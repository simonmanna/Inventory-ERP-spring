package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * What a POS refund gives back on each payment of its bill: in proportion to what is left of the payments, in whole
 * currency units, the last one taking the rest. The payments come in the order they were taken: an Android till works
 * the same shares out on its own ({@code RefundEngine}), hours before the refund reaches the server.
 */
record RefundPayout(List<Share> shares) {

    /** {@code amount} of the refund goes back on {@code allocation} (a payment of the bill), which has {@code left}. */
    record Share(Map<String, Object> allocation, BigDecimal left, BigDecimal amount) {

        boolean cash() {
            return "cash".equals(allocation.get("paymentMethod"));
        }

        /** ADR-S106: the payment came in in another currency than the company's. */
        boolean foreign() {
            return allocation.get("tenderCurrencyId") != null;
        }
    }

    /** {@code payout} over {@code allocations}; its {@link #total()} is less when they do not cover it. */
    static RefundPayout of(List<Map<String, Object>> allocations, BigDecimal payout, int scale) {
        List<Share> open = new ArrayList<>();
        BigDecimal collected = BigDecimal.ZERO;
        for (Map<String, Object> a : allocations) {
            BigDecimal left = SqlRows.dec(a, "amount").subtract(SqlRows.dec(a, "refundedAmount"));
            if (left.signum() > 0) {
                open.add(new Share(a, left, BigDecimal.ZERO));
                collected = collected.add(left);
            }
        }
        BigDecimal rest = payout.min(collected);
        BigDecimal total = rest;
        List<Share> out = new ArrayList<>();
        for (int i = 0; i < open.size() && rest.signum() > 0; i++) {
            Share s = open.get(i);
            BigDecimal share = i == open.size() - 1 ? rest
                    : Money.div(total.multiply(s.left()), collected).setScale(scale, RoundingMode.HALF_UP).min(rest);
            if (share.signum() > 0) {
                out.add(new Share(s.allocation(), s.left(), share));
                rest = rest.subtract(share);
            }
        }
        return new RefundPayout(out);
    }

    /**
     * The same with its cash as {@code round} makes it: the customer gets the cash of all payments together, so it is
     * rounded once, not payment by payment (4,830 and 4,837 are 9,700, not 9,600). Unchanged when the payments have not
     * that much left. Cash that came in in another currency is part of it when it goes back in the company's
     * ({@code foreignInOwn}).
     */
    RefundPayout withCash(UnaryOperator<BigDecimal> round, boolean foreignInOwn) {
        java.util.function.Predicate<Share> inCash = s -> s.cash() && (foreignInOwn || !s.foreign());
        BigDecimal cash = shares.stream().filter(inCash).map(Share::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal diff = cash.signum() == 0 ? BigDecimal.ZERO : round.apply(cash).subtract(cash);
        List<Share> out = new ArrayList<>();
        for (Share s : shares) {
            BigDecimal amount = s.amount();
            if (inCash.test(s) && diff.signum() != 0) {
                BigDecimal part = diff.signum() > 0 ? diff.min(s.left().subtract(amount)) : diff.max(amount.negate());
                amount = amount.add(part);
                diff = diff.subtract(part);
            }
            if (amount.signum() > 0) {
                out.add(new Share(s.allocation(), s.left(), amount));
            }
        }
        return diff.signum() == 0 ? new RefundPayout(out) : this;
    }

    /**
     * The shares in the order they are paid out: those of the company's own currency first, so that the ones of other
     * currencies can make the cash of the refund a round amount.
     */
    List<Share> ownFirst() {
        List<Share> out = new ArrayList<>(shares);
        out.sort(java.util.Comparator.comparing(Share::foreign));
        return out;
    }

    /** What goes back on each payment, by its id. */
    Map<String, BigDecimal> byPayment() {
        return shares.stream().collect(java.util.stream.Collectors.toMap(s -> (String) s.allocation().get("paymentId"),
                Share::amount, BigDecimal::add));
    }

    BigDecimal total() {
        return shares.stream().map(Share::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
