package com.inventoryerp.core.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * IIP E3 (not in Nest): product-master import, built like the opening-stock import (ADR-S090).
 *
 * <ol>
 *   <li>{@link #preview}: per-row validation and a {@code previewToken} — a hash of the resolved rows plus a snapshot of
 *       every input the apply depends on (each existing product's {@code updatedAt}, the category and unit ids). No
 *       writes.</li>
 *   <li>{@link #importRun}: needs that token and {@code approve: true}; the file is validated again and a changed input
 *       is 409 {@value #STALE}. Every row applies in one transaction through {@link ProductService} (its rules, events
 *       and audit), so the file applies completely or not at all. The same rows twice are 409 (unique import hash); a
 *       replayed Idempotency-Key gets the first answer.</li>
 * </ol>
 *
 * <p>A row whose code is new creates a product; a row whose code exists updates the master-data fields only (name, SKU,
 * barcode, description, category, sales price, minimum and reorder quantities, active, can be sold). Fields that change
 * stock valuation or tracking (type, unit, costing method, cost price, tracking flags) cannot change by import: a row
 * that tries is a row error.
 */
@Service
public class ProductImportService {

    public static final String STALE = "Preview is stale — preview and import again";
    public static final int MAX_ROWS = 5000;

    private static final Set<String> TYPES = Set.of("stockable", "consumable", "service", "fee", "subscription",
            "asset");
    private static final Set<String> COSTING = Set.of("AVCO", "FIFO", "STANDARD", "SPECIFIC");

    /** One file row as parsed by the client (every cell a string; blank = not given). */
    public record Row(Integer rowNo, String code, String name, String sku, String barcode, String description,
            String productType, String category, String uom, String salesPrice, String costPrice, String minQuantity,
            String reorderQty, String costingMethod, String trackInventory, String batchTracking,
            String expiryTracking, String serialTracking, String isActive, String canBeSold) {}

    /** Fields of a new product (component names = Product fields; null = not given). */
    public record NewProduct(String code, String name, String sku, String barcode, String description, String productType,
            String categoryId, String uomId, BigDecimal salesPrice, BigDecimal costPrice, BigDecimal minQuantity,
            BigDecimal reorderQty, String costingMethod, Boolean trackInventory, Boolean batchTracking,
            Boolean expiryTracking, Boolean serialTracking, Boolean isActive, Boolean canBeSold) {}

    /** Master-data fields an import may change on an existing product. */
    public record ProductChange(String name, String sku, String barcode, String description, String categoryId,
            BigDecimal salesPrice, BigDecimal minQuantity, BigDecimal reorderQty, Boolean isActive,
            Boolean canBeSold) {}

    private record Checked(int rowNo, Row in, String action, String productId, NewProduct create, ProductChange change,
            Map<String, Object> changes, List<String> errors) {}

    private record Validation(List<Checked> rows, List<String> globalErrors, String snapshot) {
        boolean valid() {
            return globalErrors.isEmpty() && rows.stream().allMatch(r -> r.errors().isEmpty());
        }

        int errorCount() {
            return globalErrors.size() + rows.stream().mapToInt(r -> r.errors().size()).sum();
        }
    }

    private final JdbcClient jdbc;
    private final EntityManager em;
    private final ProductService products;
    private final SequenceService seq;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;

    public ProductImportService(JdbcClient jdbc, EntityManager em, ProductService products, SequenceService seq,
            AuditService audit, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.em = em;
        this.products = products;
        this.seq = seq;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
        this.readTx = new TransactionTemplate(txm);
        this.readTx.setReadOnly(true);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    // ================================================================== preview

    /** Validate the rows; no writes. */
    public Map<String, Object> preview(List<Row> rows) {
        assertSize(rows);
        Validation v = readTx.execute(s -> validate(rows));
        return view(Objects.requireNonNull(v));
    }

    private static void assertSize(List<Row> rows) {
        if (rows == null || rows.isEmpty()) {
            throw ApiException.badRequest("The file has no rows");
        }
        if (rows.size() > MAX_ROWS) {
            throw ApiException.badRequest("A product import file holds at most " + MAX_ROWS + " rows; split it");
        }
    }

    private Map<String, Object> view(Validation v) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean valid = v.valid();
        out.put("valid", valid);
        out.put("previewToken", valid ? previewToken(v) : null);
        out.put("rowCount", v.rows().size());
        out.put("errorCount", v.errorCount());
        out.put("createCount", v.rows().stream().filter(r -> "create".equals(r.action())).count());
        out.put("updateCount", v.rows().stream().filter(r -> "update".equals(r.action())).count());
        out.put("globalErrors", v.globalErrors());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Checked c : v.rows()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("rowNo", c.rowNo());
            r.put("code", trim(c.in().code()));
            r.put("name", trim(c.in().name()));
            r.put("action", c.action());
            r.put("productId", c.productId());
            r.put("changes", c.changes());
            r.put("errors", c.errors());
            rows.add(r);
        }
        out.put("rows", rows);
        return out;
    }

    // ================================================================== validation

    private Validation validate(List<Row> rows) {
        String org = org();
        List<String> codes = new ArrayList<>();
        for (Row r : rows) {
            if (trim(r.code()) != null) {
                codes.add(trim(r.code()));
            }
        }
        Map<String, Map<String, Object>> existing = new HashMap<>();
        if (!codes.isEmpty()) {
            for (Map<String, Object> p : SqlRows.list(jdbc.sql("SELECT id, code, name, sku, barcode, description,"
                    + " \"productType\"::text AS \"productType\", \"categoryId\", \"uomId\", \"salesPrice\", \"costPrice\","
                    + " \"minQuantity\", \"reorderQty\", \"costingMethod\"::text AS \"costingMethod\", \"trackInventory\","
                    + " \"batchTracking\", \"expiryTracking\", \"serialTracking\", \"isActive\", \"canBeSold\","
                    + " \"deletedAt\", \"updatedAt\" FROM \"Product\" WHERE \"organizationId\" = :org AND code IN (:codes)")
                    .param("org", org).param("codes", codes))) {
                existing.put(String.valueOf(p.get("code")), p);
            }
        }
        Map<String, String> categories = new HashMap<>();
        for (Map<String, Object> c : SqlRows.list(jdbc.sql("SELECT id, name FROM \"ProductCategory\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY \"createdAt\"").param(org))) {
            categories.putIfAbsent(String.valueOf(c.get("name")).trim().toLowerCase(Locale.ROOT), (String) c.get("id"));
        }
        Map<String, String> uoms = new HashMap<>();
        for (Map<String, Object> u : SqlRows.list(jdbc.sql("SELECT id, code FROM \"UnitOfMeasure\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").param(org))) {
            uoms.put(String.valueOf(u.get("code")).trim().toUpperCase(Locale.ROOT), (String) u.get("id"));
        }
        Map<String, String> barcodeOwner = new HashMap<>();
        List<String> barcodes = rows.stream().map(r -> trim(r.barcode())).filter(Objects::nonNull).toList();
        if (!barcodes.isEmpty()) {
            for (Map<String, Object> b : SqlRows.list(jdbc.sql("SELECT code, barcode FROM \"Product\" WHERE"
                    + " \"organizationId\" = :org AND barcode IN (:b)").param("org", org).param("b", barcodes))) {
                barcodeOwner.put(String.valueOf(b.get("barcode")), String.valueOf(b.get("code")));
            }
        }
        Map<String, Integer> seenCodes = new HashMap<>();
        Map<String, Integer> seenBarcodes = new HashMap<>();
        List<Checked> out = new ArrayList<>();
        StringBuilder snapshot = new StringBuilder();
        int i = 0;
        for (Row r : rows) {
            i++;
            int rowNo = r.rowNo() == null ? i : r.rowNo();
            Checked c = check(r, rowNo, existing, categories, uoms, barcodeOwner, seenCodes, seenBarcodes);
            out.add(c);
            if (c.productId() != null) {
                snapshot.append(c.productId()).append('@').append(existing.get(trim(r.code())).get("updatedAt"))
                        .append('\n');
            }
        }
        return new Validation(out, List.of(), snapshot.toString());
    }

    private Checked check(Row in, int rowNo, Map<String, Map<String, Object>> existing, Map<String, String> categories,
            Map<String, String> uoms, Map<String, String> barcodeOwner, Map<String, Integer> seenCodes,
            Map<String, Integer> seenBarcodes) {
        List<String> errors = new ArrayList<>();
        String code = trim(in.code());
        if (code == null) {
            errors.add("code is required");
        } else if (code.length() > 64) {
            errors.add("code is longer than 64 characters");
        } else {
            Integer first = seenCodes.putIfAbsent(code, rowNo);
            if (first != null) {
                errors.add("code " + code + " is also on row " + first);
            }
        }
        String name = trim(in.name());
        if (name != null && name.length() > 255) {
            errors.add("name is longer than 255 characters");
        }
        String categoryId = null;
        if (trim(in.category()) != null) {
            categoryId = categories.get(trim(in.category()).toLowerCase(Locale.ROOT));
            if (categoryId == null) {
                errors.add("category " + trim(in.category()) + " not found");
            }
        }
        String uomId = null;
        if (trim(in.uom()) != null) {
            uomId = uoms.get(trim(in.uom()).toUpperCase(Locale.ROOT));
            if (uomId == null) {
                errors.add("unit " + trim(in.uom()) + " not found");
            }
        }
        String type = lower(in.productType());
        if (type != null && !TYPES.contains(type)) {
            errors.add("type must be one of: stockable, consumable, service, fee, subscription, asset");
        }
        String costing = upper(in.costingMethod());
        if (costing != null && !COSTING.contains(costing)) {
            errors.add("costing method must be one of: AVCO, FIFO, STANDARD, SPECIFIC");
        }
        BigDecimal salesPrice = amount(in.salesPrice(), "sales price", errors);
        BigDecimal costPrice = amount(in.costPrice(), "cost price", errors);
        BigDecimal minQty = amount(in.minQuantity(), "minimum quantity", errors);
        BigDecimal reorderQty = amount(in.reorderQty(), "reorder quantity", errors);
        Boolean track = bool(in.trackInventory(), "track inventory", errors);
        Boolean lots = bool(in.batchTracking(), "batch tracking", errors);
        Boolean expiry = bool(in.expiryTracking(), "expiry tracking", errors);
        Boolean serials = bool(in.serialTracking(), "serial tracking", errors);
        Boolean active = bool(in.isActive(), "active", errors);
        Boolean sold = bool(in.canBeSold(), "can be sold", errors);
        String barcode = trim(in.barcode());
        if (barcode != null) {
            Integer first = seenBarcodes.putIfAbsent(barcode, rowNo);
            if (first != null) {
                errors.add("barcode " + barcode + " is also on row " + first);
            }
            String owner = barcodeOwner.get(barcode);
            if (owner != null && !owner.equals(code)) {
                errors.add("barcode " + barcode + " belongs to product " + owner);
            }
        }
        Map<String, Object> p = code == null ? null : existing.get(code);
        if (p != null && p.get("deletedAt") != null) {
            errors.add("product " + code + " is deleted; restore it before importing it");
            return new Checked(rowNo, in, "error", null, null, null, null, errors);
        }
        if (p == null) {
            if (name == null) {
                errors.add("name is required for a new product");
            }
            NewProduct create = new NewProduct(code, name, trim(in.sku()), barcode, trim(in.description()),
                    type == null ? "stockable" : type, categoryId, uomId, salesPrice, costPrice, minQty, reorderQty,
                    costing, track, lots, expiry, serials, active, sold);
            return new Checked(rowNo, in, errors.isEmpty() ? "create" : "error", null, create, null, null, errors);
        }
        // Existing product: only master data may change.
        String id = (String) p.get("id");
        locked(errors, "type", type, p.get("productType"));
        locked(errors, "unit", uomId, p.get("uomId"));
        locked(errors, "costing method", costing, p.get("costingMethod"));
        lockedNumber(errors, "cost price", costPrice, p.get("costPrice"));
        locked(errors, "track inventory", track, p.get("trackInventory"));
        locked(errors, "batch tracking", lots, p.get("batchTracking"));
        locked(errors, "expiry tracking", expiry, p.get("expiryTracking"));
        locked(errors, "serial tracking", serials, p.get("serialTracking"));
        Map<String, Object> changes = new LinkedHashMap<>();
        String newName = differs(changes, "name", name, p.get("name"));
        String newSku = differs(changes, "sku", trim(in.sku()), p.get("sku"));
        String newBarcode = differs(changes, "barcode", barcode, p.get("barcode"));
        String newDesc = differs(changes, "description", trim(in.description()), p.get("description"));
        String newCategory = differs(changes, "categoryId", categoryId, p.get("categoryId"));
        BigDecimal newSales = differsNumber(changes, "salesPrice", salesPrice, p.get("salesPrice"));
        BigDecimal newMin = differsNumber(changes, "minQuantity", minQty, p.get("minQuantity"));
        BigDecimal newReorder = differsNumber(changes, "reorderQty", reorderQty, p.get("reorderQty"));
        Boolean newActive = differs(changes, "isActive", active, p.get("isActive"));
        Boolean newSold = differs(changes, "canBeSold", sold, p.get("canBeSold"));
        ProductChange change = new ProductChange(newName, newSku, newBarcode, newDesc, newCategory, newSales, newMin,
                newReorder, newActive, newSold);
        String action = !errors.isEmpty() ? "error" : changes.isEmpty() ? "unchanged" : "update";
        return new Checked(rowNo, in, action, id, null, change, changes, errors);
    }

    private static void locked(List<String> errors, String label, Object given, Object current) {
        if (given != null && !Objects.equals(String.valueOf(given), String.valueOf(current))) {
            errors.add(label + " cannot change by import; edit the product instead");
        }
    }

    private static void lockedNumber(List<String> errors, String label, BigDecimal given, Object current) {
        BigDecimal cur = current == null ? null : new BigDecimal(current.toString());
        if (given != null && (cur == null || given.compareTo(cur) != 0)) {
            errors.add(label + " cannot change by import; edit the product instead");
        }
    }

    private static <T> T differs(Map<String, Object> changes, String field, T given, Object current) {
        if (given == null || Objects.equals(String.valueOf(given), String.valueOf(current))) {
            return null;
        }
        changes.put(field, Obj.of("from", current, "to", given));
        return given;
    }

    private static BigDecimal differsNumber(Map<String, Object> changes, String field, BigDecimal given,
            Object current) {
        BigDecimal cur = current == null ? null : new BigDecimal(current.toString());
        if (given == null || (cur != null && given.compareTo(cur) == 0)) {
            return null;
        }
        changes.put(field, Obj.of("from", cur == null ? null : cur.stripTrailingZeros().toPlainString(), "to",
                given.stripTrailingZeros().toPlainString()));
        return given;
    }

    private static BigDecimal amount(String raw, String label, List<String> errors) {
        String s = trim(raw);
        if (s == null) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(s.replace(",", ""));
            if (v.signum() < 0) {
                errors.add(label + " must not be negative");
                return null;
            }
            return v;
        } catch (NumberFormatException e) {
            errors.add(label + " must be a number");
            return null;
        }
    }

    private static Boolean bool(String raw, String label, List<String> errors) {
        String s = lower(raw);
        if (s == null) {
            return null;
        }
        return switch (s) {
            case "true", "yes", "y", "1" -> Boolean.TRUE;
            case "false", "no", "n", "0" -> Boolean.FALSE;
            default -> {
                errors.add(label + " must be yes or no");
                yield null;
            }
        };
    }

    private static String trim(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String lower(String s) {
        String t = trim(s);
        return t == null ? null : t.toLowerCase(Locale.ROOT);
    }

    private static String upper(String s) {
        String t = trim(s);
        return t == null ? null : t.toUpperCase(Locale.ROOT);
    }

    // ================================================================== tokens

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The resolved rows: what would be written, row by row. */
    private static String canonicalRows(Validation v) {
        StringBuilder sb = new StringBuilder();
        for (Checked c : v.rows()) {
            sb.append(c.action()).append('|').append(c.productId()).append('|').append(c.create()).append('|')
                    .append(c.change()).append('\n');
        }
        return sb.toString();
    }

    private static String previewToken(Validation v) {
        return sha256(canonicalRows(v) + "#" + v.snapshot());
    }

    private static String importHash(List<Row> rows) {
        StringBuilder sb = new StringBuilder();
        for (Row r : rows) {
            sb.append(new Row(null, trim(r.code()), trim(r.name()), trim(r.sku()), trim(r.barcode()),
                    trim(r.description()), lower(r.productType()), lower(r.category()), upper(r.uom()),
                    trim(r.salesPrice()), trim(r.costPrice()), trim(r.minQuantity()), trim(r.reorderQty()),
                    upper(r.costingMethod()), lower(r.trackInventory()), lower(r.batchTracking()),
                    lower(r.expiryTracking()), lower(r.serialTracking()), lower(r.isActive()), lower(r.canBeSold())))
                    .append('\n');
        }
        return sha256(sb.toString());
    }

    // ================================================================== import

    /**
     * Apply the previewed file in one transaction. 400 without approval or with row errors, 409 {@value #STALE} when an
     * input changed since the preview, 409 when the same rows were imported before.
     */
    public Map<String, Object> importRun(List<Row> rows, String previewToken, Boolean approve, String fileName) {
        if (!Boolean.TRUE.equals(approve)) {
            throw ApiException.badRequest("Approve the previewed product import (approve: true) to import it");
        }
        if (previewToken == null || previewToken.isBlank()) {
            throw ApiException.badRequest("Preview the file first: the import needs its previewToken");
        }
        assertSize(rows);
        String hash = importHash(rows);
        try {
            return tx.execute(s -> apply(rows, previewToken, hash, fileName));
        } catch (DuplicateKeyException e) {
            String code = readTx.execute(s -> runCodeOf(hash));
            if (code != null) {
                throw ApiException.conflict("This file was already imported (run " + code + ")");
            }
            throw ApiException.conflict(STALE);
        }
    }

    private String runCodeOf(String hash) {
        return jdbc.sql("SELECT \"runCode\" FROM \"ProductImportRun\" WHERE \"organizationId\" = ? AND \"importHash\" = ?")
                .params(org(), hash).query(String.class).optional().orElse(null);
    }

    private Map<String, Object> apply(List<Row> rows, String previewToken, String hash, String fileName) {
        String org = org();
        // One product import at a time per organization: two files naming the same new code cannot both pass.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))").param("product_import:" + org).query().listOfRows();
        String done = runCodeOf(hash);
        if (done != null) {
            throw ApiException.conflict("This file was already imported (run " + done + ")");
        }
        Validation v = validate(rows);
        if (!v.valid()) {
            throw ApiException.badRequest("The file has " + v.errorCount() + " error(s); preview it again and fix them"
                    + " before importing");
        }
        if (!previewToken.equals(previewToken(v))) {
            throw ApiException.conflict(STALE);
        }
        boolean updates = v.rows().stream().anyMatch(r -> "update".equals(r.action()));
        if (updates && !TenantContext.has(Permissions.PRODUCT__UPDATE)) {
            throw ApiException.forbidden("Missing required permission(s): " + Permissions.PRODUCT__UPDATE);
        }
        List<String> created = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        EntityPatch.withPresentKeys(Set.of(), () -> {
            for (Checked c : v.rows()) {
                if ("create".equals(c.action())) {
                    created.add((String) products.create(c.create(), null).get("id"));
                } else if ("update".equals(c.action())) {
                    products.update(c.productId(), c.change(), null);
                    updated.add(c.productId());
                }
                // Hibernate checks every product it still holds before each query: with 5,000 rows that took minutes.
                em.flush();
                em.clear();
            }
            return null;
        });
        String runId = UUID.randomUUID().toString();
        String code = seq.next("product_import", "PIM-", 5);
        String user = TenantContext.userId();
        jdbc.sql("INSERT INTO \"ProductImportRun\" (id, \"organizationId\", \"runCode\", \"importHash\", \"previewToken\","
                        + " \"fileName\", \"rowCount\", \"createdCount\", \"updatedCount\", \"createdBy\") VALUES (?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?, ?)")
                .params(runId, org, code, hash, previewToken, trim(fileName), rows.size(), created.size(),
                        updated.size(), user)
                .update();
        audit.recordInTx(AuditInput.of("ProductImportRun", runId, "create", null, Obj.of("runCode", code, "rowCount",
                rows.size(), "createdCount", created.size(), "updatedCount", updated.size())));
        return Obj.of("id", runId, "runCode", code, "rowCount", rows.size(), "createdCount", created.size(),
                "updatedCount", updated.size(), "unchangedCount", rows.size() - created.size() - updated.size(),
                "createdIds", created, "updatedIds", updated);
    }

    /** The organization's import runs, newest first. */
    public List<Map<String, Object>> runs() {
        return readTx.execute(s -> SqlRows.list(jdbc.sql("SELECT id, \"runCode\", \"fileName\", \"rowCount\","
                + " \"createdCount\", \"updatedCount\", \"createdBy\", \"createdAt\" FROM \"ProductImportRun\" WHERE"
                + " \"organizationId\" = ? ORDER BY \"createdAt\" DESC LIMIT 100").param(org())));
    }

    // ================================================================== Excel

    /**
     * The first sheet of an .xlsx file as a table of strings (header row first), for the client to map like a CSV file.
     * At most {@value #MAX_ROWS} data rows.
     */
    public List<List<String>> readSheet(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw ApiException.badRequest("The file is empty");
        }
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var sheet = wb.getSheetAt(0);
            var fmt = new DataFormatter(Locale.ROOT);
            fmt.setUseCachedValuesForFormulaCells(true);
            var eval = wb.getCreationHelper().createFormulaEvaluator();
            List<List<String>> out = new ArrayList<>();
            int width = 0;
            for (int r = sheet.getFirstRowNum(); r <= sheet.getLastRowNum(); r++) {
                var row = sheet.getRow(r);
                List<String> cells = new ArrayList<>();
                if (row != null) {
                    int last = Math.max(row.getLastCellNum(), 0);
                    for (int c = 0; c < last; c++) {
                        var cell = row.getCell(c);
                        cells.add(cell == null ? "" : text(cell, fmt, eval).trim());
                    }
                }
                if (out.isEmpty()) {
                    width = cells.size();
                }
                if (cells.stream().allMatch(String::isEmpty)) {
                    continue;
                }
                while (cells.size() < width) {
                    cells.add("");
                }
                out.add(cells);
                if (out.size() > MAX_ROWS + 1) {
                    throw ApiException.badRequest("A product import file holds at most " + MAX_ROWS + " rows; split it");
                }
            }
            return out;
        } catch (IOException | RuntimeException e) {
            if (e instanceof ApiException a) {
                throw a;
            }
            throw ApiException.badRequest("The file is not a readable .xlsx workbook");
        }
    }

    /**
     * What a cell holds, not what Excel shows of it: a barcode of 13 digits is shown as 6.00123E+12, and a price of
     * 1500.5 as 1,501 by a format without decimals. A formula gives the result stored with it, because it may refer to
     * another file; it is worked out only when the file has no result.
     */
    private static String text(XSSFCell cell, DataFormatter fmt, FormulaEvaluator eval) {
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            type = cell.getRawValue() == null ? eval.evaluateFormulaCell(cell) : cell.getCachedFormulaResultType();
        }
        if (type != CellType.NUMERIC || DateUtil.isCellDateFormatted(cell)) {
            return fmt.formatCellValue(cell);
        }
        BigDecimal held = new BigDecimal(cell.getRawValue()).round(new MathContext(15)).stripTrailingZeros();
        // A format of zeros and text only, such as 00000 or "SKU-"000, is part of a code; any other is just the look.
        boolean code = held.scale() <= 0
                && !cell.getCellStyle().getDataFormatString().matches("General|.*[#?.,%E@;].*");
        return code ? fmt.formatCellValue(cell) : held.toPlainString();
    }
}
