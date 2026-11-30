package com.inventoryerp.documents.application;

import com.inventoryerp.documents.application.LabelRenderer.Label;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.validation.OneOf;
import com.inventoryerp.shared.web.ApiException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Label printing (INT-3): products, quarry stockpiles and weighbridge tickets, read org-scoped from their tables and
 * rendered by {@link LabelRenderer}. Precast pallets keep their own QR labels (ADR-S014).
 */
@Service
public class LabelService {

    /** Print {@code ids} of {@code type}. */
    public record LabelRequest(
            @NotBlank @OneOf({"product", "stockpile", "ticket", "lot", "prep"}) String type,
            @NotEmpty @Size(max = 200) List<@NotBlank String> ids,
            @Min(1) @Max(50) Integer copies,
            @OneOf({"pdf", "zpl"}) String format,
            @OneOf({"qr", "code128"}) String symbology,
            java.time.LocalDate prepDate,
            java.time.LocalDate useBy,
            @Min(0) @Max(3650) Integer useByDays) {}

    /** The rendered file. */
    public record RenderedLabels(String filename, String contentType, byte[] content) {}

    private static final String PRODUCT = """
            SELECT id, name AS title, code AS subtitle, COALESCE(barcode, code) AS code
            FROM "Product" p WHERE p."organizationId" = ? AND p."deletedAt" IS NULL""";
    private static final String STOCKPILE = """
            SELECT p.id, p.name AS title, s.name AS subtitle, p.code AS code
            FROM "QuarryStockpile" p JOIN "QuarrySite" s ON s.id = p."siteId" WHERE p."organizationId" = ?""";
    private static final String TICKET = """
            SELECT p.id, p."ticketNumber" AS title,
                   concat_ws(' · ', p."registrationPlate", pr.name,
                       CASE WHEN p."netKg" IS NULL THEN NULL ELSE trim_scale(p."netKg")::text || ' kg' END) AS subtitle,
                   p."ticketNumber" AS code
            FROM "WeighbridgeTicket" p LEFT JOIN "Product" pr ON pr.id = p."productId"
            WHERE p."organizationId" = ?""";

    /** IIP E6: an inventory lot — product name, lot number and expiry; the barcode carries the lot number. */
    private static final String LOT = """
            SELECT p.id, pr.name AS title, 'Lot ' || p."batchNumber" AS subtitle, p."batchNumber" AS code,
                   p."expiryDate" AS expiry
            FROM "InventoryBatch" p JOIN "Product" pr ON pr.id = p."productId"
            WHERE p."organizationId" = ? AND p."isActive" = true""";

    private final JdbcClient jdbc;

    public LabelService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static String select(String type) {
        return switch (type) {
            case "product" -> PRODUCT;
            case "stockpile" -> STOCKPILE;
            case "ticket" -> TICKET;
            case "lot" -> LOT;
            // IIP E6: a prep / use-by label is printed for a product; the dates come with the request.
            case "prep" -> PRODUCT;
            default -> throw ApiException.badRequest("Unknown label type " + type);
        };
    }

    private static String searchColumns(String type) {
        return switch (type) {
            case "product", "prep" -> "(p.name ILIKE ? OR p.code ILIKE ? OR COALESCE(p.barcode, '') ILIKE ?)";
            case "lot" -> "(pr.name ILIKE ? OR p.\"batchNumber\" ILIKE ? OR pr.code ILIKE ?)";
            case "stockpile" -> "(p.name ILIKE ? OR p.code ILIKE ? OR s.name ILIKE ?)";
            default -> "(p.\"ticketNumber\" ILIKE ? OR COALESCE(p.\"registrationPlate\", '') ILIKE ?"
                    + " OR COALESCE(pr.name, '') ILIKE ?)";
        };
    }

    /** What can be printed, at most 50. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> sources(String type, String search) {
        String like = "%" + (search == null ? "" : search.trim().replace("%", "\\%").replace("_", "\\_")) + "%";
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql(select(type) + " AND " + searchColumns(type)
                + " ORDER BY 2 LIMIT 50").params(TenantContext.organizationId(), like, like, like));
        rows.forEach(LabelService::expiryNote);
        return rows;
    }

    /** IIP E6: a lot's expiry as "EXP yyyy-MM-dd" in the business time zone (in {@code note}); no-op otherwise. */
    private static void expiryNote(Map<String, Object> row) {
        if (!row.containsKey("expiry")) {
            return;
        }
        Object v = row.remove("expiry");
        java.time.Instant at = v instanceof java.time.Instant i ? i
                : v instanceof java.sql.Timestamp t ? t.toInstant()
                : v instanceof java.time.OffsetDateTime o ? o.toInstant()
                : v instanceof java.time.LocalDateTime l ? l.toInstant(java.time.ZoneOffset.UTC)
                : v == null ? null : java.time.Instant.parse(v.toString());
        row.put("note", at == null ? null
                : "EXP " + at.atZone(com.inventoryerp.kernel.common.BusinessZone.get()).toLocalDate());
    }

    /**
     * IIP E6: the prep line and the use-by line of a prep label. Prep date = the request's, else today (business
     * zone); use-by = the request's date, else prep date + {@code useByDays}; one of the two is required.
     */
    static String[] prepLines(LabelRequest in) {
        java.time.LocalDate prepDate = in.prepDate() != null ? in.prepDate()
                : java.time.LocalDate.now(com.inventoryerp.kernel.common.BusinessZone.get());
        java.time.LocalDate useBy = in.useBy() != null ? in.useBy()
                : in.useByDays() != null ? prepDate.plusDays(in.useByDays()) : null;
        if (useBy == null) {
            throw ApiException.badRequest("useBy or useByDays is required for prep labels");
        }
        if (useBy.isBefore(prepDate)) {
            throw ApiException.badRequest("useBy must not be before prepDate");
        }
        return new String[] {"Prep " + prepDate, "USE BY " + useBy};
    }

    /** Renders in the order requested; 404 when an id is unknown here. */
    @Transactional(readOnly = true)
    public RenderedLabels render(LabelRequest in) {
        String[] prep = "prep".equals(in.type()) ? prepLines(in) : null;
        Map<String, Label> found = new LinkedHashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql(select(in.type()) + " AND p.id = ANY(?::text[])")
                .params(TenantContext.organizationId(), in.ids().toArray(String[]::new)))) {
            expiryNote(r);
            found.put((String) r.get("id"), prep != null
                    ? new Label((String) r.get("title"), prep[0], (String) r.get("code"), prep[1])
                    : new Label((String) r.get("title"), (String) r.get("subtitle"), (String) r.get("code"),
                            (String) r.get("note")));
        }
        List<Label> labels = new ArrayList<>();
        for (String id : in.ids()) {
            Label label = found.get(id);
            if (label == null) {
                throw ApiException.notFound("Label source not found");
            }
            labels.add(label);
        }
        String symbology = in.symbology() == null ? LabelRenderer.QR : in.symbology();
        int copies = in.copies() == null ? 1 : in.copies();
        if ("zpl".equals(in.format())) {
            return new RenderedLabels("labels.zpl", "text/plain",
                    LabelRenderer.zpl(labels, symbology, copies).getBytes(StandardCharsets.UTF_8));
        }
        return new RenderedLabels("labels.pdf", "application/pdf", LabelRenderer.pdf(labels, symbology, copies));
    }
}
