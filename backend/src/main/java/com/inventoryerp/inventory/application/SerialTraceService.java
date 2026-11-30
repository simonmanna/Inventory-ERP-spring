package com.inventoryerp.inventory.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * IIP E1 (not in Nest): serial numbers of one product and a "where is serial X" lookup (current location, status, lot
 * and the last movements of that unit). Reads honour the caller's location access; unit costs need
 * {@code inventory_valuation:read}.
 */
@Service
@Transactional(readOnly = true)
public class SerialTraceService {

    private static final Set<String> STATUSES = Set.of("in_stock", "issued", "returned", "scrapped");
    private static final int MAX_MATCHES = 50;
    private static final int MOVEMENTS = 10;

    private final JdbcClient jdbc;
    private final LocationScope scope;

    public SerialTraceService(JdbcClient jdbc, LocationScope scope) {
        this.jdbc = jdbc;
        this.scope = scope;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /** Serial numbers of one product (newest first), optionally by status and location. */
    public List<Map<String, Object>> productSerials(String productId, String status, String locationId) {
        if (status != null && !status.isBlank() && !STATUSES.contains(status)) {
            throw ApiException.badRequest("status must be one of: in_stock, issued, returned, scrapped");
        }
        Long product = jdbc.sql("SELECT count(*) FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?")
                .params(productId, org()).query(Long.class).single();
        if (product == 0) {
            throw ApiException.notFound("Product not found");
        }
        List<String> locs = scope.readLocations(locationId);
        List<Object> params = new ArrayList<>(List.of(org(), productId));
        StringBuilder where = new StringBuilder(" s.\"organizationId\" = ? AND s.\"productId\" = ?");
        if (status != null && !status.isBlank()) {
            where.append(" AND s.status::text = ?");
            params.add(status);
        }
        if (locs != null) {
            where.append(" AND s.\"locationId\" = ANY(?::text[])");
            params.add(locs.toArray(String[]::new));
        }
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql(select() + " WHERE" + where
                + " ORDER BY s.\"receivedAt\" DESC, s.\"serialNumber\" LIMIT 1000").params(params));
        return rows.stream().map(this::shape).toList();
    }

    /**
     * Every serial whose number matches {@code serial} exactly (case-insensitive), with its last movements. A serial
     * at a location outside the caller's access is left out.
     */
    public List<Map<String, Object>> lookup(String serial) {
        if (serial == null || serial.isBlank()) {
            throw ApiException.badRequest("serial should not be empty");
        }
        List<String> locs = scope.restricted() ? scope.readLocations(null) : null;
        List<Object> params = new ArrayList<>(List.of(org(), serial.trim()));
        String where = " s.\"organizationId\" = ? AND lower(s.\"serialNumber\") = lower(?)";
        if (locs != null) {
            where += " AND s.\"locationId\" = ANY(?::text[])";
            params.add(locs.toArray(String[]::new));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : SqlRows.list(jdbc.sql(select() + " WHERE" + where
                + " ORDER BY s.\"updatedAt\" DESC LIMIT " + MAX_MATCHES).params(params))) {
            Map<String, Object> m = shape(row);
            List<Map<String, Object>> moves = SqlRows.list(jdbc.sql("SELECT g.id, g.\"ledgerCode\", g.type::text AS type,"
                    + " g.\"quantityChange\", g.\"unitCost\", g.\"referenceType\", g.\"referenceId\", g.notes, g.\"createdAt\","
                    + " g.\"locationId\", l.code AS \"locationCode\", l.name AS \"locationName\" FROM \"InventoryLedger\" g"
                    + " LEFT JOIN \"InventoryLocation\" l ON l.id = g.\"locationId\" WHERE g.\"organizationId\" = ?"
                    + " AND g.\"serialId\" = ? ORDER BY g.\"createdAt\" DESC LIMIT " + MOVEMENTS)
                    .params(org(), row.get("id")));
            if (!CostVisibility.seesCost()) {
                moves.forEach(x -> CostVisibility.hideCost(x, "unitCost"));
            }
            m.put("movements", moves);
            out.add(m);
        }
        return out;
    }

    private static String select() {
        return "SELECT s.id, s.\"serialNumber\", s.status::text AS status, s.\"productId\", s.\"variantId\","
                + " s.\"locationId\", s.\"batchId\", s.\"unitCost\", s.\"receivedAt\", s.\"issuedAt\", s.\"receiptRef\","
                + " s.\"issueRef\", s.notes, p.code AS \"productCode\", p.name AS \"productName\", l.code AS"
                + " \"locationCode\", l.name AS \"locationName\", b.\"batchNumber\", b.\"expiryDate\""
                + " FROM \"InventorySerial\" s JOIN \"Product\" p ON p.id = s.\"productId\""
                + " LEFT JOIN \"InventoryLocation\" l ON l.id = s.\"locationId\""
                + " LEFT JOIN \"InventoryBatch\" b ON b.id = s.\"batchId\"";
    }

    private Map<String, Object> shape(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("serialNumber", r.get("serialNumber"));
        m.put("status", r.get("status"));
        m.put("productId", r.get("productId"));
        m.put("variantId", r.get("variantId"));
        m.put("product", Obj.of("id", r.get("productId"), "code", r.get("productCode"), "name", r.get("productName")));
        m.put("locationId", r.get("locationId"));
        m.put("location", Obj.of("id", r.get("locationId"), "code", r.get("locationCode"), "name",
                r.get("locationName")));
        m.put("batchId", r.get("batchId"));
        Map<String, Object> batch = null;
        if (r.get("batchId") != null) {
            batch = new HashMap<>();
            batch.put("id", r.get("batchId"));
            batch.put("batchNumber", r.get("batchNumber"));
            batch.put("expiryDate", r.get("expiryDate"));
        }
        m.put("batch", batch);
        m.put("unitCost", CostVisibility.seesCost() ? r.get("unitCost") : null);
        m.put("receivedAt", r.get("receivedAt"));
        m.put("issuedAt", r.get("issuedAt"));
        m.put("receiptRef", r.get("receiptRef"));
        m.put("issueRef", r.get("issueRef"));
        m.put("notes", r.get("notes"));
        return m;
    }
}
