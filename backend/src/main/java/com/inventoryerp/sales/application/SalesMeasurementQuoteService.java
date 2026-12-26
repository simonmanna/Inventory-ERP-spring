package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.core.application.ProductSizingService;
import com.inventoryerp.core.application.UomConversionService.LineUnit;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.MeasurementMath.Size;
import com.inventoryerp.sales.application.MeasurementMath.Totals;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Quotations from submitted measurements (ADR-S111). Sales chooses for each group what it is made of and whether it is
 * billed per m² or per metre; each group becomes one line in that unit, priced like any other line by
 * {@link SalesQuotationService}. A second offer for the same job is made only on purpose and under its own name.
 */
@Service
public class SalesMeasurementQuoteService {

    private final SalesDb db;
    private final SalesMeasurementService sheets;
    private final SalesMeasurementContent content;
    private final SalesQuotationMeasurements links;
    private final SalesQuotationService quotations;
    private final ProductSizingService sizing;
    private final AuditService audit;
    private final SalesMeasurementNotices notices;

    public SalesMeasurementQuoteService(SalesDb db, SalesMeasurementService sheets, SalesMeasurementContent content,
            SalesQuotationMeasurements links, SalesQuotationService quotations, ProductSizingService sizing,
            AuditService audit, SalesMeasurementNotices notices) {
        this.db = db;
        this.sheets = sheets;
        this.content = content;
        this.links = links;
        this.quotations = quotations;
        this.sizing = sizing;
        this.audit = audit;
        this.notices = notices;
    }

    /**
     * Body: {@code revision}, {@code groups} ({@code groupId, productId, variantId?, billBy, runSides?: {rowId: a|b}} or
     * {@code groupId, skip: true} for each group of the sheet), {@code alternative?}, {@code alternativeName?},
     * {@code printSizes?}. Returns the draft quotation.
     */
    @Transactional
    public Map<String, Object> create(String sheetId, Map<String, Object> in) {
        Map<String, Object> s = sheets.lock(sheetId, in);
        if (!"submitted".equals(s.get("status"))) {
            throw ApiException.conflict("draft".equals(s.get("status"))
                    ? "The measurements are not submitted yet" : "This sheet is cancelled");
        }
        if (s.get("partnerId") == null) {
            throw ApiException.badRequest("Link the customer first");
        }
        List<Map<String, Object>> live = links.live(sheetId);
        String name = links.name(sheetId, in.get("alternativeName"), null);
        if (!live.isEmpty() && !Boolean.TRUE.equals(in.get("alternative"))) {
            throw ApiException.withBody(HttpStatus.CONFLICT, Obj.of("statusCode", 409, "message", "These measurements already"
                    + " have a quotation: " + String.join(", ", live.stream().map(q -> str(q.get("number"))).toList()),
                    "error", "Conflict", "code", "ALREADY_QUOTED", "quotations", live));
        }
        if (!live.isEmpty() && name == null) {
            throw ApiException.badRequest("Give this alternative a name, for example the stone");
        }
        String unit = str(s.get("unit"));
        Map<String, Map<String, Object>> choices = new LinkedHashMap<>();
        for (Map<String, Object> c : SalesMeasurementContent.objects(in.get("groups"), "groups")) {
            if (choices.put(str(c.get("groupId")), c) != null) {
                throw ApiException.badRequest("A group is there twice");
            }
        }
        List<Map<String, Object>> lines = new ArrayList<>();
        List<Map<String, Object>> billing = new ArrayList<>();
        for (Map<String, Object> g : content.read(str(s.get("versionId")), unit)) {
            Map<String, Object> c = choices.remove(str(g.get("id")));
            if (c == null) {
                throw ApiException.badRequest("Choose a product for " + g.get("name") + ", or leave it out");
            }
            if (!Boolean.TRUE.equals(c.get("skip"))) {
                line(unit, g, c, lines, billing);
            }
        }
        if (!choices.isEmpty()) {
            throw ApiException.badRequest("A group is not on this sheet");
        }
        if (lines.isEmpty()) {
            throw ApiException.badRequest("Every group is left out; there is nothing to quote");
        }
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("partnerId", s.get("partnerId"));
        for (String k : List.of("siteId", "dealId", "branchId")) {
            if (s.get(k) != null) {
                q.put(k, s.get(k));
            }
        }
        q.put("ownerId", s.get("salespersonId") == null ? user() : s.get("salespersonId"));
        q.put("lines", lines);
        String id = str(quotations.create(q).get("id"));
        List<Map<String, Object>> stored = db.rows("SELECT id, quantity FROM \"SalesQuotationLine\" WHERE \"quotationId\" = ?"
                + " AND \"organizationId\" = ? ORDER BY \"sortOrder\"", id, org());
        for (int i = 0; i < billing.size(); i++) {
            billing.get(i).put("lineId", stored.get(i).get("id"));
        }
        links.write(id, sheetId, str(s.get("versionId")), name, !Boolean.FALSE.equals(in.get("printSizes")), billing);
        audit.recordWithCommand(AuditInput.of("SalesMeasurementSheet", sheetId, "update", null, Obj.of("quotationId", id,
                "versionNo", s.get("versionNo"), "alternativeName", name, "billing", billing)));
        if (live.isEmpty()) {
            notices.quoted(s); // once for the job, not for every alternative
        }
        return quotations.get(id);
    }

    private void line(String unit, Map<String, Object> g, Map<String, Object> c, List<Map<String, Object>> lines,
            List<Map<String, Object>> billing) {
        String billBy = str(c.get("billBy"));
        if (!"area".equals(billBy) && !"length".equals(billBy)) {
            throw ApiException.badRequest("billBy must be one of: area, length");
        }
        String productId = str(c.get("productId"));
        if (SalesDb.blank(productId)) {
            throw ApiException.badRequest("Choose a product for " + g.get("name") + ", or leave it out");
        }
        LineUnit metric = sizing.lineUnit(productId, billBy);
        Map<?, ?> answers = c.get("runSides") instanceof Map<?, ?> m ? m : Map.of();
        List<Size> sizes = new ArrayList<>();
        Map<String, Object> sides = new LinkedHashMap<>();
        for (Map<String, Object> r : SalesDb.jsonList(g.get("rows"))) {
            String side = str(answers.get(r.get("id")));
            if (side != null && !"a".equals(side) && !"b".equals(side)) {
                throw ApiException.badRequest("runSide must be one of: a, b");
            }
            Size size = SalesMeasurementContent.size(r, side);
            sizes.add(size);
            if ("length".equals(billBy) && size.runSide() != null) {
                sides.put(str(r.get("id")), size.runSide());
            }
        }
        Totals t = MeasurementMath.totals(unit, sizes);
        if ("length".equals(billBy) && t.unchosen() > 0) {
            throw ApiException.badRequest("Choose the side to bill for " + t.unchosen() + " row(s) of " + g.get("name"));
        }
        BigDecimal quantity = "length".equals(billBy) ? t.run() : t.area();
        String variantId = db.variantOf(c.get("variantId"), productId);
        Map<String, Object> p = db.row("SELECT p.name, (SELECT v.name FROM \"ProductVariant\" v WHERE v.id = ?) AS variant FROM"
                + " \"Product\" p WHERE p.id = ? AND p.\"organizationId\" = ?", variantId, productId, org());
        Map<String, Object> line = Obj.of("productId", productId, "description", g.get("name") + " – " + p.get("name")
                + (p.get("variant") == null ? "" : " " + p.get("variant")) + " (" + t.pieces() + " pcs" + (metric == null
                        ? "area".equals(billBy) ? ", per m²" : ", per m" : "") + ")", "quantity", quantity);
        if (variantId != null) {
            line.put("variantId", variantId);
        }
        if (metric != null) {
            line.put("uomId", metric.uomId()); // without it the line would count in the product's sales pack
        }
        lines.add(line);
        billing.add(Obj.of("groupId", g.get("id"), "name", g.get("name"), "billBy", billBy, "quantity", JsNumbers.js(quantity),
                "sides", sides));
    }
}
