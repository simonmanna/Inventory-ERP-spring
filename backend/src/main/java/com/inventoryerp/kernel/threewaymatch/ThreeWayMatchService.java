package com.inventoryerp.kernel.threewaymatch;

import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Three-way match (port of {@code three-way-match.service.ts}, corrected post-parity — P1-1): per PO line compares
 * ordered vs received (posted receipts) vs billed (net bill lines) quantities and prices in BigDecimal; variances beyond
 * the org tolerance (FeatureFlag {@code procurement.match_tolerance}, default 2 % price / 0 qty) are {@code blocked}.
 * A read model: never mutates the order.
 */
@Service
public class ThreeWayMatchService {

    private static final Logger log = LoggerFactory.getLogger(ThreeWayMatchService.class);

    private final JdbcClient jdbc;
    private final EventBus events;

    private final org.springframework.beans.factory.ObjectProvider<MatchToleranceProvider> tolerances;

    public ThreeWayMatchService(JdbcClient jdbc, EventBus events,
            org.springframework.beans.factory.ObjectProvider<MatchToleranceProvider> tolerances) {
        this.jdbc = jdbc;
        this.events = events;
        this.tolerances = tolerances;
    }

    private static BigDecimal n(Object v) {
        return v == null ? BigDecimal.ZERO : v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
    }

    private static final BigDecimal EPS = new BigDecimal("0.0001");

    /**
     * The base quantity of one line of a bill linked to several purchase orders that counts on {@code purchaseOrderId}:
     * the linked orders that order the product take it in order (oldest first), each up to its ordered base quantity,
     * the last of them any excess. When none of them orders the product, the first linked order takes it all.
     */
    private BigDecimal multiOrderShare(String org, String billId, String productId, String purchaseOrderId,
            BigDecimal baseQty) {
        List<Map<String, Object>> orders = SqlRows.list(jdbc.sql("SELECT po.id, COALESCE((SELECT SUM(l.quantity *"
                + " COALESCE(l.\"uomFactor\", 1)) FROM \"PurchaseOrderLine\" l WHERE l.\"organizationId\" = po.\"organizationId\""
                + " AND l.\"purchaseOrderId\" = po.id AND l.\"productId\" = ?), 0) AS ordered FROM \"VendorBillLink\" k JOIN"
                + " \"PurchaseOrder\" po ON po.id = k.\"purchaseOrderId\" WHERE k.\"organizationId\" = ? AND"
                + " k.\"vendorBillId\" = ? ORDER BY po.\"createdAt\", po.id").params(productId, org, billId));
        List<Map<String, Object>> ordering = orders.stream().filter(o -> n(o.get("ordered")).signum() > 0).toList();
        if (ordering.isEmpty()) {
            return !orders.isEmpty() && purchaseOrderId.equals(orders.getFirst().get("id")) ? baseQty : BigDecimal.ZERO;
        }
        BigDecimal remaining = baseQty;
        for (int i = 0; i < ordering.size(); i++) {
            Map<String, Object> o = ordering.get(i);
            BigDecimal take = i == ordering.size() - 1 ? remaining : remaining.min(n(o.get("ordered")));
            if (purchaseOrderId.equals(o.get("id"))) {
                return take.max(BigDecimal.ZERO);
            }
            remaining = remaining.subtract(take);
        }
        return BigDecimal.ZERO;
    }

    /** Recompute every line of a PO; returns the upserted match rows. */
    @Transactional
    public List<Map<String, Object>> recomputeForOrder(String purchaseOrderId) {
        return recomputeForOrder(purchaseOrderId, null);
    }

    /**
     * Recompute every line of a PO (P1-1, post-parity): received = posted (not reversed / draft) receipt lines; billed =
     * the net (ex-tax) lines of the PO's posted or paid bills, plus {@code includeBillId} when a draft bill is being
     * validated before posting. Product lines match bill lines of the same product (spread over the PO lines of that
     * product in line order); lines without a product share the bills' product-less net amount by ordered value.
     *
     * <p>An order price that holds its tax (an inclusive tax, which adds none on the order line) is compared with the
     * billed amount including tax. It was compared with the net one, so every bill at the very price of the order was
     * blocked for being the tax lower.
     */
    @Transactional
    public List<Map<String, Object>> recomputeForOrder(String purchaseOrderId, String includeBillId) {
        String org = TenantContext.organizationId();
        long exists = jdbc.sql("SELECT count(*) FROM \"PurchaseOrder\" WHERE \"organizationId\" = ? AND id = ?")
                .params(org, purchaseOrderId).query(Long.class).single();
        if (exists == 0) {
            log.warn("recomputeForOrder: PO {} not found in org {}", purchaseOrderId, org);
            return List.of();
        }
        List<Map<String, Object>> lines = SqlRows.list(jdbc.sql("SELECT l.*, COALESCE(l.\"taxRate\", 0) = 0 AND EXISTS"
                + " (SELECT 1 FROM \"Tax\" t WHERE t.id = l.\"taxId\" AND t.\"organizationId\" = l.\"organizationId\""
                + " AND t.\"isInclusive\" AND t.type::text <> 'withholding') AS \"priceHoldsTax\" FROM"
                + " \"PurchaseOrderLine\" l WHERE l.\"organizationId\" = ? AND l.\"purchaseOrderId\" = ?"
                + " ORDER BY l.\"lineNumber\" ASC").params(org, purchaseOrderId));
        if (lines.isEmpty()) {
            return List.of();
        }
        // Bill lines (net) of the bills linked to this order.
        List<Map<String, Object>> billLines = SqlRows.list(jdbc.sql("SELECT dl.\"productId\", dl.\"variantId\", dl.quantity,"
                + " dl.subtotal, dl.\"taxAmount\", dl.\"uomFactor\", d.id AS \"billId\","
                + " (SELECT count(*) FROM \"VendorBillLink\" k2 WHERE k2.\"organizationId\" = d.\"organizationId\""
                + " AND k2.\"vendorBillId\" = d.id) AS \"linkCount\""
                + " FROM \"DocumentLine\" dl JOIN \"Document\" d ON d.id = dl.\"documentId\" WHERE"
                + " d.\"organizationId\" = ? AND d.\"documentType\" = 'vendor_bill'"
                + " AND (d.status IN ('posted', 'paid') OR d.id = ?::text) AND d.id IN (SELECT \"vendorBillId\" FROM"
                + " \"VendorBillLink\" WHERE \"organizationId\" = ? AND \"purchaseOrderId\" = ?)")
                .params(org, includeBillId, org, purchaseOrderId));
        // productId|variantId -> {qty, net, with tax}; ADR-S058: each variant matches on its own (prices differ per
        // variant), bill lines without a variant stay under productId| and feed the product's lines as before.
        Map<String, BigDecimal[]> billedByProduct = new HashMap<>();
        BigDecimal[] unlinked = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        for (Map<String, Object> bl : billLines) {
            Object pid = bl.get("productId");
            BigDecimal net = n(bl.get("subtotal"));
            BigDecimal gross = net.add(n(bl.get("taxAmount")));
            if (pid == null) {
                unlinked[NET] = unlinked[NET].add(net);
                unlinked[GROSS] = unlinked[GROSS].add(gross);
                continue;
            }
            // Purchase readiness (2026-11-27): bill quantities are compared in base units (a bill in boxes matches an
            // order in pieces), and a bill linked to several orders counts each line once, spread over those orders.
            BigDecimal factor = n(bl.get("uomFactor")).signum() > 0 ? n(bl.get("uomFactor")) : BigDecimal.ONE;
            BigDecimal baseQty = n(bl.get("quantity")).multiply(factor);
            if (n(bl.get("linkCount")).compareTo(BigDecimal.ONE) > 0 && baseQty.signum() > 0) {
                BigDecimal share = multiOrderShare(org, (String) bl.get("billId"), pid.toString(), purchaseOrderId,
                        baseQty);
                net = net.multiply(share).divide(baseQty, 6, RoundingMode.HALF_UP);
                gross = gross.multiply(share).divide(baseQty, 6, RoundingMode.HALF_UP);
                baseQty = share;
            }
            BigDecimal[] acc = billedByProduct.computeIfAbsent(key(pid, bl.get("variantId")), k -> new BigDecimal[] {
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
            acc[0] = acc[0].add(baseQty);
            acc[NET] = acc[NET].add(net);
            acc[GROSS] = acc[GROSS].add(gross);
        }
        BigDecimal productlessOrdered = BigDecimal.ZERO;
        for (Map<String, Object> l : lines) {
            if (l.get("productId") == null) {
                productlessOrdered = productlessOrdered.add(n(l.get("quantity")).multiply(n(l.get("unitPrice"))));
            }
        }
        MatchToleranceProvider provider = tolerances.getIfAvailable();
        MatchToleranceProvider.Tolerance rule = provider == null ? null : provider.forOrder(purchaseOrderId);
        BigDecimal tolerancePct = rule != null && rule.priceFraction() != null ? rule.priceFraction()
                : BigDecimal.valueOf(priceTolerancePct(org));
        BigDecimal qtyFraction = rule != null && rule.qtyFraction() != null ? rule.qtyFraction() : BigDecimal.ZERO;
        boolean twoWay = rule != null && "two_way".equals(rule.mode());
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> line : lines) {
            BigDecimal receivedQty = n(jdbc.sql("SELECT COALESCE(SUM(l.quantity), 0) FROM \"GoodsReceiptLine\" l JOIN"
                    + " \"GoodsReceiptNote\" g ON g.id = l.\"goodsReceiptId\" WHERE l.\"organizationId\" = ?"
                    + " AND l.\"purchaseOrderLineId\" = ? AND g.status = 'posted' AND g.\"deletedAt\" IS NULL")
                    .params(org, line.get("id")).query(BigDecimal.class).single());
            BigDecimal unitPrice = n(line.get("unitPrice"));
            BigDecimal orderedQty = n(line.get("quantity"));
            BigDecimal billedQty;
            BigDecimal billedAmount;
            int basis = Boolean.TRUE.equals(line.get("priceHoldsTax")) ? GROSS : NET;
            Object pid = line.get("productId");
            if (pid != null) {
                Object vid = line.get("variantId");
                BigDecimal[] own = billedByProduct.get(key(pid, vid));
                BigDecimal[] acc = own != null && own[0].signum() > 0 || vid == null ? own
                        : billedByProduct.get(key(pid, null));
                // The order line's unit (base units per order unit): billed base quantities convert back into it.
                BigDecimal lineFactor = n(line.get("uomFactor")).signum() > 0 ? n(line.get("uomFactor"))
                        : BigDecimal.ONE;
                if (acc == null || acc[0].signum() <= 0) {
                    billedQty = BigDecimal.ZERO;
                    billedAmount = BigDecimal.ZERO;
                } else {
                    BigDecimal orderedBase = orderedQty.multiply(lineFactor);
                    // Consume the product's billed quantity line by line, up to each line's ordered quantity; the
                    // last line of the product (of the variant, for a variant's own bill lines) takes any excess (an
                    // over-bill is a variance, not lost).
                    boolean exact = acc == own && vid != null;
                    boolean lastOfProduct = lines.stream().filter(o -> pid.equals(o.get("productId"))
                            && (!exact || vid.equals(o.get("variantId")))).reduce((a, b) -> b).orElse(line) == line;
                    BigDecimal take = lastOfProduct ? acc[0] : acc[0].min(orderedBase);
                    BigDecimal[] taken = new BigDecimal[3];
                    for (int i : new int[] {NET, GROSS}) {
                        BigDecimal unit = acc[i].divide(acc[0], 10, RoundingMode.HALF_UP);
                        taken[i] = unit.multiply(take).setScale(6, RoundingMode.HALF_UP);
                        acc[i] = acc[i].subtract(taken[i]);
                    }
                    billedAmount = taken[basis];
                    billedQty = take.divide(lineFactor, 6, RoundingMode.HALF_UP);
                    acc[0] = acc[0].subtract(take);
                }
            } else {
                BigDecimal value = orderedQty.multiply(unitPrice);
                billedAmount = productlessOrdered.signum() <= 0 ? BigDecimal.ZERO
                        : unlinked[basis].multiply(value).divide(productlessOrdered, 6, RoundingMode.HALF_UP);
                billedQty = unitPrice.signum() > 0 ? billedAmount.divide(unitPrice, 6, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO;
            }
            // Two-way matching (services, direct deliveries) compares the bill with the order, not the receipt.
            BigDecimal referenceQty = twoWay ? orderedQty : receivedQty;
            BigDecimal qtyVariance = billedQty.subtract(referenceQty);
            BigDecimal billedUnitPrice = billedQty.signum() > 0 ? billedAmount.divide(billedQty, 6, RoundingMode.HALF_UP)
                    : unitPrice;
            BigDecimal priceVariance = billedUnitPrice.subtract(unitPrice);
            BigDecimal priceLimit = unitPrice.multiply(tolerancePct);
            boolean qtyOk = qtyVariance.abs().compareTo(EPS) < 0 || qtyVariance.signum() > 0
                    && qtyVariance.compareTo(referenceQty.multiply(qtyFraction)) <= 0;
            boolean priceOk = priceVariance.abs().compareTo(priceLimit) <= 0 || priceVariance.abs().compareTo(EPS) < 0;
            boolean exceeded = !qtyOk || !priceOk;
            String status;
            if (referenceQty.signum() == 0 && billedQty.signum() == 0 || twoWay && billedQty.signum() == 0) {
                status = "pending";
            } else if (qtyOk && priceOk) {
                status = "matched";
            } else if (billedQty.signum() == 0 || billedQty.compareTo(referenceQty) < 0 && priceOk) {
                // Received but not (fully) billed yet: still in progress, not an exception.
                status = "partial";
                exceeded = false;
            } else {
                status = "blocked";
            }
            Map<String, Object> row = SqlRows.one(jdbc.sql("INSERT INTO \"ThreeWayMatch\" (id, \"organizationId\","
                            + " \"purchaseOrderId\", \"purchaseOrderLineId\", \"productId\", \"orderedQuantity\","
                            + " \"receivedQuantity\", \"billedQuantity\", \"orderedUnitPrice\", \"billedUnitPrice\","
                            + " \"quantityVariance\", \"priceVariance\", status, \"thresholdExceeded\", \"updatedAt\")"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::\"MatchStatus\", ?, now())"
                            + " ON CONFLICT (\"purchaseOrderLineId\") DO UPDATE SET \"receivedQuantity\" = EXCLUDED.\"receivedQuantity\","
                            + " \"billedQuantity\" = EXCLUDED.\"billedQuantity\", \"orderedQuantity\" = EXCLUDED.\"orderedQuantity\","
                            + " \"orderedUnitPrice\" = EXCLUDED.\"orderedUnitPrice\", \"billedUnitPrice\" = EXCLUDED.\"billedUnitPrice\","
                            + " \"quantityVariance\" = EXCLUDED.\"quantityVariance\", \"priceVariance\" = EXCLUDED.\"priceVariance\","
                            + " status = EXCLUDED.status, \"thresholdExceeded\" = EXCLUDED.\"thresholdExceeded\","
                            + " \"lastCheckedAt\" = now(), \"updatedAt\" = now() RETURNING *")
                    .params(UUID.randomUUID().toString(), org, purchaseOrderId, line.get("id"), line.get("productId"),
                            scale(orderedQty), scale(receivedQty), scale(billedQty), scale(unitPrice),
                            scale(billedUnitPrice), scale(qtyVariance), scale(priceVariance), status, exceeded));
            results.add(row);
        }
        long blocked = results.stream().filter(r -> "blocked".equals(r.get("status"))).count();
        long matched = results.stream().filter(r -> "matched".equals(r.get("status"))).count();
        Map<String, Object> payload = new HashMap<>();
        payload.put("organizationId", org);
        payload.put("purchaseOrderId", purchaseOrderId);
        payload.put("matched", matched);
        payload.put("mismatched", results.size() - matched);
        payload.put("blocked", blocked);
        events.publish("three_way_match.computed", payload);
        return results;
    }

    /** Places of a billed amount before and with its tax, after the quantity. */
    private static final int NET = 1;
    private static final int GROSS = 2;

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(6, RoundingMode.HALF_UP);
    }

    private static String key(Object productId, Object variantId) {
        return productId + "|" + (variantId == null ? "" : variantId);
    }

    /** Match rows (latest first, max 200) with the order's number and partner. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String status, String purchaseOrderId) {
        List<Object> params = new ArrayList<>(List.of(TenantContext.organizationId()));
        StringBuilder where = new StringBuilder(" \"organizationId\" = ?");
        if (status != null && !status.isEmpty()) {
            where.append(" AND status = ?::\"MatchStatus\"");
            params.add(status);
        }
        if (purchaseOrderId != null && !purchaseOrderId.isEmpty()) {
            where.append(" AND \"purchaseOrderId\" = ?");
            params.add(purchaseOrderId);
        }
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT * FROM \"ThreeWayMatch\" WHERE" + where
                + " ORDER BY \"lastCheckedAt\" DESC LIMIT 200").params(params));
        for (Map<String, Object> r : rows) {
            r.put("order", SqlRows.one(jdbc.sql("SELECT \"orderNumber\", \"partnerId\" FROM \"PurchaseOrder\" WHERE id = ?"
                    + " AND \"organizationId\" = ?").params(r.get("purchaseOrderId"), TenantContext.organizationId())));
        }
        return rows;
    }

    /** {@code {ok, matches}} for every PO linked to a vendor bill (recomputed first). */
    @Transactional
    public Map<String, Object> validateBillForPosting(String vendorBillId) {
        String org = TenantContext.organizationId();
        List<String> orders = jdbc.sql("SELECT \"purchaseOrderId\" FROM \"VendorBillLink\" WHERE \"organizationId\" = ?"
                + " AND \"vendorBillId\" = ?").params(org, vendorBillId).query(String.class).list();
        List<Map<String, Object>> matches = new ArrayList<>();
        boolean ok = true;
        for (String po : orders) {
            recomputeForOrder(po, vendorBillId);
            for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT * FROM \"ThreeWayMatch\" WHERE \"organizationId\" = ?"
                    + " AND \"purchaseOrderId\" = ?").params(org, po))) {
                matches.add(r);
                if ("blocked".equals(r.get("status"))) {
                    ok = false;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", ok);
        out.put("matches", matches);
        return out;
    }

    private double priceTolerancePct(String org) {
        Object payload = SqlRows.value(jdbc.sql("SELECT payload FROM \"FeatureFlag\" WHERE \"organizationId\" = ?"
                + " AND key = 'procurement.match_tolerance'").param(org).query((rs, i) -> rs.getObject(1)).optional()
                .orElse(null));
        if (payload == null) {
            return 0.02;
        }
        JsonNode node = payload instanceof JsonNode j ? j : null;
        if (node == null || !node.has("priceTolerancePct")) {
            return 0.02;
        }
        double pct = JsNumbers.number(node.get("priceTolerancePct").asString());
        return Double.isFinite(pct) ? pct : 0.02;
    }
}
