package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.lossprevention.application.LpCommands.EventInput;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Projects this ERP's own records into the event ledger (ADR-S077 §4). It only reads POS, cash, kitchen, beverage and
 * stock tables and writes ledger events through the same ingest as an outside sender.
 *
 * <p>Each source is swept by a cursor on its timestamp, re-reading a short overlap so a row committed late is not
 * missed. A row read twice is stored once: its {@code sourceEventId} is derived from the row.
 */
@Service
public class LpProjectionService {

    private static final Logger log = LoggerFactory.getLogger(LpProjectionService.class);

    public static final String SOURCE = "erp-pos";
    static final int PAGE = 500;
    static final Duration OVERLAP = Duration.ofMinutes(5);

    public static final String SALES = "sales";
    public static final String VOIDS = "voids";
    public static final String CANCELLATIONS = "cancellations";
    public static final String REFUNDS = "refunds";
    public static final String OVERRIDES = "overrides";
    public static final String CASH_SESSIONS = "cash_sessions";
    public static final String KITCHEN = "kitchen";
    public static final String STOCK_COUNTS = "stock_counts";
    /** Drawer movements a person made: pay-ins, pay-outs, supplier payments and adjustments (LP2). */
    public static final String CASH_MOVEMENTS = "cash_movements";
    /** Stock ledger lines at the locations a {@code storage} zone watches (LP5): what V-S1 compares with. */
    public static final String STOCK_MOVEMENTS = "stock_movements";
    /** Drawer openings the POS recorded ({@code CashDrawerOpening}, LP2b): what C11 counts and V-C1 accepts. */
    public static final String DRAWER_OPENINGS = "drawer_openings";
    /** Cart lines removed before they reached the kitchen ({@code PosCartLineRemoval}, AI-0 / ADR-S102). */
    public static final String CART_REMOVALS = "cart_removals";
    /** Bill prints and reprints of POS invoices ({@code DocumentPrintLog}, AI-1). */
    public static final String PRINTS = "prints";
    /** Split bills, table and order transfers, and PIN sign-ins, from the audit log (AI-1). */
    public static final String POS_AUDIT = "pos_audit";
    /** Tips taken and paid out ({@code PosTip}, AI-1). */
    public static final String TIPS = "tips";
    public static final List<String> SOURCES = List.of(SALES, VOIDS, CANCELLATIONS, REFUNDS, OVERRIDES,
            CASH_SESSIONS, KITCHEN, STOCK_COUNTS, CASH_MOVEMENTS, STOCK_MOVEMENTS, DRAWER_OPENINGS, CART_REMOVALS, PRINTS,
            POS_AUDIT, TIPS);
    /** The till of a cash session is its {@code CashRegister}; it is sent as {@code payload.tillId} (LP2). */
    private static final String TILL_JOIN = " LEFT JOIN \"CashSession\" cs ON cs.id = %s.\"cashSessionId\"";

    private final JdbcClient jdbc;
    private final LpLedgerService ledger;
    private final LpSettingsService settings;
    private final JsonMapper mapper;
    private final Clock clock = Clock.systemUTC();

    public LpProjectionService(JdbcClient jdbc, LpLedgerService ledger, LpSettingsService settings,
            JsonMapper mapper) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.settings = settings;
        this.mapper = mapper;
    }

    /** Sweeps every source for the caller's organization. One failing source does not stop the others. */
    public Map<String, Object> sweepAll() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String source : SOURCES) {
            out.put(source, sweep(source));
        }
        return out;
    }

    /** Sweeps one source from its cursor. Returns what was read and stored, or the error. */
    public Map<String, Object> sweep(String source) {
        try {
            String org = LpScope.org();
            Instant start = jdbc.sql("SELECT \"cursorAt\" FROM \"LpProjectionCursor\" WHERE \"organizationId\" = ? AND"
                    + " source = ?").params(org, source).query(java.sql.Timestamp.class).optional()
                    .map(t -> (Instant) SqlRows.value(t))
                    .orElseGet(() -> clock.instant().minus(Duration.ofDays(
                            settings.effective(null).get(LpSettingsService.BACKFILL_DAYS))));
            List<Map<String, Object>> rows = rows(source, org, start);
            List<EventInput> events = events(source, org, rows);
            Map<String, Object> result = events.isEmpty() ? Obj.of("accepted", 0, "duplicates", 0, "rejected", 0)
                    : ingest(events);
            Instant next = start;
            if (!rows.isEmpty()) {
                Instant last = (Instant) rows.getLast().get("ts");
                // A full page continues from its last row; otherwise re-read the overlap next time.
                Instant candidate = rows.size() >= PAGE ? last : last.minus(OVERLAP);
                next = candidate.isAfter(start) ? candidate : start;
            } else if (STOCK_MOVEMENTS.equals(source)) {
                // The stock ledger is large and most of it is not read: nothing found means nothing to read again
                // before the overlap, so the next sweep does not scan the same lines.
                Instant candidate = clock.instant().minus(OVERLAP);
                next = candidate.isAfter(start) ? candidate : start;
            }
            jdbc.sql("INSERT INTO \"LpProjectionCursor\" (\"organizationId\", source, \"cursorAt\") VALUES (?, ?, ?)"
                    + " ON CONFLICT (\"organizationId\", source) DO UPDATE SET \"cursorAt\" = EXCLUDED.\"cursorAt\","
                    + " \"updatedAt\" = CURRENT_TIMESTAMP").params(org, source, SqlRows.ts(next)).update();
            return Obj.of("scanned", rows.size(), "events", events.size(), "accepted", result.get("accepted"),
                    "duplicates", result.get("duplicates"), "rejected", result.get("rejected"), "rejections",
                    rejections(result), "error", null);
        } catch (RuntimeException err) {
            log.error("loss-prevention projection of {} failed: {}", source, err.toString());
            return Obj.of("scanned", 0, "events", 0, "accepted", 0, "duplicates", 0, "rejected", 0, "rejections",
                    List.of(), "error", err.toString());
        }
    }

    private Map<String, Object> ingest(List<EventInput> events) {
        Map<String, Object> total = Obj.of("accepted", 0, "duplicates", 0, "rejected", 0, "results",
                new ArrayList<Map<String, Object>>());
        for (int i = 0; i < events.size(); i += LpCommands.MAX_BATCH) {
            Map<String, Object> r = ledger.ingest(events.subList(i, Math.min(events.size(), i + LpCommands.MAX_BATCH)),
                    false);
            for (String k : new String[] {"accepted", "duplicates", "rejected"}) {
                total.put(k, (Integer) total.get(k) + (Integer) r.get(k));
            }
            results(total).addAll(results(r));
        }
        return total;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> results(Map<String, Object> r) {
        Object v = r.get("results");
        return v == null ? new ArrayList<>() : (List<Map<String, Object>>) v;
    }

    /** The first few refusals, so a mapping mistake is visible instead of silent. */
    private static List<Map<String, Object>> rejections(Map<String, Object> result) {
        return results(result).stream().filter(r -> LpLedgerService.REJECTED.equals(r.get("status"))).limit(5)
                .toList();
    }

    // ------------------------------------------------------------------ source rows

    private List<Map<String, Object>> rows(String source, String org, Instant start) {
        if (STOCK_MOVEMENTS.equals(source)) {
            return stockMovementRows(org, start);
        }
        String sql = switch (source) {
            case SALES -> "SELECT i.id, i.\"invoiceNumber\", i.\"deviceId\", i.\"orderId\", i.\"branchId\","
                    + " i.\"cashSessionId\", i.\"businessDate\", i.subtotal, i.\"discountTotal\", i.\"taxAmount\","
                    + " i.\"totalAmount\", coalesce(i.\"postedBy\", i.\"createdBy\") AS actor, i.\"postedAt\" AS ts,"
                    + " cs.\"cashRegisterId\" AS \"tillId\", (SELECT o.\"tableId\" FROM \"Order\" o WHERE o.id ="
                    + " i.\"orderId\") AS \"tableId\", (SELECT o.\"orderType\"::text FROM \"Order\" o WHERE o.id ="
                    + " i.\"orderId\") AS \"orderType\", i.\"discountReason\", i.\"discountSource\","
                    + " i.\"discountAppliedBy\", i.\"discountApprovedBy\" FROM \"Invoice\" i" + TILL_JOIN.formatted("i")
                    + " WHERE i.\"organizationId\" = ? AND i.\"cashSessionId\" IS NOT NULL AND"
                    + " i.\"postedAt\" IS NOT NULL AND i.\"postedAt\" >= ? ORDER BY i.\"postedAt\", i.id";
            case VOIDS -> "SELECT oi.id, oi.\"orderId\", oi.description, oi.quantity, oi.\"unitPrice\", oi.cancelled,"
                    + " oi.\"cancelReason\", oi.\"voidedBy\", oi.\"voidApprovedBy\", oi.\"voidedQty\","
                    + " oi.\"kitchenPrintedQty\", coalesce(oi.\"cancelledAt\", oi.\"updatedAt\") AS at, oi.\"updatedAt\""
                    + " AS ts, o.\"branchId\", o.\"cashSessionId\", o.\"deviceId\", cs.\"cashRegisterId\" AS \"tillId\""
                    + " FROM \"OrderItem\" oi JOIN \"Order\" o ON o.id = oi.\"orderId\"" + TILL_JOIN.formatted("o")
                    + " WHERE oi.\"organizationId\" = ? AND (oi.cancelled = true OR"
                    + " coalesce(oi.\"voidedQty\", 0) > 0) AND oi.\"updatedAt\" >= ? ORDER BY oi.\"updatedAt\", oi.id";
            case CANCELLATIONS -> "SELECT o.id, o.\"branchId\", o.\"cashSessionId\", o.\"deviceId\", o.\"cancelReason\","
                    + " o.\"cancelledBy\", o.\"cancelledAt\" AS ts, cs.\"cashRegisterId\" AS \"tillId\" FROM \"Order\" o"
                    + TILL_JOIN.formatted("o") + " WHERE o.\"organizationId\" = ? AND"
                    + " o.status::text = 'cancelled' AND o.\"cancelledAt\" IS NOT NULL AND o.\"cancelledAt\" >= ?"
                    + " ORDER BY o.\"cancelledAt\", o.id";
            case REFUNDS -> "SELECT r.id, r.\"invoiceId\", r.\"cashSessionId\", r.amount, r.reason, r.payments::text AS payments,"
                    + " r.\"stockDisposition\", r.\"approvedById\", r.\"createdBy\", r.\"createdAt\" AS ts,"
                    + " i.\"branchId\", i.\"orderId\", i.\"deviceId\", coalesce(i.\"postedBy\", i.\"createdBy\") AS"
                    + " \"originalActor\", cs.\"cashRegisterId\" AS \"tillId\" FROM \"PosRefund\" r LEFT JOIN \"Invoice\" i"
                    + " ON i.id = r.\"invoiceId\"" + TILL_JOIN.formatted("r") + " WHERE r.\"organizationId\" = ? AND"
                    + " r.\"createdAt\" >= ? ORDER BY r.\"createdAt\", r.id";
            case OVERRIDES -> "SELECT g.id, g.\"cashierId\", g.\"managerId\", g.\"overrideKind\", g.endpoint,"
                    + " g.\"createdAt\" AS ts, u.\"defaultBranchId\" AS \"branchId\" FROM \"PosApprovalGrant\" g LEFT"
                    + " JOIN \"User\" u ON u.id = g.\"cashierId\" WHERE g.\"organizationId\" = ? AND g.\"createdAt\" >= ?"
                    + " ORDER BY g.\"createdAt\", g.id";
            case CASH_SESSIONS -> "SELECT s.id, s.\"branchId\", s.\"userId\", s.status::text AS status, s.\"deviceId\","
                    + " s.\"openedAt\", s.\"businessDate\", s.\"closedAt\", s.\"openingFloat\", s.\"closingCounted\","
                    + " s.\"closingExpected\", s.\"closingDifference\", s.\"varianceReason\", s.\"varianceStatus\","
                    + " s.\"cashRegisterId\" AS \"tillId\", s.\"updatedAt\" AS ts FROM \"CashSession\" s WHERE"
                    + " s.\"organizationId\" = ? AND s.\"updatedAt\" >= ? ORDER BY s.\"updatedAt\", s.id";
            case KITCHEN -> "SELECT k.id, k.\"orderId\", k.\"invoiceId\", k.\"ticketNo\", k.station, k.status::text AS"
                    + " status, k.\"startedAt\", k.\"readyAt\", k.\"servedAt\", k.\"startedBy\", k.\"readyBy\","
                    + " k.\"recallCount\", k.\"recallReason\", k.\"createdAt\", k.\"updatedAt\" AS ts, o.\"branchId\","
                    + " k.\"orderType\", o.\"tableId\", (SELECT sum(CASE WHEN (it ->> 'quantity')"
                    + " ~ '^[0-9]+(\\.[0-9]+){0,1}$' THEN"
                    + " (it ->> 'quantity')::numeric ELSE 1 END) FROM"
                    + " jsonb_array_elements(CASE WHEN jsonb_typeof(k.items::jsonb) = 'array' THEN k.items::jsonb ELSE"
                    + " '[]'::jsonb END) it WHERE coalesce(it ->> 'cancelled', 'false') <> 'true') AS \"itemCount\" FROM"
                    + " \"KitchenTicket\" k LEFT JOIN \"Order\" o ON o.id = k.\"orderId\" WHERE k.\"organizationId\" = ?"
                    + " AND k.\"updatedAt\" >= ? ORDER BY k.\"updatedAt\", k.id";
            case STOCK_COUNTS -> "SELECT s.id, s.\"countCode\", s.\"locationId\", s.\"startedAt\", s.\"submittedById\","
                    + " s.\"submittedAt\" AS ts, l.\"branchId\" FROM \"BottleCountSession\" s LEFT JOIN"
                    + " \"InventoryLocation\" l ON l.id = s.\"locationId\" WHERE s.\"organizationId\" = ? AND"
                    + " s.\"deletedAt\" IS NULL AND s.status IN ('submitted', 'approved') AND s.\"submittedAt\" IS NOT"
                    + " NULL AND s.\"submittedAt\" >= ? ORDER BY s.\"submittedAt\", s.id";
            case CASH_MOVEMENTS -> "SELECT m.id, m.\"cashSessionId\", m.\"movementType\"::text AS kind, m.amount,"
                    + " m.reason, m.\"reversalOfMovementId\", m.\"performedBy\", m.\"createdAt\" AS ts, cs.\"branchId\","
                    + " cs.\"deviceId\", cs.\"businessDate\", cs.\"cashRegisterId\" AS \"tillId\" FROM \"CashMovement\" m"
                    + TILL_JOIN.formatted("m") + " WHERE m.\"organizationId\" = ? AND m.\"movementType\"::text IN"
                    + " ('pay_in', 'pay_out', 'supplier_payment', 'adjustment') AND m.\"createdAt\" >= ? ORDER BY"
                    + " m.\"createdAt\", m.id";
            // Read by when the row was written, so an opening synced late with an earlier occurredAt is not skipped.
            case DRAWER_OPENINGS -> "SELECT d.id, d.\"cashSessionId\", d.\"cashRegisterId\" AS \"tillId\", d.\"userId\","
                    + " d.reason, d.note, d.\"referenceType\", d.\"referenceId\", d.\"occurredAt\","
                    + " d.\"createdAt\" AS ts, d.\"branchId\", cs.\"deviceId\", cs.\"businessDate\" FROM"
                    + " \"CashDrawerOpening\" d" + TILL_JOIN.formatted("d") + " WHERE d.\"organizationId\" = ? AND"
                    + " d.\"createdAt\" >= ? ORDER BY d.\"createdAt\", d.id";
            // Read by when the row was written, so a removal synced late with an earlier occurredAt is not skipped.
            case CART_REMOVALS -> "SELECT c.id, c.\"cashSessionId\", c.\"cashRegisterId\" AS \"tillId\", c.\"userId\","
                    + " c.\"cartRef\", c.\"productId\", c.\"menuItemId\", c.description, c.action, c.stage,"
                    + " c.\"billPrinted\", c.\"previousQuantity\", c.\"newQuantity\", c.\"unitPrice\", c.amount,"
                    + " c.\"occurredAt\", c.\"createdAt\" AS ts, coalesce(c.\"branchId\", cs.\"branchId\") AS \"branchId\","
                    + " coalesce(cs.\"deviceId\", c.\"deviceId\") AS \"deviceId\", cs.\"businessDate\" FROM"
                    + " \"PosCartLineRemoval\" c" + TILL_JOIN.formatted("c") + " WHERE c.\"organizationId\" = ? AND"
                    + " c.\"createdAt\" >= ? ORDER BY c.\"createdAt\", c.id";
            case PRINTS -> "SELECT p.id, p.\"invoiceId\", p.type, p.action, p.copies, p.\"printedById\", p.reason,"
                    + " p.\"createdAt\" AS ts, i.\"branchId\", i.\"orderId\", i.\"deviceId\", i.\"cashSessionId\","
                    + " i.\"totalAmount\", i.\"postedAt\", cs.\"cashRegisterId\" AS \"tillId\", cs.\"businessDate\" FROM"
                    + " \"DocumentPrintLog\" p JOIN \"Invoice\" i ON i.id = p.\"invoiceId\"" + TILL_JOIN.formatted("i")
                    + " WHERE p.\"organizationId\" = ? AND p.type IN ('BILL', 'RECEIPT') AND p.\"createdAt\" >= ?"
                    + " ORDER BY p.\"createdAt\", p.id";
            case POS_AUDIT -> "SELECT a.id, a.entity, a.\"entityId\", a.action::text AS action, a.\"newValues\"::text"
                    + " AS \"newValues\", a.\"actorId\", a.\"createdAt\" AS ts, u.\"defaultBranchId\" AS \"branchId\""
                    + " FROM \"AuditLog\" a LEFT JOIN \"User\" u ON u.id = a.\"actorId\" WHERE a.\"organizationId\" = ?"
                    + " AND ((a.entity = 'SplitBill' AND a.action::text IN ('create', 'merge', 'delete', 'cancel'))"
                    + " OR (a.entity IN ('PosTable', 'Order') AND a.action::text = 'transfer')"
                    + " OR (a.entity = 'User' AND a.action::text IN ('login', 'logout') AND a.\"newValues\" ->>"
                    + " 'posLogin' = 'true')) AND a.\"createdAt\" >= ? ORDER BY a.\"createdAt\", a.id";
            case TIPS -> "SELECT t.id, t.kind, t.\"invoiceId\", t.\"paymentMethod\", t.amount, t.\"staffUserId\","
                    + " t.reason, t.\"createdBy\", t.\"cashSessionId\", t.\"createdAt\" AS ts, coalesce(t.\"branchId\","
                    + " cs.\"branchId\") AS \"branchId\", cs.\"deviceId\", cs.\"businessDate\", cs.\"cashRegisterId\""
                    + " AS \"tillId\" FROM \"PosTip\" t" + TILL_JOIN.formatted("t") + " WHERE t.\"organizationId\" = ?"
                    + " AND t.\"createdAt\" >= ? ORDER BY t.\"createdAt\", t.id";
            default -> throw new IllegalArgumentException("Unknown projection source " + source);
        };
        return SqlRows.list(jdbc.sql(sql + " LIMIT " + PAGE).params(org, SqlRows.ts(start)));
    }

    private List<EventInput> events(String source, String org, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        return switch (source) {
            case SALES -> sales(org, rows);
            case VOIDS -> map(rows, this::voided);
            case CANCELLATIONS -> cancellations(org, rows);
            case REFUNDS -> map(rows, this::refund);
            case OVERRIDES -> map(rows, this::override);
            case CASH_SESSIONS -> flat(rows, this::cashSession);
            case KITCHEN -> flat(rows, this::kitchen);
            case CASH_MOVEMENTS -> map(rows, this::cashMovement);
            case STOCK_MOVEMENTS -> map(rows, this::stockMovement);
            case DRAWER_OPENINGS -> map(rows, this::drawerOpening);
            case CART_REMOVALS -> map(rows, this::cartRemoval);
            case PRINTS -> map(rows, this::print);
            case POS_AUDIT -> map(rows, this::posAudit);
            case TIPS -> map(rows, this::tip);
            default -> stockCounts(org, rows);
        };
    }

    private static List<EventInput> map(List<Map<String, Object>> rows, Function<Map<String, Object>, EventInput> f) {
        return rows.stream().map(f).toList();
    }

    private static List<EventInput> flat(List<Map<String, Object>> rows,
            Function<Map<String, Object>, List<EventInput>> f) {
        List<EventInput> out = new ArrayList<>();
        rows.forEach(r -> out.addAll(f.apply(r)));
        return out;
    }

    // ------------------------------------------------------------------ event building

    private static String s(Map<String, Object> r, String key) {
        Object v = r.get(key);
        return v == null || String.valueOf(v).isBlank() ? null : String.valueOf(v);
    }

    private static BigDecimal n(Map<String, Object> r, String key) {
        return LpNumbers.zeroIfNull(LpNumbers.decimal(r.get(key)));
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    /** One event of this ERP. The event id is derived from the source id, so a re-read is the same event. */
    private EventInput event(String type, String sourceEventId, Map<String, Object> ids, Instant occurredAt,
            LocalDate businessDate, String level, String evidenceSource, String status, Map<String, Object> payload) {
        return new EventInput(UUID.nameUUIDFromBytes((SOURCE + "|" + sourceEventId).getBytes(StandardCharsets.UTF_8))
                .toString(), SOURCE, sourceEventId, (String) ids.get("branchId"), (String) ids.get("deviceId"),
                (String) ids.get("actorId"), (String) ids.get("transactionId"), (String) ids.get("orderId"),
                (String) ids.get("ticketId"), (String) ids.get("lineId"), (String) ids.get("sessionId"),
                businessDate == null ? null : businessDate.toString(), occurredAt.toString(), 1, type,
                mapper.valueToTree(payload), level, evidenceSource, status, "observed".equals(status)
                        ? BigDecimal.ONE : null);
    }

    private static String[] ids(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> (String) r.get("id")).toArray(String[]::new);
    }

    private List<EventInput> sales(String org, List<Map<String, Object>> rows) {
        // LP3: what each line drew through its recipe, from the snapshot taken at the sale.
        Map<String, List<Map<String, Object>>> ingredients = new LinkedHashMap<>();
        for (Map<String, Object> g : SqlRows.list(jdbc.sql("SELECT \"invoiceItemId\", \"productId\","
                + " coalesce(\"baseQuantity\", quantity) AS quantity, \"totalValue\" FROM"
                + " \"InvoiceItemRecipeIngredient\" WHERE \"organizationId\" = ? AND \"invoiceId\" = ANY(?::text[])"
                + " ORDER BY \"invoiceItemId\", id").params(org, ids(rows)))) {
            ingredients.computeIfAbsent((String) g.get("invoiceItemId"), k -> new ArrayList<>()).add(Obj.of(
                    "productId", g.get("productId"), "quantity", g.get("quantity"), "totalValue",
                    g.get("totalValue")));
        }
        Map<String, List<Map<String, Object>>> lines = new LinkedHashMap<>();
        // AI-1: the discount's reason, source and approver; the service-charge line kind (ADR-S099).
        Map<String, List<Map<String, Object>>> discounted = new LinkedHashMap<>();
        Map<String, BigDecimal> serviceCharge = new LinkedHashMap<>();
        for (Map<String, Object> l : SqlRows.list(jdbc.sql("SELECT id, \"invoiceId\", \"productId\", description,"
                + " quantity, \"unitPrice\", \"discountAmount\", \"discountPercent\", \"discountReason\","
                + " \"discountSource\", \"discountAppliedBy\", \"discountApprovedBy\", \"lineKind\", total FROM"
                + " \"InvoiceItem\" WHERE \"organizationId\" = ? AND \"invoiceId\" = ANY(?::text[]) ORDER BY"
                + " \"lineNumber\", id").params(org, ids(rows)))) {
            String invoice = (String) l.get("invoiceId");
            if ("service_charge".equals(l.get("lineKind"))) {
                serviceCharge.merge(invoice, n(l, "total"), BigDecimal::add);
            }
            lines.computeIfAbsent(invoice, k -> new ArrayList<>()).add(Obj.of("lineId",
                    l.get("id"), "productId", l.get("productId"), "description", l.get("description"), "quantity",
                    l.get("quantity"), "unitPrice", l.get("unitPrice"), "discountAmount", l.get("discountAmount"),
                    "total", l.get("total"), "lineKind", l.get("lineKind"), "ingredients",
                    ingredients.getOrDefault((String) l.get("id"), List.of())));
            if (n(l, "discountAmount").signum() > 0) {
                BigDecimal original = LpNumbers.round(n(l, "quantity").multiply(n(l, "unitPrice")));
                discounted.computeIfAbsent(invoice, k -> new ArrayList<>()).add(Obj.of("lineId", l.get("id"),
                        "description", l.get("description"), "originalAmount", original, "discountAmount",
                        n(l, "discountAmount"), "finalAmount", original.subtract(n(l, "discountAmount")),
                        "discountPercent", l.get("discountPercent"), "reason", l.get("discountReason"), "source",
                        l.get("discountSource"), "appliedById", l.get("discountAppliedBy"), "approvedById",
                        l.get("discountApprovedBy")));
            }
        }
        // AI-1: how each sale was paid (C15 compares a cash refund with a card sale).
        Map<String, List<Map<String, Object>>> payments = new LinkedHashMap<>();
        for (Map<String, Object> p : SqlRows.list(jdbc.sql("SELECT a.\"invoiceId\", p.\"paymentMethod\" AS method,"
                + " sum(a.amount) AS amount FROM \"PaymentAllocation\" a JOIN \"Payment\" p ON p.id = a.\"paymentId\""
                + " WHERE a.\"organizationId\" = ? AND a.\"invoiceId\" = ANY(?::text[]) AND p.\"voidedAt\" IS NULL"
                + " GROUP BY a.\"invoiceId\", p.\"paymentMethod\" ORDER BY a.\"invoiceId\", p.\"paymentMethod\"")
                .params(org, ids(rows)))) {
            payments.computeIfAbsent((String) p.get("invoiceId"), k -> new ArrayList<>()).add(Obj.of("method",
                    p.get("method"), "amount", n(p, "amount")));
        }
        List<EventInput> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String id = s(r, "id");
            out.add(event(LpEventTypes.SALE_COMPLETED, "invoice:" + id, Obj.of("branchId", s(r, "branchId"),
                    "deviceId", s(r, "deviceId"), "actorId", s(r, "actor"), "transactionId", id, "orderId",
                    s(r, "orderId"), "sessionId", s(r, "cashSessionId")), (Instant) r.get("ts"),
                    (LocalDate) r.get("businessDate"), "order", "pos", "observed",
                    Obj.of("invoiceNumber", r.get("invoiceNumber"), "subtotal", n(r, "subtotal"), "discountTotal",
                            n(r, "discountTotal"), "taxAmount", n(r, "taxAmount"), "total", n(r, "totalAmount"),
                            "lines", lines.getOrDefault(id, List.of()), "tillId", s(r, "tillId"), "tableId",
                            s(r, "tableId"), "orderType", s(r, "orderType"), "serviceCharge",
                            serviceCharge.getOrDefault(id, BigDecimal.ZERO), "payments",
                            payments.getOrDefault(id, List.of()))));
            // AI-1: one discount.applied per sale with a discount, with what it cost and who approved it.
            List<Map<String, Object>> dl = discounted.getOrDefault(id, List.of());
            if (!dl.isEmpty() || n(r, "discountTotal").signum() > 0) {
                out.add(event(LpEventTypes.DISCOUNT_APPLIED, "invoice-discount:" + id, Obj.of("branchId",
                        s(r, "branchId"), "deviceId", s(r, "deviceId"), "actorId", s(r, "actor"), "transactionId", id,
                        "orderId", s(r, "orderId"), "sessionId", s(r, "cashSessionId")), (Instant) r.get("ts"),
                        (LocalDate) r.get("businessDate"), "order", "pos", "observed", Obj.of("discountTotal",
                                n(r, "discountTotal"), "subtotal", n(r, "subtotal"), "total", n(r, "totalAmount"),
                                "reason", r.get("discountReason"), "source", r.get("discountSource"), "appliedById",
                                r.get("discountAppliedBy"), "approvedById", r.get("discountApprovedBy"), "lines", dl,
                                "tillId", s(r, "tillId"))));
            }
        }
        return out;
    }

    private EventInput voided(Map<String, Object> r) {
        BigDecimal voidedQty = n(r, "voidedQty");
        BigDecimal quantity = voidedQty.signum() > 0 ? voidedQty : n(r, "quantity");
        return event(LpEventTypes.SALE_LINE_VOIDED, "order-item-void:" + s(r, "id") + ":" + plain(quantity),
                Obj.of("branchId", s(r, "branchId"), "deviceId", s(r, "deviceId"), "actorId", s(r, "voidedBy"),
                        "orderId", s(r, "orderId"), "lineId", s(r, "id"), "sessionId", s(r, "cashSessionId")),
                (Instant) r.get("at"), null, "item", "pos", "observed",
                Obj.of("quantity", quantity, "firedQuantity", n(r, "kitchenPrintedQty"), "whole",
                        Boolean.TRUE.equals(r.get("cancelled")), "reason", r.get("cancelReason"), "approvedById",
                        r.get("voidApprovedBy"), "description", r.get("description"), "amount",
                        LpNumbers.round(quantity.multiply(n(r, "unitPrice"))), "tillId", s(r, "tillId")));
    }

    private List<EventInput> cancellations(String org, List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> fired = new LinkedHashMap<>();
        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        for (Map<String, Object> l : SqlRows.list(jdbc.sql("SELECT \"orderId\", description, quantity, \"unitPrice\","
                + " \"kitchenPrintedQty\" FROM \"OrderItem\" WHERE \"organizationId\" = ? AND \"orderId\" ="
                + " ANY(?::text[]) AND coalesce(\"kitchenPrintedQty\", 0) > 0 ORDER BY \"lineNumber\", id")
                .params(org, ids(rows)))) {
            String order = (String) l.get("orderId");
            fired.computeIfAbsent(order, k -> new ArrayList<>()).add(Obj.of("description", l.get("description"),
                    "quantity", l.get("quantity"), "firedQuantity", l.get("kitchenPrintedQty")));
            amounts.merge(order, n(l, "kitchenPrintedQty").multiply(n(l, "unitPrice")), BigDecimal::add);
        }
        List<EventInput> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String id = s(r, "id");
            out.add(event(LpEventTypes.ORDER_CANCELLED, "order-cancel:" + id, Obj.of("branchId", s(r, "branchId"),
                    "deviceId", s(r, "deviceId"), "actorId", s(r, "cancelledBy"), "orderId", id, "sessionId",
                    s(r, "cashSessionId")), (Instant) r.get("ts"), null, "order", "pos", "observed",
                    Obj.of("reason", r.get("cancelReason"), "firedLines", fired.getOrDefault(id, List.of()),
                            "firedAmount", amounts.containsKey(id) ? LpNumbers.round(amounts.get(id)) : null,
                            "tillId", s(r, "tillId"))));
        }
        return out;
    }

    private EventInput refund(Map<String, Object> r) {
        return event(LpEventTypes.REFUND_ISSUED, "pos-refund:" + s(r, "id"), Obj.of("branchId", s(r, "branchId"),
                "deviceId", s(r, "deviceId"), "actorId", s(r, "createdBy"), "transactionId", s(r, "invoiceId"),
                "orderId", s(r, "orderId"), "sessionId", s(r, "cashSessionId")), (Instant) r.get("ts"), null,
                "order", "pos", "observed", Obj.of("amount", n(r, "amount"), "reason", r.get("reason"),
                        "stockDisposition", r.get("stockDisposition"), "approvedById", r.get("approvedById"),
                        "originalActorId", r.get("originalActor"), "tillId", s(r, "tillId"), "methods",
                        refundMethods(r.get("payments"))));
    }

    /** AI-1: the methods a refund paid back with, from its {@code payments} JSON. */
    private List<String> refundMethods(Object json) {
        List<String> out = new ArrayList<>();
        if (json == null) {
            return out;
        }
        try {
            tools.jackson.databind.JsonNode node = mapper.readTree(String.valueOf(json));
            if (node.isArray()) {
                for (tools.jackson.databind.JsonNode p : node) {
                    String m = p.path("method").asString(null);
                    if (m != null && !out.contains(m)) {
                        out.add(m);
                    }
                }
            }
        } catch (RuntimeException e) {
            // A malformed payments column projects without methods; C15 then skips the refund.
        }
        return out;
    }

    /** AI-1: a bill printed, or a bill or receipt printed again. */
    private EventInput print(Map<String, Object> r) {
        boolean reprint = "REPRINT".equals(r.get("action"));
        String type = reprint ? LpEventTypes.RECEIPT_REPRINTED : "BILL".equals(r.get("type"))
                ? LpEventTypes.BILL_PRINTED : LpEventTypes.RECEIPT_PRINTED;
        return event(type, "print-log:" + s(r, "id"), Obj.of("branchId", s(r, "branchId"), "deviceId",
                s(r, "deviceId"), "actorId", s(r, "printedById"), "transactionId", s(r, "invoiceId"), "orderId",
                s(r, "orderId"), "sessionId", s(r, "cashSessionId")), (Instant) r.get("ts"),
                (LocalDate) r.get("businessDate"), "order", "pos", "observed", Obj.of("document",
                        String.valueOf(r.get("type")).toLowerCase(java.util.Locale.ROOT), "copies", r.get("copies"),
                        "reason", r.get("reason"), "total", n(r, "totalAmount"), "paid", r.get("postedAt") != null,
                        "tillId", s(r, "tillId")));
    }

    /** AI-1: a split bill, a table or order transfer, or a PIN sign-in, from the audit log. */
    private EventInput posAudit(Map<String, Object> r) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (r.get("newValues") != null) {
            try {
                tools.jackson.databind.JsonNode node = mapper.readTree(String.valueOf(r.get("newValues")));
                if (node.isObject()) {
                    node.properties().forEach(e -> values.put(e.getKey(), mapper.treeToValue(e.getValue(),
                            Object.class)));
                }
            } catch (RuntimeException e) {
                // Values that do not parse are left out; the event still carries what happened and who did it.
            }
        }
        String entity = s(r, "entity");
        String action = s(r, "action");
        Map<String, Object> ids = Obj.of("branchId", s(r, "branchId"), "actorId", s(r, "actorId"));
        Instant at = (Instant) r.get("ts");
        String sourceId = "audit:" + s(r, "id");
        if ("User".equals(entity)) {
            return event(LpEventTypes.STAFF_SESSION, sourceId, ids, at, null, "session", "pos", "observed",
                    Obj.of("kind", "login".equals(action) ? "login" : "logoff", "via", "pin"));
        }
        if ("SplitBill".equals(entity)) {
            Map<String, Object> withOrder = new LinkedHashMap<>(ids);
            withOrder.put("orderId", s(r, "entityId"));
            return event(LpEventTypes.BILL_SPLIT, sourceId, withOrder, at, null, "order", "pos", "observed",
                    Obj.of("action", action, "tableId", values.get("tableId"), "bills", values.get("added"),
                            "detail", values));
        }
        Map<String, Object> withOrder = new LinkedHashMap<>(ids);
        if ("Order".equals(entity)) {
            withOrder.put("orderId", s(r, "entityId"));
        }
        return event(LpEventTypes.ORDER_TRANSFERRED, sourceId, withOrder, at, null, "order", "pos", "observed",
                Obj.of("kind", values.getOrDefault("kind", "Order".equals(entity) ? "order" : "table"),
                        "fromTableId", "PosTable".equals(entity) ? s(r, "entityId") : values.get("from"),
                        "toTableId", values.getOrDefault("targetId", values.get("to")), "detail", values));
    }

    /** AI-1: a tip taken with a sale, or tips paid out to staff. */
    private EventInput tip(Map<String, Object> r) {
        boolean payout = "payout".equals(r.get("kind"));
        return event(payout ? LpEventTypes.TIP_PAID_OUT : LpEventTypes.TIP_RECORDED, "pos-tip:" + s(r, "id"),
                Obj.of("branchId", s(r, "branchId"), "deviceId", s(r, "deviceId"), "actorId", s(r, "createdBy"),
                        "transactionId", s(r, "invoiceId"), "sessionId", s(r, "cashSessionId")),
                (Instant) r.get("ts"), (LocalDate) r.get("businessDate"), "session", "pos", "observed",
                Obj.of("amount", n(r, "amount"), "method", r.get("paymentMethod"), "staffUserId",
                        r.get("staffUserId"), "reason", r.get("reason"), "tillId", s(r, "tillId")));
    }

    private EventInput override(Map<String, Object> r) {
        return event(LpEventTypes.OVERRIDE_APPROVED, "pos-approval:" + s(r, "id"), Obj.of("branchId",
                s(r, "branchId"), "actorId", s(r, "cashierId")), (Instant) r.get("ts"), null, "order", "pos",
                "observed", Obj.of("kind", r.get("overrideKind"), "approverId", r.get("managerId"), "endpoint",
                        r.get("endpoint")));
    }

    /** A pay-in, pay-out, supplier payment or adjustment at a till: the drawer was opened for it (LP2). */
    private EventInput cashMovement(Map<String, Object> r) {
        return event(LpEventTypes.CASH_MOVEMENT, "cash-movement:" + s(r, "id"), Obj.of("branchId", s(r, "branchId"),
                "deviceId", s(r, "deviceId"), "actorId", s(r, "performedBy"), "sessionId", s(r, "cashSessionId")),
                (Instant) r.get("ts"), (LocalDate) r.get("businessDate"), "session", "pos", "observed",
                Obj.of("kind", r.get("kind"), "amount", n(r, "amount"), "reason", r.get("reason"), "tillId",
                        s(r, "tillId"), "reversalOfMovementId", r.get("reversalOfMovementId")));
    }

    private EventInput drawerOpening(Map<String, Object> r) {
        return event(LpEventTypes.CASH_DRAWER_OPENED, "cash-drawer-opening:" + s(r, "id"), Obj.of("branchId",
                s(r, "branchId"), "deviceId", s(r, "deviceId"), "actorId", s(r, "userId"), "sessionId",
                s(r, "cashSessionId")), (Instant) r.get("occurredAt"), (LocalDate) r.get("businessDate"), "session",
                "pos", "observed", Obj.of("reason", r.get("reason"), "tillId", s(r, "tillId"), "note", r.get("note"),
                        "referenceType", r.get("referenceType"), "referenceId", r.get("referenceId")));
    }

    /** AI-0: a cart line removed or reduced before it was sent to the kitchen. Opens no case on its own. */
    private EventInput cartRemoval(Map<String, Object> r) {
        return event(LpEventTypes.SALE_LINE_REMOVED, "cart-line-removal:" + s(r, "id"), Obj.of("branchId",
                s(r, "branchId"), "deviceId", s(r, "deviceId"), "actorId", s(r, "userId"), "sessionId",
                s(r, "cashSessionId")), (Instant) r.get("occurredAt"), (LocalDate) r.get("businessDate"), "item",
                "pos", "observed", Obj.of("tillId", s(r, "tillId"), "action", r.get("action"), "stage",
                        r.get("stage"), "billPrinted", r.get("billPrinted"), "cartRef", r.get("cartRef"), "productId",
                        r.get("productId"), "menuItemId", r.get("menuItemId"), "description", r.get("description"),
                        "previousQuantity", r.get("previousQuantity"), "newQuantity", r.get("newQuantity"),
                        "unitPrice", r.get("unitPrice"), "amount", r.get("amount")));
    }

    private List<EventInput> cashSession(Map<String, Object> r) {
        String id = s(r, "id");
        Map<String, Object> ids = Obj.of("branchId", s(r, "branchId"), "deviceId", s(r, "deviceId"), "actorId",
                s(r, "userId"), "sessionId", id);
        LocalDate day = (LocalDate) r.get("businessDate");
        List<EventInput> out = new ArrayList<>();
        if (r.get("openedAt") != null) {
            out.add(event(LpEventTypes.CASH_SESSION_OPENED, "cash-session:" + id + ":opened", ids,
                    (Instant) r.get("openedAt"), day, "session", "pos", "observed", Obj.of("openingFloat",
                            n(r, "openingFloat"), "tillId", s(r, "tillId"))));
        }
        Instant closedAt = (Instant) r.get("closedAt");
        if (closedAt != null) {
            // A reopened session closes again at a new time: that is a new event, and the latest close counts.
            out.add(event(LpEventTypes.CASH_SESSION_CLOSED, "cash-session:" + id + ":closed:"
                    + closedAt.toEpochMilli(), ids, closedAt, day, "session", "pos", "observed",
                    Obj.of("expected", n(r, "closingExpected"), "counted", n(r, "closingCounted"), "difference",
                            n(r, "closingDifference"), "varianceReason", r.get("varianceReason"), "varianceStatus",
                            r.get("varianceStatus"), "tillId", s(r, "tillId"))));
            if ("reconciled".equals(r.get("status"))) {
                out.add(event(LpEventTypes.CASH_SESSION_RECONCILED, "cash-session:" + id + ":reconciled:"
                        + closedAt.toEpochMilli(), ids, (Instant) r.get("ts"), day, "session", "pos", "observed",
                        Obj.of("difference", n(r, "closingDifference"), "varianceStatus", r.get("varianceStatus"))));
            }
        }
        return out;
    }

    /**
     * A kitchen ticket's life. Stage changes come from the kitchen display, per ticket: they are {@code inferred} for
     * the items on the ticket. "Served" on the display is recorded as {@code dispatched}; delivery to the guest is a
     * different stage and is not claimed here.
     */
    private List<EventInput> kitchen(Map<String, Object> r) {
        String id = s(r, "id");
        boolean wasReady = r.get("readyAt") != null;
        List<EventInput> out = new ArrayList<>();
        Function<String, Map<String, Object>> ids = actor -> Obj.of("branchId", s(r, "branchId"), "actorId", actor,
                "transactionId", s(r, "invoiceId"), "orderId", s(r, "orderId"), "ticketId", id);
        out.add(event(LpEventTypes.KITCHEN_TICKET_CREATED, "kitchen-ticket:" + id + ":created", ids.apply(null),
                (Instant) r.get("createdAt"), null, "ticket", "kds", "observed", Obj.of("station", r.get("station"),
                        "ticketNo", r.get("ticketNo"), "itemCount", n(r, "itemCount"), "orderType",
                        r.get("orderType"), "tableId", s(r, "tableId"))));
        String[][] stages = {{"startedAt", "preparation_started", "startedBy"}, {"readyAt", "prepared", "readyBy"},
            {"servedAt", "dispatched", null}};
        for (String[] st : stages) {
            Instant at = (Instant) r.get(st[0]);
            if (at != null) {
                out.add(event(LpEventTypes.KITCHEN_STAGE, "kitchen-ticket:" + id + ":" + st[1] + ":"
                        + at.toEpochMilli(), ids.apply(st[2] == null ? null : s(r, st[2])), at, null, "ticket", "kds",
                        "inferred", Obj.of("stage", st[1], "station", r.get("station"), "itemCount",
                        n(r, "itemCount"))));
            }
        }
        int recalls = r.get("recallCount") == null ? 0 : ((Number) r.get("recallCount")).intValue();
        if (recalls > 0) {
            out.add(event(LpEventTypes.KITCHEN_STAGE, "kitchen-ticket:" + id + ":recall:" + recalls, ids.apply(null),
                    (Instant) r.get("ts"), null, "ticket", "kds", "inferred", Obj.of("stage", "remade", "station",
                            r.get("station"), "itemCount", n(r, "itemCount"), "recallCount", recalls, "recallReason",
                            r.get("recallReason"), "afterReady", wasReady)));
        }
        if ("cancelled".equals(r.get("status"))) {
            out.add(event(LpEventTypes.KITCHEN_STAGE, "kitchen-ticket:" + id + ":cancelled", ids.apply(null),
                    (Instant) r.get("ts"), null, "ticket", "kds", "inferred", Obj.of("stage", "cancelled", "station",
                            r.get("station"), "recallCount", recalls, "afterReady", wasReady)));
        }
        return out;
    }

    /**
     * Stock ledger lines (LP5) at the locations linked to a live {@code storage} zone, not cost adjustments, with a
     * quantity change. Only those: the stock ledger grows with every sale, and only a watched store room needs it.
     */
    private List<Map<String, Object>> stockMovementRows(String org, Instant start) {
        Map<String, String> branches = new LinkedHashMap<>();
        for (Map<String, Object> z : SqlRows.list(jdbc.sql("SELECT z.\"linkedId\" AS location, min(z.\"branchId\") AS"
                + " branch FROM \"LpZone\" z WHERE z.\"organizationId\" = ? AND z.\"zoneType\" = 'storage' AND"
                + " z.\"linkedType\" = 'location' AND z.\"linkedId\" IS NOT NULL AND z.\"retiredAt\" IS NULL GROUP BY"
                + " z.\"linkedId\"").param(org))) {
            branches.put((String) z.get("location"), (String) z.get("branch"));
        }
        if (branches.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT l.id, l.\"locationId\", l.\"productId\","
                + " l.\"variantId\", l.type::text AS kind, l.\"quantityChange\", l.\"referenceType\","
                + " l.\"referenceId\", l.\"performedBy\", l.\"createdAt\" AS ts, loc.\"branchId\" AS"
                + " \"locationBranchId\" FROM \"InventoryLedger\" l LEFT JOIN \"InventoryLocation\" loc ON loc.id ="
                + " l.\"locationId\" WHERE l.\"organizationId\" = ? AND l.\"locationId\" = ANY(?::text[]) AND"
                + " l.\"createdAt\" >= ? AND l.type::text <> 'cost_adjustment' AND l.\"quantityChange\" <> 0 ORDER BY"
                + " l.\"createdAt\", l.id LIMIT " + PAGE)
                .params(org, branches.keySet().toArray(String[]::new), SqlRows.ts(start)))) {
            Map<String, Object> row = new LinkedHashMap<>(r);
            String branch = s(r, "locationBranchId");
            row.put("branchId", branch != null ? branch : branches.get(s(r, "locationId")));
            rows.add(row);
        }
        return rows;
    }

    /** A stock ledger line at a watched store room: its location, direction and size, and the document it is of. */
    private EventInput stockMovement(Map<String, Object> r) {
        BigDecimal change = n(r, "quantityChange");
        return event(LpEventTypes.STOCK_MOVEMENT, "inventory-ledger:" + s(r, "id"), Obj.of("branchId",
                s(r, "branchId"), "actorId", s(r, "performedBy"), "lineId", s(r, "id")), (Instant) r.get("ts"), null,
                "item", "stock", "observed", Obj.of("locationId", s(r, "locationId"), "direction",
                        change.signum() < 0 ? "out" : "in", "quantity", change.abs(), "kind", r.get("kind"),
                        "productId", r.get("productId"), "variantId", r.get("variantId"), "referenceType",
                        r.get("referenceType"), "referenceId", r.get("referenceId")));
    }

    /**
     * One event per counted line of a submitted bottle count, with the figures that explain it: the previous count,
     * what the stock ledger moved in between, and what sales drew through their recipes (the snapshot taken at the
     * sale, so a later recipe change does not alter it). The count's own variance is passed on unchanged.
     */
    private List<EventInput> stockCounts(String org, List<Map<String, Object>> sessions) {
        List<EventInput> out = new ArrayList<>();
        for (Map<String, Object> s : sessions) {
            String session = s(s, "id");
            String location = s(s, "locationId");
            Instant startedAt = (Instant) s.get("startedAt");
            Map<String, Object> previous = SqlRows.one(jdbc.sql("SELECT id, \"startedAt\" FROM \"BottleCountSession\""
                    + " WHERE \"organizationId\" = ? AND \"locationId\" = ? AND \"deletedAt\" IS NULL AND status IN"
                    + " ('submitted', 'approved') AND \"startedAt\" < ? ORDER BY \"startedAt\" DESC LIMIT 1")
                    .params(org, location, SqlRows.ts(startedAt)));
            Map<String, BigDecimal> opening = new LinkedHashMap<>();
            Map<String, Map<String, Object>> movements = new LinkedHashMap<>();
            Map<String, BigDecimal> net = new LinkedHashMap<>();
            Map<String, BigDecimal> sold = new LinkedHashMap<>();
            if (previous != null) {
                Object from = SqlRows.ts((Instant) previous.get("startedAt"));
                Object to = SqlRows.ts(startedAt);
                for (Map<String, Object> l : SqlRows.list(jdbc.sql("SELECT \"productId\", \"countedMl\" FROM"
                        + " \"BottleCountLine\" WHERE \"sessionId\" = ? AND \"countedMl\" IS NOT NULL")
                        .param(previous.get("id")))) {
                    opening.put((String) l.get("productId"), n(l, "countedMl"));
                }
                for (Map<String, Object> m : SqlRows.list(jdbc.sql("SELECT \"productId\", type::text AS type,"
                        + " sum(\"quantityChange\") AS qty FROM \"InventoryLedger\" WHERE \"organizationId\" = ? AND"
                        + " \"locationId\" = ? AND \"createdAt\" >= ? AND \"createdAt\" < ? GROUP BY \"productId\", type")
                        .params(org, location, from, to))) {
                    String product = (String) m.get("productId");
                    movements.computeIfAbsent(product, k -> new LinkedHashMap<>()).put((String) m.get("type"),
                            n(m, "qty"));
                    net.merge(product, n(m, "qty"), BigDecimal::add);
                }
                for (Map<String, Object> m : SqlRows.list(jdbc.sql("SELECT \"productId\", sum(\"baseQuantity\") AS qty"
                        + " FROM \"InvoiceItemRecipeIngredient\" WHERE \"organizationId\" = ? AND \"createdAt\" >= ? AND"
                        + " \"createdAt\" < ? GROUP BY \"productId\"").params(org, from, to))) {
                    sold.put((String) m.get("productId"), n(m, "qty"));
                }
            }
            for (Map<String, Object> l : SqlRows.list(jdbc.sql("SELECT l.id, l.\"productId\", l.\"productName\","
                    + " l.\"systemMl\", l.\"countedMl\", l.\"varianceMl\", l.\"reasonCode\", l.reason, l.confidence,"
                    + " l.\"countedById\", p.\"varianceToleranceG\", p.\"conversionFactorMlPerG\" FROM"
                    + " \"BottleCountLine\" l LEFT JOIN \"Product\" p ON p.id = l.\"productId\" WHERE l.\"sessionId\" = ?"
                    + " AND l.\"countedMl\" IS NOT NULL ORDER BY l.id").param(session))) {
                String product = (String) l.get("productId");
                BigDecimal tolerance = n(l, "varianceToleranceG").multiply(n(l, "conversionFactorMlPerG"));
                String counter = s(l, "countedById");
                out.add(event(LpEventTypes.STOCK_COUNT_LINE, "bottle-count-line:" + s(l, "id"), Obj.of("branchId",
                        s(s, "branchId"), "actorId", counter != null ? counter : s(s, "submittedById"), "lineId",
                        s(l, "id"), "sessionId", session), (Instant) s.get("ts"), null, "session", "stock",
                        "observed", Obj.of("productId", product, "productName", l.get("productName"), "countCode",
                                s.get("countCode"), "locationId", location, "systemMl", n(l, "systemMl"), "countedMl",
                                n(l, "countedMl"), "varianceMl", n(l, "varianceMl"), "reasonCode",
                                l.get("reasonCode"), "reason", l.get("reason"), "confidence", l.get("confidence"),
                                "toleranceMl", tolerance.signum() > 0 ? LpNumbers.round(tolerance) : null,
                                "openingMl", opening.get(product), "ledgerNetMl",
                                previous == null ? null : net.getOrDefault(product, BigDecimal.ZERO), "movements",
                                movements.getOrDefault(product, Map.of()), "soldMl",
                                previous == null ? null : sold.getOrDefault(product, BigDecimal.ZERO))));
            }
        }
        return out;
    }
}
