package com.inventoryerp.pos.application;

import com.inventoryerp.inventory.application.PosStockLocation;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.common.Savepoints;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.shared.web.EntityJson;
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
import org.springframework.transaction.support.TransactionSynchronization;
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
    public record Line(String orderItemId, double quantity, double unitsGone) {}

    private final JdbcClient jdbc;
    private final StockService stock;
    private final PosStockLocation locations;

    private final TransactionTemplate lineTx;

    public KitchenWaste(JdbcClient jdbc, StockService stock, PosStockLocation locations, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.stock = stock;
        this.locations = locations;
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
                if (line.quantity() > 0) {
                    recordFailure(organizationId, orderId, null, null, null, null, BigDecimal.valueOf(line.quantity()),
                            line.orderItemId() + ":" + JsFormat.str(line.unitsGone()),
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
        m.put("sourceId", line.orderItemId() + ":" + JsFormat.str(line.unitsGone()));
        m.put("quantity", line.quantity());
        m.put("unitsGone", line.unitsGone());
        m.put("reason", reason);
        m.put("approvedById", approvedById);
        return m;
    }

    private void recordLines(String organizationId, String orderId, List<Line> lines, String reason,
            String approvedById) {
        Map<String, Object> order = SqlRows.one(jdbc.sql("SELECT \"orderNumber\", \"cashSessionId\" FROM \"Order\""
                + " WHERE id = ? AND \"organizationId\" = ?").params(orderId, organizationId));
        String orderNumber = order == null ? orderId : (String) order.get("orderNumber");
        String location = location(organizationId, order);
        for (Line line : lines) {
            if (!(line.quantity() > 0)) {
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
                        BigDecimal.valueOf(line.quantity()), line.orderItemId() + ":" + JsFormat.str(line.unitsGone()),
                        retryPayload(orderId, line, reason, approvedById), e);
            }
        }
    }

    private String location(String organizationId, Map<String, Object> order) {
        String registerLocationId = order == null || order.get("cashSessionId") == null ? null
                : jdbc.sql("SELECT \"registerLocationId\" FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(order.get("cashSessionId"), organizationId).query(String.class).optional().orElse(null);
        return locations.resolve(organizationId, registerLocationId);
    }

    /**
     * Issue one line's waste, all or nothing; already issued (same {@code itemId:unitsGone}) or not inventory-tracked
     * is a no-op. Throws when the stock cannot be issued.
     */
    private void wasteLine(String organizationId, String orderNumber, String location, Line line, String reason,
            String approvedById) {
        Map<String, Object> item = SqlRows.one(jdbc.sql("SELECT id, description, \"menuItemId\", \"productId\","
                + " \"variantId\" FROM \"OrderItem\" WHERE id = ? AND \"organizationId\" = ?")
                .params(line.orderItemId(), organizationId));
        if (item == null) {
            return;
        }
        String sourceId = item.get("id") + ":" + JsFormat.str(line.unitsGone());
        long already = jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"organizationId\" = ?"
                        + " AND \"referenceType\" = 'pos_kitchen_waste' AND \"referenceId\" = ?")
                .params(organizationId, sourceId).query(Long.class).single();
        if (already > 0) {
            return;
        }
        BigDecimal lineQty = BigDecimal.valueOf(line.quantity());
        List<Object[]> components = components(organizationId, item.get("menuItemId"), item.get("productId"),
                item.get("variantId"), lineQty);
        if (components == null) {
            return;
        }
        List<Object[]> moves = components.stream().filter(c -> ((BigDecimal) c[1]).signum() > 0).toList();
        if (moves.isEmpty()) {
            return;
        }
        String notes = item.get("description") + " ×" + JsFormat.str(line.quantity()) + " cancelled after kitchen: "
                + reason;
        // Post-parity (ADR-S072): one line's components post together (a recipe is all or nothing).
        runLine(() -> {
            for (Object[] c : moves) {
                StockMove mv = StockMove.of((String) c[0], location, (BigDecimal) c[1]);
                mv.uomId = (String) c[2];
                mv.variantId = (String) c[3];
                mv.moveType = "waste";
                mv.sourceType = "pos_kitchen_waste";
                mv.sourceId = sourceId;
                mv.reference = "Kitchen waste " + orderNumber;
                mv.notes = notes;
                mv.approvedById = approvedById;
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
        Line line = new Line(payload.get("orderItemId").asString(), payload.path("quantity").asDouble(),
                payload.get("unitsGone").asDouble());
        Map<String, Object> order = SqlRows.one(jdbc.sql("SELECT \"orderNumber\", \"cashSessionId\" FROM \"Order\""
                + " WHERE id = ? AND \"organizationId\" = ?").params(orderId, organizationId));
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
            for (Map<String, Object> r : jdbc.sql("SELECT \"productId\", quantity, \"uomId\" FROM \"MenuProduct\""
                    + " WHERE \"menuItemId\" = ? AND \"organizationId\" = ?").params(menuItemId, organizationId)
                    .query().listOfRows()) {
                components.add(new Object[] {r.get("productId"), Money.qtyMul(Money.qtyMul(r.get("quantity"), lineQty),
                        multiplier), r.get("uomId"), null});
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
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                log.error("[waste] failed to record the kitchen-waste exception for {}: {}", orderNumber, re.toString());
                return;
            }
            // Last resort: the row could not be written inside the void; write it in its own transaction once the void
            // commits, so the missing waste still shows on the Posting Monitor.
            log.error("[waste] kitchen-waste exception for {} deferred to after commit: {}", orderNumber, re.toString());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        lineTx.executeWithoutResult(st -> write.run());
                    } catch (RuntimeException again) {
                        log.error("[waste] kitchen-waste exception for {} NOT recorded: {}", orderNumber,
                                again.toString());
                    }
                }
            });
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
