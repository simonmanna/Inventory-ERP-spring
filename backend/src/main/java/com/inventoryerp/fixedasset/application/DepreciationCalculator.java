package com.inventoryerp.fixedasset.application;

import com.inventoryerp.kernel.common.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * One month of depreciation from the asset's carrying amount (ADR-S103; replaces the cost-based schedule ported from
 * {@code asset-depreciation.strategy.ts}). Every method works on the book value at the start of the month, so a
 * revaluation, an impairment, a cost adjustment or a change of useful life or residual value applies prospectively by
 * construction (IAS 16.51, IAS 8.36):
 * <ul>
 *   <li>{@code straight_line}: (book value − residual) / months of useful life left;</li>
 *   <li>{@code declining_balance} / {@code double_declining}: book value × factor / years of useful life / 12
 *       ({@code declining_balance} takes the category's factor, default 2; {@code double_declining} is always 2,
 *       twice the straight-line rate), switching to straight line over the months left when that charges more, so the
 *       asset reaches its residual value at the end of its life;</li>
 *   <li>{@code units_of_production}: (book value − residual) × units used in the month / units still to come; it
 *       never falls back to straight line, so it needs the month's units;</li>
 *   <li>{@code manual}: nothing.</li>
 * </ul>
 * The last month of the useful life (and a month whose units reach the total) takes the whole remaining depreciable
 * amount. Math runs at 20 significant digits (Decimal.js precision); the charge is rounded (HALF_UP) to the base
 * currency's decimals so the asset ledger and the general ledger hold the same figure, and it never takes the book value
 * below the residual value.
 */
public final class DepreciationCalculator {

    private DepreciationCalculator() {}

    /** Declining-balance factor of existing categories (V517 column default). */
    public static final BigDecimal DEFAULT_DECLINING_FACTOR = BigDecimal.valueOf(2);

    private static final BigDecimal TWELVE = BigDecimal.valueOf(12);

    /**
     * The asset at the start of a month: its book value, residual value, useful life and the months of it used so far,
     * and for units of production its total units and the units used so far.
     */
    public record State(BigDecimal bookValue, BigDecimal residual, int lifeMonths, int monthsUsed,
            BigDecimal totalUnits, BigDecimal unitsUsed) {

        /** What may still be depreciated: book value less residual value, never negative. */
        public BigDecimal headroom() {
            return Money.max(BigDecimal.ZERO, bookValue.subtract(residual == null ? BigDecimal.ZERO : residual));
        }

        /** Months of useful life left (0 or less once the life is used up). */
        public int remainingMonths() {
            return lifeMonths - monthsUsed;
        }

        /** Units still to come (null without a total). */
        public BigDecimal remainingUnits() {
            return totalUnits == null ? null : totalUnits.subtract(unitsUsed == null ? BigDecimal.ZERO : unitsUsed);
        }

        /** The state after charging {@code amount} for one month that used {@code units}. */
        public State after(BigDecimal amount, BigDecimal units) {
            BigDecimal used = unitsUsed == null ? BigDecimal.ZERO : unitsUsed;
            return new State(bookValue.subtract(amount), residual, lifeMonths, monthsUsed + 1, totalUnits,
                    units == null ? used : used.add(units));
        }
    }

    /** The annual-rate multiplier of a declining method: the configured factor for declining balance, else 2. */
    public static BigDecimal factor(String method, BigDecimal decliningFactor) {
        return "declining_balance".equals(method) && decliningFactor != null && decliningFactor.signum() > 0
                ? decliningFactor : DEFAULT_DECLINING_FACTOR;
    }

    /** Whether {@code method} charges by units used (each month needs its units). */
    public static boolean byUnits(String method) {
        return "units_of_production".equals(method);
    }

    /**
     * Whether nothing is left to depreciate and nothing can come back by the passage of time: the book value is at
     * the residual value and the useful life (or, by units, the total units) is used up.
     */
    public static boolean exhausted(String method, State s) {
        if (s.headroom().signum() > 0) {
            return false;
        }
        if (byUnits(method)) {
            BigDecimal left = s.remainingUnits();
            return left != null && left.signum() <= 0;
        }
        return s.remainingMonths() <= 0;
    }

    /** {@link #monthly(String, State, BigDecimal, BigDecimal, int)} in cents (2 decimals). */
    public static BigDecimal monthly(String method, State s, BigDecimal decliningFactor, BigDecimal units) {
        return monthly(method, s, decliningFactor, units, 2);
    }

    /**
     * The charge for one month, rounded (HALF_UP) to {@code scale} decimals, the base currency's. {@code units} (units
     * of production only) are the units used in the month.
     *
     * @return the amount (0 when nothing is due), or {@code null} for units of production without the asset's total
     *     units or the month's units
     */
    public static BigDecimal monthly(String method, State s, BigDecimal decliningFactor, BigDecimal units,
            int scale) {
        String m = method == null ? "" : method;
        if (byUnits(m) && (units == null || units.signum() < 0 || s.totalUnits() == null
                || s.totalUnits().signum() <= 0)) {
            return null;
        }
        BigDecimal headroom = s.headroom();
        if (headroom.signum() <= 0 || "manual".equals(m)) {
            return BigDecimal.ZERO;
        }
        BigDecimal amount = switch (m) {
            case "units_of_production" -> {
                BigDecimal left = s.remainingUnits();
                yield left.signum() <= 0 || units.compareTo(left) >= 0 ? headroom
                        : Money.div(headroom.multiply(units, Money.DECIMAL_JS), left);
            }
            case "declining_balance", "double_declining" -> {
                int left = s.remainingMonths();
                if (left <= 1) {
                    yield headroom;
                }
                BigDecimal years = Money.max(BigDecimal.ONE, Money.div(BigDecimal.valueOf(s.lifeMonths()), TWELVE));
                BigDecimal rate = Money.div(factor(m, decliningFactor), years);
                BigDecimal declining = Money.div(s.bookValue().multiply(rate, Money.DECIMAL_JS), TWELVE);
                yield Money.max(declining, Money.div(headroom, BigDecimal.valueOf(left)));
            }
            default -> {
                int left = s.remainingMonths();
                yield left <= 1 ? headroom : Money.div(headroom, BigDecimal.valueOf(left));
            }
        };
        BigDecimal rounded = Money.min(amount, headroom).setScale(scale, RoundingMode.HALF_UP);
        if (rounded.compareTo(headroom) > 0) {
            // A residual value finer than the currency: never round below it.
            rounded = headroom.setScale(scale, RoundingMode.DOWN);
        }
        return Money.max(BigDecimal.ZERO, rounded);
    }
}
