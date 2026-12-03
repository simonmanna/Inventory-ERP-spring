package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.fleet.application.DispatchCommands.FromSourceInput;
import com.inventoryerp.fleet.application.FleetDeliveryOrderService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Fulfilment orchestration of sales orders (ADR-S011 phase S5, sales.md §4.1, §10).
 *
 * <p>Fleet's delivery order is the only delivery document: {@link #createDelivery} asks fleet to deliver the order's
 * open quantities. The physical quantities on the order lines are projections <em>recomputed absolutely</em> from
 * fleet's records (loaded, dispatched − returned, received per POD, accepted = fleet billable after approved
 * discrepancies) — so duplicate or out-of-order fleet events are harmless and {@link #rebuild} is always safe.
 *
 * <p>The billable quantity follows the product's billing basis: {@code accepted} and {@code weighed} bill the POD-accepted,
 * undisputed quantity (Phase A A4, decision A-2: the weighbridge ticket proves what left the quarry, not what was
 * accepted); {@code ordered} keeps ordered-quantity billing, dispatched capped at the ordered quantity (owner decision
 * 2026-11-16, unchanged from before A4); every change is an immutable
 * {@code SalesFulfilmentDecision}. A manual decision (permission {@code sales:billing:override}) sticks until replaced.
 */
@Service
public class SalesFulfilmentService {

    private final SalesDb db;
    private final SalesOrderService orders;
    private final SalesAtpService atp;
    private final FleetDeliveryOrderService fleet;
    private final AuditService audit;

    public SalesFulfilmentService(SalesDb db, SalesOrderService orders, SalesAtpService atp,
            FleetDeliveryOrderService fleet, AuditService audit) {
        this.db = db;
        this.orders = orders;
        this.atp = atp;
        this.fleet = fleet;
        this.audit = audit;
    }

    /** Create the fleet delivery order for the open quantities of a confirmed, released order. */
    @Transactional
    public Map<String, Object> createDelivery(String orderId, Map<String, Object> in) {
        orders.require(orderId);
        LocalDate date = in.get("requestedDate") == null ? null : SalesDb.date(str(in.get("requestedDate")));
        Map<String, Object> d = fleet.fromSalesOrder(new FromSourceInput(orderId, blank(str(in.get("siteId"))) ? null
                : str(in.get("siteId")), blank(str(in.get("locationId"))) ? null : str(in.get("locationId")), date, null,
                null, blank(str(in.get("priority"))) ? null : str(in.get("priority")), null, null, null,
                str(in.get("notes"))));
        audit.recordWithCommand(AuditInput.of("SalesOrder", orderId, "update", null, Obj.of("deliveryOrder", d.get("code"))));
        return d;
    }

    /**
     * Recompute the physical quantity projections and billable decisions of an order from fleet's records, then
     * refresh the order status and its reservations. Returns the lines whose projection changed.
     */
    @Transactional
    public List<Map<String, Object>> rebuild(String orderId) {
        // Lock order (IPR LK-3, ADR-S094 C2b): the sales order first, then its lines (order → delivery order → trip →
        // order lines, as every sales route takes them). A rebuild also runs as a fleet event reaction; this keeps it and
        // a sales delivery route on the same order from deadlocking, and its status refresh needs the sale anyway.
        Map<String, Object> o = db.row("SELECT * FROM \"SalesOrder\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE",
                orderId, org());
        if (o == null) {
            throw ApiException.notFound("Sales order not found");
        }
        // Lock first, then read: a rebuild from an earlier event must not write back a quantity older than the lock holder's.
        db.rows("SELECT id FROM \"SalesOrderLine\" WHERE \"orderId\" = ? FOR UPDATE", orderId);
        Map<String, Map<String, Object>> fromFleet = fleetQuantities(orderId);
        // R6 Q5: excess over the ordered quantity (a load within tolerance above the order) is billed by default;
        // "absorb" caps the automatic billable quantity at ordered − cancelled. Manual decisions are left as decided.
        Map<String, Object> policy = db.row("SELECT \"overOrderExcess\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?",
                org());
        boolean absorbExcess = policy != null && "absorb".equals(policy.get("overOrderExcess"));
        List<Map<String, Object>> changed = new ArrayList<>();
        for (Map<String, Object> l : db.rows("SELECT l.*, p.\"billingBasis\" FROM \"SalesOrderLine\" l LEFT JOIN"
                + " \"Product\" p ON p.id = l.\"productId\" WHERE l.\"orderId\" = ? FOR UPDATE OF l", orderId)) {
            String lineId = str(l.get("id"));
            if (l.get("productId") == null) {
                continue; // SF-10: a free-text line is fulfilled on the ordered quantity by the order itself
            }
            Map<String, Object> f = fromFleet.getOrDefault(lineId, Map.of());
            BigDecimal loaded = dec(f.get("loaded"));
            BigDecimal dispatched = dec(f.get("dispatched")).max(BigDecimal.ZERO);
            BigDecimal received = dec(f.get("received"));
            BigDecimal accepted = dec(f.get("accepted"));
            String basis = l.get("billingBasis") == null ? "accepted" : str(l.get("billingBasis"));
            // Phase A A4: accepted / weighed bill what the customer accepted at the POD (pending disputes never count);
            // the ordered basis keeps ordered-quantity billing as before A4 (owner decision 2026-11-16).
            BigDecimal physical = switch (basis) {
                case "ordered" -> dispatched.min(dec(l.get("quantity")).subtract(dec(l.get("qtyCancelled"))));
                default -> absorbExcess ? accepted.min(dec(l.get("quantity")).subtract(dec(l.get("qtyCancelled")))
                        .max(BigDecimal.ZERO)) : accepted;
            };
            // ADR-S094 §4.5 B: goods returned and credited, and quantities written off, are no longer billable; a
            // zero-value line is never invoiced (AD-19: delivery note only).
            BigDecimal auto = dec(l.get("lineTotal")).signum() == 0 ? BigDecimal.ZERO
                    : physical.subtract(dec(l.get("qtyReturnCredited"))).subtract(dec(l.get("qtyWrittenOff")))
                            .max(BigDecimal.ZERO);
            Map<String, Object> last = db.row("SELECT basis, quantity FROM \"SalesFulfilmentDecision\" WHERE"
                    + " \"orderLineId\" = ? ORDER BY \"createdAt\" DESC LIMIT 1", lineId);
            boolean manual = last != null && "manual".equals(last.get("basis"));
            BigDecimal billable = manual ? dec(last.get("quantity")) : auto;
            BigDecimal previous = dec(l.get("qtyBillable"));
            if (billable.compareTo(previous) != 0 && !manual) {
                decide(orderId, lineId, basis, billable, previous, "Recomputed from fleet deliveries");
            }
            boolean diff = loaded.compareTo(dec(l.get("qtyLoaded"))) != 0
                    || dispatched.compareTo(dec(l.get("qtyDispatched"))) != 0
                    || received.compareTo(dec(l.get("qtyReceived"))) != 0
                    || accepted.compareTo(dec(l.get("qtyAccepted"))) != 0 || billable.compareTo(previous) != 0;
            if (diff) {
                db.update("UPDATE \"SalesOrderLine\" SET \"qtyLoaded\" = ?, \"qtyDispatched\" = ?, \"qtyReceived\" = ?,"
                        + " \"qtyAccepted\" = ?, \"qtyDelivered\" = ?, \"qtyBillable\" = ? WHERE id = ?"
                                + " AND \"organizationId\" = ?", loaded, dispatched,
                        received, accepted, dispatched, billable, lineId, org());
                changed.add(Obj.of("lineId", lineId, "dispatched", JsNumbers.js(dispatched), "accepted",
                        JsNumbers.js(accepted), "billable", JsNumbers.js(billable)));
            }
        }
        if (!changed.isEmpty()) {
            // ADR-S094 C2b: a fleet change that reached sales by its event only (no source hook) moves the deferral
            if (deferrals != null) {
                deferrals.resync(orderId, "fulfilment");
            }
            orders.refreshStatus(orderId);
            followAfterCommit(orderId);
        }
        return changed;
    }

    private org.springframework.transaction.support.TransactionTemplate followTx;

    @org.springframework.beans.factory.annotation.Autowired
    void setFollowTransactions(org.springframework.transaction.PlatformTransactionManager txm) {
        this.followTx = new org.springframework.transaction.support.TransactionTemplate(txm);
        this.followTx.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * IIP LK-4: the order's reservations are re-planned once the rebuild has committed, in their own transaction (sales
     * order → cells in the engine's order), never while a dispatch still holds the quant locks of the cells it issued
     * (a reservation cell of another product taken then is out of the engine's lock order). Reservations are soft
     * state: a failure here is logged and leaves the committed rebuild as it is. IIP R1 (P3-7): the order is then
     * flagged ({@code reservationFollowPending}) and the nightly {@link SalesReconcileJob} re-plans it.
     */
    private void followAfterCommit(String orderId) {
        Runnable follow = () -> {
            try {
                followTx.executeWithoutResult(st -> atp.followOrder(orderId));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(SalesFulfilmentService.class).warn(
                        "Re-planning the reservations of sales order {} after a fulfilment rebuild failed: {}", orderId,
                        e.getMessage());
                try {
                    followTx.executeWithoutResult(st -> db.update("UPDATE \"SalesOrder\" SET"
                            + " \"reservationFollowPending\" = true WHERE id = ? AND \"organizationId\" = ?", orderId,
                            org()));
                } catch (RuntimeException flag) {
                    org.slf4j.LoggerFactory.getLogger(SalesFulfilmentService.class).error(
                            "Could not flag sales order {} for a reservation re-plan: {}", orderId, flag.getMessage());
                }
            }
        };
        if (followTx == null) {
            atp.followOrder(orderId);
        } else if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            follow.run();
                        }
                    });
        } else {
            follow.run();
        }
    }

    /**
     * IIP LK-4: re-plan an order's reservations now, inside the caller's transaction. Only for a caller that runs
     * several orders in one transaction and holds no dispatch locks (the demo seeds): the after-commit re-plan of
     * {@link #rebuild} would come too late for its next order.
     */
    public void followNow(String orderId) {
        atp.followOrder(orderId);
    }

    /**
     * IIP R1 (P3-7): re-plan the reservations of every order of the current organisation whose follow-up after a
     * fulfilment rebuild failed, one transaction per order; the flag clears with a successful re-plan. Returns how many
     * were re-planned.
     */
    public int refollowPending() {
        int done = 0;
        for (Map<String, Object> r : db.rows("SELECT id FROM \"SalesOrder\" WHERE \"organizationId\" = ? AND"
                + " \"reservationFollowPending\" ORDER BY id", org())) {
            String orderId = (String) r.get("id");
            try {
                followTx.executeWithoutResult(st -> {
                    atp.followOrder(orderId);
                    db.update("UPDATE \"SalesOrder\" SET \"reservationFollowPending\" = false WHERE id = ? AND"
                            + " \"organizationId\" = ?", orderId, org());
                });
                done++;
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(SalesFulfilmentService.class).warn(
                        "Re-planning the reservations of sales order {} failed again: {}", orderId, e.getMessage());
            }
        }
        return done;
    }

    /** Per order line: quantities from the fleet delivery orders of this sales order (not cancelled). */
    private Map<String, Map<String, Object>> fleetQuantities(String orderId) {
        Map<String, Map<String, Object>> out = new HashMap<>();
        for (Map<String, Object> r : db.rows("""
                SELECT dl."sourceLineId" AS line,
                       COALESCE(sum(ll."loadedQty") FILTER (WHERE t.status <> 'cancelled'), 0) AS loaded,
                       COALESCE(sum(COALESCE(ll."dispatchedQty", 0) - COALESCE(ll."returnedQty", 0)) FILTER (WHERE t.status
                           IN ('dispatched', 'in_transit', 'delivered', 'closed', 'returned')), 0) AS dispatched,
                       COALESCE(sum(ll."deliveredQty") FILTER (WHERE t.status IN ('delivered', 'closed')), 0) AS received,
                       COALESCE(sum(COALESCE(ll."billableQty", ll."deliveredQty")) FILTER (WHERE t.status IN ('delivered',
                           'closed')), 0) AS accepted
                  FROM "FleetLoadLine" ll
                  JOIN "FleetLoad" t ON t.id = ll."loadId"
                  JOIN "FleetDeliveryOrderLine" dl ON dl.id = ll."deliveryOrderLineId"
                  JOIN "FleetDeliveryOrder" d ON d.id = dl."deliveryOrderId"
                 WHERE d."organizationId" = ? AND d."sourceType" = 'sales_order' AND d."sourceId" = ?
                   AND d.status <> 'cancelled' AND dl."sourceLineId" IS NOT NULL
                 GROUP BY dl."sourceLineId\"""", org(), orderId)) {
            out.put(str(r.get("line")), r);
        }
        return out;
    }

    /**
     * ADR-S094 §4.5: goods returned and credited (R) or written off (W) on a line leave its billable quantity by
     * {@code less}, recorded with {@code reason} on the basis the line follows now — a manual decision stays manual, so
     * it keeps applying; otherwise the next rebuild computes the same figure (physical − R − W). Zero-value lines stay 0.
     */
    @Transactional
    public void lessBillable(String orderId, String lineId, BigDecimal less, String reason) {
        Map<String, Object> l = db.row("SELECT l.\"qtyBillable\", l.\"lineTotal\", p.\"billingBasis\" FROM \"SalesOrderLine\" l"
                + " LEFT JOIN \"Product\" p ON p.id = l.\"productId\" WHERE l.id = ? AND l.\"orderId\" = ? AND"
                + " l.\"organizationId\" = ? FOR UPDATE OF l", lineId, orderId, org());
        if (l == null || less.signum() <= 0) {
            return;
        }
        BigDecimal before = dec(l.get("qtyBillable"));
        BigDecimal after = dec(l.get("lineTotal")).signum() == 0 ? BigDecimal.ZERO
                : before.subtract(less).max(BigDecimal.ZERO);
        if (after.compareTo(before) == 0) {
            return;
        }
        Map<String, Object> last = db.row("SELECT basis FROM \"SalesFulfilmentDecision\" WHERE \"orderLineId\" = ? ORDER"
                + " BY \"createdAt\" DESC LIMIT 1", lineId);
        String basis = last != null && "manual".equals(last.get("basis")) ? "manual"
                : l.get("billingBasis") == null ? "accepted" : str(l.get("billingBasis"));
        decide(orderId, lineId, basis, after, before, reason);
        db.update("UPDATE \"SalesOrderLine\" SET \"qtyBillable\" = ? WHERE id = ? AND \"organizationId\" = ?", after,
                lineId, org());
    }

    private void decide(String orderId, String lineId, String basis, BigDecimal qty, BigDecimal previous, String reason) {
        db.update("INSERT INTO \"SalesFulfilmentDecision\" (id, \"organizationId\", \"orderId\", \"orderLineId\", basis,"
                + " quantity, \"previousQty\", reason, \"decidedById\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", SalesDb.newId(),
                org(), orderId, lineId, basis, qty, previous, reason, user());
    }

    /** Manual billable quantity (permission {@code sales:billing:override}); recorded, sticks until replaced. */
    @Transactional
    public Map<String, Object> overrideBillable(String orderId, String lineId, Map<String, Object> in) {
        Map<String, Object> o = orders.lock(orderId);
        if (!SalesOrderService.OPEN.contains(o.get("status")) && !"done".equals(o.get("status"))) {
            throw ApiException.badRequest("Only confirmed orders have billable quantities");
        }
        Map<String, Object> l = db.row("SELECT * FROM \"SalesOrderLine\" WHERE id = ? AND \"orderId\" = ? FOR UPDATE",
                lineId, orderId);
        if (l == null) {
            throw ApiException.notFound("Order line not found");
        }
        String reason = str(in.get("reason"));
        if (blank(reason)) {
            throw ApiException.badRequest("reason should not be empty");
        }
        BigDecimal qty = dec(in.get("quantity"));
        if (qty.signum() < 0) {
            throw ApiException.badRequest("quantity must not be less than 0");
        }
        // SF-23: never above what was ordered (less cancelled) or, for an accepted over-delivery, what was accepted.
        BigDecimal cap = dec(l.get("quantity")).subtract(dec(l.get("qtyCancelled"))).max(dec(l.get("qtyAccepted")));
        if (qty.compareTo(cap) > 0) {
            throw ApiException.badRequest("Billable quantity cannot exceed " + cap.stripTrailingZeros().toPlainString()
                    + " (ordered less cancelled, or accepted)");
        }
        BigDecimal net = dec(l.get("qtyInvoiced")).subtract(dec(l.get("qtyCredited")));
        if (qty.compareTo(net) < 0) {
            throw ApiException.badRequest("Billable quantity cannot go below the net invoiced quantity ("
                    + net.stripTrailingZeros().toPlainString() + "); issue a credit note first");
        }
        decide(orderId, lineId, "manual", qty, dec(l.get("qtyBillable")), reason);
        db.update("UPDATE \"SalesOrderLine\" SET \"qtyBillable\" = ? WHERE id = ?"
                + " AND \"organizationId\" = ?", qty, lineId, org());
        audit.recordWithCommand(AuditInput.of("SalesOrder", orderId, "update", null, Obj.of("lineId", lineId, "billable", qty,
                "reason", reason)));
        orders.refreshStatus(orderId);
        return fulfilment(orderId);
    }

    /** Quantities per line, billable decisions and fleet deliveries of an order. */
    @Transactional(readOnly = true)
    public Map<String, Object> fulfilment(String orderId) {
        orders.require(orderId);
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> l : db.rows("SELECT l.id, l.description, l.quantity, l.\"qtyCancelled\", l.\"qtyLoaded\","
                + " l.\"qtyDispatched\", l.\"qtyReceived\", l.\"qtyAccepted\", l.\"qtyBillable\", l.\"qtyInvoiced\","
                + " l.\"qtyCredited\", l.\"qtyReturned\", l.\"qtyReturnCredited\", l.\"qtyWrittenOff\", p.\"billingBasis\""
                + " FROM \"SalesOrderLine\" l LEFT JOIN \"Product\" p ON p.id = l.\"productId\" WHERE l.\"orderId\" = ? ORDER BY"
                + " l.\"sortOrder\"", orderId)) {
            l.put("decisions", db.rows("SELECT basis, quantity, \"previousQty\", reason, \"decidedById\", \"createdAt\" FROM"
                    + " \"SalesFulfilmentDecision\" WHERE \"orderLineId\" = ? ORDER BY \"createdAt\" DESC", l.get("id")));
            lines.add(l);
        }
        List<Map<String, Object>> deliveries = db.rows("SELECT d.id, d.code, d.status, d.\"requestedDate\", (SELECT"
                + " count(*) FROM \"FleetLoad\" t WHERE t.\"deliveryOrderId\" = d.id AND t.status NOT IN ('cancelled'))"
                + " AS trips FROM \"FleetDeliveryOrder\" d WHERE d.\"organizationId\" = ? AND d.\"sourceType\" ="
                + " 'sales_order' AND d.\"sourceId\" = ? ORDER BY d.\"createdAt\"", org(), orderId);
        return Obj.of("orderId", orderId, "lines", lines, "deliveries", deliveries);
    }

    /** Record an applied fulfilment event in the inbox. */
    @Transactional
    public void logEvent(String eventName, String sourceType, String sourceId, String orderId, String payload,
            String status, String error) {
        db.update("INSERT INTO \"SalesProcessedEvent\" (id, \"organizationId\", \"eventName\", \"sourceType\", \"sourceId\","
                + " \"orderId\", payload, status, error) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)", SalesDb.newId(), org(),
                eventName, sourceType, sourceId, orderId, payload, status, error);
    }

    /** Sales order fed by a fleet delivery order, or null. */
    @Transactional(readOnly = true)
    public String orderOfDelivery(String deliveryOrderId) {
        Map<String, Object> d = db.row("SELECT \"sourceType\", \"sourceId\" FROM \"FleetDeliveryOrder\" WHERE id = ? AND"
                + " \"organizationId\" = ?", deliveryOrderId, org());
        if (d == null || !"sales_order".equals(d.get("sourceType"))) {
            return null;
        }
        return db.exists("SalesOrder", str(d.get("sourceId"))) ? str(d.get("sourceId")) : null;
    }

    /**
     * Nightly reconciliation body: rebuild every open order with fleet deliveries, record how many lines drifted
     * (a drift means an event was missed; the rebuild repaired it).
     */
    public Map<String, Object> reconcile() {
        List<Map<String, Object>> drift = new ArrayList<>();
        List<Map<String, Object>> open = db.rows("SELECT DISTINCT o.id FROM \"SalesOrder\" o JOIN \"FleetDeliveryOrder\" d"
                + " ON d.\"sourceType\" = 'sales_order' AND d.\"sourceId\" = o.id WHERE o.\"organizationId\" = ? AND"
                + " o.status IN ('confirmed')", org());
        // Sales readiness R5 (SO-5): each order is rebuilt in its own transaction (locks held per order, one failure
        // recorded instead of rolling back the whole organisation).
        for (Map<String, Object> o : open) {
            try {
                List<Map<String, Object>> changes = perOrder.execute(s -> rebuild(str(o.get("id"))));
                for (Map<String, Object> c : changes == null ? List.<Map<String, Object>>of() : changes) {
                    c.put("orderId", o.get("id"));
                    drift.add(c);
                }
            } catch (RuntimeException e) {
                drift.add(Obj.of("orderId", o.get("id"), "error", e.getMessage()));
            }
        }
        perOrder.executeWithoutResult(s -> db.update("INSERT INTO \"SalesReconciliation\" (id, \"organizationId\", \"ordersChecked\", \"linesDrifted\","
                + " details) VALUES (?, ?, ?, ?, ?::jsonb)", SalesDb.newId(), org(), open.size(), drift.size(),
                SalesDb.toJson(drift)));
        return Obj.of("ordersChecked", open.size(), "linesDrifted", drift.size(), "details", drift);
    }

    private org.springframework.transaction.support.TransactionTemplate perOrder;

    private SalesRevenueDeferralService deferrals;

    @org.springframework.beans.factory.annotation.Autowired
    void setDeferrals(SalesRevenueDeferralService deferrals) {
        this.deferrals = deferrals;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactions(org.springframework.transaction.PlatformTransactionManager txm) {
        this.perOrder = new org.springframework.transaction.support.TransactionTemplate(txm);
    }
}
