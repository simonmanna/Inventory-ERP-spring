package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.pos.application.PosLines.Resolved;
import com.inventoryerp.shared.web.ApiException;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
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
 * second PIN. It stands for nothing else: a sale that changed has another fingerprint and needs a new approval. What a
 * manager approved holds only while they are active and still have the right.
 */
@Component
public class PosSaleApprovals {

    /** The approval kind of a price list the customer does not have anyway. */
    public static final String PRICE_LIST = "price_list";

    /** Input key: the {@link Kept} approval that stands for the sale being paid (an object, so no request has one). */
    static final String KEPT = "_keptApproval";

    /** A sale as its manager sees it; {@code pricelistId} null = no list was chosen for it, and nothing is kept. */
    public record Sale(String pricelistId, String partnerId, String fingerprint) {

        static final Sale NOT_CHOSEN = new Sale(null, null, null);
    }

    /** An approval the server checked and keeps with an order: who, for what, why, for which sale and when. */
    public record Kept(String orderId, String approvedById, List<String> kinds, String reason, String fingerprint,
            Instant approvedAt) {

        boolean covers(String kind) {
            return kinds.contains(kind);
        }
    }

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
            insert(sale, orderId, kinds, managerId, reason, Instant.now());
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
     * kept with one of these orders (the one that is paid; the parked one a checkout replaces).
     */
    void attach(Map<String, Object> request, Sale sale, String... orderIds) {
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
        }
    }

    /** The kept approval that the request of a payment was given by {@link #attach}, or null. */
    static Kept kept(Map<String, Object> request) {
        return request != null && request.get(KEPT) instanceof Kept k ? k : null;
    }

    /**
     * Who approved the chosen list, written with the bill of the sale: they stand or fall together. Nothing to write
     * when the approval is on the order already. One of the order a checkout replaces is written to the new order with
     * the time it was given.
     */
    void record(Sale sale, String orderId, Map<String, Object> request) {
        String approver = (String) request.get(PricingPolicy.PRICE_LIST_BY);
        if (approver == null) {
            return;
        }
        Kept kept = kept(request);
        if (kept == null || !kept.approvedById().equals(approver) || !kept.covers(PRICE_LIST)) {
            insert(sale, orderId, List.of(PRICE_LIST), approver, null, Instant.now());
        } else if (!kept.orderId().equals(orderId)) {
            insert(sale, orderId, kept.kinds(), approver, kept.reason(), kept.approvedAt());
        }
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

    /** The latest approval of exactly this sale on an order that is still open: once billed or cancelled, none. */
    private Kept find(String orderId, Sale sale) {
        if (orderId == null || sale.pricelistId() == null) {
            return null;
        }
        Map<String, Object> a = SqlRows.one(jdbc.sql("SELECT a.\"approvedById\", a.kinds, a.reason, a.\"approvedAt\""
                + " FROM \"PosSaleApproval\" a JOIN \"Order\" o ON o.id = a.\"orderId\""
                + " AND o.\"organizationId\" = a.\"organizationId\""
                + " WHERE a.\"organizationId\" = ? AND a.\"orderId\" = ?"
                + " AND a.source = 'server_checked' AND a.fingerprint = ? AND o.\"invoiceId\" IS NULL"
                + " AND o.status::text NOT IN ('cancelled', 'closed') ORDER BY a.\"createdAt\" DESC, a.id LIMIT 1")
                .params(org(), orderId, sale.fingerprint()));
        return a == null ? null : new Kept(orderId, (String) a.get("approvedById"), PosSql.strings(a.get("kinds")),
                (String) a.get("reason"), sale.fingerprint(), (Instant) a.get("approvedAt"));
    }

    private void insert(Sale sale, String orderId, List<String> kinds, String approvedById, String reason,
            Instant approvedAt) {
        jdbc.sql("INSERT INTO \"PosSaleApproval\" (id, \"organizationId\", \"orderId\", \"pricelistId\", \"partnerId\","
                + " kinds, \"approvedById\", \"cashierId\", reason, fingerprint, source, \"rightsHeld\","
                + " \"approvedAt\", \"createdAt\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'server_checked', true, ?, "
                + NOW + ")")
                .params(UUID.randomUUID().toString(), org(), orderId, sale.pricelistId(), sale.partnerId(),
                        PosSql.arr(kinds), approvedById, user(), reason, sale.fingerprint(), SqlRows.ts(approvedAt))
                .update();
    }
}
