package com.inventoryerp.inventory.application;

import com.inventoryerp.inventory.application.StockMove.Issued;
import com.inventoryerp.inventory.application.StockMove.Received;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Direct stock in / out (port of {@code direct-stock.service.ts}): immediately-posting movements without a
 * document, attributed to a responsible person and (while the approval setting is on) a provable approver.
 */
@Service
public class DirectStockService {

    /** One direct-stock line. */
    public record Line(String productId, String variantId, BigDecimal quantity, BigDecimal unitCost,
            String batchNumber, String expiryDate, String distStrategy, String notes, String zeroCostReason,
            List<String> serialNumbers) {

        /** A line without a zero-cost reason (stock-outs, offline sync). */
        public Line(String productId, String variantId, BigDecimal quantity, BigDecimal unitCost, String batchNumber,
                String expiryDate, String distStrategy, String notes) {
            this(productId, variantId, quantity, unitCost, batchNumber, expiryDate, distStrategy, notes, null, null);
        }
    }

    /** Request body common to in and out. */
    public record Request(String locationId, String responsibleById, String approvedById, String approverPin,
            List<Line> items, String notes) {}

    private final JdbcClient jdbc;
    private final InventoryLookups lookups;
    private final SequenceService seq;
    private final StockService stock;
    private final SettingResolverService settings;
    private final StaffAttribution staff;
    private final LocationScope scope;
    private final SegregationOfDutiesService sod;

    public DirectStockService(JdbcClient jdbc, InventoryLookups lookups, SequenceService seq, StockService stock,
            SettingResolverService settings, StaffAttribution staff, LocationScope scope,
            SegregationOfDutiesService sod) {
        this.scope = scope;
        this.sod = sod;
        this.jdbc = jdbc;
        this.lookups = lookups;
        this.seq = seq;
        this.stock = stock;
        this.settings = settings;
        this.staff = staff;
    }

    /**
     * Attribution and approval proof. IPR S-4: under the separation-of-duties pair of the move ({@code
     * stock_adjustment} for a stock-in, {@code stock_write_off} for a stock-out) the person posting cannot name
     * themselves as approver, even with the approver permission. {@code askPin}: the movement comes from a till device,
     * where another approver proves it with their PIN; the office screens only name the approver.
     */
    private void assertAttribution(Request dto, boolean approvalNeeded, String pairKey, String kind, boolean askPin) {
        String org = TenantContext.organizationId();
        staff.assertActiveStaff(org, StaffAttribution.people(dto.responsibleById(), dto.approvedById()));
        if (!approvalNeeded) {
            return;
        }
        String actor = TenantContext.userId();
        if (actor != null && actor.equals(dto.approvedById()) && sod.enforced(pairKey)) {
            sod.recordBlocked(pairKey, kind, dto.locationId(), actor, List.of(actor));
            throw ApiException.forbidden("Separation of duties: you cannot approve your own direct stock movement;"
                    + " name another approver" + (askPin ? " and enter their PIN" : ""));
        }
        if (!askPin) {
            staff.assertNamedApprover(org, actor, TenantContext.permissions(), dto.approvedById());
            return;
        }
        staff.assertDirectStockApproval(org, actor, TenantContext.permissions(), dto.approvedById(),
                dto.approverPin());
    }

    /**
     * {@link #directIn} from a user's screen (BR-1), the approver named without a PIN; offline sync calls {@link
     * #directIn} and is not scoped.
     */
    @Transactional
    public Map<String, Object> directInChecked(Request dto) {
        scope.assertAllowed(dto.locationId());
        return directIn(dto, false);
    }

    /** {@link #directOut} from a user's screen (BR-1). */
    @Transactional
    public Map<String, Object> directOutChecked(Request dto) {
        scope.assertAllowed(dto.locationId());
        return directOut(dto, false);
    }

    /** Direct stock-in: a stock gain (Dr Stock Valuation / Cr Inventory Adjustment). */
    @Transactional
    public Map<String, Object> directIn(Request dto) {
        return directIn(dto, true);
    }

    private Map<String, Object> directIn(Request dto, boolean askPin) {
        lookups.requireLocation(dto.locationId());
        boolean approvalNeeded = settings.resolveBool("inventory.stockInApprovalNeeded",
                new SettingContext(null, null, dto.locationId()));
        assertAttribution(dto, approvalNeeded, SegregationOfDutiesService.STOCK_ADJUSTMENT, "DirectStockIn", askPin);
        Map<String, Map<String, Object>> products = products(dto.items());
        for (Line item : dto.items()) {
            Map<String, Object> prod = products.get(item.productId());
            if (prod == null) {
                throw ApiException.notFound("Product " + item.productId() + " not found");
            }
            if (Boolean.TRUE.equals(prod.get("batchTracking")) && item.batchNumber() == null) {
                throw ApiException.badRequest("Batch number required for batch-tracked product \"" + prod.get("name")
                        + "\"");
            }
            if (Boolean.TRUE.equals(prod.get("expiryTracking")) && item.expiryDate() == null) {
                throw ApiException.badRequest("Expiry date required for expiry-tracked product \"" + prod.get("name")
                        + "\"");
            }
            // Gaps h-00 F5: a negative cost drove the average (or the lot) below its value and posted no journal.
            if (item.unitCost() != null && item.unitCost().signum() < 0) {
                throw ApiException.badRequest("Unit cost of \"" + prod.get("name") + "\" cannot be negative; enter 0 or"
                        + " more");
            }
            assertZeroCostAllowed(item, prod);
        }
        String code = seq.next("direct_stock_in", "DSI-", 5);
        BigDecimal total = Money.ZERO;
        // Post in the engine's lock order (product, variant) so concurrent documents cannot deadlock; answer in the
        // entered order.
        List<Line> ordered = new ArrayList<>(dto.items());
        ordered.sort(Comparator.comparing(Line::productId)
                .thenComparing(l -> l.variantId() == null ? "" : l.variantId()));
        Map<Line, Map<String, Object>> byLine = new java.util.IdentityHashMap<>();
        for (Line item : ordered) {
            String notes = item.notes() != null ? item.notes() : dto.notes();
            if (zeroCost(item, products.get(item.productId()))) {
                notes = (notes == null || notes.isBlank() ? "" : notes + " · ") + "Zero cost: "
                        + item.zeroCostReason().trim();
            }
            StockMove m = StockMove.of(item.productId(), dto.locationId(), item.quantity()).variant(item.variantId())
                    .unitCost(item.unitCost()).batch(item.batchNumber()).expiry(item.expiryDate())
                    .source("direct_stock_in", code).notes(notes)
                    .serials(item.serialNumbers())
                    .people(dto.responsibleById(), dto.approvedById()).manual(); // IPR X-3
            Received res = stock.receiveForDocument(m,
                    StockService.GlReceiptContext.stockGain("direct_stock_in", code, Instant.now()));
            BigDecimal uc = res.unitCost() == null ? Money.ZERO : res.unitCost();
            total = total.add(uc.multiply(item.quantity()));
            byLine.put(item, Obj.of("productId", item.productId(), "quantity", JsNumbers.js(item.quantity()),
                    "unitCost", JsNumbers.dec(uc)));
        }
        List<Map<String, Object>> results = new ArrayList<>();
        dto.items().forEach(item -> results.add(byLine.get(item)));
        return Obj.of("code", code, "type", "IN", "locationId", dto.locationId(), "totalValue", JsNumbers.js(total),
                "items", results, "notes", dto.notes(), "timestamp", Instant.now());
    }

    /** IPR C-3 / GL-6: an explicit 0 cost on a product valued at its receipts (not STANDARD). */
    private static boolean zeroCost(Line item, Map<String, Object> prod) {
        return item.unitCost() != null && item.unitCost().signum() == 0 && prod != null
                && !"STANDARD".equals(String.valueOf(prod.get("costingMethod")));
    }

    /**
     * IPR C-3 / GL-6 (owner decision D3): a blank unit cost enters at the current cost (the engine resolves it); an
     * explicit 0 takes stock in at no value, so it needs a reason (kept on the ledger row) and
     * {@code inventory_valuation:manage}.
     */
    private static void assertZeroCostAllowed(Line item, Map<String, Object> prod) {
        if (!zeroCost(item, prod)) {
            return;
        }
        if (item.zeroCostReason() == null || item.zeroCostReason().isBlank()) {
            throw ApiException.badRequest("Unit cost of \"" + prod.get("name") + "\" is 0: give a reason"
                    + " (zeroCostReason) to receive it at no cost, or leave the cost blank to use the current cost");
        }
        if (!TenantContext.permissions().contains(Permissions.INVENTORY_VALUATION__MANAGE)) {
            throw ApiException.forbidden("Receiving \"" + prod.get("name") + "\" at no cost needs the "
                    + Permissions.INVENTORY_VALUATION__MANAGE + " permission; leave the cost blank to use the current"
                    + " cost");
        }
    }

    /** Direct stock-out: a plain issue, refused when short unless negative stock is allowed. */
    @Transactional
    public Map<String, Object> directOut(Request dto) {
        return directOut(dto, true);
    }

    private Map<String, Object> directOut(Request dto, boolean askPin) {
        lookups.requireLocation(dto.locationId());
        SettingContext ctx = new SettingContext(null, null, dto.locationId());
        boolean approvalNeeded = settings.resolveBool("inventory.stockOutApprovalNeeded", ctx);
        assertAttribution(dto, approvalNeeded, SegregationOfDutiesService.STOCK_WRITE_OFF, "DirectStockOut", askPin);
        Map<String, Map<String, Object>> products = products(dto.items());
        for (Line item : dto.items()) {
            if (!products.containsKey(item.productId())) {
                throw ApiException.notFound("Product " + item.productId() + " not found");
            }
        }
        String code = seq.next("direct_stock_out", "DSO-", 5);
        boolean allowNegative = settings.resolveBool("inventory.allowNegativeStock", ctx);
        // IIP N3 (ADR-S083 S4, owner decision 2026-11-30): a stock-out replayed from an offline device already
        // happened; strict negative stock does not refuse it (the sync op flags the location that went below zero).
        com.inventoryerp.kernel.common.EffectiveTime.Context timeCtx = com.inventoryerp.kernel.common.EffectiveTime
                .current();
        boolean offlineReplay = timeCtx != null && timeCtx.offline();
        List<Line> ordered = new ArrayList<>(dto.items());
        ordered.sort(Comparator.comparing(Line::productId)
                .thenComparing(l -> l.variantId() == null ? "" : l.variantId()));
        BigDecimal total = Money.ZERO;
        List<Map<String, Object>> results = new ArrayList<>();
        for (Line item : ordered) {
            StockMove m = StockMove.of(item.productId(), dto.locationId(), item.quantity()).variant(item.variantId())
                    .moveType("issue").strategy(item.distStrategy() != null ? item.distStrategy() : "FEFO")
                    .batch(item.batchNumber()).source("direct_stock_out", code).requireAvailable(!allowNegative && !offlineReplay)
                    .notes(item.notes() != null ? item.notes() : dto.notes())
                    .serials(item.serialNumbers())
                    .people(dto.responsibleById(), dto.approvedById()).manual().honourReservations(null);
            m.acceptShortfall = offlineReplay;
            Issued res = stock.issue(m);
            total = total.add(res.totalValue());
            results.add(Obj.of("productId", item.productId(), "quantity", JsNumbers.js(item.quantity()),
                    "unitCost", JsNumbers.dec(res.unitCost())));
        }
        return Obj.of("code", code, "type", "OUT", "locationId", dto.locationId(), "totalValue", JsNumbers.js(total),
                "items", results, "notes", dto.notes(), "timestamp", Instant.now());
    }

    private Map<String, Map<String, Object>> products(List<Line> items) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        items.forEach(i -> ids.add(i.productId()));
        Map<String, Map<String, Object>> out = new java.util.HashMap<>();
        for (Map<String, Object> p : jdbc.sql("SELECT id, name, \"batchTracking\", \"expiryTracking\","
                        + " \"costingMethod\"::text AS \"costingMethod\" FROM \"Product\""
                        + " WHERE id IN (:ids) AND \"organizationId\" = :org AND \"deletedAt\" IS NULL")
                .param("ids", List.copyOf(ids)).param("org", TenantContext.organizationId()).query().listOfRows()) {
            out.put((String) p.get("id"), p);
        }
        return out;
    }
}
