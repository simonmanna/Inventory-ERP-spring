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
 * currency units, the last one taking the rest.
 */
record RefundPayout(List<Share> shares) {

    /** {@code amount} of the refund goes back on {@code allocation} (a payment of the bill), which has {@code left}. */
    record Share(Map<String, Object> allocation, BigDecimal left, BigDecimal amount) {

        boolean cash() {
            return "cash".equals(allocation.get("paymentMethod"));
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

    /** The same with each cash share as {@code round} makes it, where the payment has that much left. */
    RefundPayout withCash(UnaryOperator<BigDecimal> round) {
        return new RefundPayout(shares.stream().map(s -> {
            BigDecimal rounded = s.cash() ? round.apply(s.amount()) : s.amount();
            return rounded.compareTo(s.left()) > 0 ? s : new Share(s.allocation(), s.left(), rounded);
        }).toList());
    }

    BigDecimal total() {
        return shares.stream().map(Share::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
