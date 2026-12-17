package com.inventoryerp.rental.application;

import com.inventoryerp.pos.application.PosSql;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Pure rental arithmetic shared by the services: rate-band matching ({@code resolveRate}), rate-period units
 * ({@code calcUnits}), late days and late fees ({@code createReturn}), the deposit requirement
 * ({@code computeDeposit}), the deposit status ({@code deriveStatus}) and the customer trust score
 * ({@code recompute}).
 *
 * <p>Durations, unit counts and the score follow the JavaScript number semantics of the Nest source. Money and
 * quantities do not (Wave D11, deviation from Nest, {@code docs/spec/rental.md}): a request number is read as a
 * JavaScript number, so the same inputs are refused with the same errors, and from there on amounts are exact
 * decimals ({@link #times}).
 */
public final class RentalMath {

    static final double DAY_MS = 86_400_000d;
    static final double HOUR_MS = 3_600_000d;

    private RentalMath() {}

    /**
     * The first band (already ordered by priority ASC, minUnits DESC) with {@code minUnits <= units <= maxUnits}, an
     * open-ended band when {@code maxUnits} is null; {@code null} when none matches.
     */
    public static Map<String, Object> pickBand(List<Map<String, Object>> bands, double units) {
        for (Map<String, Object> b : bands) {
            double min = ((Number) b.get("minUnits")).doubleValue();
            Object max = b.get("maxUnits");
            if (units >= min && (max == null || units <= ((Number) max).doubleValue())) {
                return b;
            }
        }
        return null;
    }

    /** Duration in rate-period units, rounded up and at least 1 (hour / day / week / month = 30 days). */
    public static int calcUnits(Instant from, Instant to, String period) {
        double ms = to.toEpochMilli() - from.toEpochMilli();
        if ("hour".equals(period)) {
            return (int) Math.max(1, Math.ceil(ms / HOUR_MS));
        }
        if ("week".equals(period)) {
            return (int) Math.max(1, Math.ceil(ms / (7 * DAY_MS)));
        }
        if ("month".equals(period)) {
            return (int) Math.max(1, Math.ceil(ms / (30 * DAY_MS)));
        }
        return (int) Math.max(1, Math.ceil(ms / DAY_MS));
    }

    /** {@code Math.max(0, Math.ceil((now - dueAt) / 1 day))}: any started day past due counts. */
    public static int lateDays(Instant now, Instant dueAt) {
        return (int) Math.max(0, Math.ceil((now.toEpochMilli() - dueAt.toEpochMilli()) / DAY_MS));
    }

    /**
     * The exact product of JavaScript numbers, each taken as the decimal it is written as ({@code 3 × 0.1} is
     * {@code 0.3}, not {@code 0.30000000000000004}). A {@code NaN} or infinite factor is refused like a decimal write
     * of it ({@link RentalRows#dec(double)}).
     */
    static BigDecimal times(double... factors) {
        BigDecimal product = BigDecimal.ONE;
        for (double f : factors) {
            product = product.multiply(RentalRows.dec(f));
        }
        return product;
    }

    /** {@code lateDays > 0 ? lateDays × lateFeePerDay × quantity : 0}, exact. */
    public static BigDecimal lateFee(int lateDays, double lateFeePerDay, double quantity) {
        return lateDays > 0 ? times(lateDays, lateFeePerDay, quantity) : BigDecimal.ZERO;
    }

    /**
     * Deposit required by the {@code rental.depositPolicy}: a truthy {@code fixedAmount} in {@code fixed} mode, else
     * {@code ceil(sum(lineTotal) × percent / 100)} (10 % when unset). A missing policy is {@code percent 10}.
     *
     * <p>Exact (Wave D11): as doubles, 7 % of 100,000 is 7000.000000000001 and rounded up to 7,001. A setting that is
     * not a number asks for no deposit, as its {@code NaN} did.
     */
    public static BigDecimal computeDeposit(List<Map<String, Object>> lines, Map<?, ?> policyIn) {
        Map<?, ?> policy = policyIn != null ? policyIn : Map.of("mode", "percent", "percent", 10);
        Object mode = policy.get("mode") != null ? policy.get("mode") : "percent";
        if ("fixed".equals(mode) && PosSql.truthy(policy.get("fixedAmount"))) {
            double fixed = PosSql.num(policy.get("fixedAmount"));
            return Double.isNaN(fixed) ? BigDecimal.ZERO : RentalRows.dec(fixed);
        }
        double percent = policy.get("percent") != null ? PosSql.num(policy.get("percent")) : 10;
        if (Double.isNaN(percent)) {
            return BigDecimal.ZERO;
        }
        BigDecimal base = BigDecimal.ZERO;
        for (Map<String, Object> l : lines) {
            base = base.add(PosSql.dec(l.get("lineTotal")));
        }
        return base.multiply(RentalRows.dec(percent)).movePointLeft(2).setScale(0, RoundingMode.CEILING);
    }

    /**
     * Deposit status after a movement: {@code held} until something is collected; once applied + refunded +
     * forfeited reach the collected total it is {@code refunded} / {@code forfeited} when that was the only kind of
     * release, else {@code applied}; in between {@code partially_applied}.
     */
    public static String depositStatus(BigDecimal collected, BigDecimal applied, BigDecimal refunded,
            BigDecimal forfeited) {
        if (collected.signum() == 0) {
            return "held";
        }
        BigDecimal consumed = applied.add(refunded).add(forfeited);
        if (consumed.compareTo(collected) >= 0) {
            if (refunded.signum() > 0 && applied.signum() == 0 && forfeited.signum() == 0) {
                return "refunded";
            }
            if (forfeited.signum() > 0 && applied.signum() == 0 && refunded.signum() == 0) {
                return "forfeited";
            }
            return "applied";
        }
        return "partially_applied";
    }

    /**
     * Trust score 0–100: late returns −5 each (max −30), damage events −15 each (max −30), lost items −20 each,
     * cancelled reservations −2 each (max −10), an unpaid balance −2 per started 100,000 (max −10).
     */
    public static int score(long lateReturns, long damageEvents, long lostItems, long cancelled, double unpaidBalance) {
        double score = 100;
        score -= Math.min(lateReturns * 5, 30);
        score -= Math.min(damageEvents * 15, 30);
        score -= lostItems * 20;
        score -= Math.min(cancelled * 2, 10);
        if (unpaidBalance > 0) {
            score -= Math.min(Math.ceil(unpaidBalance / 100_000) * 2, 10);
        }
        return (int) Math.max(0, Math.min(100, score));
    }

    /** 80+ good · 50–79 caution · below 50 blocked. */
    public static String band(int score) {
        return score >= 80 ? "good" : score >= 50 ? "caution" : "blocked";
    }
}
