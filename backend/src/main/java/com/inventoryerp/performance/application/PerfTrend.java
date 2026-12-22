package com.inventoryerp.performance.application;

import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Where a row of results is heading (spec section 12). A result is an overall result or the achievement of one KPI, in
 * percent with one decimal as people see it.
 *
 * @param latest the newest result, null without any
 * @param before the average of the three periods right before it; null unless all three have a result
 * @param direction improving, declining or steady; null without {@code before} (TRD-6)
 * @param under how many periods in a row, back from the newest result, were below 100%; a gap ends the run
 * @param consistentlyUnder {@code under} reached the number in the settings (TRD-5)
 */
record PerfTrend(BigDecimal latest, BigDecimal before, String direction, int under, boolean consistentlyUnder) {

    static final String IMPROVING = "improving";
    static final String DECLINING = "declining";
    static final String STEADY = "steady";

    /** As many periods as beside a goal (TRD-1). */
    static final int AVERAGED = 3;

    private static final PerfTrend NONE = new PerfTrend(null, null, null, 0, false);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /**
     * @param results one per period, the oldest first; null where the owner has no closed scorecard or no data
     * @param underPeriods setting, normally 3
     * @param points setting, normally 5
     */
    static PerfTrend of(List<BigDecimal> results, int underPeriods, BigDecimal points) {
        int last = results.size() - 1;
        while (last >= 0 && results.get(last) == null) {
            last--;
        }
        if (last < 0) {
            return NONE;
        }
        BigDecimal latest = results.get(last);
        int under = 0;
        while (under <= last && results.get(last - under) != null && results.get(last - under).compareTo(HUNDRED) < 0) {
            under++;
        }
        BigDecimal before = last < AVERAGED ? null : average(results.subList(last - AVERAGED, last));
        String direction = null;
        if (before != null) {
            BigDecimal change = latest.subtract(before);
            direction = change.abs().compareTo(points) < 0 || change.signum() == 0 ? STEADY
                    : change.signum() > 0 ? IMPROVING : DECLINING;
        }
        return new PerfTrend(latest, before, direction, under, under >= underPeriods);
    }

    private static BigDecimal average(List<BigDecimal> results) {
        return results.stream().anyMatch(Objects::isNull) ? null : results.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(results.size()), 1, RoundingMode.HALF_UP);
    }

    /** In points: 86 after an average of 80 is +6. */
    BigDecimal change() {
        return before == null ? null : latest.subtract(before);
    }

    Map<String, Object> json() {
        return Obj.of("latest", JsNumbers.js(latest), "before", JsNumbers.js(before), "change", JsNumbers.js(change()),
                "direction", direction, "under", under, "consistentlyUnder", consistentlyUnder);
    }
}
