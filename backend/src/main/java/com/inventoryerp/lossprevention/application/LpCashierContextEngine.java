package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.Obj;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Cashier rules that judge an action in its context (AI-1, ADR-S102), C12–C19: a refund soon after the same cashier
 * took the payment, a line removed after the bill was printed, a reprint followed by a refund or void, a cash refund of
 * a card sale, voids clustered before a shift closes, tips paid out above tips taken, a large discount nobody approved
 * and, where the organization asks for it, a dine-in sale without its service charge. An action a manager approved is
 * never a finding here. Kept apart from {@link LpCashierEngine} so the findings of C01–C11 stay as they were.
 */
@Component
public class LpCashierContextEngine implements LpEngine {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    @Override
    public String code() {
        return LpRuleCatalog.CASHIER_CONTEXT;
    }

    @Override
    public String version() {
        return "1";
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(LpEventTypes.SALE_COMPLETED, LpEventTypes.REFUND_ISSUED, LpEventTypes.SALE_LINE_VOIDED,
                LpEventTypes.SALE_LINE_REMOVED, LpEventTypes.BILL_PRINTED, LpEventTypes.RECEIPT_REPRINTED,
                LpEventTypes.CASH_SESSION_CLOSED, LpEventTypes.TIP_RECORDED, LpEventTypes.TIP_PAID_OUT,
                LpEventTypes.DISCOUNT_APPLIED);
    }

    @Override
    public Map<String, Integer> lookbackDays() {
        // A refund or void today of a sale, bill or reprint of yesterday; tips of a shift that crossed midnight.
        return Map.of(LpEventTypes.SALE_COMPLETED, 1, LpEventTypes.BILL_PRINTED, 1, LpEventTypes.RECEIPT_REPRINTED,
                1, LpEventTypes.TIP_RECORDED, 1, LpEventTypes.TIP_PAID_OUT, 1, LpEventTypes.SALE_LINE_VOIDED, 1,
                LpEventTypes.SALE_LINE_REMOVED, 1);
    }

    @Override
    public List<Finding> evaluate(Input in) {
        List<LedgerEvent> day = in.events().stream().filter(e -> in.businessDate().equals(e.businessDate())).toList();
        Map<String, LedgerEvent> sales = new HashMap<>();
        for (LedgerEvent e : in.events()) {
            if (LpEventTypes.SALE_COMPLETED.equals(e.type()) && e.transactionId() != null) {
                sales.put(e.transactionId(), e);
            }
        }
        List<Finding> out = new ArrayList<>();
        refundAfterPayment(in, day, sales, out);
        removedAfterBill(in, day, out);
        reprintThenRefund(in, day, out);
        cashRefundOfCardSale(in, day, sales, out);
        endOfShiftCluster(in, out);
        tipsPaidAboveTaken(in, out);
        unapprovedDiscount(in, day, out);
        serviceChargeMissing(in, day, out);
        return out;
    }

    private static List<LedgerEvent> ofType(List<LedgerEvent> events, String type) {
        return events.stream().filter(e -> type.equals(e.type())).toList();
    }

    private static boolean approved(LedgerEvent e) {
        return e.text("approvedById") != null && !e.text("approvedById").isBlank();
    }

    private static long minutesBetween(Instant a, Instant b) {
        return Math.abs(Duration.between(a, b).toMinutes());
    }

    // ---------------------------------------------------------------- C12

    /** A refund by the cashier who took the payment, in the same shift, soon after it, with no manager approving. */
    private static void refundAfterPayment(Input in, List<LedgerEvent> day, Map<String, LedgerEvent> sales,
            List<Finding> out) {
        RuleConfig rule = in.active("C12");
        if (rule == null) {
            return;
        }
        int window = rule.intValue("windowMinutes", 60);
        for (LedgerEvent r : ofType(day, LpEventTypes.REFUND_ISSUED)) {
            LedgerEvent sale = r.transactionId() == null ? null : sales.get(r.transactionId());
            if (sale == null || approved(r) || r.actorId() == null || !r.actorId().equals(sale.actorId())) {
                continue;
            }
            boolean sameShift = r.sessionId() != null && r.sessionId().equals(sale.sessionId());
            long minutes = minutesBetween(sale.occurredAt(), r.occurredAt());
            if (sameShift && minutes <= window) {
                BigDecimal amount = LpNumbers.zeroIfNull(r.num("amount"));
                out.add(new Finding("C12", r.id(), "Refund soon after the same cashier took the payment", "actor",
                        r.actorId(), null, BigDecimal.valueOf(minutes), null, "minutes", amount, "Refund amount",
                        Obj.of("transactionId", r.transactionId(), "minutesAfterSale", minutes, "windowMinutes",
                                window, "reason", r.text("reason"), "sessionId", r.sessionId()),
                        List.of(sale.id(), r.id())));
            }
        }
    }

    // ---------------------------------------------------------------- C13

    /**
     * A line taken off after the customer was shown the bill: a cart line removed with {@code billPrinted}, or an
     * order line voided after a bill for that order was printed. An approved void is not a finding.
     */
    private static void removedAfterBill(Input in, List<LedgerEvent> day, List<Finding> out) {
        RuleConfig rule = in.active("C13");
        if (rule == null) {
            return;
        }
        for (LedgerEvent e : ofType(day, LpEventTypes.SALE_LINE_REMOVED)) {
            if (Boolean.TRUE.equals(e.payload().get("billPrinted"))) {
                out.add(new Finding("C13", e.id(), "Line removed after the bill was printed", "actor", e.actorId(),
                        e.num("previousQuantity"), e.num("newQuantity"), null, "qty", e.num("amount"),
                        e.num("amount") == null ? null : "Removed quantity × unit price",
                        Obj.of("description", e.text("description"), "action", e.text("action"), "cartRef",
                                e.text("cartRef")),
                        List.of(e.id())));
            }
        }
        Map<String, LedgerEvent> firstBill = new HashMap<>();
        for (LedgerEvent b : ofType(in.events(), LpEventTypes.BILL_PRINTED)) {
            if (b.orderId() != null) {
                firstBill.merge(b.orderId(), b, (x, y) -> y.occurredAt().isBefore(x.occurredAt()) ? y : x);
            }
        }
        // A line voided in steps arrives once per step: keep the last.
        Map<String, LedgerEvent> voids = new LinkedHashMap<>();
        for (LedgerEvent v : ofType(day, LpEventTypes.SALE_LINE_VOIDED)) {
            voids.put(v.lineId() != null ? v.lineId() : v.id(), v);
        }
        voids.forEach((key, v) -> {
            LedgerEvent bill = v.orderId() == null ? null : firstBill.get(v.orderId());
            if (bill == null || approved(v) || !v.occurredAt().isAfter(bill.occurredAt())) {
                return;
            }
            out.add(new Finding("C13", key, "Line removed after the bill was printed", "actor", v.actorId(), null,
                    v.num("quantity"), null, "qty", v.num("amount"), v.num("amount") == null ? null
                            : "Voided quantity × unit price",
                    Obj.of("description", v.text("description"), "orderId", v.orderId(), "billPrintedAt",
                            bill.occurredAt().toString(), "reason", v.text("reason")),
                    List.of(bill.id(), v.id())));
        });
    }

    // ---------------------------------------------------------------- C14

    /** A bill or receipt printed again and then refunded or voided soon after, with no manager approving. */
    private static void reprintThenRefund(Input in, List<LedgerEvent> day, List<Finding> out) {
        RuleConfig rule = in.active("C14");
        if (rule == null) {
            return;
        }
        int window = rule.intValue("windowMinutes", 30);
        List<LedgerEvent> reprints = ofType(in.events(), LpEventTypes.RECEIPT_REPRINTED);
        List<LedgerEvent> after = new ArrayList<>(ofType(day, LpEventTypes.REFUND_ISSUED));
        after.addAll(ofType(day, LpEventTypes.SALE_LINE_VOIDED));
        for (LedgerEvent a : after) {
            if (approved(a)) {
                continue;
            }
            for (LedgerEvent p : reprints) {
                boolean same = (a.transactionId() != null && a.transactionId().equals(p.transactionId()))
                        || (a.orderId() != null && a.orderId().equals(p.orderId()));
                if (same && !a.occurredAt().isBefore(p.occurredAt())
                        && minutesBetween(p.occurredAt(), a.occurredAt()) <= window) {
                    out.add(new Finding("C14", a.id(), "Reprint followed by a refund or void", "actor", a.actorId(),
                            null, BigDecimal.valueOf(minutesBetween(p.occurredAt(), a.occurredAt())), null,
                            "minutes", a.num("amount"), a.num("amount") == null ? null : "Refunded or voided amount",
                            Obj.of("reprintedById", p.actorId(), "reprintReason", p.text("reason"), "followedBy",
                                    a.type(), "windowMinutes", window),
                            List.of(p.id(), a.id())));
                    break;
                }
            }
        }
    }

    // ---------------------------------------------------------------- C15

    /** A refund paid back in cash for a sale that was paid without any cash. */
    private static void cashRefundOfCardSale(Input in, List<LedgerEvent> day, Map<String, LedgerEvent> sales,
            List<Finding> out) {
        RuleConfig rule = in.active("C15");
        if (rule == null) {
            return;
        }
        for (LedgerEvent r : ofType(day, LpEventTypes.REFUND_ISSUED)) {
            if (!(r.payload().get("methods") instanceof List<?> methods) || !methods.contains("cash")) {
                continue;
            }
            LedgerEvent sale = r.transactionId() == null ? null : sales.get(r.transactionId());
            if (sale == null || !(sale.payload().get("payments") instanceof List<?> paid) || paid.isEmpty()) {
                continue;
            }
            boolean cashPaid = paid.stream().anyMatch(p -> p instanceof Map<?, ?> m && "cash".equals(m.get("method")));
            if (!cashPaid) {
                BigDecimal amount = LpNumbers.zeroIfNull(r.num("amount"));
                out.add(new Finding("C15", r.id(), "Cash refund of a sale paid without cash", "actor", r.actorId(),
                        null, amount, null, "amount", amount, "Cash refunded",
                        Obj.of("transactionId", r.transactionId(), "salePayments", paid, "refundMethods", methods,
                                "approvedById", r.text("approvedById")),
                        List.of(sale.id(), r.id())));
            }
        }
    }

    // ---------------------------------------------------------------- C16

    /** Many voids and removals by a shift's cashier in its last minutes, unapproved. */
    private static void endOfShiftCluster(Input in, List<Finding> out) {
        RuleConfig rule = in.active("C16");
        if (rule == null) {
            return;
        }
        int window = rule.intValue("windowMinutes", 30);
        int minCount = rule.intValue("minCount", 4);
        Map<String, LedgerEvent> closes = new LinkedHashMap<>();
        for (LedgerEvent c : ofType(in.events(), LpEventTypes.CASH_SESSION_CLOSED)) {
            if (c.sessionId() != null && in.businessDate().equals(c.businessDate())) {
                closes.merge(c.sessionId(), c, (a, b) -> b.occurredAt().isAfter(a.occurredAt()) ? b : a);
            }
        }
        closes.forEach((session, close) -> {
            Instant from = close.occurredAt().minus(Duration.ofMinutes(window));
            List<LedgerEvent> cluster = in.events().stream()
                    .filter(e -> LpEventTypes.SALE_LINE_VOIDED.equals(e.type())
                            || LpEventTypes.SALE_LINE_REMOVED.equals(e.type()))
                    .filter(e -> session.equals(e.sessionId()) && !approved(e))
                    .filter(e -> !e.occurredAt().isBefore(from) && !e.occurredAt().isAfter(close.occurredAt()))
                    .toList();
            if (cluster.size() >= minCount) {
                BigDecimal amount = cluster.stream().map(e -> LpNumbers.zeroIfNull(e.num("amount")))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                out.add(new Finding("C16", session, "Voids and removals clustered before the shift closed", "actor",
                        close.actorId(), BigDecimal.valueOf(minCount), BigDecimal.valueOf(cluster.size()),
                        BigDecimal.valueOf(cluster.size() - minCount), "count", amount.signum() > 0 ? amount : null,
                        amount.signum() > 0 ? "Voided and removed amount" : null,
                        Obj.of("sessionId", session, "windowMinutes", window, "closedAt",
                                close.occurredAt().toString()),
                        cluster.stream().map(LedgerEvent::id).toList()));
            }
        });
    }

    // ---------------------------------------------------------------- C17

    /** A shift's tip pay-outs exceed the tips taken in it by more than the tolerance. */
    private static void tipsPaidAboveTaken(Input in, List<Finding> out) {
        RuleConfig rule = in.active("C17");
        if (rule == null) {
            return;
        }
        BigDecimal tolerance = LpNumbers.zeroIfNull(rule.num("tolerance"));
        Map<String, BigDecimal[]> bySession = new LinkedHashMap<>();
        Map<String, List<String>> evidence = new HashMap<>();
        Map<String, String> payer = new HashMap<>();
        Set<String> paidToday = new java.util.HashSet<>();
        for (LedgerEvent e : in.events()) {
            boolean taken = LpEventTypes.TIP_RECORDED.equals(e.type());
            boolean paid = LpEventTypes.TIP_PAID_OUT.equals(e.type());
            if ((!taken && !paid) || e.sessionId() == null) {
                continue;
            }
            BigDecimal[] t = bySession.computeIfAbsent(e.sessionId(), k -> new BigDecimal[] {BigDecimal.ZERO,
                    BigDecimal.ZERO});
            t[taken ? 0 : 1] = t[taken ? 0 : 1].add(LpNumbers.zeroIfNull(e.num("amount")));
            evidence.computeIfAbsent(e.sessionId(), k -> new ArrayList<>()).add(e.id());
            if (paid) {
                payer.put(e.sessionId(), e.actorId());
                if (in.businessDate().equals(e.businessDate())) {
                    paidToday.add(e.sessionId());
                }
            }
        }
        bySession.forEach((session, t) -> {
            BigDecimal excess = t[1].subtract(t[0]);
            if (paidToday.contains(session) && excess.compareTo(tolerance) > 0) {
                out.add(new Finding("C17", session, "Tips paid out above the tips taken", "actor", payer.get(session),
                        t[0], t[1], excess, "amount", excess, "Paid out above tips taken",
                        Obj.of("sessionId", session, "tipsTaken", t[0], "tipsPaid", t[1], "tolerance", tolerance),
                        evidence.get(session)));
            }
        });
    }

    // ---------------------------------------------------------------- C18

    /** A discount line at or above the limit percent with no approver on the line or the sale. */
    private static void unapprovedDiscount(Input in, List<LedgerEvent> day, List<Finding> out) {
        RuleConfig rule = in.active("C18");
        if (rule == null || rule.num("maxPercent") == null) {
            return;
        }
        BigDecimal max = rule.num("maxPercent");
        for (LedgerEvent d : ofType(day, LpEventTypes.DISCOUNT_APPLIED)) {
            if (approved(d) || !(d.payload().get("lines") instanceof List<?> lines)) {
                continue;
            }
            BigDecimal amount = BigDecimal.ZERO;
            List<Object> over = new ArrayList<>();
            for (Object o : lines) {
                if (!(o instanceof Map<?, ?> l) || (l.get("approvedById") != null
                        && !String.valueOf(l.get("approvedById")).isBlank())) {
                    continue;
                }
                BigDecimal original = LpNumbers.zeroIfNull(LpNumbers.decimal(l.get("originalAmount")));
                BigDecimal discount = LpNumbers.zeroIfNull(LpNumbers.decimal(l.get("discountAmount")));
                BigDecimal percent = original.signum() > 0 ? LpNumbers.divide(discount.multiply(HUNDRED), original)
                        : LpNumbers.zeroIfNull(LpNumbers.decimal(l.get("discountPercent")));
                if (percent.compareTo(max) >= 0) {
                    over.add(l);
                    amount = amount.add(discount);
                }
            }
            if (!over.isEmpty()) {
                out.add(new Finding("C18", d.id(), "Large discount with no approver", "actor", d.actorId(), max, null,
                        null, "percent", amount, "Discount given without approval",
                        Obj.of("transactionId", d.transactionId(), "lines", over, "maxPercent", max),
                        List.of(d.id())));
            }
        }
    }

    // ---------------------------------------------------------------- C19

    /** Off by default: a dine-in sale with no service-charge line, where the organization charges one on every bill. */
    private static void serviceChargeMissing(Input in, List<LedgerEvent> day, List<Finding> out) {
        RuleConfig rule = in.active("C19");
        if (rule == null) {
            return;
        }
        BigDecimal minTotal = LpNumbers.zeroIfNull(rule.num("minTotal"));
        for (LedgerEvent s : ofType(day, LpEventTypes.SALE_COMPLETED)) {
            if (!"dine_in".equals(s.text("orderType"))) {
                continue;
            }
            BigDecimal charge = LpNumbers.zeroIfNull(s.num("serviceCharge"));
            BigDecimal total = LpNumbers.zeroIfNull(s.num("total"));
            if (charge.signum() == 0 && total.compareTo(minTotal) >= 0) {
                out.add(new Finding("C19", s.id(), "Dine-in sale without the service charge", "actor", s.actorId(),
                        null, BigDecimal.ZERO, null, "amount", null, null,
                        Obj.of("transactionId", s.transactionId(), "total", total, "tableId", s.text("tableId")),
                        List.of(s.id())));
            }
        }
    }
}
