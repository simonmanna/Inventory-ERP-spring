package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.MeasurementMath.Size;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/** The groups and rows of one version of a measurement sheet (ADR-S111): checked, written and read here only. */
@Component
class SalesMeasurementContent {

    static final int MAX_GROUPS = 50;
    static final int MAX_ROWS = 2_000;

    private final SalesDb db;

    SalesMeasurementContent(SalesDb db) {
        this.db = db;
    }

    /** A stored row; {@code side} replaces the stored running side (null keeps it). */
    static Size size(Map<String, Object> r, String side) {
        return new Size(SalesDb.dec(r.get("sideA")), SalesDb.dec(r.get("sideB")), SalesDb.dec(r.get("pieces")).intValue(),
                str(r.get("label")), side == null ? str(r.get("runSide")) : side);
    }

    /** Groups with rows and totals, in order. */
    List<Map<String, Object>> read(String versionId, String unit) {
        Map<String, List<Map<String, Object>>> byGroup = new LinkedHashMap<>();
        List<Map<String, Object>> groups = db.rows("SELECT id, name FROM \"SalesMeasurementGroup\" WHERE \"versionId\" = ? AND"
                + " \"organizationId\" = ? ORDER BY \"sortOrder\"", List.of(versionId, org()));
        for (Map<String, Object> r : db.rows("SELECT r.id, r.\"groupId\", r.\"sideA\", r.\"sideB\", r.pieces,"
                + " r.\"piecesSource\", r.\"confirmedAt\", r.\"confirmedById\", r.\"runSide\", r.label, r.\"originalText\","
                + " r.warnings, r.\"acknowledgedAt\", r.\"acknowledgedById\", r.\"sourceRowId\", r.\"measuredById\", "
                + SalesMeasurementService.name("m") + " AS \"measuredByName\" FROM \"SalesMeasurementRow\" r LEFT JOIN"
                + " \"User\" m ON m.id = r.\"measuredById\" WHERE r.\"versionId\" = ? AND r.\"organizationId\" = ? ORDER BY"
                + " r.\"sortOrder\"", List.of(versionId, org()))) {
            byGroup.computeIfAbsent(str(r.remove("groupId")), k -> new ArrayList<>()).add(r);
        }
        for (Map<String, Object> g : groups) {
            List<Map<String, Object>> rows = byGroup.getOrDefault(str(g.get("id")), List.of());
            g.put("rows", rows);
            g.put("totals", totals(unit, rows));
        }
        return groups;
    }

    static Map<String, Object> totals(String unit, List<Map<String, Object>> rows) {
        MeasurementMath.Totals t = MeasurementMath.totals(unit, rows.stream().map(r -> size(r, null)).toList());
        return Obj.of("rows", t.rows(), "pieces", t.pieces(), "inferred", rows.stream().filter(r -> "inferred".equals(
                r.get("piecesSource"))).count(), "area", JsNumbers.js(t.area()), "run", JsNumbers.js(t.run()), "unchosen",
                t.unchosen(), "toCheck", rows.stream().filter(SalesMeasurementContent::unchecked).count());
    }

    static boolean unchecked(Map<String, Object> r) {
        return r.get("warnings") instanceof List<?> w && !w.isEmpty() && r.get("acknowledgedAt") == null;
    }

    /**
     * Replace the content of a draft version. What a person confirmed, accepted or measured keeps its name and time as long
     * as the row still says the same; the checks are worked out here, never taken from the request.
     */
    void write(String versionId, String unit, Object raw) {
        List<Map<String, Object>> groups = objects(raw, "groups");
        if (groups.size() > MAX_GROUPS) {
            throw ApiException.badRequest("A sheet can have " + MAX_GROUPS + " groups");
        }
        Map<String, Map<String, Object>> before = new LinkedHashMap<>();
        db.rows("SELECT * FROM \"SalesMeasurementRow\" WHERE \"versionId\" = ? AND \"organizationId\" = ?",
                List.of(versionId, org())).forEach(r -> before.put(str(r.get("id")), r));
        Set<Object> groupsBefore = new java.util.HashSet<>();
        db.rows("SELECT id FROM \"SalesMeasurementGroup\" WHERE \"versionId\" = ? AND \"organizationId\" = ?",
                List.of(versionId, org())).forEach(g -> groupsBefore.add(g.get("id")));
        // Ids are kept only when they are ours; every other id is a name the client gave a new row.
        Map<String, String> ids = new LinkedHashMap<>();
        int count = 0;
        for (Map<String, Object> g : groups) {
            for (Map<String, Object> r : objects(g.get("rows"), "rows")) {
                String given = blank(str(r.get("id"))) ? "row " + count : str(r.get("id"));
                if (ids.put(given, before.containsKey(given) ? given : SalesDb.newId()) != null) {
                    throw ApiException.badRequest("Two rows have the same id");
                }
                r.put("id", given);
                count++;
            }
        }
        if (count > MAX_ROWS) {
            throw ApiException.badRequest("A sheet can have " + MAX_ROWS + " rows");
        }
        db.update("DELETE FROM \"SalesMeasurementGroup\" WHERE \"versionId\" = ? AND \"organizationId\" = ?", versionId, org());
        int sortGroup = 0;
        int sortRow = 0;
        for (Map<String, Object> g : groups) {
            String name = text(g, "name", 120);
            if (name == null) {
                throw ApiException.badRequest("Every group needs a name");
            }
            String groupId = groupsBefore.remove(g.get("id")) ? str(g.get("id")) : SalesDb.newId();
            db.insert("SalesMeasurementGroup", Obj.of("id", groupId, "versionId", versionId, "sortOrder", sortGroup++, "name",
                    name));
            List<Map<String, Object>> rows = objects(g.get("rows"), "rows");
            List<Size> sizes = rows.stream().map(SalesMeasurementContent::requested).toList();
            List<List<String>> warnings = MeasurementMath.warnings(unit, sizes);
            for (int i = 0; i < rows.size(); i++) {
                Map<String, Object> r = rows.get(i);
                Map<String, Object> row = row(r, sizes.get(i), warnings.get(i), before.get(str(r.get("id"))));
                row.put("id", ids.get(str(r.get("id"))));
                row.put("versionId", versionId);
                row.put("groupId", groupId);
                row.put("sortOrder", sortRow++);
                row.put("sourceRowId", r.get("sourceRowId") == null ? null : ids.get(str(r.get("sourceRowId"))));
                db.insert("SalesMeasurementRow", row);
            }
        }
    }

    private static Map<String, Object> row(Map<String, Object> in, Size s, List<String> warnings, Map<String, Object> was) {
        boolean sameSize = was != null && SalesDb.dec(was.get("sideA")).compareTo(s.a()) == 0
                && SalesDb.dec(was.get("sideB")).compareTo(s.b()) == 0;
        boolean samePieces = was != null && SalesDb.dec(was.get("pieces")).intValue() == s.pieces();
        String original = text(in, "originalText", 300);
        String source = in.get("pieces") == null || in.get("piecesSource") == null ? "inferred" : str(in.get("piecesSource"));
        if (!List.of("stated", "inferred", "confirmed").contains(source)) {
            throw ApiException.badRequest("piecesSource must be one of: stated, inferred, confirmed");
        }
        if ("stated".equals(source) && original != null && !MeasurementTextParser.statesPieces(original)) {
            source = "inferred"; // the message did not say it, whatever the client claims
        }
        Map<String, Object> row = Obj.of("sideA", s.a(), "sideB", s.b(), "pieces", s.pieces(), "piecesSource", source,
                "runSide", s.runSide(), "label", s.label(), "originalText", original);
        if ("confirmed".equals(source)) {
            boolean kept = samePieces && was.get("confirmedAt") != null;
            row.put("confirmedAt", kept ? was.get("confirmedAt") : Instant.now());
            row.put("confirmedById", kept ? was.get("confirmedById") : user());
        }
        if (!warnings.isEmpty()) {
            row.put("warnings", warnings);
            if (Boolean.TRUE.equals(in.get("acknowledged")) || in.get("acknowledgedAt") != null) {
                boolean kept = sameSize && samePieces && was.get("acknowledgedAt") != null && Objects.equals(
                        was.get("warnings"), warnings);
                // An old acceptance does not cover a row that changed since: only a fresh one does.
                if (kept || Boolean.TRUE.equals(in.get("acknowledged"))) {
                    row.put("acknowledgedAt", kept ? was.get("acknowledgedAt") : Instant.now());
                    row.put("acknowledgedById", kept ? was.get("acknowledgedById") : user());
                }
            }
        }
        row.put("measuredById", sameSize ? was.get("measuredById") : user());
        return row;
    }

    /** The sizes of a request row; the running side stays open (null) when the second side is longer and nobody chose. */
    private static Size requested(Map<String, Object> r) {
        BigDecimal a = side(r.get("sideA"));
        BigDecimal b = side(r.get("sideB"));
        BigDecimal pieces = r.get("pieces") == null ? BigDecimal.ONE : number(r.get("pieces"), "pieces");
        if (pieces.signum() <= 0 || pieces.stripTrailingZeros().scale() > 0 || pieces.compareTo(new BigDecimal(99_999)) > 0) {
            throw ApiException.badRequest("pieces must be a whole number from 1 to 99999");
        }
        String run = blank(str(r.get("runSide"))) ? null : str(r.get("runSide"));
        if (run != null && !Set.of("a", "b").contains(run)) {
            throw ApiException.badRequest("runSide must be one of: a, b");
        }
        Size s = new Size(a, b, pieces.intValue(), text(r, "label", 60), run);
        return run != null || MeasurementMath.asksRunSide(s) ? s : new Size(a, b, s.pieces(), s.label(), "a");
    }

    private static BigDecimal side(Object v) {
        BigDecimal d = number(v, "A side");
        if (d.signum() <= 0) {
            throw ApiException.badRequest("Both sides must be greater than 0");
        }
        if (d.stripTrailingZeros().scale() > 4 || d.compareTo(new BigDecimal(100_000)) >= 0) {
            throw ApiException.badRequest("A side can have 5 digits and 4 decimals");
        }
        return d;
    }

    private static BigDecimal number(Object v, String field) {
        String s = str(v);
        if (blank(s) || s.length() > 30 || !s.matches("-?\\d+(\\.\\d+)?([eE]-?\\d{1,2})?")) {
            throw ApiException.badRequest(field + " must be a number");
        }
        return new BigDecimal(s);
    }

    static String text(Map<String, Object> in, String key, int max) {
        String v = str(in.get(key));
        if (blank(v)) {
            return null;
        }
        if (v.length() > max) {
            throw ApiException.badRequest(key + " is too long (at most " + max + " characters)");
        }
        return v.trim();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> objects(Object raw, String field) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> l) || !l.stream().allMatch(Map.class::isInstance)) {
            throw ApiException.badRequest(field + " must be a list");
        }
        return (List<Map<String, Object>>) raw;
    }
}
