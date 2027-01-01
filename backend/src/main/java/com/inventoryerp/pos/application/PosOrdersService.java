package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.num;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.core.domain.Product;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.PreparedLine;
import com.inventoryerp.invoicing.application.DocumentBuilderService.Totals;
import com.inventoryerp.invoicing.domain.Invoice;
import com.inventoryerp.core.application.ProductLifecycleGuard;
import com.inventoryerp.core.application.ProductVariantService;
import com.inventoryerp.core.application.TaxService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.ReadMemo;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.workflow.MilestoneService;
import com.inventoryerp.kernel.workflow.WorkflowService;
import com.inventoryerp.pos.application.PosLines.Mod;
import com.inventoryerp.pos.application.PosLines.Resolved;
import com.inventoryerp.pos.domain.MenuItem;
import com.inventoryerp.pos.domain.Order;
import com.inventoryerp.pos.domain.OrderItem;
import com.inventoryerp.pos.domain.OrderItemModifier;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The operational Order aggregate (port of {@code order/pos-orders.service.ts}): draft/open lifecycle, item editing
 * with the F10 signature diff, per-item kitchen flow, table/waiter assignment. No GL / stock / cash effect.
 * Inputs are JS-shaped maps ({@code OrderLineDto} etc.) produced by the controllers.
 */
@Service
public class PosOrdersService {

    private static final Logger log = LoggerFactory.getLogger(PosOrdersService.class);
    /** Tolerance of a void quantity against the line (was {@code 0.000001} on doubles). */
    private static final BigDecimal QTY_EPSILON = new BigDecimal("0.000001");
    private static final BigDecimal PRICE_EPSILON = new BigDecimal("0.000001");

    private final PosDb db;
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final EventBus events;
    private final SequenceService sequence;
    private final DocumentBuilderService builder;
    private final PosVariantService variants;
    private final PosAccompanimentService accompaniments;
    private final PosModifiersService modifiers;
    private final KitchenStationResolver stations;
    private final org.springframework.beans.factory.ObjectProvider<PosSettingsService> settings;
    private final PosKdsService kds;
    private final PosOverridesService overrides;
    private final PosReceiptsService receipts;
    private final WorkflowService workflows;
    private final MilestoneService milestones;
    private final PricingPolicy pricing;
    private final OrderMutationPolicy mutationPolicy;
    private final KitchenWaste kitchenWaste;
    private final OrderStockReversalService orderStock;
    private final TransactionTemplate tx;
    private final Map<String, String> actorNameCache = new ConcurrentHashMap<>();

    private final org.springframework.beans.factory.ObjectProvider<ProductLifecycleGuard> lifecycleGuard;

    private final TaxService taxes;

    public PosOrdersService(PosDb db, AuditService audit, EventBus events, SequenceService sequence,
            DocumentBuilderService builder, PosVariantService variants, PosAccompanimentService accompaniments,
            PosModifiersService modifiers, PosKdsService kds, PosOverridesService overrides, PosReceiptsService receipts,
            WorkflowService workflows, MilestoneService milestones, PricingPolicy pricing,
            OrderMutationPolicy mutationPolicy, KitchenWaste kitchenWaste, OrderStockReversalService orderStock,
            PlatformTransactionManager txm,
            org.springframework.beans.factory.ObjectProvider<ProductLifecycleGuard> lifecycleGuard,
            KitchenStationResolver stations,
            org.springframework.beans.factory.ObjectProvider<PosSettingsService> settings, TaxService taxes) {
        this.taxes = taxes;
        this.settings = settings;
        this.stations = stations;
        this.lifecycleGuard = lifecycleGuard;
        this.db = db;
        this.jdbc = db.jdbc();
        this.audit = audit;
        this.events = events;
        this.sequence = sequence;
        this.builder = builder;
        this.variants = variants;
        this.accompaniments = accompaniments;
        this.modifiers = modifiers;
        this.kds = kds;
        this.overrides = overrides;
        this.receipts = receipts;
        this.workflows = workflows;
        this.milestones = milestones;
        this.pricing = pricing;
        this.mutationPolicy = mutationPolicy;
        this.kitchenWaste = kitchenWaste;
        this.orderStock = orderStock;
        this.tx = new TransactionTemplate(txm);
    }

    // ─── quote ───

    /** Price a cart without saving it; {@code authority} says what the discount rules make of it. */
    public Map<String, Object> quote(Map<String, Object> input) {
        List<Map<String, Object>> lines = maps(input.get("lines"));
        validateLines(lines, false);
        String partnerId = (String) input.get("partnerId");
        String list = tillLists.chosen(input);
        List<Resolved> resolved = resolveLines(lines, partnerId, list);
        List<DocumentBuilderService.LineInput> inputs =
                PosLines.lineInputs(PricingPolicy.discountedLines(preparedInputs(resolved), input));
        Totals itemTotals = builder.prepareLines(inputs);
        PosServiceCharge.Charge charge = serviceCharge.preview(inputs, itemTotals, cartOrderType(input));
        Totals charged = charge == null ? itemTotals : charge.totals();
        // R-series: the bill total in whole currency units (+ the cash-rounding view the tender screen needs).
        Totals totals = rounding.apply(PosServiceCharge.chargedInputs(inputs, charge), charged,
                PosRounding.Paid.NO_CASH, false).totals();
        PricingPolicy.Verdict authority = pricing.evaluate(pricingLines(resolved), input);
        List<Map<String, Object>> base = new ArrayList<>();
        resolved.forEach(r -> base.add(r.toMap()));
        Map<String, Object> rules = authority.toMap();
        PosBelowCost.mark(rules, belowCost.find(PosBelowCost.cart(resolved), itemTotals.prepared(),
                PosBelowCost.Bill.of(input)));
        Map<String, Object> out = Obj.of("baseLines", base, "pricingVersion", 1, "subtotal", PosSql.js(totals.subtotal()),
                "discountTotal", PosSql.js(totals.discountTotal()), "taxAmount", PosSql.js(totals.taxAmount()),
                "total", PosSql.js(totals.total()), "lines", itemTotals.prepared(), "authority", rules);
        if (charge != null) {
            out.put("serviceCharge", charge.toMap()); // ADR-S099: additive, only when a charge applies
        }
        out.put("rounding", rounding.quoteView(charged.total()));
        if (tillLists.active()) {
            out.put("priceList", tillLists.view(list, partnerId)); // ADR-S113: additive, where tills use price lists
        }
        return out;
    }

    /** Resolved lines + their totals, for the checkout / tab paths (quote without serialization). */
    /**
     * {@code total}: the bill total for this payment (R-series: rounded to the currency, and to the cash increment when
     * the payment has cash); {@code plainTotal}: the same bill without cash rounding (what a quote showed);
     * {@code prepared}: the lines priced and discounted, in the order of {@code baseLines}.
     */
    public record Quote(List<Resolved> baseLines, List<PreparedLine> prepared, double total, double plainTotal) {

        /** True when {@code expected} matches the bill with or without cash rounding. */
        public boolean matches(double expected) {
            return Math.abs(total - expected) <= 0.000001 || Math.abs(plainTotal - expected) <= 0.000001;
        }
    }

    public Quote quoteRaw(Map<String, Object> input) {
        List<Map<String, Object>> lines = maps(input.get("lines"));
        validateLines(lines, false);
        List<Resolved> resolved = resolveLines(lines, (String) input.get("partnerId"), tillLists.chosen(input));
        List<DocumentBuilderService.LineInput> inputs =
                PosLines.lineInputs(PricingPolicy.discountedLines(preparedInputs(resolved), input));
        Totals itemTotals = builder.prepareLines(inputs);
        PosServiceCharge.Charge charge = serviceCharge.preview(inputs, itemTotals, cartOrderType(input));
        BigDecimal charged = (charge == null ? itemTotals : charge.totals()).total();
        return new Quote(resolved, itemTotals.prepared(),
                rounding.target(charged, rounding.paid(input)).doubleValue(),
                rounding.target(charged, PosRounding.Paid.NO_CASH).doubleValue());
    }

    /** The order type a cart is sold as: the stated one, else dine-in at a table, else takeaway (as checkout). */
    static Object cartOrderType(Map<String, Object> input) {
        return input.get("orderType") != null ? input.get("orderType")
                : PosSql.truthy(input.get("tableId")) ? "dine_in" : "takeaway";
    }

    private PosServiceCharge serviceCharge;

    /** ADR-S099. */
    @org.springframework.beans.factory.annotation.Autowired
    void setServiceCharge(PosServiceCharge serviceCharge) {
        this.serviceCharge = serviceCharge;
    }

    private PosBelowCost belowCost;

    /** R-series: lines sold for less than they cost or should earn (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setBelowCost(PosBelowCost belowCost) {
        this.belowCost = belowCost;
    }

    private PosRounding rounding;
    private com.inventoryerp.core.application.PriceListService priceLists;

    /** R-series: customer pricelists at the till (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setPriceLists(com.inventoryerp.core.application.PriceListService priceLists) {
        this.priceLists = priceLists;
    }

    private com.inventoryerp.kernel.health.JobMetrics jobMetrics;

    @org.springframework.beans.factory.annotation.Autowired
    void setJobMetrics(com.inventoryerp.kernel.health.JobMetrics jobMetrics) {
        this.jobMetrics = jobMetrics;
    }

    /** R-series: the bill's rounding line (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setRounding(PosRounding rounding) {
        this.rounding = rounding;
    }

    private PosPriceLists tillLists;

    /** ADR-S113: the price list chosen for a sale (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setTillLists(PosPriceLists tillLists) {
        this.tillLists = tillLists;
    }

    /** What the prices of a saved order go by: its customer and the price list chosen for it, and the till it is at. */
    private record PriceBasis(String partnerId, String pricelistId, String cashSessionId, String branchId) {}

    private PriceBasis priceBasis(String orderId) {
        Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT \"partnerId\", \"pricelistId\", \"cashSessionId\","
                + " \"branchId\" FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?").params(orderId, org()));
        return o == null ? new PriceBasis(null, null, null, null) : new PriceBasis((String) o.get("partnerId"),
                (String) o.get("pricelistId"), (String) o.get("cashSessionId"), (String) o.get("branchId"));
    }

    /**
     * Lines are priced before their order is locked. Refused when another till changed the customer or the price list
     * they were priced for in the meantime: they would be saved with prices of the one before.
     */
    private static void assertPricedFor(PriceBasis basis, Map<String, Object> locked) {
        if (!Objects.equals(basis.partnerId(), locked.get("partnerId"))
                || !Objects.equals(basis.pricelistId(), locked.get("pricelistId"))) {
            throw ApiException.conflict("Order was modified by someone else. Reload and retry.");
        }
    }

    /**
     * ADR-S113: before a saved order is billed to {@code partnerId}, its prices are checked against today's. With a
     * chosen price list they must be the same, and the list must still be one for the till it is paid at (the shift
     * {@code cashSessionId}, where the order names none). Without one, only an order priced for another customer is
     * checked: nobody gets the prices of somebody else's list. An order that costs this customer no less than it should
     * is billed as it was saved, as always.
     */
    void assertPricesStand(Map<String, Object> order, List<Map<String, Object>> items, String partnerId,
            Object cashSessionId) {
        if (!pricesStand(order, items, partnerId, cashSessionId)) {
            throw ApiException.badRequest(PRICE_CHANGED);
        }
    }

    private boolean pricesStand(Map<String, Object> order, List<Map<String, Object>> items, String partnerId,
            Object cashSessionId) {
        boolean chosen = order.get("pricelistId") != null;
        if (!chosen) {
            if (Objects.equals(partnerId, order.get("partnerId")) || !tillLists.active()
                    || tillLists.namedCustomer((String) order.get("partnerId")) == null) {
                return true;
            }
        }
        Object shift = order.get("cashSessionId") != null ? order.get("cashSessionId") : cashSessionId;
        String list = tillLists.chosen(order.get("pricelistId"), (String) shift, (String) order.get("branchId"));
        List<Resolved> saved = new ArrayList<>();
        List<Map<String, Object>> cart = new ArrayList<>();
        for (Map<String, Object> it : items) {
            if (Boolean.TRUE.equals(it.get("cancelled"))) {
                continue;
            }
            saved.add(PosLines.itemToResolved(it));
            Map<String, Object> line = new LinkedHashMap<>(it);
            // A price somebody typed that is not the list's own: a manager approves it. One that was the list's own
            // price is no exception, and is judged like the list's.
            if (it.get("originalUnitPrice") != null) {
                line.put("overridePrice", typedPrice(it));
            }
            cart.add(line);
        }
        List<PreparedLine> was = beforeDiscounts(saved);
        List<PreparedLine> now = beforeDiscounts(resolveLines(cart, partnerId, list));
        for (int i = 0; i < was.size(); i++) {
            BigDecimal more = now.get(i).total().subtract(was.get(i).total());
            if ((chosen ? more.abs() : more).compareTo(PRICE_EPSILON) > 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * ADR-S113: items moved from one open order to another keep the prices they have. Refused when the other order is
     * priced with another list, or when its customer would pay more for them: nobody gets the prices of somebody else.
     * {@code items}: the lines of {@code source} that move, whole. An order with a chosen list is checked again when it
     * is paid, so what moves to it needs no check here.
     */
    void assertMayMove(Map<String, Object> source, List<Map<String, Object>> items, Map<String, Object> target) {
        tillLists.assertSameList(source, target);
        if (target.get("pricelistId") != null) {
            return;
        }
        Map<String, Object> priced = new LinkedHashMap<>(source);
        priced.put("pricelistId", null); // the other order has no chosen list: these are its automatic prices
        if (!pricesStand(priced, items, (String) target.get("partnerId"), null)) {
            throw ApiException.conflict("These items have prices of another customer. Choose the same customer for both"
                    + " orders first.");
        }
    }

    /** The refusal of a payment for prices that are not today's; the till shows the new ones and asks again. */
    static final String PRICE_CHANGED = "The price has changed. Review the refreshed quote before taking payment.";

    /** What lines come to with their tax, without their discounts. */
    private List<PreparedLine> beforeDiscounts(List<Resolved> lines) {
        List<Map<String, Object>> inputs = preparedInputs(lines);
        inputs.forEach(l -> {
            l.put("discountPercent", 0);
            l.put("discountType", null);
            l.put("discountAmount", null);
        });
        return prepare(inputs).prepared();
    }

    static List<Map<String, Object>> pricingLines(List<Resolved> resolved) {
        List<Map<String, Object>> out = new ArrayList<>();
        resolved.forEach(r -> out.add(r.pricing()));
        return out;
    }

    private static List<Map<String, Object>> preparedInputs(List<Resolved> resolved) {
        List<Map<String, Object>> out = new ArrayList<>();
        resolved.forEach(r -> out.add(r.preparedInput()));
        return out;
    }

    private Totals prepare(List<Map<String, Object>> inputs) {
        return builder.prepareLines(PosLines.lineInputs(inputs));
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> maps(Object v) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : PosSql.list(v)) {
            out.add((Map<String, Object>) o);
        }
        return out;
    }

    // ─── queries ───

    private List<Map<String, Object>> itemsWithModifiers(String orderId) {
        List<Map<String, Object>> items = db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false"
                + " ORDER BY \"lineNumber\" ASC", orderId);
        PosModifiers.attach(jdbc, items, OrderItemModifier.class, "OrderItemModifier", "orderItemId");
        return items;
    }

    /** Order with live items (+ modifiers) and its invoice. */
    public Map<String, Object> getOrder(String orderId) {
        Map<String, Object> order = db.first(Order.class, "id = ? AND \"organizationId\" = ?", orderId, org());
        if (order == null) {
            throw ApiException.notFound("Order not found");
        }
        order.put("items", itemsWithModifiers(orderId));
        order.put("invoice", order.get("invoiceId") == null ? null
                : db.first(Invoice.class, "id = ?", order.get("invoiceId")));
        return order;
    }

    public List<Map<String, Object>> getMilestones(String orderId) {
        getOrder(orderId);
        return milestones.forEntity("order", orderId);
    }

    /** The current open (un-billed) order on a table, or {@code null}. */
    public Map<String, Object> getOpenOrderForTable(String tableId) {
        Map<String, Object> order = db.first(Order.class, "\"organizationId\" = ? AND \"tableId\" = ? AND status::text IN "
                + TableStatus.HELD_SQL + " AND \"invoiceId\" IS NULL ORDER BY \"openedAt\" DESC", org(), tableId);
        if (order != null) {
            order.put("items", itemsWithModifiers((String) order.get("id")));
        }
        return order;
    }

    public List<Map<String, Object>> list(String status, String tableId, String cashSessionId) {
        StringBuilder where = new StringBuilder("\"organizationId\" = ?");
        List<Object> params = new ArrayList<>(List.of(org()));
        if (status != null && !status.isEmpty()) {
            where.append(" AND status = ?::\"OrderStatus\"");
            params.add(OrderStatusUtil.toCanonical(status));
        }
        if (tableId != null && !tableId.isEmpty()) {
            where.append(" AND \"tableId\" = ?");
            params.add(tableId);
        }
        if (cashSessionId != null && !cashSessionId.isEmpty()) {
            where.append(" AND \"cashSessionId\" = ?");
            params.add(cashSessionId);
        }
        List<Map<String, Object>> rows = SqlRows.list(Order.class, jdbc.sql("SELECT * FROM \"Order\" WHERE " + where
                + " ORDER BY \"openedAt\" DESC LIMIT 200").params(params));
        for (Map<String, Object> o : rows) {
            o.put("items", db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false ORDER BY \"lineNumber\" ASC",
                    o.get("id")));
        }
        return rows;
    }

    /** Live open-orders feed ({@code { count, rows }}). */
    public Map<String, Object> listOpenOrders(String orderType, String cashSessionId, String branchId, String search) {
        String orgId = org();
        StringBuilder where = new StringBuilder("o.\"organizationId\" = ? AND " + TableStatus.HELD_ORDER_WHERE);
        List<Object> params = new ArrayList<>(List.of(orgId));
        if (orderType != null && !orderType.isEmpty()) {
            where.append(" AND o.\"orderType\" = ?::\"OrderType\"");
            params.add(orderType);
        }
        if (cashSessionId != null && !cashSessionId.isEmpty()) {
            where.append(" AND o.\"cashSessionId\" = ?");
            params.add(cashSessionId);
        }
        if (branchId != null && !branchId.isEmpty()) {
            where.append(" AND o.\"branchId\" = ?");
            params.add(branchId);
        }
        if (search != null && !search.isEmpty()) {
            where.append(" AND o.\"orderNumber\" ILIKE ?");
            params.add(PosSql.contains(search));
        }
        List<Map<String, Object>> orders = SqlRows.list(Order.class, jdbc.sql("SELECT o.* FROM \"Order\" o WHERE " + where
                + " ORDER BY o.\"openedAt\" DESC LIMIT 200").params(params));
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> tableNames = new HashMap<>();
        Map<String, String> waiterNames = new HashMap<>();
        Map<String, String> partnerNames = new HashMap<>();
        Map<String, String> registerNames = new HashMap<>();
        Map<String, String> listNames = new HashMap<>();
        for (Map<String, Object> o : orders) {
            String tid = (String) o.get("tableId");
            String wid = (String) o.get("waiterId");
            String pid = (String) o.get("partnerId");
            String sid = (String) o.get("cashSessionId");
            String lid = (String) o.get("pricelistId");
            if (lid != null && !listNames.containsKey(lid)) {
                listNames.put(lid, tillLists.name(lid));
            }
            if (sid != null && !registerNames.containsKey(sid)) {
                registerNames.put(sid, jdbc.sql("SELECT r.name FROM \"CashSession\" s JOIN \"CashRegister\" r ON r.id ="
                        + " s.\"cashRegisterId\" WHERE s.id = ? AND s.\"organizationId\" = ?").params(sid, orgId)
                        .query(String.class).optional().orElse(null));
            }
            if (tid != null && !tableNames.containsKey(tid)) {
                tableNames.put(tid, jdbc.sql("SELECT name FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(tid, orgId).query(String.class).optional().orElse(null));
            }
            if (wid != null && !waiterNames.containsKey(wid)) {
                Map<String, Object> u = SqlRows.one(jdbc.sql("SELECT \"firstName\", \"lastName\" FROM \"User\" WHERE id = ?"
                        + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(wid, orgId));
                waiterNames.put(wid, u == null ? null : u.get("firstName")
                        + (PosSql.truthy(u.get("lastName")) ? " " + u.get("lastName") : ""));
            }
            if (pid != null && !partnerNames.containsKey(pid)) {
                partnerNames.put(pid, jdbc.sql("SELECT name FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL").params(pid, orgId).query(String.class).optional().orElse(null));
            }
            Map<String, Object> r = Obj.of("id", o.get("id"), "orderNumber", o.get("orderNumber"),
                    "orderType", o.get("orderType"), "status", o.get("status"),
                    "legacyStatus", OrderStatusUtil.toLegacy((String) o.get("status")),
                    "openedAt", o.get("openedAt") != null ? o.get("openedAt") : o.get("createdAt"), "tableId", tid,
                    "tableName", tid == null ? null : tableNames.get(tid), "waiterId", wid,
                    "waiterName", wid == null ? null : waiterNames.get(wid), "partnerId", pid,
                    "customerName", pid == null ? null : partnerNames.get(pid), "guestCount", o.get("guestCount"),
                    "totalAmount", PosSql.js(o.get("totalAmount")),
                    // additive: a sale is paid at the till whose shift it was parked in
                    "cashSessionId", sid, "registerName", sid == null ? null : registerNames.get(sid),
                    // additive (ADR-S113): the price list chosen for the sale; null = none, priced as always
                    "pricelistId", lid, "pricelistName", lid == null ? null : listNames.get(lid));
            rows.add(r);
        }
        return Obj.of("count", rows.size(), "rows", rows);
    }

    // ─── lifecycle ───

    private String opKey() {
        BusinessOutcome.Operation op = BusinessOutcome.current();
        return op == null ? null : op.key();
    }

    /** Create a new order (number assigned immediately; items optional). */
    public Map<String, Object> createOrder(Map<String, Object> dto) {
        String orgId = org();
        String partnerId = PosSql.truthy(dto.get("partnerId")) ? (String) dto.get("partnerId") : ensureWalkInCustomer(orgId);
        boolean bypassRequired = PosSql.truthy(dto.get("overrideById")) && assertOverride((String) dto.get("overrideById"));
        List<Map<String, Object>> lines = maps(dto.get("lines"));
        if (!lines.isEmpty()) {
            validateLines(lines, bypassRequired);
        }
        String list = tillLists.chosen(dto);
        List<Resolved> resolved = lines.isEmpty() ? List.of()
                : resolveLines(lines, (String) dto.get("partnerId"), list);
        requireSellableAtTill(resolved, null);
        String orderType = dto.get("orderType") == null ? "dine_in" : dto.get("orderType").toString();
        String tableId = (String) dto.get("tableId");
        return tx.execute(st -> {
            String table = tableId;
            Object notes = dto.get("notes");
            if ("dine_in".equals(orderType) && PosSql.truthy(tableId)) {
                jdbc.sql("SELECT id FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(tableId, orgId).query().listOfRows();
                Map<String, Object> held = SqlRows.one(jdbc.sql("SELECT id, \"orderNumber\" FROM \"Order\" WHERE"
                        + " \"organizationId\" = ? AND \"tableId\" = ? AND \"orderType\" = 'dine_in' AND \"invoiceId\" IS NULL"
                        + " AND status::text IN " + TableStatus.HELD_SQL + " LIMIT 1").params(orgId, tableId));
                if (held != null) {
                    if (!com.inventoryerp.kernel.common.OfflineReplay.active()) {
                        throw ApiException.conflict("Table already has an open order (" + held.get("orderNumber") + ")");
                    }
                    // A1 (H2): an offline till already sold this and took the money. Keep the sale off the table the
                    // web holds instead of refusing it (a refused paid sale blocks the shift close).
                    String note = "Offline sale for a table held by order " + held.get("orderNumber")
                            + "; recorded without the table";
                    notes = PosSql.truthy(notes) ? notes + " | " + note : note;
                    table = null;
                }
            }
            Object cashSessionId = dto.get("cashSessionId");
            if (PosSql.truthy(cashSessionId)) {
                jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(cashSessionId, orgId).query().listOfRows();
                String status = jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(cashSessionId, orgId).query(String.class).optional().orElse(null);
                if (!"open".equals(status)) {
                    throw ApiException.badRequest("Select an open register session before creating an order");
                }
            }
            String orderNumber = nextOrderNumber();
            Map<String, Object> order = db.insert(Order.class, Obj.of("organizationId", orgId, "orderNumber", orderNumber,
                    "clientOperationKey", opKey(), "orderType", orderType, "status", "confirmed", "tableId", table,
                    "partnerId", partnerId, "pricelistId", list,
                    "waiterId", dto.get("waiterId") != null ? dto.get("waiterId") : user(),
                    "branchId", dto.get("branchId"), "cashSessionId", cashSessionId, "guestCount", intOrNull(dto.get("guestCount")),
                    "notes", notes, "createdBy", user()));
            String id = (String) order.get("id");
            if (!resolved.isEmpty()) {
                writeItems(id, resolved, false, false, dto);
            }
            TableStatus.recompute(jdbc, orgId, table);
            Map<String, Object> fresh = reload(id);
            BusinessOutcome.record(jdbc, Obj.of("orderId", id, "orderNumber", orderNumber), false);
            events.publishOnCommit(DomainEvents.POS_ORDER_CREATED, Obj.of("organizationId", orgId, "orderId", id,
                    "orderNumber", orderNumber, "tableId", table));
            audit.recordInTx(AuditInput.of("Order", id, "create", null, Obj.of("orderNumber", orderNumber,
                    "tableId", table, "lineCount", resolved.size())));
            return fresh;
        });
    }

    private static Integer intOrNull(Object v) {
        return v == null ? null : (int) num(v);
    }

    /**
     * Create an order from already-priced lines (split bills); joins the caller's transaction when there is one.
     * {@code pricelistId}: the price list chosen for the order the lines come from, which made their prices.
     */
    public Map<String, Object> createOrderFromResolved(String orderType, String tableId, String sourceDocumentType,
            String partnerIdIn, String pricelistId, String cashSessionId, String branchId, Integer guestCount,
            List<Resolved> resolved) {
        String orgId = org();
        String partnerId = partnerIdIn != null ? partnerIdIn : ensureWalkInCustomer(orgId);
        return tx.execute(st -> {
            String orderNumber = nextOrderNumber();
            Map<String, Object> order = db.insert(Order.class, Obj.of("organizationId", orgId, "orderNumber", orderNumber,
                    "orderType", orderType == null ? "dine_in" : orderType, "status", "confirmed", "tableId", tableId,
                    "sourceDocumentType", sourceDocumentType, "partnerId", partnerId, "pricelistId", pricelistId,
                    "waiterId", user(),
                    "branchId", branchId, "cashSessionId", cashSessionId, "guestCount", guestCount, "createdBy", user()));
            String id = (String) order.get("id");
            if (!resolved.isEmpty()) {
                writeItems(id, resolved, false, false, Map.of());
            }
            TableStatus.recompute(jdbc, orgId, tableId);
            Map<String, Object> fresh = reload(id);
            events.publishOnCommit(DomainEvents.POS_ORDER_CREATED, Obj.of("organizationId", orgId, "orderId", id,
                    "orderNumber", orderNumber, "tableId", tableId));
            return fresh;
        });
    }

    /**
     * Auto-save: replace the order's item set with exactly these lines, priced for the customer this save leaves on the
     * order. An explicit {@code "partnerId": null} makes it a walk-in sale again (left out = customer unchanged). The
     * chosen price list goes the same way (ADR-S113): {@code "pricelistId": null} prices the sale as always again.
     */
    public Map<String, Object> saveItems(String orderId, Map<String, Object> dto) {
        String orgId = org();
        boolean bypassRequired = PosSql.truthy(dto.get("overrideById")) && assertOverride((String) dto.get("overrideById"));
        List<Map<String, Object>> lines = maps(dto.get("lines"));
        if (!lines.isEmpty()) {
            validateLines(lines, bypassRequired);
        }
        // A customer chosen after the goods were scanned brings their own prices: priced for the customer the order had
        // before, the saved bill differed from the quote on the screen and the payment was refused.
        String newPartner = PosSql.truthy(dto.get("partnerId")) ? (String) dto.get("partnerId")
                : dto.containsKey("partnerId") && dto.get("partnerId") == null ? ensureWalkInCustomer(orgId) : null;
        PriceBasis basis = priceBasis(orderId);
        boolean listNamed = dto.containsKey("pricelistId");
        Object asked = listNamed ? dto.get("pricelistId") : lines.isEmpty() ? null : basis.pricelistId();
        String list = tillLists.chosen(asked, basis.cashSessionId(), basis.branchId());
        List<Resolved> resolved = lines.isEmpty() ? List.of()
                : resolveLines(lines, newPartner != null ? newPartner : basis.partnerId(), list);
        Map<String, Object> saved = tx.execute(st -> {
            Map<String, Object> order = lockOrder(orderId);
            assertEditable(order);
            assertNoSplitInProgress(orderId);
            assertVersion(order, dto.get("expectedVersion"));
            assertPricedFor(basis, order);
            requireSellableAtTill(resolved, orderId);
            approveRemovedItems(orderId, resolved, dto);
            writeItems(orderId, resolved, true, false, dto);
            Object guestCount = dto.get("guestCount");
            boolean otherList = listNamed && !Objects.equals(list, order.get("pricelistId"));
            if (guestCount != null || newPartner != null || otherList) {
                Map<String, Object> data = new LinkedHashMap<>();
                if (guestCount != null) {
                    data.put("guestCount", intOrNull(guestCount));
                }
                if (newPartner != null) {
                    data.put("partnerId", newPartner);
                }
                if (otherList) {
                    data.put("pricelistId", list);
                }
                db.update(Order.class, data, "id = ? AND \"organizationId\" = ?", orderId, orgId);
            }
            if (otherList) {
                audit.recordInTx(AuditInput.of("Order", orderId, "update", null, Obj.of("kind", "price_list_chosen",
                        "from", order.get("pricelistId"), "to", list)));
            }
            TableStatus.recompute(jdbc, orgId, (String) order.get("tableId"));
            Map<String, Object> fresh = reload(orderId);
            events.publishOnCommit(DomainEvents.POS_ORDER_UPDATED, Obj.of("organizationId", orgId, "orderId", orderId,
                    "version", fresh.get("version")));
            return fresh;
        });
        autoSendRoutedLines(orderId);
        return saved;
    }

    private RemovalApproval removals;

    /** Setter: keeps the constructor unchanged. */
    @org.springframework.beans.factory.annotation.Autowired
    void setRemovals(RemovalApproval removals) {
        this.removals = removals;
    }

    /** Retail setting {@code removalsRequireApproval}: a save that leaves items out names the manager who agreed to it. */
    private void approveRemovedItems(String orderId, List<Resolved> resolved, Map<String, Object> dto) {
        if (!removals.needed()) {
            return;
        }
        List<Map<String, Object>> gone = RemovalApproval.gone(db.list(OrderItem.class,
                "\"orderId\" = ? AND cancelled = false ORDER BY \"lineNumber\" ASC", orderId), resolved);
        if (gone.isEmpty()) {
            return;
        }
        String approver = PosSql.str(dto, "removalApprovedById");
        removals.require(approver, PosSql.str(dto, "removalPin"), "take items off this sale: "
                + String.join(", ", gone.stream().map(g -> String.valueOf(g.get("description"))).toList()));
        audit.recordInTx(AuditInput.of("Order", orderId, "update", null, Obj.of("kind", "items_removed", "items", gone,
                "approvedById", approver)));
    }

    /**
     * Give up a saved sale from the till: {@link #cancelOrder}, with a manager's approval when the company asks one for
     * removals and the sale still holds items. A sale that was charged another way is cancelled without this question.
     */
    public Map<String, Object> discardOrder(String orderId, String reason, String overrideById, String overridePin) {
        return tx.execute(st -> {
            Map<String, Object> order = lockOrder(orderId);
            boolean open = order.get("invoiceId") == null && !"cancelled".equals(order.get("status"))
                    && !"closed".equals(order.get("status"));
            if (open && removals.needed() && !db.list(OrderItem.class, "\"orderId\" = ? AND cancelled = false", orderId)
                    .isEmpty()) {
                removals.require(overrideById, overridePin, "give up this sale");
            }
            return cancelOrder(orderId, reason, null, overrideById, overridePin);
        });
    }

    /**
     * Best-effort auto-send of lines pinned to a prep station. ADR-S098: skipped when the capability
     * {@code autoFireOnSave} is off (restaurant default — the waiter sends each course); with {@code courses} on, only
     * the order's first (lowest) course and lines without a course go automatically.
     */
    public Map<String, Object> autoSendRoutedLines(String orderId) {
        try {
            Map<String, Boolean> caps = settings.getObject().capabilities();
            if (!Boolean.TRUE.equals(caps.get("autoFireOnSave"))) {
                return null;
            }
            // #111: the order's first course is its lowest course number (an order may start at course 2).
            Double first = Boolean.TRUE.equals(caps.get("courses")) ? jdbc.sql("SELECT min(course)::float8 FROM"
                    + " \"OrderItem\" WHERE \"orderId\" = ? AND \"organizationId\" = ? AND quantity > 0").params(orderId, org())
                    .query(Double.class).optional().orElse(null) : null;
            return fireKitchen(orderId, null, true, first);
        } catch (RuntimeException e) {
            log.warn("auto-send to KDS failed for order {}: {}", orderId, e.getMessage());
            return null;
        }
    }

    /** Append a round of items. */
    public Map<String, Object> addItems(String orderId, Map<String, Object> dto) {
        String orgId = org();
        boolean bypassRequired = PosSql.truthy(dto.get("overrideById")) && assertOverride((String) dto.get("overrideById"));
        List<Map<String, Object>> lines = maps(dto.get("lines"));
        validateLines(lines, bypassRequired);
        PriceBasis basis = priceBasis(orderId);
        List<Resolved> resolved = resolveLines(lines, basis.partnerId(),
                tillLists.chosen(basis.pricelistId(), basis.cashSessionId(), basis.branchId()));
        Map<String, Object> result = tx.execute(st -> {
            Map<String, Object> order = lockOrder(orderId);
            assertEditable(order);
            assertNoSplitInProgress(orderId);
            assertPricedFor(basis, order);
            requireSellableAtTill(resolved, orderId);
            Map<String, Object> opts = new LinkedHashMap<>();
            if (dto.containsKey("transactionDiscountPercent")) {
                opts.put("transactionDiscountPercent", dto.get("transactionDiscountPercent"));
            }
            writeItems(orderId, resolved, false, true, opts);
            if (dto.get("guestCount") != null) {
                db.update(Order.class, Obj.of("guestCount", intOrNull(dto.get("guestCount"))),
                        "id = ? AND \"organizationId\" = ?", orderId, orgId);
            }
            TableStatus.recompute(jdbc, orgId, (String) order.get("tableId"));
            return reload(orderId);
        });
        events.publishOnCommit(DomainEvents.POS_ORDER_UPDATED, Obj.of("organizationId", orgId, "orderId", orderId,
                "version", result.get("version")));
        if (Boolean.TRUE.equals(dto.get("sendToKitchen"))) {
            try {
                fireKitchen(orderId, null, false);
            } catch (RuntimeException e) {
                log.warn("addItems fire-kitchen failed: {}", e.getMessage());
            }
        } else {
            autoSendRoutedLines(orderId);
        }
        return result;
    }

    /** Cancel the whole order (un-billed only; fired food needs void authority). */
    public Map<String, Object> cancelOrder(String orderId, String reason, Object expectedVersion, String overrideById,
            String overridePin) {
        String orgId = org();
        Map<String, Object> cancelled = tx.execute(st -> {
            Map<String, Object> order = lockOrder(orderId);
            if (order.get("invoiceId") != null) {
                throw ApiException.conflict("Order already billed — refund/void the invoice instead");
            }
            if ("cancelled".equals(order.get("status")) || "closed".equals(order.get("status"))) {
                return order;
            }
            assertNoSplitInProgress(orderId);
            if (expectedVersion != null) {
                assertVersion(order, expectedVersion);
            }
            List<OrderMutationPolicy.FiredLine> firedLost = mutationPolicy.assertOrderCancellationAllowed(jdbc, orderId,
                    reason, overrideById, overridePin);
            workflows.transition("order", orderId, "cancel", Obj.of("reason", reason), order);
            Map<String, Object> updated = db.update(Order.class, Obj.of("cancelReason", reason,
                    "version", PosDb.raw("version + 1")), "id = ? AND \"organizationId\" = ?", orderId, orgId);
            jdbc.sql("UPDATE \"PosTableOrder\" SET \"closedAt\" = " + NOW + ", \"updatedAt\" = " + NOW
                    + " WHERE \"orderId\" = ? AND \"closedAt\" IS NULL AND \"organizationId\" = ?").params(orderId, orgId).update();
            TableStatus.recompute(jdbc, orgId, (String) order.get("tableId"));
            events.publishOnCommit(DomainEvents.POS_ORDER_CANCELLED, Obj.of("organizationId", orgId, "orderId", orderId,
                    "reason", reason));
            List<Map<String, Object>> fired = new ArrayList<>();
            for (OrderMutationPolicy.FiredLine f : firedLost) {
                fired.add(Obj.of("description", f.description(), "quantity", PosSql.js(f.quantity()),
                        "firedQuantity", PosSql.js(f.kitchenPrintedQty())));
            }
            audit.recordInTx(AuditInput.of("Order", orderId, "cancel", null, Obj.of("reason", reason,
                    "approvedById", overrideById, "firedItems", fired)));
            // W1 / C2: fired food is wasted inside the cancel's transaction (savepoint per line), not after it.
            if (!firedLost.isEmpty()) {
                List<KitchenWaste.Line> lines = new ArrayList<>();
                for (OrderMutationPolicy.FiredLine f : firedLost) {
                    // The cancel takes the whole remaining line: units gone = voided before + what was left; the
                    // fired units still on the line (a partial void took unfired units first) are the waste.
                    Map<String, Object> q = SqlRows.one(jdbc.sql("SELECT coalesce(\"voidedQty\", 0) AS voided, quantity,"
                            + " coalesce(\"kitchenPrintedQty\", 0) AS fired FROM \"OrderItem\" WHERE id = ?"
                            + " AND \"organizationId\" = ?").params(f.id(), orgId));
                    BigDecimal quantity = PosSql.dec(q.get("quantity"));
                    lines.add(new KitchenWaste.Line(f.id(), quantity.min(PosSql.dec(q.get("fired"))),
                            PosSql.dec(q.get("voided")).add(quantity)));
                }
                kitchenWaste.record(orgId, orderId, lines, reason == null ? "Order cancelled" : reason, overrideById);
            }
            return updated;
        });
        return cancelled;
    }

    /** Void one line (whole or partial). The only way a fired item may leave an open order. */
    public Map<String, Object> voidItem(String orderId, String itemId, Map<String, Object> dto) {
        String orgId = org();
        String reason = dto.get("reason") == null ? null : dto.get("reason").toString().trim();
        if (reason == null || reason.isEmpty()) {
            throw ApiException.badRequest("A reason is required to void an item");
        }
        String overrideById = (String) dto.get("overrideById");
        Object[] outcome = tx.execute(st -> {
            Map<String, Object> order = lockOrder(orderId);
            assertEditable(order);
            // IIP R1 (P3-3): once no split bill is open (a partial settle, then the split cancelled), the units no
            // settled bill took may be voided; the settled ones never (checked below).
            boolean settledSplit = assertNoOpenSplit(orderId);
            Map<String, Object> row = db.first(OrderItem.class, "id = ? AND \"orderId\" = ? AND \"organizationId\" = ?",
                    itemId, orderId, orgId);
            if (row == null) {
                throw ApiException.notFound("Order item not found");
            }
            if (Boolean.TRUE.equals(row.get("cancelled"))) {
                throw ApiException.conflict("That item has already been voided");
            }
            // W1 (POS readiness audit): quantities as exact decimals (were doubles), same tolerance as before.
            BigDecimal current = PosSql.dec(row.get("quantity"));
            Object askedIn = dto.get("quantity");
            if (askedIn != null && !Double.isFinite(num(askedIn))) {
                throw ApiException.badRequest("Void quantity must be between 0 and " + JsFormat.str(current.doubleValue()));
            }
            BigDecimal asked = askedIn == null ? current : PosSql.dec(askedIn);
            if (current.signum() > 0 && (asked.signum() <= 0 || asked.compareTo(current.add(QTY_EPSILON)) > 0)) {
                throw ApiException.badRequest("Void quantity must be between 0 and " + JsFormat.str(current.doubleValue()));
            }
            if (settledSplit && asked.compareTo(current.subtract(settledSplitQty(itemId)).add(QTY_EPSILON)) > 0) {
                throw ApiException.badRequest(SPLIT_SETTLED_UNITS);
            }
            boolean whole = current.signum() <= 0 || asked.compareTo(current.subtract(QTY_EPSILON)) >= 0;
            BigDecimal firedQty = PosSql.dec(row.get("kitchenPrintedQty"));
            if (firedQty.signum() > 0) {
                if (!PosSql.truthy(overrideById)) {
                    throw ApiException.forbidden(
                            "This item was already sent to the kitchen — a manager approval and PIN are required to void it");
                }
                overrides.verifyOperationApproval(overrideById, (String) dto.get("overridePin"), "void");
            } else if (removals.needed()) {
                removals.require(overrideById, (String) dto.get("overridePin"), "take this item off the sale");
            }
            BigDecimal remaining = current.subtract(asked);
            BigDecimal voidedBefore = PosSql.dec(row.get("voidedQty"));
            if (whole) {
                // W1 review (deviation): voidedQty is the line's running total; Nest overwrote it with the remaining
                // quantity, so a whole void after a partial one under-reported the voided units (audit, waste, LP).
                db.update(OrderItem.class, Obj.of("cancelled", true, "cancelledAt", PosDb.raw(NOW), "cancelReason", reason,
                        "voidedBy", user(), "voidApprovedBy", overrideById, "voidedQty", voidedBefore.add(current)),
                        "id = ?", row.get("id"));
            } else {
                db.update(OrderItem.class, Obj.of("quantity", remaining,
                        "kitchenPrintedQty", row.get("kitchenPrintedQty") == null ? null : firedQty.min(remaining),
                        "kotPrintedQty", PosSql.dec(row.get("kotPrintedQty")).min(remaining),
                        "voidedQty", voidedBefore.add(asked), "cancelReason", reason,
                        "voidedBy", user(), "voidApprovedBy", overrideById), "id = ?", row.get("id"));
            }
            recomputeOrderTotals(orderId, Map.of());
            // R4: a line the order's job already issued gets the voided share back (original cost, lot, serial); the
            // fired part then goes to kitchen waste once, below.
            orderStock.onItemVoided(orderId, (String) row.get("id"), asked, current);
            // W1 / C2: the fired part is wasted in this transaction (each line under its own savepoint), so a crash can
            // no longer commit the void and lose the waste. Nest wasted after the void, un-awaited.
            // IIP P1-B (owner-approved deviation): a partial void takes the unfired units first (kitchenPrintedQty above
            // drops to min(fired, remaining)), so only the fired units it actually took are wasted:
            // max(0, asked − (current − fired)). Nest wasted min(asked, fired), i.e. units never cooked.
            BigDecimal firedTaken = whole ? current.min(firedQty)
                    : asked.subtract(current.subtract(firedQty)).max(BigDecimal.ZERO).min(firedQty);
            if (firedTaken.signum() > 0) {
                // Keyed by the line's units voided so far including this void (= the new voidedQty).
                BigDecimal unitsGone = voidedBefore.add(asked);
                kitchenWaste.record(orgId, orderId, List.of(new KitchenWaste.Line((String) row.get("id"), firedTaken,
                        unitsGone)), reason, overrideById);
            }
            if (settledSplit) {
                closeIfSplitBillsCoverTab(orderId);
            }
            TableStatus.recompute(jdbc, orgId, (String) order.get("tableId"));
            audit.recordInTx(AuditInput.of("OrderItem", (String) row.get("id"), "cancel", null, Obj.of("kind", "item_void",
                    "orderId", orderId, "orderNumber", order.get("orderNumber"), "description", row.get("description"),
                    "voidedQuantity", PosSql.js(asked), "remainingQuantity", whole ? 0 : PosSql.js(remaining),
                    "whole", whole, "reason", reason, "approvedById", overrideById, "hadBeenFired", firedQty.signum() > 0,
                    "firedQuantity", PosSql.js(firedQty), "unitPrice", PosSql.jsString(row.get("unitPrice")))));
            return new Object[] {row, asked, whole, firedQty};
        });
        @SuppressWarnings("unchecked")
        Map<String, Object> row = (Map<String, Object>) outcome[0];
        BigDecimal asked = (BigDecimal) outcome[1];
        boolean whole = (boolean) outcome[2];
        BigDecimal firedQty = (BigDecimal) outcome[3];
        if (firedQty.signum() > 0) {
            try {
                kds.cancelOrderItemTickets(orderId, (String) row.get("id"), whole ? null : asked.doubleValue(),
                        "Voided: " + reason);
            } catch (RuntimeException e) {
                log.warn("KDS cancel failed for voided item {}: {}", row.get("id"), e.getMessage());
            }
        }
        events.publishOnCommit(DomainEvents.POS_ORDER_ITEM_VOIDED, Obj.of("organizationId", orgId, "orderId", orderId,
                "orderItemId", row.get("id"), "description", row.get("description"), "quantity", PosSql.js(asked),
                "whole", whole, "reason", reason, "approvedById", overrideById));
        return getOrder(orderId);
    }

    /** Reopen a cancelled (un-billed) order. */
    public Map<String, Object> reopenOrder(String orderId) {
        String orgId = org();
        return tx.execute(st -> {
            // W1 (POS readiness audit): the one-open-tab rule holds for a reopen of a dine-in tab, as createOrder checks
            // it. Locks follow the other order changes (session, order, then the table that TableStatus updates), so a
            // reopen cannot deadlock against a void or a save on the same table.
            Map<String, Object> order = lockOrder(orderId);
            if (order.get("invoiceId") != null) {
                throw ApiException.conflict("Billed orders cannot be reopened");
            }
            if (!"cancelled".equals(order.get("status"))) {
                throw ApiException.badRequest("Only a cancelled order can be reopened");
            }
            String tableId = (String) order.get("tableId");
            if ("dine_in".equals(order.get("orderType")) && PosSql.truthy(tableId)) {
                jdbc.sql("SELECT id FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(tableId, orgId).query().listOfRows();
                Map<String, Object> held = SqlRows.one(jdbc.sql("SELECT id, \"orderNumber\" FROM \"Order\" WHERE"
                        + " \"organizationId\" = ? AND \"tableId\" = ? AND \"orderType\" = 'dine_in'"
                        + " AND \"invoiceId\" IS NULL AND id <> ? AND status::text IN " + TableStatus.HELD_SQL
                        + " LIMIT 1").params(orgId, tableId, orderId));
                if (held != null) {
                    throw ApiException.conflict("Table already has an open order (" + held.get("orderNumber") + ")");
                }
            }
            workflows.transition("order", orderId, "reopen", null, order);
            Map<String, Object> updated = db.update(Order.class, Obj.of("cancelledAt", null, "cancelReason", null,
                    "cancelledBy", null, "version", PosDb.raw("version + 1")), "id = ? AND \"organizationId\" = ?",
                    orderId, org());
            TableStatus.recompute(jdbc, org(), (String) order.get("tableId"));
            return updated;
        });
    }

    /** Move an open order to another table. */
    public Map<String, Object> moveTable(String orderId, String targetTableId) {
        String orgId = org();
        return tx.execute(st -> {
            Map<String, Object> order = lockOrder(orderId);
            assertEditable(order);
            assertNoSplitInProgress(orderId);
            String status = jdbc.sql("SELECT status::text FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(targetTableId, orgId).query(String.class).optional().orElse(null);
            if (status == null) {
                throw ApiException.notFound("Target table not found");
            }
            if ("out_of_service".equals(status)) {
                throw ApiException.conflict("Target table is out of service");
            }
            // Post-parity (owner-approved 2026-11-10): the same one-open-tab rule as opening an order, under the table
            // lock. Nest moved the order onto an occupied table, which then held two tabs and showed only the newest.
            if (!targetTableId.equals(order.get("tableId"))) {
                jdbc.sql("SELECT id FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(targetTableId, orgId).query().listOfRows();
                Map<String, Object> held = SqlRows.one(jdbc.sql("SELECT id, \"orderNumber\" FROM \"Order\" WHERE"
                        + " \"organizationId\" = ? AND \"tableId\" = ? AND \"invoiceId\" IS NULL AND id <> ?"
                        + " AND status::text IN " + TableStatus.HELD_SQL + " LIMIT 1").params(orgId, targetTableId, orderId));
                if (held != null) {
                    throw ApiException.conflict("Table already has an open order (" + held.get("orderNumber") + ")");
                }
            }
            String sourceTableId = (String) order.get("tableId");
            Map<String, Object> updated = db.update(Order.class, Obj.of("tableId", targetTableId,
                    "version", PosDb.raw("version + 1")), "id = ? AND \"organizationId\" = ?", orderId, orgId);
            TableStatus.recompute(jdbc, orgId, sourceTableId);
            TableStatus.recompute(jdbc, orgId, targetTableId);
            audit.recordInTx(AuditInput.of("Order", orderId, "transfer", null, Obj.of("from", sourceTableId,
                    "to", targetTableId)));
            return updated;
        });
    }

    /** Merge a source order's items into this one; the source is superseded. */
    public Map<String, Object> mergeOrders(String targetOrderId, String sourceOrderId) {
        if (targetOrderId.equals(sourceOrderId)) {
            throw ApiException.badRequest("Cannot merge an order into itself");
        }
        String orgId = org();
        return tx.execute(st -> {
            // W1 (POS readiness audit): lock both orders in id order, so opposite merges queue instead of deadlocking.
            boolean targetFirst = targetOrderId.compareTo(sourceOrderId) < 0;
            Map<String, Object> first = lockOrder(targetFirst ? targetOrderId : sourceOrderId);
            Map<String, Object> second = lockOrder(targetFirst ? sourceOrderId : targetOrderId);
            Map<String, Object> target = targetFirst ? first : second;
            Map<String, Object> source = targetFirst ? second : first;
            assertEditable(target);
            assertEditable(source);
            assertNoSplitInProgress(targetOrderId);
            assertNoSplitInProgress(sourceOrderId);
            List<Map<String, Object>> moved = itemsWithModifiers(sourceOrderId);
            assertMayMove(source, moved, target);
            List<Resolved> merged = new ArrayList<>();
            for (Map<String, Object> it : itemsWithModifiers(targetOrderId)) {
                merged.add(PosLines.itemToResolved(it));
            }
            for (Map<String, Object> it : moved) {
                merged.add(PosLines.itemToResolved(it));
            }
            writeItems(targetOrderId, merged, true, false, Map.of());
            workflows.transition("order", sourceOrderId, "supersede", Obj.of("mergedInto", targetOrderId), source);
            db.update(Order.class, Obj.of("cancelReason", "Merged into " + target.get("orderNumber"),
                    "version", PosDb.raw("version + 1")), "id = ? AND \"organizationId\" = ?", sourceOrderId, orgId);
            TableStatus.recompute(jdbc, orgId, (String) source.get("tableId"));
            audit.recordInTx(AuditInput.of("Order", targetOrderId, "merge", null, Obj.of("sourceOrderId", sourceOrderId)));
            return reload(targetOrderId);
        });
    }

    // ─── kitchen ───

    /** Fire un-sent quantities (delta) to the KDS, one ticket per station; prints the paper KOT unless auto-send. */
    public Map<String, Object> fireKitchen(String orderId, Double course, boolean onlyRouted) {
        return fireKitchen(orderId, course, onlyRouted, null);
    }

    /** As above; {@code maxCourse} (auto-send with courses) holds back lines of a later course. */
    public Map<String, Object> fireKitchen(String orderId, Double course, boolean onlyRouted, Double maxCourse) {
        return fireKitchen(orderId, course, onlyRouted, maxCourse, false);
    }

    /** As above; {@code uncoursedOnly} (#111 "Send items") sends only lines without a course. */
    public Map<String, Object> fireKitchen(String orderId, Double course, boolean onlyRouted, Double maxCourse,
            boolean uncoursedOnly) {
        String orgId = org();
        Map<String, Object> order = db.first(Order.class, "id = ? AND \"organizationId\" = ?", orderId, orgId);
        if (order == null) {
            throw ApiException.notFound("Order not found");
        }
        Map<String, String> stationCache = new HashMap<>();
        Map<String, Integer> prepCache = new HashMap<>();
        Object[] result = tx.execute(st -> {
            jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(orderId, orgId)
                    .query().listOfRows();
            // W1 (POS readiness audit): a cancelled (or merged-away) order never reaches the kitchen. Checked under the
            // order lock; a billed order still fires (a counter checkout fires after its invoice). Nest did not check.
            String status = jdbc.sql("SELECT status::text FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(orderId, orgId).query(String.class).single();
            if ("cancelled".equals(status)) {
                throw ApiException.conflict("Order is cancelled");
            }
            List<Map<String, Object>> items = itemsWithModifiers(orderId);
            List<Object[]> deltas = new ArrayList<>();
            for (Map<String, Object> it : items) {
                if (!PosSql.truthy(it.get("productId")) && !PosSql.truthy(it.get("menuItemId"))
                        && !PosSql.truthy(it.get("comboId"))) {
                    continue;
                }
                if (course != null && it.get("course") != null && num(it.get("course")) != course) {
                    continue;
                }
                if (maxCourse != null && it.get("course") != null && num(it.get("course")) > maxCourse) {
                    continue;
                }
                if (uncoursedOnly && it.get("course") != null) {
                    continue;
                }
                if (onlyRouted && explicitStationFor(it, stationCache).isEmpty()) {
                    continue;
                }
                double delta = num(it.get("quantity")) - num(it.get("kitchenPrintedQty"));
                if (delta > 0) {
                    deltas.add(new Object[] {it, delta});
                }
            }
            if (deltas.isEmpty()) {
                return new Object[] {List.of(), deltas};
            }
            List<Map<String, Object>> kdsItems = new ArrayList<>();
            for (Object[] d : deltas) {
                @SuppressWarnings("unchecked")
                Map<String, Object> item = (Map<String, Object>) d[0];
                List<Map<String, Object>> mods = new ArrayList<>();
                for (Object o : PosSql.list(item.get("modifiers"))) {
                    Map<String, Object> m = PosSql.map(o);
                    mods.add(Obj.of("name", m.get("name"), "kitchenPrintName", m.get("kitchenPrintName"),
                            "priceDelta", PosSql.js(m.get("priceDelta"))));
                }
                Map<String, Object> k = new LinkedHashMap<>();
                k.put("orderItemId", item.get("id"));
                k.put("productId", item.get("productId") != null ? item.get("productId")
                        : item.get("menuItemId") != null ? item.get("menuItemId") : item.get("comboId"));
                k.put("productName", item.get("description"));
                k.put("quantity", PosSql.js((double) d[1]));
                k.put("modifiers", mods);
                k.put("notes", item.get("note"));
                k.put("station", stationForOrderItem(item, stationCache));
                if (item.get("variantName") != null) {
                    k.put("variantName", item.get("variantName"));
                }
                k.put("accompanimentNames", PosSql.strings(item.get("accompanimentNames")));
                k.put("prepTime", prepTimeForItem(item, prepCache));
                k.put("course", item.get("course"));
                kdsItems.add(k);
            }
            List<String> ticketIds = kds.createTicketsForSale(null, orderId, ticketLabel(order),
                    order.get("orderType") == null ? null : order.get("orderType").toString(), null, kdsItems, true);
            for (Object[] d : deltas) {
                @SuppressWarnings("unchecked")
                Map<String, Object> item = (Map<String, Object>) d[0];
                db.update(OrderItem.class, Obj.of("kitchenPrintedQty", item.get("quantity"), "kitchenStatus", "sent",
                        "kitchenPrintCount", PosDb.raw("\"kitchenPrintCount\" + 1"), "kitchenLastPrintedAt", PosDb.raw(NOW),
                        "lastKitchenPrintedById", user()), "id = ?", item.get("id"));
            }
            return new Object[] {ticketIds, deltas};
        });
        @SuppressWarnings("unchecked")
        List<String> ticketIds = (List<String>) result[0];
        @SuppressWarnings("unchecked")
        List<Object[]> deltas = (List<Object[]>) result[1];
        if (deltas.isEmpty()) {
            return Obj.of("ticketIds", List.of(), "count", 0, "message", "No new items to send");
        }
        if ("confirmed".equals(order.get("status")) || "open".equals(order.get("status"))) {
            workflows.transition("order", orderId, "start_fulfillment", null, order);
        }
        audit.record(AuditInput.of("Order", orderId, "update", null, Obj.of("kind", "fire_kitchen",
                "tickets", ticketIds.size())));
        if (onlyRouted) {
            return Obj.of("ticketIds", ticketIds, "count", ticketIds.size());
        }
        Map<String, Object> paper = receipts.printKotDelta(orderId, user(), course);
        Map<String, Object> out = Obj.of("ticketIds", ticketIds, "count", ticketIds.size(), "paperKot", paper.get("backend"));
        if (paper.get("kotNumber") != null) {
            out.put("kotNumber", paper.get("kotNumber"));
        }
        // ADR-S096 (review #109): the caller can tell a paper ticket that is queued or failed from one that printed.
        if (paper.get("printStatus") != null) {
            out.put("printStatus", paper.get("printStatus"));
            out.put("printJobIds", paper.get("printJobIds"));
        }
        return out;
    }

    public Map<String, Object> fireKitchen(String orderId) {
        return fireKitchen(orderId, null, false);
    }

    // ─── internals ───

    private Map<String, Object> actorStamp() {
        String userId = user();
        if (userId == null) {
            return Obj.of("punchedById", null, "punchedByName", null);
        }
        String cached = actorNameCache.get(userId);
        if (cached != null) {
            return Obj.of("punchedById", userId, "punchedByName", cached);
        }
        String name = null;
        try {
            Map<String, Object> u = SqlRows.one(jdbc.sql("SELECT \"firstName\", \"lastName\" FROM \"User\" WHERE id = ?"
                    + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(userId, org()));
            if (u != null) {
                String n = (u.get("firstName") + (PosSql.truthy(u.get("lastName")) ? " " + u.get("lastName") : "")).trim();
                name = n.isEmpty() ? null : n;
            }
        } catch (RuntimeException e) {
            name = null;
        }
        if (name != null) {
            actorNameCache.put(userId, name);
        }
        return Obj.of("punchedById", userId, "punchedByName", name);
    }

    String nextOrderNumber() {
        String ymd = BusinessZone.today().toString().replace("-", "");
        return sequence.next("order:" + ymd, "ORD-" + ymd + "-", 6);
    }

    private String stationForOrderItem(Map<String, Object> it, Map<String, String> cache) {
        return stations.stationForOrderItem(it, cache);
    }

    private String explicitStationFor(Map<String, Object> it, Map<String, String> cache) {
        return stations.explicitStationFor(it, cache);
    }

    static String pickPrimaryStation(List<String> stations) {
        return KitchenStationResolver.pickPrimaryStation(stations);
    }

    private Integer prepTimeForItem(Map<String, Object> it, Map<String, Integer> cache) {
        if (!PosSql.truthy(it.get("menuItemId"))) {
            return null;
        }
        String id = (String) it.get("menuItemId");
        if (cache.containsKey(id)) {
            return cache.get(id);
        }
        Integer t = jdbc.sql("SELECT \"preparationTime\" FROM \"MenuItem\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(id, org()).query(Integer.class).optional().orElse(null);
        cache.put(id, t);
        return t;
    }

    /** Variant + accompaniment + modifier rules before pricing. */
    private void validateLines(List<Map<String, Object>> lines, boolean bypassRequired) {
        for (Map<String, Object> ln : lines) {
            String menuItemId = (String) ln.get("menuItemId");
            if (PosSql.truthy(ln.get("variantId")) && PosSql.truthy(menuItemId)) {
                variants.validateVariant(menuItemId, (String) ln.get("variantId"));
            }
            if (PosSql.truthy(menuItemId)) {
                accompaniments.validateSelections(menuItemId, PosSql.strings(ln.get("accompanimentOptionIds")),
                        bypassRequired);
            }
        }
        List<Map<String, Object>> noCombo = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            if (!PosSql.truthy(l.get("comboId"))) {
                noCombo.add(l);
            }
        }
        modifiers.validateSelections(noCombo, bypassRequired);
    }

    /** The override user exists and holds {@code pos:override}. */
    private boolean assertOverride(String overrideById) {
        BusinessOutcome.Operation op = BusinessOutcome.current();
        String approved = op == null ? null : op.approvedById();
        if (!overrideById.equals(approved) && !overrideById.equals(user())) {
            throw ApiException.forbidden("An authenticated manager approval is required");
        }
        long exists = jdbc.sql("SELECT count(*) FROM \"User\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL")
                .params(overrideById, org()).query(Long.class).single();
        if (exists == 0) {
            throw ApiException.notFound("Override user not found");
        }
        List<String> perms = jdbc.sql("SELECT DISTINCT p FROM \"_UserRoles\" ur JOIN \"Role\" r ON r.id = ur.\"A\","
                + " unnest(r.permissions) p WHERE ur.\"B\" = ?").param(overrideById).query(String.class).list();
        if (!perms.contains("pos:override")) {
            throw ApiException.forbidden("User does not have pos:override permission");
        }
        return true;
    }

    /** Fold variants / accompaniments / modifiers into unitPrice and expand combos. */
    /**
     * ADR-S086 §6 (owner decisions 2026-11-24): the {@code pos} column of the PLM lifecycle policy — by default a
     * product not yet released, or obsolete, is not put on a new ticket line nor rung up in a counter checkout. Only
     * products new to the order are checked (lines already on a ticket are never refused). Owner decision 2026-11-25:
     * a sale replayed from an offline till is checked too: the refusal rolls the replay back and the sync push
     * dead-letters it ({@code LIFECYCLE_BLOCKED}) for a supervisor, who retries it once the product may be sold.
     */
    void requireSellableAtTill(List<Resolved> resolved, String orderId) {
        if (resolved.isEmpty()) {
            return;
        }
        ProductLifecycleGuard guard = lifecycleGuard.getIfAvailable();
        if (guard == null) {
            return;
        }
        java.util.Set<String> had = new java.util.HashSet<>();
        if (orderId != null) {
            had.addAll(jdbc.sql("SELECT DISTINCT \"productId\" FROM \"OrderItem\" WHERE \"orderId\" = ? AND"
                    + " \"organizationId\" = ? AND \"productId\" IS NOT NULL").params(orderId, org()).query(String.class)
                    .list());
        }
        guard.requireAllowed(ProductLifecycleGuard.POS, resolved.stream().map(Resolved::productId)
                .filter(p -> p != null && !had.contains(p)).toList());
    }

    List<Resolved> resolveLines(List<Map<String, Object>> inputLines) {
        return resolveLines(inputLines, null);
    }

    List<Resolved> resolveLines(List<Map<String, Object>> inputLines, String partnerId) {
        return resolveLines(inputLines, partnerId, null);
    }

    /**
     * Resolve sale lines against the catalog. R-series (docs/spec/pos-retail.md), for the bill's customer
     * {@code partnerId}: the customer's sales pricelist prices product lines ({@code pricelists} capability), a tax-exempt
     * customer buys without output tax ({@code retail.taxExemptCustomers}), a line may carry a manual price
     * ({@code overridePrice} + reason, {@code priceOverride} capability; approved at settle), the serials scanned and the
     * lot picked. {@code pricelistId} (ADR-S113): the price list chosen for the sale, in the place of the customer's;
     * one that {@link PosPriceLists#chosen} accepted, or null.
     */
    List<Resolved> resolveLines(List<Map<String, Object>> inputLines, String partnerId, String pricelistId) {
        List<Resolved> base = resolveCatalogLines(inputLines);
        RetailContext rc = retailContext(partnerId, pricelistId);
        List<Resolved> out = new ArrayList<>();
        for (int i = 0; i < base.size(); i++) {
            out.add(applyRetail(base.get(i), inputLines.get(i), rc));
        }
        return out;
    }

    /** What the retail rules need about the bill: capabilities, settings, the customer and the chosen price list. */
    private record RetailContext(boolean pricelists, boolean priceOverride, boolean taxExempt, String partnerId,
            String pricelistId) {}

    private RetailContext retailContext(String partnerId, String pricelistId) {
        PosSettingsService s = settings.getIfAvailable();
        if (s == null) {
            return new RetailContext(false, false, false, partnerId, null);
        }
        Map<String, Boolean> caps = s.capabilities();
        boolean exempt = false;
        boolean namedCustomer = false;
        if (partnerId != null) {
            Map<String, Object> p = SqlRows.one(jdbc.sql("SELECT code, \"taxExempt\" FROM \"Partner\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(partnerId, org()));
            namedCustomer = p != null && !"WALKIN".equals(p.get("code"));
            exempt = p != null && Boolean.TRUE.equals(p.get("taxExempt")) && s.retail().taxExemptCustomers();
        }
        // pricing tiers (promotions, default and branch lists) apply to every bill; the customer's own lists and rules
        // only to a named customer (a walk-in is priced as nobody in particular). A list that was accepted for the sale
        // prices it: an offline till may have sold with it before the company turned price lists off.
        return new RetailContext(pricelistId != null || Boolean.TRUE.equals(caps.get("pricelists")),
                Boolean.TRUE.equals(caps.get("priceOverride")), exempt, namedCustomer ? partnerId : null, pricelistId);
    }

    private Resolved applyRetail(Resolved r, Map<String, Object> l, RetailContext rc) {
        double unitPrice = r.unitPrice();
        String taxId = r.taxId();
        Boolean taxInclusive = r.taxInclusive();
        boolean productLine = r.productId() != null && r.menuItemId() == null && r.comboId() == null;
        // pricelist: the customer's price for the product (before modifiers, which product lines do not carry)
        // A till without price lists has the normal prices, full packs included (ADR-S115).
        if (productLine && priceLists != null && r.modifiers().isEmpty()) {
            try {
                var asked = new com.inventoryerp.core.application.PriceListService.PriceQuery(rc.partnerId(),
                        r.productId(), BigDecimal.valueOf(r.quantity()), null, null, null,
                        rc.pricelistId() == null ? BusinessZone.today() : PosPriceLists.day(), r.variantId(),
                        rc.pricelistId());
                com.inventoryerp.core.application.PriceListService.ListPrice lp = rc.pricelists()
                        ? priceLists.resolveWithPromotions(asked) : priceLists.packPrice(asked);
                if (lp != null) {
                    // the tier's unit price (or the catalog price) less the tier's discount: a percent promotion
                    // comes back as the list price plus a discount
                    BigDecimal p = (lp.unitPrice() != null ? lp.unitPrice() : BigDecimal.valueOf(unitPrice))
                            .multiply(BigDecimal.ONE.subtract((lp.discountPercent() == null ? BigDecimal.ZERO
                                    : lp.discountPercent()).movePointLeft(2)));
                    if (p.signum() >= 0) {
                        unitPrice = p.setScale(6, java.math.RoundingMode.HALF_UP).doubleValue();
                    }
                }
            } catch (RuntimeException e) {
                log.warn("pricelist price skipped for {}: {}", r.productId(), e.toString());
                if (jobMetrics != null) {
                    jobMetrics.priceFailed();
                }
            }
        }
        // manual price override (approved at settle / checkout; recorded on the order line)
        Double original = null;
        String overrideReason = null;
        Object op = l.get("overridePrice");
        if (op != null) {
            if (!rc.priceOverride()) {
                throw ApiException.forbidden("Price changes are turned off for this till");
            }
            double price = num(op);
            if (!Double.isFinite(price) || price < 0) {
                throw ApiException.badRequest("The new price must be zero or more");
            }
            Object reason = l.get("priceOverrideReason");
            if (reason == null || reason.toString().isBlank()) {
                throw ApiException.badRequest("A reason is required to change the price");
            }
            // The reason stays with the line even when the typed price is the list's own one: it is the mark of a price
            // somebody typed. Without it a parked sale came back without that price, and took the next list's instead.
            overrideReason = reason.toString().trim();
            if (Math.abs(price - unitPrice) > 0.000001) {
                original = unitPrice;
                unitPrice = price;
            }
        }
        // tax-exempt customer: the line carries the organisation's Exempt (0 %) tax — a null tax would fall back to the
        // product's — and a tax-inclusive price drops its tax share
        String productTax = taxId != null ? taxId : r.productId() == null ? null : jdbc.sql("SELECT \"taxId\" FROM"
                + " \"Product\" WHERE id = ? AND \"organizationId\" = ?").params(r.productId(), org()).query(String.class)
                .optional().orElse(null);
        if (rc.taxExempt() && productTax != null) {
            if (Boolean.TRUE.equals(taxInclusive)) {
                BigDecimal rate = jdbc.sql("SELECT rate FROM \"Tax\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(productTax, org()).query(BigDecimal.class).optional().orElse(BigDecimal.ZERO);
                unitPrice = BigDecimal.valueOf(unitPrice).divide(BigDecimal.ONE.add(rate.movePointLeft(2)), 6,
                        java.math.RoundingMode.HALF_UP).doubleValue();
            }
            taxId = exemptTax();
            taxInclusive = false;
        }
        List<String> serials = new ArrayList<>();
        for (String sn : PosSql.strings(l.get("serialNumbers"))) {
            if (sn != null && !sn.isBlank() && !serials.contains(sn.trim())) {
                serials.add(sn.trim());
            }
        }
        Object lot = l.get("lotId");
        PosLines.Extras extras = new PosLines.Extras(serials.isEmpty() ? null : serials,
                lot == null || lot.toString().isBlank() ? null : lot.toString(), original, overrideReason, null);
        return new Resolved(r.productId(), r.menuItemId(), r.comboId(), r.description(), r.quantity(), unitPrice, taxId,
                r.discountPercent(), r.discountType(), r.discountAmount(), r.discountReason(), r.note(), taxInclusive,
                r.modifiers(), r.variantId(), r.variantName(), r.accompanimentNames(), r.accompanimentOptionIds(),
                r.course(), r.combo(), r.resolvedMods(), extras);
    }

    /**
     * The price a cashier typed on a line whose price was changed. A tax-exempt customer's line is stored without the tax
     * that was in it ({@link #applyRetail}); sent back as stored, the tax would come off a second time.
     */
    BigDecimal typedPrice(Map<String, Object> item) {
        BigDecimal stored = PosSql.dec(item.get("unitPrice"));
        return jdbc.sql("SELECT t.rate FROM \"Tax\" t JOIN \"Tax\" line ON line.id = ? AND line.code = 'EXEMPT'"
                        + " WHERE t.\"organizationId\" = ? AND t.\"isInclusive\" = true AND t.id <> line.id AND t.id = COALESCE("
                        + "(SELECT \"taxId\" FROM \"MenuItem\" WHERE id = ?), (SELECT \"taxId\" FROM \"Product\" WHERE id = ?))")
                .params(item.get("taxId"), org(), item.get("menuItemId"), item.get("productId")).query(BigDecimal.class)
                .optional().map(rate -> stored.multiply(BigDecimal.ONE.add(rate.movePointLeft(2)))
                        .setScale(4, java.math.RoundingMode.HALF_UP)).orElse(stored);
    }

    /** The organisation's "Exempt" VAT (rate 0, category exempt, code {@code EXEMPT}), created on first use. */
    private String exemptTax() {
        return taxes.ensureExemptTax();
    }

    private List<Resolved> resolveCatalogLines(List<Map<String, Object>> inputLines) {
        String orgId = org();
        Map<String, String> skuMap = resolveSkus(inputLines);
        List<Resolved> lines = new ArrayList<>();
        for (Map<String, Object> l : inputLines) {
            double qty = l.get("quantity") == null ? Double.NaN : num(l.get("quantity"));
            if (!Double.isFinite(qty)) {
                throw ApiException.badRequest("Sale quantity must be a number");
            }
            if (qty < 0) {
                throw ApiException.badRequest("Sale quantities cannot be negative");
            }
            double discountPercent = l.get("discountPercent") == null ? 0 : num(l.get("discountPercent"));
            String discountType = l.get("discountType") == null ? null : l.get("discountType").toString();
            Double discountAmount = l.get("discountAmount") == null ? null : num(l.get("discountAmount"));
            String discountReason = (String) l.get("discountReason");
            Double course = l.get("course") == null ? null : num(l.get("course"));
            if (PosSql.truthy(l.get("comboId"))) {
                Map<String, Object> combo = modifiers.getCombo((String) l.get("comboId"));
                if (combo == null || PosSql.list(combo.get("items")).isEmpty()) {
                    throw ApiException.badRequest("This combo is unavailable or has no components");
                }
                lines.add(new Resolved(null, null, (String) combo.get("id"), (String) combo.get("name"), qty,
                        num(combo.get("price")), null, discountPercent, discountType, discountAmount, discountReason,
                        (String) l.get("note"), false, List.of(), null, null, List.of(), List.of(), course, true, false));
                continue;
            }
            String sku = l.get("sku") == null ? "" : l.get("sku").toString().toLowerCase();
            String productId = l.get("productId") != null ? (String) l.get("productId") : skuMap.get(sku);
            Map<String, Object> product = productId == null ? null : db.first(Product.class, "id = ? AND \"organizationId\" = ?"
                    + " AND \"deletedAt\" IS NULL AND \"isActive\" = true", productId, orgId);
            Map<String, Object> menuItem = l.get("menuItemId") == null ? null : db.first(MenuItem.class,
                    "id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isAvailable\" = true",
                    l.get("menuItemId"), orgId);
            String menuItemId = menuItem != null ? (String) l.get("menuItemId") : null;
            Map<String, Object> catalog = menuItem != null ? menuItem : product;
            if (catalog == null) {
                throw ApiException.badRequest("A sale line must identify an available catalog item");
            }
            List<String> modIds = new ArrayList<>();
            for (Object o : PosSql.list(l.get("modifiers"))) {
                modIds.add((String) PosSql.map(o).get("modifierId"));
            }
            List<PosModifiersService.Resolved> resolvedMods = modIds.isEmpty() ? List.of()
                    : modifiers.resolveSelectedModifiers(menuItemId, (String) l.get("productId"), modIds);
            double modifierDelta = 0;
            for (PosModifiersService.Resolved m : resolvedMods) {
                modifierDelta += m.priceDelta();
            }
            String variantName = null;
            double variantPrice = 0;
            boolean hasVariant = false;
            String variantId = (String) l.get("variantId");
            if (PosSql.truthy(variantId) && menuItemId != null) {
                Map<String, Object> v = variants.validateVariant(menuItemId, variantId);
                variantName = (String) v.get("name");
                variantPrice = num(v.get("price"));
                hasVariant = true;
            }
            double accompanimentImpact = 0;
            List<String> accompanimentNames = new ArrayList<>();
            List<String> accIds = PosSql.strings(l.get("accompanimentOptionIds"));
            if (!accIds.isEmpty() && menuItemId != null) {
                PosAccompanimentService.Selection r = accompaniments.validateSelections(menuItemId, accIds, true);
                accompanimentImpact = r.priceImpact();
                accompanimentNames = new ArrayList<>(r.names());
            }
            if (PosSql.truthy(variantId) && productId != null && menuItemId == null) {
                // Post-parity (ADR-S072): the variant's effective price — its fixed price, else the product price
                // plus its attribute extras — as Sales and invoices price it (ProductVariantService.PRICE_SQL).
                Map<String, Object> variant = SqlRows.one(jdbc.sql("SELECT v.name, v.\"salesPrice\" AS fixed,"
                        + " p.\"salesPrice\" AS base, " + ProductVariantService.PRICE_SQL + " AS price"
                        + " FROM \"ProductVariant\" v JOIN \"Product\" p ON p.id = v.\"productId\""
                        + " WHERE v.id = ? AND v.\"productId\" = ? AND v.\"organizationId\" = ? AND v.\"isActive\" = true"
                        + " AND v.\"deletedAt\" IS NULL LIMIT 1").params(variantId, productId, orgId));
                if (variant == null) {
                    throw ApiException.badRequest("Variant does not belong to this product");
                }
                variantName = (String) variant.get("name");
                if (variant.get("fixed") != null || variant.get("base") != null) {
                    variantPrice = num(variant.get("price"));
                    hasVariant = true;
                }
            }
            Object catalogPrice = menuItemId != null ? catalog.get("basePrice") : catalog.get("salesPrice");
            if (!hasVariant && catalogPrice == null) {
                throw ApiException.badRequest("Configure a catalog selling price before selling this item");
            }
            double baseUnitPrice = hasVariant ? variantPrice : num(catalogPrice);
            double finalUnitPrice = baseUnitPrice + accompanimentImpact + modifierDelta;
            if (!Double.isFinite(finalUnitPrice) || finalUnitPrice < 0) {
                throw ApiException.badRequest("Catalog price must be finite and non-negative");
            }
            String taxId = (String) catalog.get("taxId");
            Boolean taxRowInclusive = taxId == null ? null : ReadMemo.get(() -> jdbc.sql("SELECT \"isInclusive\" FROM"
                    + " \"Tax\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(taxId, orgId)
                    .query(Boolean.class).optional().orElse(null), "Tax.isInclusive", orgId, taxId);
            // Post-parity (owner-approved 2026-11-10): the catalog tax decides inclusivity. Nest let the request's
            // taxInclusive override it, so a crafted line could sell an 18%-exclusive item at the net price.
            boolean taxInclusive = taxRowInclusive != null ? taxRowInclusive
                    : l.get("taxInclusive") instanceof Boolean b ? b : Boolean.TRUE.equals(catalog.get("taxInclusive"));
            List<String> noteParts = new ArrayList<>();
            if (PosSql.truthy(l.get("note"))) {
                noteParts.add(l.get("note").toString());
            }
            accompanimentNames.forEach(n -> noteParts.add("+ " + n));
            resolvedMods.forEach(m -> noteParts.add("+ " + m.name()));
            List<Mod> mods = new ArrayList<>();
            resolvedMods.forEach(m -> mods.add(new Mod(m.modifierId(), m.name(), m.kitchenPrintName(), m.priceDelta())));
            lines.add(new Resolved(productId, menuItemId, null, (String) l.get("description"), qty, finalUnitPrice, taxId,
                    discountPercent, discountType, discountAmount, discountReason,
                    noteParts.isEmpty() ? null : String.join(" | ", noteParts), taxInclusive, mods,
                    PosSql.truthy(variantId) ? variantId : null, variantName, accompanimentNames, accIds, course, false,
                    true));
        }
        return lines;
    }

    /** Table merge: fold an open tab's items into another open tab (caller's transaction). */
    public void absorbOrderInTx(String targetOrderId, String sourceOrderId, String reason) {
        String orgId = org();
        Map<String, Object> source = db.first(Order.class, "id = ? AND \"organizationId\" = ?", sourceOrderId, orgId);
        if (source == null || source.get("invoiceId") != null || "closed".equals(source.get("status"))
                || "cancelled".equals(source.get("status"))) {
            throw ApiException.conflict("Only an open, unbilled order can be merged");
        }
        if (num(source.get("transactionDiscountPercent")) > 0 || num(source.get("transactionDiscountAmount")) > 0) {
            throw ApiException.conflict("Remove the order discount on the merged table before merging");
        }
        assertMayMove(source, itemsWithModifiers(sourceOrderId),
                db.first(Order.class, "id = ? AND \"organizationId\" = ?", targetOrderId, orgId));
        if (jdbc.sql("SELECT count(*) FROM \"SplitBill\" WHERE \"organizationId\" = ? AND \"sourceOrderId\" = ?")
                .params(orgId, sourceOrderId).query(Long.class).single() > 0) {
            throw ApiException.conflict("This table has split bills in progress — settle or clear them before merging");
        }
        Integer last = jdbc.sql("SELECT max(\"lineNumber\") FROM \"OrderItem\" WHERE \"orderId\" = ? AND \"organizationId\" = ?")
                .params(targetOrderId, orgId).query(Integer.class).optional().orElse(null);
        int lineNumber = last == null ? 0 : last;
        for (String id : jdbc.sql("SELECT id FROM \"OrderItem\" WHERE \"orderId\" = ? AND \"organizationId\" = ?"
                + " ORDER BY \"lineNumber\" ASC").params(sourceOrderId, orgId).query(String.class).list()) {
            db.update(OrderItem.class, Obj.of("orderId", targetOrderId, "lineNumber", ++lineNumber), "id = ?", id);
        }
        jdbc.sql("UPDATE \"KitchenTicket\" SET \"orderId\" = ?, \"updatedAt\" = " + NOW + " WHERE \"organizationId\" = ?"
                + " AND \"orderId\" = ?").params(targetOrderId, orgId, sourceOrderId).update();
        db.update(Order.class, Obj.of("status", "cancelled", "cancelledAt", PosDb.raw(NOW), "cancelReason", reason,
                "subtotal", 0, "discountTotal", 0, "taxAmount", 0, "totalAmount", 0, "version", PosDb.raw("version + 1")),
                "id = ? AND \"organizationId\" = ?", sourceOrderId, orgId);
        recomputeOrderTotals(targetOrderId, Map.of());
    }

    /** Refresh the header snapshot from the active items (order discount re-applied). */
    void recomputeOrderTotals(String orderId, Map<String, Object> pricingIn) {
        String orgId = org();
        Map<String, Object> header = db.first(Order.class, "id = ? AND \"organizationId\" = ?", orderId, orgId);
        List<Resolved> lines = new ArrayList<>();
        for (Map<String, Object> it : itemsWithModifiers(orderId)) {
            lines.add(PosLines.itemToResolved(it));
        }
        Map<String, Object> applied = new LinkedHashMap<>();
        if (!lines.isEmpty()) {
            applied.put("transactionDiscountType", pricingIn.get("transactionDiscountType") != null
                    ? pricingIn.get("transactionDiscountType")
                    : header.get("transactionDiscountType") != null ? header.get("transactionDiscountType") : "percentage");
            applied.put("transactionDiscountPercent", pricingIn.get("transactionDiscountPercent") != null
                    ? pricingIn.get("transactionDiscountPercent") : num(header.get("transactionDiscountPercent")));
            applied.put("transactionDiscountAmount", pricingIn.get("transactionDiscountAmount") != null
                    ? pricingIn.get("transactionDiscountAmount") : num(header.get("transactionDiscountAmount")));
            applied.put("discountReason", pricingIn.get("discountReason") != null ? pricingIn.get("discountReason")
                    : header.get("discountReason"));
        } else {
            applied.put("transactionDiscountType", "percentage");
            applied.put("transactionDiscountPercent", 0);
            applied.put("transactionDiscountAmount", 0);
            applied.put("discountReason", null);
        }
        Totals discounted = prepare(PricingPolicy.discountedLines(preparedInputs(lines), applied));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("subtotal", discounted.subtotal());
        data.put("taxAmount", discounted.taxAmount());
        data.put("totalAmount", discounted.total());
        data.put("discountTotal", discounted.discountTotal());
        data.put("transactionDiscountType", applied.get("transactionDiscountType"));
        data.put("transactionDiscountPercent", PosSql.dec(applied.get("transactionDiscountPercent")));
        data.put("transactionDiscountAmount", PosSql.dec(applied.get("transactionDiscountAmount")));
        data.put("discountReason", applied.get("discountReason"));
        data.put("version", PosDb.raw("version + 1"));
        db.update(Order.class, data, "id = ? AND \"organizationId\" = ?", orderId, orgId);
    }

    /**
     * Persist resolved lines with the F10 one-to-one signature diff; dropped rows are soft-cancelled, fired rows may
     * not leave this way. {@code opts} carries the pricing fields ({@code transactionDiscount*}, {@code discountReason}).
     */
    private void writeItems(String orderId, List<Resolved> resolved, boolean replace, boolean append,
            Map<String, Object> opts) {
        String orgId = org();
        TableStatus.lockFloorShared(jdbc, orgId);
        List<Map<String, Object>> existing = replace || append ? itemsWithModifiers(orderId) : List.of();
        List<Resolved> all = new ArrayList<>();
        if (append) {
            for (Map<String, Object> it : existing) {
                all.add(PosLines.itemToResolved(it));
            }
        }
        all.addAll(resolved);
        Map<String, Deque<Map<String, Object>>> queue = new LinkedHashMap<>();
        for (Map<String, Object> row : existing) {
            queue.computeIfAbsent(PosLines.rowSignature(row), k -> new ArrayDeque<>()).add(row);
        }
        Totals totals = prepare(preparedInputs(all));
        Map<String, Object> stamp = actorStamp();
        List<Object[]> pairs = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            Resolved src = all.get(i);
            Deque<Map<String, Object>> q = queue.get(PosLines.resolvedSignature(src));
            Map<String, Object> row = q == null ? null : q.pollFirst();
            pairs.add(new Object[] {src, totals.prepared().get(i), row});
        }
        List<Map<String, Object>> removed = new ArrayList<>();
        queue.values().forEach(removed::addAll);
        List<Map<String, Object>> cut = new ArrayList<>();
        for (Object[] p : pairs) {
            @SuppressWarnings("unchecked")
            Map<String, Object> row = (Map<String, Object>) p[2];
            PreparedLine prepared = (PreparedLine) p[1];
            if (row != null && num(row.get("kitchenPrintedQty")) > 0
                    && prepared.quantity().doubleValue() < num(row.get("kitchenPrintedQty")) - 0.000001) {
                cut.add(row);
            }
        }
        OrderMutationPolicy.assertNoFiredItemLoss(removed, cut);
        for (Object[] p : pairs) {
            Resolved src = (Resolved) p[0];
            PreparedLine prepared = (PreparedLine) p[1];
            @SuppressWarnings("unchecked")
            Map<String, Object> row = (Map<String, Object>) p[2];
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("productId", prepared.productId());
            data.put("menuItemId", prepared.menuItemId());
            data.put("comboId", src.comboId());
            if (prepared.variantId() != null) {
                data.put("variantId", prepared.variantId());
            }
            if (prepared.variantName() != null) {
                data.put("variantName", prepared.variantName());
            }
            data.put("description", prepared.description());
            data.put("quantity", prepared.quantity());
            data.put("unitPrice", prepared.unitPrice());
            data.put("discountPercent", prepared.discountPercent());
            data.put("discountType", prepared.discountType() == null ? "percentage" : prepared.discountType());
            data.put("discountAmount", prepared.discountAmount() == null ? BigDecimal.ZERO : prepared.discountAmount());
            data.put("discountReason", prepared.discountReason());
            data.put("taxId", prepared.taxId());
            data.put("taxInclusive", prepared.taxInclusive());
            data.put("note", src.note());
            data.put("accompanimentNames", src.accompanimentNames());
            data.put("accompanimentOptionIds", src.accompanimentOptionIds());
            data.put("course", src.course() == null ? null : (int) Math.round(src.course()));
            data.put("lineNumber", prepared.lineNumber());
            data.putAll(src.extras().columns()); // R-series (V766)
            String itemId;
            if (row != null) {
                db.update(OrderItem.class, data, "id = ?", row.get("id"));
                itemId = (String) row.get("id");
                jdbc.sql("DELETE FROM \"OrderItemModifier\" WHERE \"orderItemId\" = ?").param(itemId).update();
            } else {
                Map<String, Object> create = new LinkedHashMap<>();
                create.put("organizationId", orgId);
                create.put("orderId", orderId);
                create.putAll(data);
                create.put("punchedById", stamp.get("punchedById"));
                create.put("punchedByName", stamp.get("punchedByName"));
                create.put("kitchenStatus", "pending");
                create.put("kitchenPrintCount", 0);
                itemId = (String) db.insert(OrderItem.class, create).get("id");
            }
            for (Mod m : src.modifiers()) {
                db.insert(OrderItemModifier.class, Obj.of("organizationId", orgId, "orderItemId", itemId,
                        "modifierId", m.modifierId(), "name", m.name(), "kitchenPrintName", m.kitchenPrintName(),
                        "priceDelta", PosSql.decOf(m.priceDelta())));
            }
        }
        for (Map<String, Object> row : removed) {
            db.update(OrderItem.class, Obj.of("cancelled", true, "cancelledAt", PosDb.raw(NOW),
                    "cancelReason", "Removed from the order before it was sent to the kitchen", "voidedBy", user(),
                    "voidedQty", row.get("quantity")), "id = ?", row.get("id"));
        }
        if (replace || append) {
            List<Map<String, Object>> added = new ArrayList<>();
            List<Map<String, Object>> requantified = new ArrayList<>();
            for (Object[] p : pairs) {
                PreparedLine prepared = (PreparedLine) p[1];
                @SuppressWarnings("unchecked")
                Map<String, Object> row = (Map<String, Object>) p[2];
                if (row == null) {
                    added.add(Obj.of("description", prepared.description(),
                            "quantity", PosSql.js(prepared.quantity())));
                } else if (Math.abs(prepared.quantity().doubleValue() - num(row.get("quantity"))) > 0.000001) {
                    requantified.add(Obj.of("description", prepared.description(), "from", PosSql.js(row.get("quantity")),
                            "to", PosSql.js(prepared.quantity())));
                }
            }
            List<Map<String, Object>> dropped = new ArrayList<>();
            removed.forEach(r -> dropped.add(Obj.of("description", r.get("description"), "quantity",
                    PosSql.js(r.get("quantity")))));
            if (!added.isEmpty() || !requantified.isEmpty() || !dropped.isEmpty()) {
                audit.recordInTx(AuditInput.of("Order", orderId, "update", null, Obj.of("kind", "items_saved",
                        "added", added, "requantified", requantified, "removed", dropped)));
            }
        }
        Map<String, Object> pricingOpts = new LinkedHashMap<>();
        if (!all.isEmpty()) {
            for (String k : List.of("transactionDiscountType", "transactionDiscountPercent", "transactionDiscountAmount",
                    "discountReason")) {
                if (opts.get(k) != null) {
                    pricingOpts.put(k, opts.get(k));
                }
            }
        } else {
            pricingOpts.put("transactionDiscountType", "percentage");
            pricingOpts.put("transactionDiscountPercent", 0);
            pricingOpts.put("transactionDiscountAmount", 0);
        }
        recomputeOrderTotals(orderId, pricingOpts);
    }

    /** Order + live items (+ modifiers); no tenant predicate (Nest {@code where: { id }} inside the scoped tx). */
    private Map<String, Object> reload(String orderId) {
        Map<String, Object> o = db.first(Order.class, "id = ? AND \"organizationId\" = ?", orderId, org());
        if (o != null) {
            o.put("items", itemsWithModifiers(orderId));
        }
        return o;
    }

    /** Lock the order (and its register session, which must still be open). */
    Map<String, Object> lockOrder(String orderId) {
        String orgId = org();
        String sessionId = jdbc.sql("SELECT \"cashSessionId\" FROM \"Order\" WHERE id = ? AND \"organizationId\" = ?")
                .params(orderId, orgId).query(String.class).optional().orElse(null);
        if (sessionId != null) {
            jdbc.sql("SELECT id FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(sessionId, orgId).query().listOfRows();
            String status = jdbc.sql("SELECT status::text FROM \"CashSession\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(sessionId, orgId).query(String.class).optional().orElse(null);
            if (!"open".equals(status)) {
                throw ApiException.conflict("The order belongs to a closed register session");
            }
        }
        jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(orderId, orgId)
                .query().listOfRows();
        Map<String, Object> order = db.first(Order.class, "id = ? AND \"organizationId\" = ?", orderId, orgId);
        if (order == null) {
            throw ApiException.notFound("Order not found");
        }
        return order;
    }

    static void assertEditable(Map<String, Object> order) {
        if (order.get("invoiceId") != null) {
            throw ApiException.conflict("Order is already billed and cannot be edited");
        }
        if ("cancelled".equals(order.get("status"))) {
            throw ApiException.conflict("Order is cancelled");
        }
        if ("closed".equals(order.get("status"))) {
            throw ApiException.conflict("Order is closed");
        }
    }

    /**
     * IIP P1-A: a tab with a split bill that is not void (open or settled) is frozen. Its lines are billed through the
     * split bills, so a void, cancel, item change, move, merge or table split of the source would waste, bill or issue
     * them a second time. Call under the order lock (a split takes the table, then the order lock).
     */
    public void assertNoSplitInProgress(String orderId) {
        if (orderId != null && jdbc.sql("SELECT count(*) FROM \"SplitBill\" WHERE \"sourceOrderId\" = ? AND"
                + " \"organizationId\" = ? AND status::text <> 'void'").params(orderId, org()).query(Long.class).single() > 0) {
            throw ApiException.badRequest(SPLIT_IN_PROGRESS);
        }
    }

    /**
     * IIP R1 (P3-3): the void rule of a tab with split bills: refused while a split bill is open; true when settled
     * bills exist (the caller then refuses units they took).
     */
    private boolean assertNoOpenSplit(String orderId) {
        Map<String, Object> n = SqlRows.one(jdbc.sql("SELECT count(*) FILTER (WHERE status::text = 'open') AS open,"
                + " count(*) FILTER (WHERE status::text = 'settled') AS settled FROM \"SplitBill\" WHERE"
                + " \"sourceOrderId\" = ? AND \"organizationId\" = ?").params(orderId, org()));
        if (((Number) n.get("open")).longValue() > 0) {
            throw ApiException.badRequest(SPLIT_IN_PROGRESS);
        }
        return ((Number) n.get("settled")).longValue() > 0;
    }

    /** IIP R1 (P3-3): units of one tab line paid on settled split bills. */
    private BigDecimal settledSplitQty(String itemId) {
        return jdbc.sql("SELECT COALESCE(sum(i.quantity), 0) FROM \"SplitBillItem\" i JOIN \"SplitBill\" b ON"
                + " b.id = i.\"splitBillId\" WHERE i.\"sourceItemId\" = ? AND b.\"organizationId\" = ? AND"
                + " b.status::text = 'settled'").params(itemId, org()).query(BigDecimal.class).single();
    }

    /**
     * IIP R1 (P3-3): after a void on a tab whose split was cancelled part-paid, close it once the settled bills cover
     * every line left (as {@code PosSplitService.settleBill} closes it when the last bill settles).
     */
    private void closeIfSplitBillsCoverTab(String orderId) {
        String orgId = org();
        long uncovered = jdbc.sql("SELECT count(*) FROM \"OrderItem\" oi WHERE oi.\"orderId\" = ? AND"
                + " oi.\"organizationId\" = ? AND NOT oi.cancelled AND oi.quantity > COALESCE((SELECT sum(i.quantity)"
                + " FROM \"SplitBillItem\" i JOIN \"SplitBill\" b ON b.id = i.\"splitBillId\" WHERE"
                + " i.\"sourceItemId\" = oi.id AND b.status::text = 'settled'), 0) + 0.000001").params(orderId, orgId)
                .query(Long.class).single();
        if (uncovered > 0) {
            return;
        }
        db.update(Order.class, Obj.of("status", "closed", "closedAt", PosDb.raw(NOW), "version", PosDb.raw("version + 1")),
                "id = ?", orderId);
        db.updateMany(com.inventoryerp.pos.domain.PosTableOrder.class, Obj.of("closedAt", PosDb.raw(NOW)),
                "\"orderId\" = ? AND \"closedAt\" IS NULL AND \"organizationId\" = ?", orderId, orgId);
    }

    /** IIP R1 (P3-3): a void that would take units already paid on a split bill. */
    public static final String SPLIT_SETTLED_UNITS = "Those units were paid on a split bill and cannot be voided";

    /** The refusal of a change to a tab with split bills (PosService.saveTabItems' message). */
    public static final String SPLIT_IN_PROGRESS =
            "Split in progress — settle or cancel the split before changing this order.";

    static void assertVersion(Map<String, Object> order, Object expected) {
        if (expected == null) {
            throw ApiException.conflict("An order version is required before replacing saved items");
        }
        int version = PosSql.intOf(order.get("version"));
        if (version != num(expected)) {
            throw ApiException.conflict("Order was modified by someone else (expected v" + JsFormat.str(num(expected))
                    + ", found v" + version + "). Reload and retry.");
        }
    }

    private Map<String, String> resolveSkus(List<Map<String, Object>> lines) {
        LinkedHashSet<String> skus = new LinkedHashSet<>();
        for (Map<String, Object> l : lines) {
            if (!PosSql.truthy(l.get("productId")) && !PosSql.truthy(l.get("menuItemId")) && PosSql.truthy(l.get("sku"))) {
                skus.add(l.get("sku").toString().toLowerCase());
            }
        }
        Map<String, String> map = new HashMap<>();
        if (skus.isEmpty()) {
            return map;
        }
        List<String> list = new ArrayList<>(skus);
        List<Object> params = new ArrayList<>(List.of(org()));
        params.addAll(list);
        params.addAll(list);
        for (Map<String, Object> p : SqlRows.list(jdbc.sql("SELECT id, sku, code FROM \"Product\" WHERE \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL AND \"isActive\" = true AND (lower(sku) IN (" + PosSql.marks(list.size())
                + ") OR lower(code) IN (" + PosSql.marks(list.size()) + "))").params(params))) {
            if (p.get("sku") != null) {
                map.put(p.get("sku").toString().toLowerCase(), (String) p.get("id"));
            }
            if (p.get("code") != null) {
                map.put(p.get("code").toString().toLowerCase(), (String) p.get("id"));
            }
        }
        return map;
    }

    /** The WALKIN partner (created on first use). */
    public String ensureWalkInCustomer(String orgId) {
        String id = jdbc.sql("SELECT id FROM \"Partner\" WHERE \"organizationId\" = ? AND code = 'WALKIN' AND \"deletedAt\" IS NULL"
                + " LIMIT 1").param(orgId).query(String.class).optional().orElse(null);
        if (id != null) {
            return id;
        }
        return (String) db.insert(com.inventoryerp.core.domain.Partner.class, Obj.of("organizationId", orgId,
                "code", "WALKIN", "name", "Walk-in Customer", "isCustomer", true, "isCompany", false)).get("id");
    }

    /**
     * POS W8 (owner decision 2026-11-30): a table order's kitchen tickets read "T101 · ORD-…", so the waiter's "Ready"
     * badge and the KDS name the table; other orders keep the order number (Nest: the order number only).
     */
    private String ticketLabel(Map<String, Object> order) {
        String number = (String) order.get("orderNumber");
        Object tableId = order.get("tableId");
        if (tableId == null) {
            return number;
        }
        String name = jdbc.sql("SELECT name FROM \"PosTable\" WHERE id = ? AND \"organizationId\" = ?")
                .params(tableId, org()).query(String.class).optional().orElse(null);
        return name == null || name.isBlank() ? number : name + " · " + number;
    }

}
