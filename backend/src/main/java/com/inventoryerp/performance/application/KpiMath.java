package com.inventoryerp.performance.application;

import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;

/**
 * The arithmetic of the module (spec section 6). Exact decimals throughout; only a result is rounded (CAL-7). A missing
 * figure is null and means "No data", which is never zero (CAL-6).
 */
public final class KpiMath {

    private static final MathContext MC = new MathContext(30, RoundingMode.HALF_UP);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private KpiMath() {}

    /** How a goal runs during the period (CAL-9, CAL-10). */
    public enum Progress {
        NO_DATA("no_data"), TOO_EARLY("too_early"), AHEAD("ahead"), ON_TRACK("on_track"), AT_RISK("at_risk"),
        BEHIND("behind");

        private final String value;

        Progress(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    /** Where ahead, on track and at risk begin, in percent of what is expected by now (CAL-9, adjustable per KPI). */
    public record Limits(BigDecimal ahead, BigDecimal onTrack, BigDecimal atRisk) {
        public static final Limits DEFAULT = new Limits(BigDecimal.valueOf(110), BigDecimal.valueOf(90),
                BigDecimal.valueOf(70));
    }

    /** One goal as it enters the overall result: its weight and its unrounded achievement, null without data. */
    public record Weighted(BigDecimal weight, BigDecimal achievement) {}

    /**
     * The overall result.
     *
     * @param percent one decimal, null when no goal has data (CAL-5)
     * @param basis the weight that has data, in percent of all weights: "Based on 60% of the weight"
     */
    public record Overall(BigDecimal percent, BigDecimal basis) {}

    /** The figure two parts make (KPI-2). An average or ratio over nothing has no value (CAL-6). */
    public static BigDecimal value(KpiMethod method, KpiUnit unit, BigDecimal part, BigDecimal whole) {
        if (part == null || (method.twoParts() && whole == null)) {
            return null;
        }
        return switch (method) {
            case SUM, COUNT, CLOSING -> part;
            case DIFFERENCE -> part.subtract(whole);
            case AVERAGE, RATIO -> {
                if (whole.signum() == 0) {
                    yield null;
                }
                BigDecimal q = part.divide(whole, MC);
                yield method == KpiMethod.RATIO && unit == KpiUnit.PERCENT ? q.multiply(HUNDRED, MC) : q;
            }
        };
    }

    /**
     * Achievement in percent, not rounded (CAL-1 to CAL-3): {@code 1 ± (actual − target) ÷ |target|}, which also works
     * below zero. A target of zero is met or not. Never below 0.
     */
    public static BigDecimal achievement(BigDecimal target, BigDecimal actual, boolean lowerIsBetter) {
        if (target == null || actual == null) {
            return null;
        }
        if (target.signum() == 0) {
            boolean met = lowerIsBetter ? actual.signum() <= 0 : actual.signum() >= 0;
            return met ? HUNDRED : BigDecimal.ZERO;
        }
        BigDecimal off = actual.subtract(target).multiply(HUNDRED).divide(target.abs(), MC);
        BigDecimal percent = lowerIsBetter ? HUNDRED.subtract(off) : HUNDRED.add(off);
        return percent.max(BigDecimal.ZERO);
    }

    /** Percentages are shown, compared with the bands and stored with one decimal (CAL-7). */
    public static BigDecimal round(BigDecimal percent) {
        return percent == null ? null : percent.setScale(1, RoundingMode.HALF_UP);
    }

    /** Σ weight × achievement over the goals with data, each counted for at most {@code cap} percent (CAL-3 to CAL-5). */
    public static Overall overall(List<Weighted> goals, BigDecimal cap) {
        BigDecimal all = BigDecimal.ZERO;
        BigDecimal known = BigDecimal.ZERO;
        BigDecimal sum = BigDecimal.ZERO;
        for (Weighted g : goals) {
            all = all.add(g.weight());
            if (g.achievement() != null) {
                known = known.add(g.weight());
                sum = sum.add(g.weight().multiply(g.achievement().min(cap)));
            }
        }
        if (known.signum() == 0) {
            return new Overall(null, BigDecimal.ZERO.setScale(1));
        }
        return new Overall(round(sum.divide(known, MC)), round(known.multiply(HUNDRED).divide(all, MC)));
    }

    /** The part of the target expected by now for a figure that builds up, else the full target (CAL-9). */
    public static BigDecimal expected(KpiMethod method, KpiUnit unit, BigDecimal target, long completedDays, long days) {
        if (target == null || !method.buildsUp(unit)) {
            return target;
        }
        long done = Math.clamp(completedDays, 0, days);
        return target.multiply(BigDecimal.valueOf(done)).divide(BigDecimal.valueOf(days), MC);
    }

    /** Ahead, on track, at risk or behind; "Too early" until a tenth of the period has passed (CAL-9, CAL-10). */
    public static Progress progress(KpiMethod method, KpiUnit unit, BigDecimal target, BigDecimal actual,
            boolean lowerIsBetter, long completedDays, long days, Limits limits) {
        if (target == null || actual == null) {
            return Progress.NO_DATA;
        }
        if (completedDays * 10 < days) {
            return Progress.TOO_EARLY;
        }
        BigDecimal pace = round(achievement(expected(method, unit, target, completedDays, days), actual, lowerIsBetter));
        if (pace.compareTo(limits.ahead()) >= 0) {
            return Progress.AHEAD;
        }
        if (pace.compareTo(limits.onTrack()) >= 0) {
            return Progress.ON_TRACK;
        }
        return pace.compareTo(limits.atRisk()) >= 0 ? Progress.AT_RISK : Progress.BEHIND;
    }

    /** Actual less target; null without either (CAL-12). */
    public static BigDecimal variance(BigDecimal target, BigDecimal actual) {
        return target == null || actual == null ? null : actual.subtract(target);
    }

    /** Whether a variance is good news; zero is. */
    public static Boolean favourable(BigDecimal variance, boolean lowerIsBetter) {
        return variance == null ? null : lowerIsBetter ? variance.signum() <= 0 : variance.signum() >= 0;
    }

    /** (now − before) ÷ |before| in percent with one decimal, null without an earlier figure or when it is 0 (TRD-3). */
    public static BigDecimal change(BigDecimal before, BigDecimal now) {
        return before == null || now == null || before.signum() == 0 ? null
                : round(now.subtract(before).multiply(HUNDRED).divide(before.abs(), MC));
    }

    /**
     * Equal weights that total exactly 100, the last one taking the remainder (CAL-4): 33.33, 33.33, 33.34.
     */
    public static List<BigDecimal> equalWeights(int goals) {
        if (goals <= 0) {
            return List.of();
        }
        BigDecimal each = HUNDRED.divide(BigDecimal.valueOf(goals), 2, RoundingMode.DOWN);
        List<BigDecimal> out = new java.util.ArrayList<>(java.util.Collections.nCopies(goals, each));
        out.set(goals - 1, HUNDRED.subtract(each.multiply(BigDecimal.valueOf(goals - 1L))));
        return out;
    }
}
