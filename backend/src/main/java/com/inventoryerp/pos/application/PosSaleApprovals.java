package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.EffectiveTime;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.pos.application.PosLines.Resolved;
import com.inventoryerp.shared.web.ApiException;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * ADR-S113: who approved a sale with a price list chosen at the till ({@code PosSaleApproval}, rows are only added).
 *
 * <p>A manager approves a sale as it stands: its price list, customer, lines, prices and discounts, together its
 * fingerprint. The approval is kept with the order, so a parked sale can be paid later and by somebody else without a
 * second PIN. It stands for nothing else: a sale that changed has another fingerprint and needs a new approval, and one
 * approval pays for one sale ({@link #claim}). What a manager approved holds only while they are active and still have
 * the right.
 *
 * <p>A till without a connection checks the PIN by itself, and the server learns of it with the sale. That is the
 * till's word, not proof ({@link Reported}): it is kept as {@code till_reported}, with the till and the operation it
 * came with, and never as an approval the server checked.
 */
@Component
public class PosSaleApprovals {

    /** The approval kind of a price list the customer does not have anyway. */
    public static final String PRICE_LIST = "price_list";

    /** Input key: the {@link Kept} approval that stands for the sale being paid (an object, so no request has one). */
    static final String KEPT = "_keptApproval";
    /** Input key: what the offline till that made the sale says a manager approved ({@link Reported}, as above). */
    static final String REPORTED = "_reportedApproval";

    /** The kind of the audit row by which a bill says who approved its price list ({@link #noteOnBill}). */
    static final String ON_BILL = "price_list_approval";
    /** Who checked an approval: the server, or only the till. */
    private static final String BY_SERVER = "server_checked";
    private static final String BY_TILL = "till_reported";

    /** The kinds of approval in the words of the offline sales review. */
    private static final Map<String, String> KIND_NAMES = Map.of(PRICE_LIST, "price list", "price_change",
            "changed price", "discount", "discount", PosBelowCost.APPROVAL, "price too low");
    private static final int MAX_REASON = 500;

    /** A sale as its manager sees it; {@code pricelistId} null = no list was chosen for it, and nothing is kept. */
    public record Sale(String pricelistId, String partnerId, String fingerprint) {

        static final Sale NOT_CHOSEN = new Sale(null, null, null);
    }

    /** An approval the server checked and keeps with an order: who, for what, why, for which sale and when. */
    public record Kept(String id, String orderId, String approvedById, List<String> kinds, String reason,
            String fingerprint, Instant approvedAt) {

        boolean covers(String kind) {
            return kinds.contains(kind);
        }
    }

    /** Who approved a chosen price list; {@code checked} false: only the till says so. */
    public record By(String userId, boolean checked) {}

    /**
     * What a till without a connection says a manager approved there. The till is known by its own key; the PIN is not
     * proven, because nobody but the till saw it. {@code approvedById} is null when it names nobody of this company;
     * {@code denied} are the kinds this person may not approve, by the rights they have when the sale arrives.
     */
    public record Reported(String approvedById, String approvedByName, List<String> kinds, List<String> denied,
            String reason, Instant approvedAt, String deviceId, String opId) {

        boolean names(String kind) {
            return kinds.contains(kind);
        }

        boolean covers(String kind) {
            return names(kind) && !denied.contains(kind);
        }
    }

    /** The till and the operation an approval came with, and whether its manager holds the rights for it. */
    private record Till(String deviceId, String opId, boolean rightsHeld) {}

    private final JdbcClient jdbc;
    private final PosOverridesService overrides;
    private final PosPriceLists tillLists;
    private final AuditService audit;

    public PosSaleApprovals(JdbcClient jdbc, PosOverridesService overrides, PosPriceLists tillLists,
            AuditService audit) {
        this.jdbc = jdbc;
        this.overrides = overrides;
        this.tillLists = tillLists;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ the sale that is approved

    /**
     * A saved order as it is billed to {@code partnerId}: its list, its live lines, and the discount of the request
     * where it names one, else the saved one (as {@link PosInvoiceService} bills it).
     */
    Sale sale(Map<String, Object> order, String partnerId, List<Map<String, Object>> items,
            Map<String, Object> request) {
        String list = (String) order.get("pricelistId");
        if (list == null) {
            return Sale.NOT_CHOSEN;
        }
        List<Resolved> lines = new ArrayList<>();
        for (Map<String, Object> i : items) {
            if (!Boolean.TRUE.equals(i.get("cancelled"))) {
                lines.add(PosLines.itemToResolved(i));
            }
        }
        return sale(list, partnerId, lines, request, order);
    }

    /** A sale of priced lines; {@code saved}: where a discount comes from that {@code request} does not name. */
    Sale sale(String pricelistId, String partnerId, List<Resolved> lines, Map<String, Object> request,
            Map<String, Object> saved) {
        if (pricelistId == null) {
            return Sale.NOT_CHOSEN;
        }
        String customer = tillLists.namedCustomer(partnerId);
        return new Sale(pricelistId, customer, fingerprint(pricelistId, customer, saleDiscount(request, saved), lines));
    }

    /**
     * SHA-256 over all a manager approves with the sale. The order of the lines does not count, and numbers are written
     * the same way whether they come from the order or from a request (10 and 10.000000).
     */
    static String fingerprint(String pricelistId, String customerId, String saleDiscount, List<Resolved> lines) {
        List<String> rows = new ArrayList<>();
        for (Resolved l : lines) {
            rows.add(String.join("|", id(l.productId()), id(l.variantId()), id(l.menuItemId()), id(l.comboId()),
                    plain(l.quantity(), 6), plain(l.unitPrice(), 6),
                    l.extras().originalUnitPrice() == null ? "" : "typed",
                    discount(l.discountType(), l.discountPercent(), l.discountAmount())));
        }
        rows.sort(null);
        String text = "1\n" + id(pricelistId) + "\n" + id(customerId) + "\n" + saleDiscount + "\n"
                + String.join("\n", rows);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The discount of the whole sale: each part from {@code request} where it names one, else from {@code saved}. */
    static String saleDiscount(Map<String, Object> request, Map<String, Object> saved) {
        Object type = first(request, saved, "transactionDiscountType");
        Object percent = first(request, saved, "transactionDiscountPercent");
        Object amount = first(request, saved, "transactionDiscountAmount");
        return discount(type == null ? null : type.toString(), PosSql.num(percent == null ? 0 : percent),
                PosSql.num(amount == null ? 0 : amount));
    }

    private static Object first(Map<String, Object> request, Map<String, Object> saved, String key) {
        return request.get(key) != null ? request.get(key) : saved.get(key);
    }

    private static String discount(String type, double percent, Double amount) {
        boolean fixed = "fixed_amount".equals(type);
        double value = fixed ? amount == null ? 0 : amount : percent;
        return value == 0 ? "" : fixed ? "-" + plain(value, 6) : "%" + plain(value, 4);
    }

    private static String id(String id) {
        return id == null ? "" : id;
    }

    /** A number as the order keeps it, written the same way wherever it comes from. */
    private static String plain(double n, int decimals) {
        return PosSql.decOf(n).setScale(decimals, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    // ------------------------------------------------------------------ given before the payment

    /**
     * Who approves {@code kinds} of a saved sale: the manager named in the request, by their PIN, or whoever is signed
     * in at the till when they hold the rights themselves.
     */
    String approver(Map<String, Object> request, List<String> kinds) {
        String managerId = PosSql.str(request, "managerId");
        if (!PosSql.truthy(managerId)) {
            if (allowed(user(), kinds) == null) {
                throw ApiException.forbidden("This sale requires manager approval and PIN");
            }
            return user();
        }
        String pin = PosSql.str(request, "pin");
        if (!PosSql.truthy(pin)) {
            throw ApiException.badRequest("The manager's PIN is required");
        }
        for (String kind : kinds) {
            overrides.assertCanOverride(managerId, kind);
        }
        overrides.verifyPinForOverride(managerId, pin, kinds.getFirst());
        return managerId;
    }

    /**
     * Keep an approval with a saved order, in the transaction that holds the order's lock: what is approved is what is
     * saved. The same approval given again adds nothing.
     */
    Map<String, Object> keep(Map<String, Object> order, List<Map<String, Object>> items, String managerId,
            List<String> kinds, String reason) {
        if (order.get("pricelistId") == null) {
            throw ApiException.badRequest("Only a sale with a chosen price list keeps its approval");
        }
        String orderId = (String) order.get("id");
        Sale sale = sale(order, (String) order.get("partnerId"), items, Map.of());
        Kept before = find(orderId, sale);
        if (before == null || !before.approvedById().equals(managerId) || !before.kinds().containsAll(kinds)
                || reason != null && !reason.equals(before.reason())) {
            insert(sale, orderId, kinds, managerId, reason, Instant.now(), null, null);
            audit.recordInTx(AuditInput.of("Order", orderId, "approve", null, Obj.of("kind", "till_sale_approved",
                    "kinds", kinds, "pricelistId", sale.pricelistId(), "approvedById", managerId, "reason", reason)));
        }
        return view(order, items);
    }

    /**
     * What the till shows of the approval that stands for an order as it is saved now, so that it does not ask again;
     * null when there is none, also when its manager left or lost the right since.
     */
    Map<String, Object> view(Map<String, Object> order, List<Map<String, Object>> items) {
        Kept k = order.get("pricelistId") == null ? null
                : find((String) order.get("id"), sale(order, (String) order.get("partnerId"), items, Map.of()));
        PosOverridesService.Manager m = k == null ? null : allowed(k.approvedById(), k.kinds());
        return m == null ? null : Obj.of("managerId", m.id(), "managerName", m.firstName()
                + (PosSql.truthy(m.lastName()) ? " " + m.lastName() : ""), "kinds", k.kinds(), "reason", k.reason(),
                "approvedAt", k.approvedAt());
    }

    // ------------------------------------------------------------------ at the payment

    /**
     * Give the request of a payment the approval that stands for {@code sale}, when there is one and its manager is
     * still active and allowed to ({@link #KEPT}; {@link PricingPolicy} asks for it): one it carries already, else one
     * kept with one of these orders (the one that is paid; the parked one a checkout replaces). A sale from an offline
     * till is also given what the till says was approved ({@link #REPORTED}), unless that is the approval kept here:
     * the till names it again, so that it still counts as its word when the prices changed before the sale got here.
     */
    void attach(Map<String, Object> request, Sale sale, String... orderIds) {
        if (reported(request) == null) {
            request.remove(REPORTED);
            Reported said = fromTill();
            if (said != null) {
                request.put(REPORTED, said);
            }
        }
        Kept kept = kept(request);
        request.remove(KEPT);
        if (sale.pricelistId() == null) {
            return;
        }
        if (kept == null || !kept.fingerprint().equals(sale.fingerprint())) {
            kept = null;
            for (int i = 0; i < orderIds.length && kept == null; i++) {
                kept = find(orderIds[i], sale);
            }
            if (kept != null && allowed(kept.approvedById(), kept.kinds()) == null) {
                kept = null;
            }
        }
        if (kept != null) {
            request.put(KEPT, kept);
            Reported said = reported(request);
            if (said != null && kept.kinds().containsAll(said.kinds())) {
                request.remove(REPORTED);
            }
        }
    }

    /** The kept approval that the request of a payment was given by {@link #attach}, or null. */
    static Kept kept(Map<String, Object> request) {
        return request != null && request.get(KEPT) instanceof Kept k ? k : null;
    }

    /** What the offline till of a sale says a manager approved, as {@link #attach} gave it to the request, or null. */
    static Reported reported(Map<String, Object> request) {
        return request != null && request.get(REPORTED) instanceof Reported r ? r : null;
    }

    /**
     * What the till of the sale being replayed says a manager approved, with the rights that manager has now; null when
     * it says nothing, and for every sale made with a connection.
     */
    private Reported fromTill() {
        if (!(OfflineReplay.stated(OfflineReplay.TILL_APPROVAL) instanceof Map<?, ?> said)) {
            return null;
        }
        Till till = till();
        List<String> kinds = PosSql.strings(said.get("kinds")).stream()
                .filter(kind -> kind != null && KIND_NAMES.containsKey(kind)).distinct().sorted().toList();
        if (till == null || kinds.isEmpty()) {
            return null;
        }
        String id = said.get("approvedById") instanceof String s ? s : null;
        String name = id == null ? null : jdbc.sql("SELECT trim(concat(\"firstName\", ' ', \"lastName\")) FROM \"User\""
                + " WHERE id = ? AND \"organizationId\" = ?").params(id, org()).query(String.class).optional()
                .orElse(null);
        String manager = name == null ? null : id;
        List<String> denied = kinds.stream()
                .filter(kind -> manager == null || allowed(manager, List.of(kind)) == null).toList();
        String reason = said.get("reason") instanceof String s && !s.isBlank() ? s.trim() : null;
        return new Reported(manager, name, kinds, denied, reason == null || reason.length() <= MAX_REASON ? reason
                : reason.substring(0, MAX_REASON), given(said.get("approvedAt")), till.deviceId(), till.opId());
    }

    /** The till and the operation of the sale being replayed, as the server knows them; null for every other sale. */
    private static Till till() {
        return OfflineReplay.stated(OfflineReplay.SENT_BY) instanceof Map<?, ?> by
                && by.get("deviceId") instanceof String device
                ? new Till(device, by.get("opId") instanceof String op ? op : null, true) : null;
    }

    /** When it was approved, by the till's clock; the time of the sale where that says nothing that can be right. */
    private static Instant given(Object at) {
        EffectiveTime.Context op = EffectiveTime.current();
        Instant sold = op == null || op.at() == null ? Instant.now() : op.at();
        try {
            Instant t = at instanceof String s ? EntityPatch.toInstant(s) : sold;
            return t.isAfter(sold) || t.isBefore(sold.minus(31, ChronoUnit.DAYS)) ? sold : t;
        } catch (RuntimeException e) {
            return sold;
        }
    }

    /**
     * One approval pays for one sale. In the transaction of the bill, before anything is written, with the order of the
     * bill locked: the approval this payment brings along is still free. It is not when the order it was given for is
     * paid or cancelled by now, or when another sale took that order's place with it; that order can stay open, because
     * one whose items went to the kitchen is not cancelled by itself. Of several payments at once the first gets it.
     *
     * <p>A sale from an offline till is not refused, the customer has paid.
     */
    void claim(String orderId, Map<String, Object> request) {
        Kept kept = kept(request);
        if (kept == null || OfflineReplay.active()) {
            return;
        }
        if (!kept.orderId().equals(orderId)) {
            jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(kept.orderId(), org()).query().listOfRows();
        }
        boolean free = jdbc.sql("SELECT count(*) FROM \"PosSaleApproval\" a JOIN \"Order\" o ON o.id = a.\"orderId\""
                + " AND o.\"organizationId\" = a.\"organizationId\" WHERE a.id = ? AND a.\"organizationId\" = ? AND "
                + UNPAID + " AND NOT " + USED_UP).params(kept.id(), org()).query(Long.class).single() > 0;
        if (!free) {
            throw ApiException.forbidden("The manager approval of this sale was used for another one."
                    + " Ask for it again.");
        }
    }

    /**
     * Who approved the sale, written with its bill: they stand or fall together. For a chosen list nothing is written
     * when the approval is on the order already; one of the order a checkout replaces is written to the new order with
     * the time it was given, also when this sale needs none any more, and is used up by that ({@link #claim}). What an
     * offline till says was approved is written for any sale, as the till's word. The bill itself says who approved its
     * price list ({@link #noteOnBill}).
     */
    void record(Sale sale, String orderId, Map<String, Object> invoice, Map<String, Object> request) {
        noteOnBill(sale, orderId, invoice, request);
        Reported said = reported(request);
        if (said != null) {
            insert(sale, orderId, said.kinds(), said.approvedById(), said.reason(), said.approvedAt(),
                    new Till(said.deviceId(), said.opId(), said.denied().isEmpty()), null);
        }
        Kept kept = kept(request);
        if (kept != null && !kept.orderId().equals(orderId)) {
            insert(sale, orderId, kept.kinds(), kept.approvedById(), kept.reason(), kept.approvedAt(), null, kept.id());
        }
        By by = request.get(PricingPolicy.PRICE_LIST_BY) instanceof By b ? b : null;
        if (by == null || kept != null && kept.approvedById().equals(by.userId()) && kept.covers(PRICE_LIST)) {
            return;
        }
        if (by.checked()) {
            insert(sale, orderId, List.of(PRICE_LIST), by.userId(), null, Instant.now(), null, null);
        } else {
            Till till = till();
            if (till != null) { // the number of the operation stands on one row: on what the till says, if it does
                insert(sale, orderId, List.of(PRICE_LIST), by.userId(), null, given(null),
                        said == null ? till : new Till(till.deviceId(), null, true), null);
            }
        }
    }

    /**
     * Who approved the price list of a bill, on the bill itself: the reports read it there. A bill whose list needed
     * nobody has no such row, and that could not be found out later, because customers get and lose their lists.
     * {@code source} says who checked the approval ({@code till_reported}: only the till says so). {@code approved} is
     * false on a sale an offline till had already made without an approval that counts, and {@code problem} says why.
     */
    private void noteOnBill(Sale sale, String orderId, Map<String, Object> invoice, Map<String, Object> request) {
        if (sale.pricelistId() == null) {
            return;
        }
        By by = request.get(PricingPolicy.PRICE_LIST_BY) instanceof By b ? b : null;
        Object problem = request.get(PricingPolicy.PRICE_LIST_PROBLEM);
        Reported said = reported(request);
        if (by == null && problem == null && said != null && said.names(PRICE_LIST)
                && tillLists.needsApproval(sale.pricelistId(), sale.partnerId())) { // a till can ask for too much
            by = new By(said.approvedById(), false);
            problem = said.covers(PRICE_LIST) ? null : "approved by somebody who may not";
        }
        if (by == null && problem == null) {
            return;
        }
        audit.recordWithCommand(AuditInput.of("Invoice", (String) invoice.get("id"), problem == null ? "approve"
                : "update", null, PosSql.defined("kind", ON_BILL, "invoiceNumber", invoice.get("invoiceNumber"),
                        "orderId", orderId, "pricelistId", sale.pricelistId(), "partnerId", sale.partnerId(),
                        "approved", problem == null, "approvedById", by == null ? null : by.userId(), "source",
                        by == null ? null : by.checked() ? BY_SERVER : BY_TILL, "problem", problem)));
    }

    /**
     * What somebody has to look at about a sale from an offline till, for the offline sales review; null when all is in
     * order. Its price list has no approval or is none for the tills any more, or the manager whom the till names may
     * not approve what it says they did.
     */
    static Map<String, Object> problem(Map<String, Object> request) {
        List<String> why = new ArrayList<>();
        Reported said = reported(request);
        if (said != null && !said.denied().isEmpty()) {
            why.add("Approved at the till by " + (said.approvedById() == null ? "somebody this company does not know"
                    : said.approvedByName() + ", who may not approve it") + ": "
                    + String.join(", ", said.denied().stream().map(KIND_NAMES::get).toList()));
        }
        if (request.get(PosPriceLists.OFFLINE_LIST_FLAG) != null) {
            why.add(request.get(PosPriceLists.OFFLINE_LIST_FLAG).toString());
        }
        return why.isEmpty() ? null : Obj.of("reason", String.join(". ", why), "kinds",
                said == null ? null : said.kinds(), "approvedById", said == null ? null : said.approvedById(),
                "approvedByName", said == null ? null : said.approvedByName());
    }

    // ------------------------------------------------------------------ helpers

    /** The approver when they are active and hold every right that {@code kinds} asks of them, else null. */
    private PosOverridesService.Manager allowed(String managerId, List<String> kinds) {
        PosOverridesService.Manager manager = null;
        try {
            for (String kind : kinds) {
                manager = overrides.assertCanOverride(managerId, kind);
            }
        } catch (ApiException e) {
            return null;
        }
        return manager;
    }

    /** SQL: the order {@code o} can still be paid. */
    private static final String UNPAID = "o.\"invoiceId\" IS NULL AND o.status::text NOT IN ('cancelled', 'closed')";
    /** SQL: another sale took the place of the one that the approval {@code a} was given for. */
    private static final String USED_UP = "EXISTS (SELECT 1 FROM \"PosSaleApproval\" c WHERE c.\"carriedFromId\" = a.id"
            + " AND c.\"organizationId\" = a.\"organizationId\")";

    /**
     * The latest approval of exactly this sale on an order that is still open: once billed or cancelled, none, and none
     * when another sale took its place with that approval.
     */
    private Kept find(String orderId, Sale sale) {
        if (orderId == null || sale.pricelistId() == null) {
            return null;
        }
        Map<String, Object> a = SqlRows.one(jdbc.sql("SELECT a.id, a.\"approvedById\", a.kinds, a.reason,"
                + " a.\"approvedAt\", " + USED_UP + " AS used FROM \"PosSaleApproval\" a JOIN \"Order\" o"
                + " ON o.id = a.\"orderId\" AND o.\"organizationId\" = a.\"organizationId\""
                + " WHERE a.\"organizationId\" = ? AND a.\"orderId\" = ? AND a.source = 'server_checked'"
                + " AND a.fingerprint = ? AND " + UNPAID + " ORDER BY a.\"createdAt\" DESC, a.id LIMIT 1")
                .params(org(), orderId, sale.fingerprint()));
        return a == null || Boolean.TRUE.equals(a.get("used")) ? null : new Kept((String) a.get("id"), orderId,
                (String) a.get("approvedById"), PosSql.strings(a.get("kinds")), (String) a.get("reason"),
                sale.fingerprint(), (Instant) a.get("approvedAt"));
    }

    /**
     * Write an approval: one the server checked, or with {@code till} what that till says. Only a checked one says what
     * exactly it was given for (the fingerprint), so the till's word never stands for another payment. A sale that a
     * till sends twice leaves one row. {@code carriedFrom}: the approval of the order this sale took the place of.
     */
    private void insert(Sale sale, String orderId, List<String> kinds, String approvedById, String reason,
            Instant approvedAt, Till till, String carriedFrom) {
        jdbc.sql("INSERT INTO \"PosSaleApproval\" (id, \"organizationId\", \"orderId\", \"pricelistId\", \"partnerId\","
                + " kinds, \"approvedById\", \"cashierId\", reason, fingerprint, source, \"rightsHeld\","
                + " \"deviceId\", \"opId\", \"carriedFromId\", \"approvedAt\", \"createdAt\") VALUES (?, ?, ?, ?, ?, ?,"
                + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, " + NOW + ") ON CONFLICT DO NOTHING")
                .params(UUID.randomUUID().toString(), org(), orderId, sale.pricelistId(), sale.partnerId(),
                        PosSql.arr(kinds), approvedById, user(), reason, till == null ? sale.fingerprint() : null,
                        till == null ? BY_SERVER : BY_TILL, till == null || till.rightsHeld(),
                        till == null ? null : till.deviceId(), till == null ? null : till.opId(), carriedFrom,
                        SqlRows.ts(approvedAt))
                .update();
    }
}
