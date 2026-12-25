package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The tie between a quotation and the measurements it was made from (ADR-S111): which version, which side of each row is
 * billed, and what the customer sees of it. It never changes a sheet, and losing it never changes a quotation's lines.
 */
@Component
class SalesQuotationMeasurements {

    /** A quotation that still counts as an offer for the job (alias {@code q}). */
    static final String LIVE = "q.\"deletedAt\" IS NULL AND q.status NOT IN ('cancelled', 'rejected', 'expired')"
            + " AND NOT (q.status IN ('approved', 'sent') AND q.\"validUntil\" IS NOT NULL AND q.\"validUntil\" <"
            + " company_today())";

    static final int NAME_LENGTH = 60;

    private final SalesDb db;
    private final AuditService audit;

    SalesQuotationMeasurements(SalesDb db, AuditService audit) {
        this.db = db;
        this.audit = audit;
    }

    Map<String, Object> link(String quotationId) {
        return db.row("SELECT * FROM \"SalesQuotationMeasurement\" WHERE \"quotationId\" = ? AND \"organizationId\" = ?",
                quotationId, org());
    }

    /** Live quotations of a sheet, any version, oldest first. */
    List<Map<String, Object>> live(String sheetId) {
        return db.rows("SELECT q.id, q.number, q.status, m.\"alternativeName\", v.\"versionNo\" FROM"
                + " \"SalesQuotationMeasurement\" m JOIN \"SalesQuotation\" q ON q.id = m.\"quotationId\" JOIN"
                + " \"SalesMeasurementVersion\" v ON v.id = m.\"versionId\" WHERE m.\"sheetId\" = ? AND m.\"organizationId\" = ?"
                + " AND " + LIVE + " ORDER BY q.\"createdAt\", q.id", List.of(sheetId, org()));
    }

    /** A checked alternative name (null when blank), unlike those of the sheet's other live quotations. */
    String name(String sheetId, Object raw, String exceptQuotationId) {
        String name = blank(str(raw)) ? null : str(raw).trim();
        if (name == null) {
            return null;
        }
        if (name.length() > NAME_LENGTH) {
            throw ApiException.badRequest("The name of an alternative can have " + NAME_LENGTH + " characters");
        }
        for (Map<String, Object> q : live(sheetId)) {
            if (!Objects.equals(q.get("id"), exceptQuotationId) && name.equalsIgnoreCase(str(q.get("alternativeName")))) {
                throw ApiException.conflict("Quotation " + q.get("number") + " is already named " + q.get("alternativeName"));
            }
        }
        return name;
    }

    void write(String quotationId, String sheetId, String versionId, String name, boolean printSizes, Object billing) {
        db.update("INSERT INTO \"SalesQuotationMeasurement\" (\"quotationId\", \"organizationId\", \"sheetId\", \"versionId\","
                + " \"alternativeName\", \"printSizes\", billing, \"createdById\") VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)",
                quotationId, org(), sheetId, versionId, name, printSizes, SalesDb.toJson(billing), user());
    }

    /**
     * What the quotation editor shows of the measurements, or null when there are none: where the lines no longer say what
     * was measured ({@code differences}), newer measurements, and the other offers for the same job.
     */
    Map<String, Object> describe(String quotationId, List<Map<String, Object>> lines) {
        Map<String, Object> l = link(quotationId);
        if (l == null) {
            return null;
        }
        Map<String, Object> s = db.row("SELECT s.number, s.status, v.\"versionNo\", (SELECT max(n.\"versionNo\") FROM"
                + " \"SalesMeasurementVersion\" n WHERE n.\"sheetId\" = s.id AND n.status = 'submitted') AS \"latestVersionNo\""
                + " FROM \"SalesMeasurementSheet\" s JOIN \"SalesMeasurementVersion\" v ON v.\"sheetId\" = s.id WHERE s.id = ?"
                + " AND v.id = ? AND s.\"organizationId\" = ?", l.get("sheetId"), l.get("versionId"), org());
        List<Map<String, Object>> differences = new ArrayList<>();
        for (Map<String, Object> g : SalesDb.jsonList(l.get("billing"))) {
            Map<String, Object> line = lines.stream().filter(x -> Objects.equals(x.get("id"), g.get("lineId"))).findFirst()
                    .orElse(null);
            if (line == null || dec(line.get("quantity")).compareTo(dec(g.get("quantity"))) != 0) {
                differences.add(Obj.of("group", g.get("name"), "measured", g.get("quantity"), "billBy", g.get("billBy"),
                        "quoted", line == null ? null : line.get("quantity")));
            }
        }
        return Obj.of("sheetId", l.get("sheetId"), "sheetNumber", s.get("number"), "versionId", l.get("versionId"),
                "versionNo", s.get("versionNo"), "newerVersionNo", dec(s.get("latestVersionNo")).compareTo(dec(
                        s.get("versionNo"))) > 0 ? s.get("latestVersionNo") : null, "alternativeName",
                l.get("alternativeName"), "printSizes", l.get("printSizes"), "differences", differences, "others",
                live(str(l.get("sheetId"))).stream().filter(q -> !quotationId.equals(q.get("id"))).toList());
    }

    /**
     * An edit of the quotation {@code q}: its name and size-list switch, and the tie itself. The sizes of one customer must
     * never print on another's quotation, so a new customer or site needs {@code removeMeasurements} and unties them.
     */
    void onUpdate(Map<String, Object> q, Map<String, Object> changes, Map<String, Object> in) {
        String id = str(q.get("id"));
        Map<String, Object> l = link(id);
        if (l == null) {
            return;
        }
        boolean moved = changes.containsKey("partnerId") && !same(changes.get("partnerId"), q.get("partnerId"))
                || changes.containsKey("siteId") && !same(changes.get("siteId"), q.get("siteId"));
        if (moved) {
            if (!Boolean.TRUE.equals(in.get("removeMeasurements"))) {
                throw ApiException.withBody(HttpStatus.CONFLICT, Obj.of("statusCode", 409, "message", "This quotation was"
                        + " made from site measurements. With another customer or site the measurements are taken off it;"
                        + " the lines stay", "error", "Conflict", "code", "MEASUREMENTS_REMOVED"));
            }
            db.update("DELETE FROM \"SalesQuotationMeasurement\" WHERE \"quotationId\" = ? AND \"organizationId\" = ?", id,
                    org());
            audit.recordWithCommand(AuditInput.of("SalesQuotation", id, "update", Obj.of("measurementSheetId",
                    l.get("sheetId"), "measurementVersionId", l.get("versionId")), Obj.of("measurementVersionId", null)));
            return;
        }
        if (in.containsKey("measurementName")) {
            db.row("SELECT id FROM \"SalesMeasurementSheet\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE",
                    l.get("sheetId"), org());
            db.update("UPDATE \"SalesQuotationMeasurement\" SET \"alternativeName\" = ? WHERE \"quotationId\" = ? AND"
                    + " \"organizationId\" = ?", name(str(l.get("sheetId")), in.get("measurementName"), id), id, org());
        }
        if (in.get("measurementPrintSizes") instanceof Boolean b) {
            db.update("UPDATE \"SalesQuotationMeasurement\" SET \"printSizes\" = ? WHERE \"quotationId\" = ? AND"
                    + " \"organizationId\" = ?", b, id, org());
        }
    }

    /**
     * Before a quotation is copied: locks the sheet and checks the name of the copy, so two copies at once cannot take the
     * same one. Null when there is nothing to carry over or no name was given.
     */
    String nameOfCopy(Map<String, Object> source, Object raw) {
        Map<String, Object> l = blank(str(raw)) ? null : link(str(source.get("id")));
        if (l == null) {
            return null;
        }
        db.row("SELECT id FROM \"SalesMeasurementSheet\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE",
                l.get("sheetId"), org());
        return name(str(l.get("sheetId")), raw, null);
    }

    /**
     * After a quotation was copied: the measurements go along only for the same customer, site and opportunity, and under a
     * name of their own. Returns {@code kept}, or why not ({@code other_project}, {@code no_name}, {@code cancelled}); null
     * when the source has none.
     */
    String onCopy(Map<String, Object> source, Map<String, Object> copy, String name) {
        Map<String, Object> l = link(str(source.get("id")));
        if (l == null) {
            return null;
        }
        String result = !same(source.get("partnerId"), copy.get("partnerId")) || !same(source.get("siteId"),
                copy.get("siteId")) || !same(source.get("dealId"), copy.get("dealId")) ? "other_project"
                        : name == null ? "no_name" : "cancelled".equals(db.require("SalesMeasurementSheet",
                                str(l.get("sheetId")), "Measurements not found").get("status")) ? "cancelled" : "kept";
        if ("kept".equals(result)) {
            // The copy has the same rows in the same order under new ids.
            Map<String, Object> moved = new LinkedHashMap<>();
            db.rows("SELECT a.id AS old, b.id AS new FROM \"SalesQuotationLine\" a JOIN \"SalesQuotationLine\" b ON"
                    + " b.\"quotationId\" = ? AND b.\"sortOrder\" = a.\"sortOrder\" WHERE a.\"quotationId\" = ? AND"
                    + " a.\"organizationId\" = ?", copy.get("id"), source.get("id"), org())
                    .forEach(r -> moved.put(str(r.get("old")), r.get("new")));
            List<Map<String, Object>> billing = new ArrayList<>();
            for (Map<String, Object> g : SalesDb.jsonList(l.get("billing"))) {
                Map<String, Object> m = new LinkedHashMap<>(g);
                m.put("lineId", moved.get(str(g.get("lineId"))));
                billing.add(m);
            }
            write(str(copy.get("id")), str(l.get("sheetId")), str(l.get("versionId")), name, Boolean.TRUE.equals(
                    l.get("printSizes")), billing);
        }
        return result;
    }

    /** The size list the customer gets after the quotation, or null when there is none or it is switched off. */
    SalesMeasurementPdf.SizeList sizeList(Map<String, Object> q) {
        Map<String, Object> l = link(str(q.get("id")));
        if (l == null || !Boolean.TRUE.equals(l.get("printSizes"))) {
            return null;
        }
        Map<String, Object> v = db.require("SalesMeasurementVersion", str(l.get("versionId")), "Measurements not found");
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        db.rows("SELECT * FROM \"SalesMeasurementRow\" WHERE \"versionId\" = ? AND \"organizationId\" = ? ORDER BY"
                + " \"sortOrder\"", List.of(v.get("id"), org())).forEach(r -> rows.computeIfAbsent(str(r.get("groupId")),
                        k -> new ArrayList<>()).add(r));
        List<Object> lineIds = new ArrayList<>();
        db.rows("SELECT id FROM \"SalesQuotationLine\" WHERE \"quotationId\" = ? AND \"organizationId\" = ?",
                List.of(q.get("id"), org())).forEach(r -> lineIds.add(r.get("id")));
        List<SalesMeasurementPdf.Group> groups = new ArrayList<>();
        for (Map<String, Object> g : SalesDb.jsonList(l.get("billing"))) {
            if (!lineIds.contains(g.get("lineId"))) {
                continue; // the group's line was taken off the quotation
            }
            Map<?, ?> sides = g.get("sides") instanceof Map<?, ?> m ? m : Map.of();
            String billBy = str(g.get("billBy"));
            List<SalesMeasurementPdf.Row> out = new ArrayList<>();
            for (Map<String, Object> r : rows.getOrDefault(str(g.get("groupId")), List.of())) {
                MeasurementMath.Size size = SalesMeasurementContent.size(r, str(sides.get(r.get("id"))));
                out.add(new SalesMeasurementPdf.Row(size.a(), size.b(), size.pieces(), size.label(), "length".equals(billBy)
                        ? MeasurementMath.run(str(v.get("unit")), size, size.runSide())
                        : MeasurementMath.area(str(v.get("unit")), size)));
            }
            groups.add(new SalesMeasurementPdf.Group(str(g.get("name")), billBy, out));
        }
        return groups.isEmpty() ? null : new SalesMeasurementPdf.SizeList(str(q.get("number")), str(v.get("unit")), groups);
    }

    private static boolean same(Object a, Object b) {
        String x = blank(str(a)) ? null : str(a);
        return Objects.equals(x, blank(str(b)) ? null : str(b));
    }
}
