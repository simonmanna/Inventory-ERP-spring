package com.inventoryerp.pos.application;

import com.inventoryerp.inventory.application.PosStockLocation;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.common.Savepoints;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import org.springframework.http.HttpStatus;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Food the kitchen had started that leaves an unpaid order is issued as {@code waste} (port of
 * {@code order/kitchen-waste.ts}). Called inside the void / cancel transaction (W1 / C2), so the waste commits with it;
 * everything it writes runs under savepoints and a waste failure never fails or undoes the void. A line that cannot be
 * issued is recorded as an {@code InventoryException} (kind {@code kitchen_waste}). Outside a transaction each line
 * posts in its own transaction.
 */
@Component
public class KitchenWaste {

    private static final Logger log = LoggerFactory.getLogger(KitchenWaste.class);

    /**
     * One wasted line. {@code unitsGone} is the line's cumulative quantity voided or cancelled once this event is done;
     * {@code itemId:unitsGone} keys the waste, so each void or cancel is wasted once and a later one never reuses an
     * earlier key (the old {@code itemId:voidedQty} key repeated after a partial void and skipped real waste).
     */
    public record Line(String orderItemId, BigDecimal quantity, BigDecimal unitsGone) {

        /** The waste key's {@code unitsGone} part, as the double-based key was written before (e.g. {@code 2}). */
        String key() {
            return orderItemId + ":" + JsFormat.str(unitsGone.doubleValue());
        }
    }

    private final JdbcClient jdbc;
    private final StockService stock;
    private final PosStockLocation locations;
    private final PosStockSnapshot snapshots;

    private final TransactionTemplate lineTx;

    public KitchenWaste(JdbcClient jdbc, StockService stock, PosStockLocation locations, PosStockSnapshot snapshots,
            PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.stock = stock;
        this.locations = locations;
        this.snapshots = snapshots;
        // Used only when no transaction is active; inside one, lines run under savepoints (runLine).
        this.lineTx = new TransactionTemplate(txm);
        this.lineTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * One wasted line's moves, all or nothing. Inside the caller's transaction (a void or cancel, W1 / C2) they run under a
     * savepoint, so the waste commits with the void and a failed line rolls back alone; otherwise in their own transaction.
     */
    private void runLine(Runnable body) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            Savepoints.runIsolated(jdbc, body);
        } else {
            lineTx.executeWithoutResult(st -> body.run());
        }
    }

    /**
     * Waste the fired part of voided / cancelled lines. Never fails the caller, and never loses a line silently: a line
     * that cannot be issued leaves an open {@code kitchen_waste} {@code InventoryException} (Posting Monitor) carrying
     * everything {@link #retryException} needs to issue it later.
     */
    public void record(String organizationId, String orderId, List<Line> lines, String reason, String approvedById) {
        if (lines.isEmpty()) {
            return;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            recordLines(organizationId, orderId, lines, reason, approvedById);
            return;
        }
        // Inside the void: a failure here (lookups, the exception row) rolls back to this savepoint, so it can neither
        // abort the void's transaction nor be committed half-done. Then each line is still recorded as an exception.
        try {
            Savepoints.runIsolated(jdbc, () -> recordLines(organizationId, orderId, lines, reason, approvedById));
        } catch (RuntimeException e) {
            log.error("[waste] kitchen waste for order {} failed as a whole: {}", orderId, e.toString());
            for (Line line : lines) {
                if (line.quantity().signum() > 0) {
                    recordFailure(organizationId, orderId, null, null, null, null, line.quantity(), line.key(),
                            retryPayload(orderId, line, reason, approvedById), e);
                }
            }
        }
    }

    /** What a retry needs to waste one line again (W1 review: waste failures are recoverable, not only visible). */
    private static Map<String, Object> retryPayload(String orderId, Line line, String reason, String approvedById) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("orderId", orderId);
        m.put("orderItemId", line.orderItemId());
        m.put("sourceId", line.key());
        // Stored as before (JSON doubles), so rows written by earlier releases and new ones read back alike.
        m.put("quantity", line.quantity().doubleValue());
        m.put("unitsGone", line.unitsGone().doubleValue());
        m.put("reason", reason);
        m.put("approvedById", approvedById);
        return m;
    }

    private void recordLines(String organizationId, String orderId, List<Line> lines, String reason,
            String approvedById) {
        Map<String, Object> order = orderRow(organizationId, orderId);
        String orderNumber = order == null ? orderId : (String) order.get("orderNumber");
        String location = location(organizationId, order);
        for (Line line : lines) {
            if (line.quantity().signum() <= 0) {
                continue;
            }
            try {
                if (location == null) {
                    throw new IllegalStateException("No stock location for the order's register; waste not issued");
                }
                wasteLine(organizationId, orderNumber, location, line, reason, approvedById);
            } catch (RuntimeException e) {
                log.warn("[waste] line {} on {}: {}", line.orderItemId(), orderNumber, e.getMessage());
                Map<String, Object> item = SqlRows.one(jdbc.sql("SELECT description, \"menuItemId\", \"productId\""
                        + " FROM \"OrderItem\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(line.orderItemId(), organizationId));
                recordFailure(organizationId, orderNumber, location, item == null ? null : item.get("productId"),
                        item == null ? null : item.get("menuItemId"), item == null ? null : item.get("description"),
                        line.quantity(), line.key(), retryPayload(orderId, line, reason, approvedById), e);
            }
        }
    }

    private Map<String, Object> orderRow(String organizationId, String orderId) {
        return SqlRows.one(jdbc.sql("SELECT id, \"orderNumber\", \"cashSessionId\", \"branchId\" FROM \"Order\""
                + " WHERE id = ? AND \"organizationId\" = ?").params(orderId, organizationId));
    }

    /**
     * IIP P2-2: where the waste is issued, as the sale issues: the order's till (the session's register location, else
     * its register's location — the old lookup ignored the register's). A tab without a session (a table split or an
     * item transfer creates one) uses its branch's till location when the branch's registers name exactly one;
     * otherwise the POS default location, as a session-less sale.
     */
    private String location(String organizationId, Map<String, Object> order) {
        String preferred = null;
        if (order != null && order.get("cashSessionId") != null) {
            Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT cs.\"registerLocationId\", cr.\"locationId\" FROM"
                    + " \"CashSession\" cs LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = ?"
                    + " AND cs.\"organizationId\" = ?").params(order.get("cashSessionId"), organizationId));
            if (s != null) {
                preferred = s.get("registerLocationId") != null ? (String) s.get("registerLocationId")
                        : (String) s.get("locationId");
            }
        } else if (order != null && order.get("branchId") != null) {
            List<String> tills = jdbc.sql("SELECT DISTINCT \"locationId\" FROM \"CashRegister\" WHERE \"organizationId\" = ?"
                    + " AND \"branchId\" = ? AND \"locationId\" IS NOT NULL AND \"isActive\" = true AND \"deletedAt\" IS NULL")
                    .params(organizationId, order.get("branchId")).query(String.class).list();
            preferred = tills.size() == 1 ? tills.getFirst() : null;
        }
        return locations.resolve(organizationId, preferred);
    }

    /**
     * Issue one line's waste, all or nothing; already issued (same {@code itemId:unitsGone}) or not inventory-tracked
     * is a no-op. Throws when the stock cannot be issued.
     */
    private void wasteLine(String organizationId, String orderNumber, String location, Line line, String reason,
            String approvedById) {
        // K-review 2 (K-3): with the order's bill, whose reservation is the waste's own (as the sale drain's holder).
        Map<String, Object> item = SqlRows.one(jdbc.sql("SELECT i.id, i.description, i.\"menuItemId\", i.\"productId\","
                + " i.\"variantId\", i.\"comboId\", i.\"accompanimentOptionIds\", o.\"invoiceId\" FROM \"OrderItem\" i"
                + " LEFT JOIN \"Order\" o ON o.id = i.\"orderId\" AND o.\"organizationId\" = i.\"organizationId\""
                + " WHERE i.id = ? AND i.\"organizationId\" = ?")
                .params(line.orderItemId(), organizationId));
        if (item == null) {
            return;
        }
        String sourceId = line.key();
        long already = jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ?"
                        + " AND \"referenceType\" = 'pos_kitchen_waste' AND \"referenceId\" = ?")
                .params(organizationId, sourceId).query(Long.class).single();
        if (already > 0) {
            return;
        }
        List<Object[]> components = lineComponents(organizationId, item, line.quantity());
        if (components == null) {
            return;
        }
        List<Object[]> moves = components.stream().filter(c -> ((BigDecimal) c[1]).signum() > 0).toList();
        if (moves.isEmpty()) {
            return;
        }
        String bill = (String) item.get("invoiceId");
        String notes = item.get("description") + " ×" + JsFormat.str(line.quantity().doubleValue())
                + " cancelled after kitchen: " + reason;
        // Post-parity (ADR-S072): one line's components post together (a recipe is all or nothing).
        runLine(() -> {
            for (Object[] c : StockMove.inLockOrder(moves, m -> (String) m[0], m -> (String) m[4])) {
                StockMove mv = StockMove.of((String) c[0], location, (BigDecimal) c[1]);
                mv.uomId = (String) c[2];
                mv.uomFactor = c[2] == null ? null : (BigDecimal) c[3];
                mv.variantId = (String) c[4];
                mv.moveType = "waste";
                mv.sourceType = "pos_kitchen_waste";
                mv.sourceId = sourceId;
                mv.reference = "Kitchen waste " + orderNumber;
                mv.notes = notes;
                mv.approvedById = approvedById;
                mv.honourSalesReservations = true; // K1 (F5): a sale drain, accepted and flagged
                mv.reservationHolderIds = bill == null ? null : List.of(bill); // K-3: the bill's own reservation
                stock.issue(mv);
            }
        });
    }

    /**
     * Retry an open {@code kitchen_waste} exception recorded by {@link #record}: issue the line again (idempotent on its
     * waste key). Success resolves the exception; a failure keeps it open with the new reason. {@code null} when the
     * exception is not a retryable kitchen-waste line.
     */
    public Map<String, Object> retryException(String organizationId, Map<String, Object> exception) {
        JsonNode payload = payloadOf(exception.get("payload"));
        if (payload == null || !payload.hasNonNull("orderItemId") || !payload.hasNonNull("unitsGone")) {
            return null;
        }
        String orderId = payload.path("orderId").asString(null);
        Line line = new Line(payload.get("orderItemId").asString(), decimal(payload.path("quantity")),
                decimal(payload.get("unitsGone")));
        Map<String, Object> order = orderRow(organizationId, orderId);
        String orderNumber = order == null ? orderId : (String) order.get("orderNumber");
        String location = location(organizationId, order);
        String error = null;
        try {
            if (location == null) {
                throw new IllegalStateException("No stock location for the order's register; waste not issued");
            }
            wasteLine(organizationId, orderNumber, location, line, payload.path("reason").asString(null),
                    payload.path("approvedById").asString(null));
        } catch (RuntimeException e) {
            error = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("ok", error == null);
        out.put("reason", error);
        return out;
    }

    private static BigDecimal decimal(JsonNode n) {
        return n == null || n.isMissingNode() || n.isNull() ? BigDecimal.ZERO : new BigDecimal(n.asString());
    }

    /**
     * IIP P2-2: the moves of a wasted order line, {@code {productId, quantity, uomId, uomFactor, variantId}}: the line's
     * entry of the sale's stock snapshot (the job's frozen one when the sale already has a job, else built now, as the
     * job would) — recipe, combo components and paid modifier / accompaniment components — or, for a plain tracked
     * product line, the product in its sales unit with its variant, plus its extras. {@code null} when the line moves
     * no stock.
     */
    private List<Object[]> lineComponents(String organizationId, Map<String, Object> item, BigDecimal lineQty) {
        Map<String, Object> entry = jobSnapshot(organizationId, item);
        if (entry == null) {
            List<Map<String, Object>> withMods = new ArrayList<>(List.of(new java.util.LinkedHashMap<>(item)));
            PosModifiers.attach(jdbc, withMods, com.inventoryerp.pos.domain.OrderItemModifier.class, "OrderItemModifier",
                    "orderItemId");
            entry = snapshots.entry(withMods.getFirst(), organizationId);
        }
        List<Object[]> out = new ArrayList<>();
        if (item.get("menuItemId") == null && item.get("comboId") == null && item.get("productId") != null) {
            Map<String, Object> product = SqlRows.one(jdbc.sql("SELECT \"trackInventory\", \"salesUomId\" FROM \"Product\""
                    + " WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                    .params(item.get("productId"), organizationId));
            if (product != null && Boolean.TRUE.equals(product.get("trackInventory"))) {
                // Post-parity (ADR-S072): the order line is in the product's sales unit and names its
                // ProductVariant; Nest wasted the parent product in its base unit.
                out.add(new Object[] {item.get("productId"), lineQty, product.get("salesUomId"), null,
                        item.get("variantId")});
            }
        }
        out.addAll(PosStockSnapshot.moves(entry, lineQty));
        return out.isEmpty() && entry == null && item.get("productId") == null ? null : out;
    }

    /** The line's entry in its sale's job snapshot, when the sale already has a job that froze one. */
    private Map<String, Object> jobSnapshot(String organizationId, Map<String, Object> item) {
        Object orderId = jdbc.sql("SELECT \"orderId\" FROM \"OrderItem\" WHERE id = ? AND \"organizationId\" = ?")
                .params(item.get("id"), organizationId).query(String.class).optional().orElse(null);
        if (orderId == null) {
            return null;
        }
        String raw = jdbc.sql("SELECT \"recipeSnapshot\"::text FROM \"StockPostingJob\" WHERE \"organizationId\" = ?"
                + " AND \"orderId\" = ? AND \"recipeSnapshot\" IS NOT NULL ORDER BY \"createdAt\" LIMIT 1")
                .params(organizationId, orderId).query(String.class).optional().orElse(null);
        Object entry = raw == null ? null : PosSql.map(PosSql.java(EntityJson.tree(raw))).get((String) item.get("id"));
        return entry instanceof Map<?, ?> ? PosSql.map(entry) : null;
    }

    private static JsonNode payloadOf(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return raw instanceof JsonNode n ? n : EntityJson.tree(raw.toString());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The stock a wasted line consumes, as {@code {productId, quantity, uomId, variantId}}: a menu item's recipe
     * (scaled by its menu variant's multiplier), or a tracked product in its sales unit with its variant. {@code null}
     * when the menu item is not inventory-tracked.
     */
    private List<Object[]> components(String organizationId, Object menuItemId, Object productId, Object variantId,
            BigDecimal lineQty) {
        List<Object[]> components = new ArrayList<>();
        if (menuItemId != null) {
            Boolean tracked = jdbc.sql("SELECT \"isInventoryTracked\" FROM \"MenuItem\" WHERE id = ? AND \"organizationId\" = ?"
                    + " AND \"deletedAt\" IS NULL").params(menuItemId, organizationId).query(Boolean.class)
                    .optional().orElse(null);
            if (Boolean.FALSE.equals(tracked)) {
                return null;
            }
            BigDecimal multiplier = BigDecimal.ONE;
            if (variantId != null) {
                Object m = jdbc.sql("SELECT \"qtyMultiplier\" FROM \"MenuItemVariant\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL").params(variantId, organizationId)
                        .query(PosSql.SCALAR).optional().orElse(null);
                BigDecimal mv = m == null ? null : PosSql.dec(m);
                if (mv != null && mv.signum() > 0) {
                    multiplier = mv;
                }
            }
            for (Map<String, Object> r : jdbc.sql("SELECT \"productId\", \"variantId\", quantity, \"uomId\" FROM"
                    + " \"MenuProduct\" WHERE \"menuItemId\" = ? AND \"organizationId\" = ?")
                    .params(menuItemId, organizationId).query().listOfRows()) {
                components.add(new Object[] {r.get("productId"), Money.qtyMul(Money.qtyMul(r.get("quantity"), lineQty),
                        multiplier), r.get("uomId"), r.get("variantId")});
            }
        } else if (productId != null) {
            Map<String, Object> product = SqlRows.one(jdbc.sql("SELECT \"trackInventory\", \"salesUomId\" FROM \"Product\""
                    + " WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                    .params(productId, organizationId));
            if (product != null && Boolean.TRUE.equals(product.get("trackInventory"))) {
                // Post-parity (ADR-S072): the order line is in the product's sales unit and names its
                // ProductVariant; Nest wasted the parent product in its base unit.
                components.add(new Object[] {productId, lineQty, product.get("salesUomId"), variantId});
            }
        }
        return components;
    }

    /** A line of a device-held tab voided after its kitchen ticket ({@code kitchen.void} sync op, Phase I6). */
    public record DeviceLine(String menuItemId, String productId, String variantId, double quantity,
            String description) {}

    /**
     * Phase I6: kitchen waste for lines taken off a tab the device kept to itself (the server sees the tab only when
     * it is settled, so there is no order line). Same issue rules as {@link #record}: the shift's register location,
     * {@code waste} moves, one transaction per line, a failure recorded as an {@code InventoryException}. Each line is
     * keyed {@code sourceKey:index}, so a replayed op wastes nothing twice. Returns the number of lines issued.
     */
    public int recordDeviceVoid(String organizationId, String cashSessionId, String sourceKey, String label,
            List<DeviceLine> lines, String reason, String approvedById) {
        String registerLocationId = cashSessionId == null ? null
                : jdbc.sql("SELECT \"registerLocationId\" FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(cashSessionId, organizationId).query(String.class).optional().orElse(null);
        String location = locations.resolve(organizationId, registerLocationId);
        if (location == null) {
            log.warn("[waste] no stock location for device void {}; kitchen waste not recorded", sourceKey);
            return 0;
        }
        String reference = "Kitchen waste " + (label == null || label.isBlank() ? "(device tab)" : label);
        int issued = 0;
        for (int i = 0; i < lines.size(); i++) {
            DeviceLine line = lines.get(i);
            if (!(line.quantity() > 0)) {
                continue;
            }
            String sourceId = sourceKey + ":" + i;
            long already = jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ?"
                            + " AND \"referenceType\" = 'pos_kitchen_waste' AND \"referenceId\" = ?")
                    .params(organizationId, sourceId).query(Long.class).single();
            if (already > 0) {
                continue;
            }
            BigDecimal lineQty = BigDecimal.valueOf(line.quantity());
            List<Object[]> components = components(organizationId, line.menuItemId(), line.productId(),
                    line.variantId(), lineQty);
            if (components == null) {
                continue;
            }
            List<Object[]> moves = components.stream().filter(c -> ((BigDecimal) c[1]).signum() > 0).toList();
            if (moves.isEmpty()) {
                continue;
            }
            String notes = line.description() + " ×" + JsFormat.str(line.quantity()) + " cancelled after kitchen: "
                    + reason;
            try {
                lineTx.executeWithoutResult(st -> {
                    for (Object[] c : moves) {
                        StockMove mv = StockMove.of((String) c[0], location, (BigDecimal) c[1]);
                        mv.uomId = (String) c[2];
                        mv.variantId = (String) c[3];
                        mv.moveType = "waste";
                        mv.sourceType = "pos_kitchen_waste";
                        mv.sourceId = sourceId;
                        mv.reference = reference;
                        mv.notes = notes;
                        mv.approvedById = approvedById;
                        mv.honourSalesReservations = true; // K1 (F5): a sale drain, accepted and flagged
                        stock.issue(mv);
                    }
                });
                issued++;
            } catch (RuntimeException e) {
                log.warn("[waste] {} on {}: {}", line.description(), sourceKey, e.getMessage());
                recordFailure(organizationId, reference, location, line.productId(), line.menuItemId(),
                        line.description(), lineQty, sourceId, Map.of("sourceId", sourceId, "deviceOp", sourceKey), e);
            }
        }
        return issued;
    }

    private void recordFailure(String organizationId, String orderNumber, String location, Object productId,
            Object menuItemId, Object description, BigDecimal quantity, String sourceId, Map<String, Object> payload,
            RuntimeException e) {
        Runnable write = () -> recordFailureRow(organizationId, orderNumber, location, productId, menuItemId,
                description, quantity, sourceId, payload, e);
        try {
            runLine(write);
        } catch (RuntimeException re) {
            // IIP X-10: neither the waste nor its exception row could be written. Never only log it (the old after-commit
            // fallback could fail the same way and lose the waste silently): refuse, so the void or cancel rolls back
            // whole and can be retried, or the device op fails and is replayed.
            log.error("[waste] kitchen-waste exception for {} could not be recorded: {}", orderNumber, re.toString());
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Kitchen waste could not be recorded — try again in a moment");
        }
    }

    private void recordFailureRow(String organizationId, String orderNumber, String location, Object productId,
            Object menuItemId, Object description, BigDecimal quantity, String sourceId, Map<String, Object> payload,
            RuntimeException e) {
        {
            long open = jdbc.sql("SELECT count(*) FROM \"InventoryException\" WHERE \"organizationId\" = ? AND"
                    + " kind = 'kitchen_waste' AND status = 'open' AND payload->>'sourceId' = ?")
                    .params(organizationId, sourceId).query(Long.class).single();
            if (open > 0) {
                return;
            }
            String reason = e.getMessage() == null ? e.toString() : e.getMessage();
            jdbc.sql("INSERT INTO \"InventoryException\" (id, \"organizationId\", \"invoiceNumber\", \"locationId\","
                    + " \"productId\", \"menuItemId\", description, quantity, kind, reason, payload, status)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'kitchen_waste', ?, ?::jsonb, 'open')")
                    .params(UUID.randomUUID().toString(), organizationId, orderNumber, location, productId, menuItemId,
                            "Kitchen waste: " + description, quantity,
                            reason.length() > 1000 ? reason.substring(0, 1000) : reason, EntityJson.toJson(payload))
                    .update();
        }
    }
}
