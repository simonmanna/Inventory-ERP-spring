package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.performance.application.KpiMath;
import com.inventoryerp.performance.application.KpiMath.Limits;
import com.inventoryerp.performance.application.KpiMath.Overall;
import com.inventoryerp.performance.application.KpiMath.Progress;
import com.inventoryerp.performance.application.KpiMath.Weighted;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Every worked example of sections 5 to 7 and 12 of docs/spec/performance.md; the rule is in the name. */
class KpiMathTest {

    static final BigDecimal CAP = BigDecimal.valueOf(120);

    static BigDecimal d(String v) {
        return v == null ? null : new BigDecimal(v);
    }

    @ParameterizedTest(name = "CAL-1/2: target {0}, actual {1}, lower is better {2} -> {3}%")
    @CsvSource({
        "500, 380, false, 76.0", "50000, 42000, false, 84.0", "30, 35, false, 116.7", // the client's example
        "20000, 22000, true, 90.0", "20000, 18000, true, 110.0", // expenses
        "-10000, -8000, false, 120.0", "-10000, -12000, false, 80.0", // a planned loss
        "0, 0, true, 100.0", "0, 3, true, 0.0", // accidents
        "0, 150, false, 100.0", "0, -20, false, 0.0", // budget variance
        "100, 105, true, 95.0", "100, 90, true, 110.0", // budget used
        "500, 900, false, 180.0", "100, 250, true, 0.0", "100, -5, false, 0.0"}) // CAL-3: never below zero
    void achievement(String target, String actual, boolean lower, String expected) {
        assertThat(KpiMath.round(KpiMath.achievement(d(target), d(actual), lower))).isEqualByComparingTo(expected);
    }

    static Weighted goal(String weight, String target, String actual) {
        return new Weighted(d(weight), KpiMath.achievement(d(target), d(actual), false));
    }

    @Test
    @DisplayName("CAL-4: the client's example gives 92.2%")
    void clientExample() {
        List<BigDecimal> w = KpiMath.equalWeights(3);
        assertThat(w).containsExactly(d("33.33"), d("33.33"), d("33.34"));
        Overall o = KpiMath.overall(List.of(new Weighted(w.get(0), KpiMath.achievement(d("500"), d("380"), false)),
                new Weighted(w.get(1), KpiMath.achievement(d("50000"), d("42000"), false)),
                new Weighted(w.get(2), KpiMath.achievement(d("30"), d("35"), false))), CAP);
        assertThat(o.percent()).isEqualByComparingTo("92.2");
        assertThat(o.basis()).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("CAL-4: equal weights always total 100")
    void equalWeights() {
        for (int n = 1; n <= 20; n++) {
            assertThat(KpiMath.equalWeights(n).stream().reduce(BigDecimal.ZERO, BigDecimal::add)).as(n + " goals")
                    .isEqualByComparingTo("100");
        }
        assertThat(KpiMath.equalWeights(0)).isEmpty();
    }

    @Test
    @DisplayName("CAL-3: 180% counts as 120% in the overall")
    void cap() {
        assertThat(KpiMath.overall(List.of(goal("50", "500", "900"), goal("50", "100", "60")), CAP).percent())
                .isEqualByComparingTo("90.0");
    }

    @Test
    @DisplayName("CAL-5: a goal without data is left out and the rest is scaled up")
    void noData() {
        Overall o = KpiMath.overall(List.of(goal("40", "50000", "42000"), goal("20", "30", "35"), goal("40", "10", null)),
                CAP);
        assertThat(o.percent()).isEqualByComparingTo("94.9");
        assertThat(o.basis()).isEqualByComparingTo("60.0");
        Overall none = KpiMath.overall(List.of(goal("100", "10", null)), CAP);
        assertThat(none.percent()).isNull();
        assertThat(none.basis()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("CAL-6: zero is a figure, an average or ratio over nothing is no data")
    void zeroAndNoData() {
        assertThat(KpiMath.value(KpiMethod.SUM, KpiUnit.MONEY, BigDecimal.ZERO, null)).isEqualByComparingTo("0");
        assertThat(KpiMath.value(KpiMethod.AVERAGE, KpiUnit.DAYS, BigDecimal.ZERO, BigDecimal.ZERO)).isNull();
        assertThat(KpiMath.value(KpiMethod.RATIO, KpiUnit.PERCENT, BigDecimal.ONE, BigDecimal.ZERO)).isNull();
        assertThat(KpiMath.value(KpiMethod.RATIO, KpiUnit.PERCENT, BigDecimal.ONE, null)).isNull();
        assertThat(KpiMath.value(KpiMethod.SUM, KpiUnit.MONEY, null, null)).isNull();
        assertThat(KpiMath.achievement(d("10"), null, false)).isNull();
    }

    @Test
    @DisplayName("CAL-7: the rounded percentage is rated: 99.95% is 100.0%")
    void rounding() {
        assertThat(KpiMath.round(d("99.95"))).isEqualByComparingTo("100.0");
        assertThat(KpiMath.round(d("99.9499"))).isEqualByComparingTo("99.9");
    }

    @Test
    @DisplayName("KPI-3: the department takes 3.0 days, not the 5.0 of the two averages")
    void groupFromParts() {
        KpiParts group = KpiParts.of(d("20"), d("10")).plus(KpiParts.of(d("16"), d("2")));
        assertThat(KpiMath.value(KpiMethod.AVERAGE, KpiUnit.DAYS, group.part(), group.whole()))
                .isEqualByComparingTo("3");
    }

    @ParameterizedTest(name = "section 8: {0} of {1} is {2}%")
    @CsvSource({"17, 18, 94.4", "2, 17, 11.8", "2, 12, 16.7", "17, 17, 100.0", "46, 49, 93.9", "188, 200, 94.0",
        "18, 24, 75.0"})
    void ratios(String part, String whole, String percent) {
        assertThat(KpiMath.round(KpiMath.value(KpiMethod.RATIO, KpiUnit.PERCENT, d(part), d(whole))))
                .isEqualByComparingTo(percent);
    }

    @Test
    @DisplayName("KPI-2: a ratio in times and a difference")
    void timesAndDifference() {
        assertThat(KpiMath.value(KpiMethod.RATIO, KpiUnit.TIMES, d("60000"), d("40000"))).isEqualByComparingTo("1.5");
        assertThat(KpiMath.value(KpiMethod.DIFFERENCE, KpiUnit.MONEY, d("42000"), d("30000")))
                .isEqualByComparingTo("12000");
    }

    @ParameterizedTest(name = "CAL-9: {0} sold after 12 of 30 days, target 500 -> {1}")
    @CsvSource({"230, AHEAD", "220, AHEAD", "190, ON_TRACK", "180, ON_TRACK", "160, AT_RISK", "140, AT_RISK", "130, BEHIND",
        "0, BEHIND"})
    void progress(String sold, Progress expected) {
        assertThat(KpiMath.progress(KpiMethod.SUM, KpiUnit.NUMBER, d("500"), d(sold), false, 12, 30, Limits.DEFAULT)).isEqualTo(expected);
    }

    @Test
    @DisplayName("CAL-9: profit is compared with the target expected by now (P1): 3,800 of 12,000 on day 10 is 95%")
    void profitPace() {
        BigDecimal expected = KpiMath.expected(KpiMethod.DIFFERENCE, KpiUnit.NUMBER, d("12000"), 10, 30);
        assertThat(expected).isEqualByComparingTo("4000");
        assertThat(KpiMath.round(KpiMath.achievement(expected, d("3800"), false))).isEqualByComparingTo("95.0");
        assertThat(KpiMath.progress(KpiMethod.DIFFERENCE, KpiUnit.NUMBER, d("12000"), d("3800"), false, 10, 30, Limits.DEFAULT))
                .isEqualTo(Progress.ON_TRACK);
    }

    @Test
    @DisplayName("CAL-9: an average, a ratio and a closing balance are compared with the full target")
    void fullTarget() {
        for (KpiMethod m : List.of(KpiMethod.AVERAGE, KpiMethod.RATIO, KpiMethod.CLOSING)) {
            assertThat(KpiMath.expected(m, KpiUnit.NUMBER, d("95"), 12, 30)).as(m.value()).isEqualByComparingTo("95");
        }
        assertThat(KpiMath.progress(KpiMethod.RATIO, KpiUnit.NUMBER, d("95"), d("94.4"), false, 12, 30, Limits.DEFAULT))
                .isEqualTo(Progress.ON_TRACK);
        // spending builds up: after 12 of 30 days 8,000 of 20,000 is expected
        assertThat(KpiMath.progress(KpiMethod.SUM, KpiUnit.NUMBER, d("20000"), d("8800"), true, 12, 30, Limits.DEFAULT))
                .isEqualTo(Progress.ON_TRACK);
        assertThat(KpiMath.progress(KpiMethod.SUM, KpiUnit.NUMBER, d("20000"), d("11000"), true, 12, 30, Limits.DEFAULT))
                .isEqualTo(Progress.BEHIND);
    }

    @Test
    @DisplayName("CAL-9: a ratio counted in times builds up: 2 times a month is 0.8 times after 12 of 30 days")
    void timesBuildUp() {
        assertThat(KpiMath.expected(KpiMethod.RATIO, KpiUnit.TIMES, d("2"), 12, 30)).isEqualByComparingTo("0.8");
        assertThat(KpiMath.expected(KpiMethod.RATIO, KpiUnit.PERCENT, d("95"), 12, 30)).isEqualByComparingTo("95");
        assertThat(KpiMath.progress(KpiMethod.RATIO, KpiUnit.TIMES, d("2"), d("0.8"), false, 12, 30, Limits.DEFAULT))
                .isEqualTo(Progress.ON_TRACK);
        assertThat(KpiMath.progress(KpiMethod.RATIO, KpiUnit.TIMES, d("2"), d("0.5"), false, 12, 30, Limits.DEFAULT))
                .isEqualTo(Progress.BEHIND);
    }

    @Test
    @DisplayName("CAL-10: too early until a tenth of the period has passed")
    void tooEarly() {
        assertThat(KpiMath.progress(KpiMethod.SUM, KpiUnit.NUMBER, d("500"), d("0"), false, 2, 30, Limits.DEFAULT))
                .isEqualTo(Progress.TOO_EARLY);
        assertThat(KpiMath.progress(KpiMethod.SUM, KpiUnit.NUMBER, d("500"), d("0"), false, 3, 30, Limits.DEFAULT))
                .isEqualTo(Progress.BEHIND);
        assertThat(KpiMath.progress(KpiMethod.SUM, KpiUnit.NUMBER, d("500"), null, false, 12, 30, Limits.DEFAULT))
                .isEqualTo(Progress.NO_DATA);
    }

    @ParameterizedTest(name = "CAL-12: target {0}, actual {1} -> {3}")
    @CsvSource({"500, 380, false, -120, false", "30, 35, false, 5, true", "20000, 22000, true, 2000, false",
        "20000, 20000, true, 0, true"})
    void variance(String target, String actual, boolean lower, String variance, boolean favourable) {
        BigDecimal v = KpiMath.variance(d(target), d(actual));
        assertThat(v).isEqualByComparingTo(variance);
        assertThat(KpiMath.favourable(v, lower)).isEqualTo(favourable);
    }

    @Test
    @DisplayName("TRD-3: 42,000 after an average of 41,000 is +2.4%; no change without an earlier figure")
    void change() {
        assertThat(KpiMath.change(d("41000"), d("42000"))).isEqualByComparingTo("2.4");
        assertThat(KpiMath.change(d("-100"), d("-50"))).isEqualByComparingTo("50.0");
        assertThat(KpiMath.change(BigDecimal.ZERO, d("5"))).isNull();
        assertThat(KpiMath.change(null, d("5"))).isNull();
    }
}
