package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.fleet.application.FleetDeliveryOrderService;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SF-26: what happens after a delivery went wrong.
 * <ul>
 *   <li><b>Send again</b>: units lost on a delivery (damaged in transit, short at the customer) that were not credited
 *       can be put back on the order's delivery plan; the next trip delivers them on the same order.</li>
 *   <li><b>Rejected goods in quarantine</b>: goods the customer rejected at delivery wait in the sales quarantine
 *       location. They are released back to a saleable location, or scrapped (issued as waste).</li>
 * </ul>
 */
@Service
public class SalesDeliveryRecoveryService {

    private static final BigDecimal EPS = new BigDecimal("0.0005");

    private final SalesDb db;
    private final SalesOrderService orders;
    private final FleetDeliveryOrderService fleet;
    private final StockService stock;
    private final AuditService audit;

    public SalesDeliveryRecoveryService(SalesDb db, SalesOrderService orders, FleetDeliveryOrderService fleet,
            StockService stock, AuditService audit) {
        this.db = db;
        this.orders = orders;
        this.fleet = fleet;
        this.stock = stock;
        this.audit = audit;
    }

    private SalesAccess access;
    private SalesAtpService atp;

    @org.springframework.beans.factory.annotation.Autowired
    void setCollaborators(SalesAccess access, @org.springframework.context.annotation.Lazy SalesAtpService atp) {
        this.access = access;
        this.atp = atp;
    }

    // ------------------------------------------------------------------ send again

    /** Per product line of the order: lost on deliveries, credited for it, already sent again, and what can be. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> redeliverable(String orderId) {
        orders.require(orderId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> l : db.rows("SELECT id, description, \"qtyRedeliver\" FROM \"SalesOrderLine\" WHERE"
                + " \"orderId\" = ? AND \"organizationId\" = ? AND \"productId\" IS NOT NULL ORDER BY \"sortOrder\"", orderId,
                org())) {
            BigDecimal[] f = lost(orderId, str(l.get("id")));
            BigDecimal again = dec(l.get("qtyRedeliver"));
            BigDecimal can = f[0].subtract(f[1]).subtract(again).max(BigDecimal.ZERO);
            if (f[0].signum() > 0) {
                out.add(Obj.of("lineId", l.get("id"), "description", l.get("description"), "lost", JsNumbers.js(f[0]),
                        "credited", JsNumbers.js(f[1]), "sentAgain", JsNumbers.js(again), "redeliverable",
                        JsNumbers.js(can)));
            }
        }
        return out;
    }

    /** Put {@code quantity} lost units of an order line back on its delivery plan. */
    @Transactional
    public List<Map<String, Object>> redeliver(String orderId, Map<String, Object> in) {
        Map<String, Object> o = db.row("SELECT id, number, status FROM \"SalesOrder\" WHERE id = ? AND \"organizationId\" ="
                + " ? AND \"deletedAt\" IS NULL FOR UPDATE", orderId, org());
        if (o == null) {
            throw ApiException.notFound("Sales order not found");
        }
        orders.require(orderId); // visibility
        if (!SalesOrderService.OPEN.contains(o.get("status"))) {
            throw ApiException.badRequest("Only an open order can have goods sent again");
        }
        String lineId = str(in.get("lineId"));
        String reason = str(in.get("reason"));
        if (blank(reason)) {
            throw ApiException.badRequest("reason should not be empty");
        }
        BigDecimal qty = in.get("quantity") == null ? BigDecimal.ZERO : dec(in.get("quantity"));
        Map<String, Object> l = db.row("SELECT id, description, \"qtyRedeliver\" FROM \"SalesOrderLine\" WHERE id = ? AND"
                + " \"orderId\" = ? AND \"organizationId\" = ? AND \"productId\" IS NOT NULL FOR UPDATE", lineId, orderId,
                org());
        if (l == null) {
            throw ApiException.notFound("Order line not found");
        }
        BigDecimal[] f = lost(orderId, lineId);
        BigDecimal can = f[0].subtract(f[1]).subtract(dec(l.get("qtyRedeliver"))).max(BigDecimal.ZERO);
        if (qty.signum() <= 0 || qty.compareTo(can.add(EPS)) > 0) {
            throw ApiException.badRequest("Only " + can.stripTrailingZeros().toPlainString() + " of " + l.get("description")
                    + " was lost on deliveries and not credited, so at most that can be sent again");
        }
        db.update("UPDATE \"SalesOrderLine\" SET \"qtyRedeliver\" = \"qtyRedeliver\" + ? WHERE id = ? AND"
                + " \"organizationId\" = ?", qty, lineId, org());
        // the live delivery order takes the open quantity again (no delivery order: the next one created offers it)
        fleet.resyncFromSource("sales_order", orderId);
        orders.refreshStatus(orderId);
        atp.followOrder(orderId); // the units to send again are reserved like any other open quantity
        audit.recordWithCommand(AuditInput.of("SalesOrder", orderId, "update", null, Obj.of("sendAgain", Obj.of("lineId",
                lineId, "quantity", JsNumbers.js(qty), "reason", reason))));
        return redeliverable(orderId);
    }

    /**
     * {lost, credited} of one order line, in the line's unit: lost = dispatched − delivered − returned on finished trips
     * (damaged and short units); credited = shortages a claim credit note settled.
     */
    private BigDecimal[] lost(String orderId, String lineId) {
        Map<String, Object> r = db.row("""
                SELECT COALESCE(sum(GREATEST(COALESCE(ll."dispatchedQty", 0) - COALESCE(ll."deliveredQty", 0)
                         - COALESCE(ll."returnedQty", 0), 0)), 0) AS lost,
                       COALESCE((SELECT sum(GREATEST(x."differenceQty", 0)) FROM "FleetDeliveryDiscrepancy" x
                          WHERE x."organizationId" = d."organizationId" AND x."creditNoteId" IS NOT NULL
                            AND x."loadLineId" IN (SELECT ll2.id FROM "FleetLoadLine" ll2
                              JOIN "FleetDeliveryOrderLine" dl2 ON dl2.id = ll2."deliveryOrderLineId"
                             WHERE dl2."sourceLineId" = ?)), 0) AS credited
                  FROM "FleetDeliveryOrder" d
                  JOIN "FleetDeliveryOrderLine" dl ON dl."deliveryOrderId" = d.id AND dl."sourceLineId" = ?
                  JOIN "FleetLoadLine" ll ON ll."deliveryOrderLineId" = dl.id
                  JOIN "FleetLoad" t ON t.id = ll."loadId" AND t.status IN ('delivered', 'closed')
                 WHERE d."organizationId" = ? AND d."sourceType" = 'sales_order' AND d."sourceId" = ?
                 GROUP BY d."organizationId\"""", lineId, lineId, org(), orderId);
        return r == null ? new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO}
                : new BigDecimal[] {dec(r.get("lost")), dec(r.get("credited"))};
    }

    // ------------------------------------------------------------------ rejected goods in quarantine

    /** The sales quarantine locations: the configured one and the default {@code SALES-QUARANTINE}. */
    private List<String> quarantineLocations() {
        return db.rows("SELECT l.id FROM \"InventoryLocation\" l WHERE l.\"organizationId\" = ? AND l.\"deletedAt\" IS NULL"
                + " AND (l.code = ? OR l.id = (SELECT s.\"rejectedQuarantineLocationId\" FROM \"SalesSettings\" s WHERE"
                + " s.\"organizationId\" = l.\"organizationId\"))", org(), SalesDeliverySource.DEFAULT_QUARANTINE_CODE)
                .stream().map(x -> str(x.get("id"))).toList();
    }

    /**
     * The default quarantine belongs to no branch and is shared by every warehouse, so it is open to all who may handle
     * returns; a quarantine location that does belong to a branch is limited to the users of that branch.
     */
    private boolean quarantineInScope(String locationId) {
        if (access.scope().allowsLocation(locationId)) {
            return true;
        }
        Map<String, Object> l = db.row("SELECT \"branchId\" FROM \"InventoryLocation\" WHERE id = ? AND"
                + " \"organizationId\" = ?", locationId, org());
        return l != null && l.get("branchId") == null;
    }

    private static ApiException outsideScope() {
        return ApiException.forbidden("This location is outside your data access");
    }

    /**
     * Stock waiting in the sales quarantine, per product (and variant) and location, with its value (cost figures only
     * for users who may see cost).
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> quarantine() {
        List<String> locs = quarantineLocations().stream().filter(this::quarantineInScope).toList();
        if (locs.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> rows = db.rows("SELECT s.\"productId\", s.\"variantId\", s.\"locationId\", loc.name AS \"locationName\", p.name AS"
                + " \"productName\", p.sku, COALESCE(p.\"serialTracking\", false) AS \"serialTracking\", s.quantity, s.\"runningAverageCost\" AS \"unitCost\", round(s.quantity *"
                + " s.\"runningAverageCost\", 2) AS value, (SELECT max(g.\"createdAt\") FROM \"InventoryLedger\" g WHERE"
                + " g.\"organizationId\" = s.\"organizationId\" AND g.\"productId\" = s.\"productId\" AND g.\"locationId\" ="
                + " s.\"locationId\" AND g.\"quantityChange\" > 0) AS \"lastInAt\" FROM \"StockItem\" s JOIN \"Product\" p ON"
                + " p.id = s.\"productId\" JOIN \"InventoryLocation\" loc ON loc.id = s.\"locationId\" WHERE"
                + " s.\"organizationId\" = ? AND s.\"locationId\" = ANY(?::text[]) AND s.quantity > 0 ORDER BY p.name", org(),
                locs.toArray(String[]::new));
        if (!access.canSeeCost()) {
            rows.forEach(r -> {
                r.remove("unitCost");
                r.remove("value");
            });
        }
        return rows;
    }

    /** Release quarantined goods back to a saleable location: {@code productId, variantId?, quantity, locationId}. */
    @Transactional
    public List<Map<String, Object>> release(Map<String, Object> in) {
        Held h = held(in);
        String to = str(in.get("locationId"));
        Map<String, Object> target = blank(to) ? null : db.row("SELECT type::text AS type FROM \"InventoryLocation\" WHERE"
                + " id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL", to, org());
        if (target == null) {
            throw ApiException.badRequest("Choose the location the goods go back to");
        }
        if ("virtual".equals(target.get("type")) || h.locationId.equals(to)) {
            throw ApiException.badRequest("Released goods go back to a stock location, not a virtual one");
        }
        if (!access.scope().allowsLocation(to)) {
            throw outsideScope();
        }
        lockAndCheck(h, to);
        StockMove m = StockMove.transfer(h.productId, h.locationId, to, h.quantity).variant(h.variantId)
                .reference("Quarantine release").source("sales_quarantine", h.productId).notes(h.notes)
                .quarantineFlow();
        serials(m, in);
        stock.transfer(m);
        audit.recordWithCommand(AuditInput.of("SalesQuarantine", h.productId, "transfer", null, Obj.of("released",
                JsNumbers.js(h.quantity), "from", h.locationId, "to", to, "notes", h.notes)));
        return quarantine();
    }

    /** Scrap quarantined goods (issued as waste): {@code productId, variantId?, quantity, reason}. */
    @Transactional
    public List<Map<String, Object>> scrap(Map<String, Object> in) {
        Held h = held(in);
        if (blank(h.notes)) {
            throw ApiException.badRequest("Give the reason the goods are scrapped");
        }
        lockAndCheck(h, null);
        StockMove m = StockMove.of(h.productId, h.locationId, h.quantity).variant(h.variantId).moveType("waste")
                .reference("Quarantine scrap").source("sales_quarantine", h.productId).notes("Scrapped from quarantine: "
                        + h.notes).quarantineFlow();
        serials(m, in);
        stock.issue(m);
        audit.recordWithCommand(AuditInput.of("SalesQuarantine", h.productId, "issue", null, Obj.of("scrapped",
                JsNumbers.js(h.quantity), "from", h.locationId, "reason", h.notes)));
        return quarantine();
    }

    private record Held(String productId, String variantId, String locationId, BigDecimal quantity, String notes) {}

    /** The quarantined stock a release or scrap names (checked against what is there by {@link #lockAndCheck}). */
    private Held held(Map<String, Object> in) {
        String product = str(in.get("productId"));
        String variant = blank(str(in.get("variantId"))) ? null : str(in.get("variantId"));
        BigDecimal qty = in.get("quantity") == null ? BigDecimal.ZERO : dec(in.get("quantity"));
        if (blank(product) || qty.signum() <= 0) {
            throw ApiException.badRequest("Give the product and a quantity above 0");
        }
        List<String> locs = quarantineLocations();
        String from = blank(str(in.get("fromLocationId"))) ? (locs.isEmpty() ? null : locs.getFirst())
                : str(in.get("fromLocationId"));
        if (from == null || !locs.contains(from)) {
            throw ApiException.badRequest("Only goods in the sales quarantine can be released or scrapped here");
        }
        if (!quarantineInScope(from)) {
            throw outsideScope();
        }
        return new Held(product, variant, from, qty, str(in.get("notes")) == null ? str(in.get("reason"))
                : str(in.get("notes")));
    }

    /**
     * Takes the stock engine's locks of the quarantine quant (and of the release target) in the engine order — costing,
     * then each quant's advisory lock — before locking the quarantine {@code StockItem} row and checking the quantity.
     * The row used to be locked first, the reverse of every engine move (lock hierarchy L3 → L4 → L5), so a release or
     * scrap racing a movement of the same quant could deadlock (2026-12-08 inventory readiness check).
     */
    private void lockAndCheck(Held h, String to) {
        List<StockService.Cell> cells = new ArrayList<>();
        cells.add(new StockService.Cell(h.productId, h.variantId, h.locationId));
        if (to != null) {
            cells.add(new StockService.Cell(h.productId, h.variantId, to));
        }
        stock.lockCells(cells);
        Map<String, Object> s = db.row("SELECT quantity FROM \"StockItem\" WHERE \"organizationId\" = ? AND \"productId\" = ?"
                + " AND \"locationId\" = ? AND \"variantId\" IS NOT DISTINCT FROM ? FOR UPDATE", org(), h.productId,
                h.locationId, h.variantId);
        BigDecimal there = s == null ? BigDecimal.ZERO : dec(s.get("quantity"));
        if (h.quantity.compareTo(there.add(EPS)) > 0) {
            throw ApiException.badRequest("Only " + there.stripTrailingZeros().toPlainString() + " is in quarantine");
        }
    }

    private static void serials(StockMove m, Map<String, Object> in) {
        List<String> serials = SalesDb.strings(in.get("serialNumbers"));
        if (serials != null && !serials.isEmpty()) {
            m.serials(serials);
        }
    }
}
