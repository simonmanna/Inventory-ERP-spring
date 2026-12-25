package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.inventoryerp.decision.application.ForecastEngine.Accuracy;
import com.inventoryerp.decision.application.ForecastEngine.Input;
import com.inventoryerp.decision.application.ForecastEngine.Method;
import com.inventoryerp.decision.application.ForecastEngine.Point;
import com.inventoryerp.decision.application.ForecastEngine.Result;
import com.inventoryerp.manufacturing.application.DemandForecastCalculator;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntToDoubleFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** DC-FC-1..8 golden cases for the forecast engine; DC-FC-10 drift. No Spring. */
class ForecastEngineTest {

    static Input series(String key, int n, IntToDoubleFunction f, String grade, int horizon, boolean nonNegative) {
        List<String> months = new ArrayList<>();
        List<BigDecimal> values = new ArrayList<>();
        YearMonth m = YearMonth.of(2023, 1);
        for (int i = 0; i < n; i++) {
            months.add(m.plusMonths(i).toString());
            values.add(BigDecimal.valueOf(f.applyAsDouble(i)).setScale(2, java.math.RoundingMode.HALF_UP));
        }
        return new Input(key, key, months, values, grade, horizon, nonNegative);
    }

    static Accuracy acc(Result r, String method, int h) {
        return r.accuracy().stream().filter(a -> a.method().equals(method) && a.horizon() == h).findFirst()
                .orElseThrow();
    }

    @Test
    @DisplayName("DC-FC-6: backtest metrics of naive on 10, 20, …, 100 match the hand-worked figures")
    void handWorkedAccuracy() {
        Result r = ForecastEngine.run(series("lin", 10, i -> 10 * (i + 1), "A", 3, true));
        // Seasonal naive needs 12 + 6 months, Holt-Winters 24 + 6: only naive and Holt run, from origin 4 (Holt's
        // four training months) to 9: six origins.
        assertThat(r.tried()).extracting(ForecastEngine.Tried::method).containsExactly("naive", "holt");
        assertThat(r.backtestOrigins()).isEqualTo(6);
        assertThat(r.benchmark()).isEqualTo("naive");
        // h=1: six errors of 10; Σ|actual| = 50+…+100 = 450; MASE scale = mean one-step change 10.
        Accuracy h1 = acc(r, "naive", 1);
        assertThat(h1.n()).isEqualTo(6);
        assertThat(h1.mae()).isEqualByComparingTo("10.00");
        assertThat(h1.wape()).isEqualByComparingTo("0.1333");
        assertThat(h1.mase()).isEqualByComparingTo("1.0000");
        // Only the last origin has five earlier errors: its error (10) lies in [10, 10].
        assertThat(h1.coverage80()).isEqualByComparingTo("1.0000");
        Accuracy h2 = acc(r, "naive", 2);
        assertThat(h2.n()).isEqualTo(5);
        assertThat(h2.mae()).isEqualByComparingTo("20.00");
        assertThat(h2.wape()).isEqualByComparingTo("0.2500");
        assertThat(h2.mase()).isEqualByComparingTo("2.0000");
        assertThat(h2.coverage80()).isNull();
        Accuracy h3 = acc(r, "naive", 3);
        assertThat(h3.n()).isEqualTo(4);
        assertThat(h3.mae()).isEqualByComparingTo("30.00");
        assertThat(h3.wape()).isEqualByComparingTo("0.3529");
        // Holt learns the trend and beats naive.
        assertThat(r.method()).isEqualTo("holt");
        assertThat(r.reasons()).doesNotContain("BENCHMARK_NOT_BEATEN").contains("SHORT_HISTORY");
        assertThat(r.reliability()).isEqualTo(ForecastEngine.LOW);
        assertThat(r.firstMonth()).isEqualTo("2023-11");
        assertThat(r.points()).extracting(Point::month).containsExactly("2023-11", "2023-12", "2024-01");
    }

    @Test
    @DisplayName("DC-FC-5: nothing beats the benchmark on a flat series, so the benchmark is shown and says so")
    void benchmarkNotBeaten() {
        Result r = ForecastEngine.run(series("flat", 10, i -> 100, "A", 4, true));
        assertThat(r.method()).isEqualTo("naive");
        assertThat(r.reasons()).contains("BENCHMARK_NOT_BEATEN", "SHORT_HISTORY");
        for (Point p : r.points()) {
            assertThat(p.point()).isEqualByComparingTo("100.00");
            assertThat(p.lo95()).isEqualByComparingTo("100.00");
            assertThat(p.hi95()).isEqualByComparingTo("100.00");
        }
        assertThat(acc(r, "naive", 1).mase()).as("scale 0: MASE undefined").isNull();
        assertThat(acc(r, "naive", 1).wape()).isEqualByComparingTo("0.0000");
    }

    @Test
    @DisplayName("DC-FC-3: Holt is the same recursion and start as manufacturing's weekly forecast")
    void holtMatchesManufacturing() {
        double[] y = {5, 7, 6, 9, 12, 10, 14, 13, 15};
        double[] mine = ForecastEngine.holt(y, 0.3, 0.1);
        List<BigDecimal> weekly = new ArrayList<>();
        for (double v : y) {
            weekly.add(BigDecimal.valueOf(v));
        }
        DemandForecastCalculator.Result theirs = DemandForecastCalculator.smooth(weekly);
        assertThat(mine[1]).isCloseTo(theirs.level().doubleValue(), within(1e-4));
        assertThat(mine[2]).isCloseTo(theirs.trend().doubleValue(), within(1e-4));
    }

    @Test
    @DisplayName("DC-FC-4: on three years of trend + season + noise, a Holt-Winters method beats seasonal naive")
    void seasonalSeries() {
        double[] season = {0, 50, 100, 150, 100, 50, 0, -50, -100, -150, -100, -50};
        Result r = ForecastEngine.run(series("rev", 36, i -> 1000 + 10 * i + season[i % 12] + noise(i), "A", 12,
                true));
        assertThat(r.benchmark()).isEqualTo("seasonal_naive");
        assertThat(r.tried()).hasSize(5);
        assertThat(r.backtestOrigins()).isEqualTo(12);
        assertThat(r.method()).startsWith("holt_winters");
        assertThat(r.reliability()).as(r.reasons() + " " + acc(r, r.method(), 1)).isEqualTo(ForecastEngine.OK);
        assertThat(r.reasons()).isEmpty();
        assertThat(acc(r, r.method(), 1).mae()).isLessThan(acc(r, "seasonal_naive", 1).mae());
        assertThat(r.points()).hasSize(12);
        for (Point p : r.points()) {
            assertThat(p.lo95()).isLessThanOrEqualTo(p.lo80());
            assertThat(p.lo80()).isLessThanOrEqualTo(p.point());
            assertThat(p.point()).isLessThanOrEqualTo(p.hi80());
            assertThat(p.hi80()).isLessThanOrEqualTo(p.hi95());
        }
        // The next month is month 36: 1000 + 360 + season[0], give or take the noise.
        assertThat(r.points().getFirst().point().doubleValue()).isCloseTo(1360, within(60.0));
    }

    /** A fixed pseudo-random disturbance between −30 and 30. */
    static double noise(int i) {
        return ((i * 7919L) % 13 - 6) * 5;
    }

    @Test
    @DisplayName("DC-FC-8: errors that repeat (no noise, wrong-shaped model) make intervals too narrow: labelled low")
    void systematicErrorsLabelled() {
        double[] season = {0, 50, 100, 150, 100, 50, 0, -50, -100, -150, -100, -50};
        Result r = ForecastEngine.run(series("rev", 36, i -> 1000 + 10 * i + season[i % 12], "A", 12, true));
        assertThat(acc(r, "seasonal_naive", 1).mae()).as("one year of trend: 120 every month")
                .isEqualByComparingTo("120.00");
        assertThat(r.method()).startsWith("holt_winters");
        assertThat(r.reasons()).contains("INTERVALS_TOO_NARROW");
        assertThat(r.reliability()).isEqualTo(ForecastEngine.LOW);
    }

    @Test
    @DisplayName("DC-FC-4: multiplicative Holt-Winters is not tried on a series with a zero or negative month")
    void multiplicativeNeedsPositive() {
        Result r = ForecastEngine.run(series("p", 36, i -> i == 5 ? 0 : 100 + i, "A", 6, false));
        assertThat(r.tried()).extracting(ForecastEngine.Tried::method)
                .doesNotContain(Method.HOLT_WINTERS_MULTIPLICATIVE.code).contains(Method.HOLT_WINTERS_ADDITIVE.code);
    }

    @Test
    @DisplayName("DC-FC-8: withheld on grade D, under 7 months, or no activity; low on grade C")
    void withheld() {
        Result d = ForecastEngine.run(series("d", 30, i -> 100 + i, "D", 6, true));
        assertThat(d.reliability()).isEqualTo(ForecastEngine.WITHHELD);
        assertThat(d.reasons()).containsExactly("DATA_GRADE_D");
        assertThat(d.points()).isEmpty();
        Result shortOne = ForecastEngine.run(series("s", 6, i -> 100 + i, "A", 6, true));
        assertThat(shortOne.reasons()).containsExactly("INSUFFICIENT_HISTORY");
        assertThat(shortOne.method()).isNull();
        Result zero = ForecastEngine.run(series("z", 12, i -> 0, "A", 6, true));
        assertThat(zero.reasons()).containsExactly("NO_ACTIVITY");
        Result c = ForecastEngine.run(series("c", 30, i -> 100 + i, "C", 6, true));
        assertThat(c.reliability()).isEqualTo(ForecastEngine.LOW);
        assertThat(c.reasons()).contains("DATA_GRADE_C");
    }

    @Test
    @DisplayName("DC-FC-7: past the last horizon with five errors, the interval grows with √h")
    void intervalWidening() {
        double[][] e = new double[6][3];
        for (int k = 0; k < 6; k++) {
            e[k][0] = k - 2.5;
            e[k][1] = k < 5 ? 2 * (k - 2) : Double.NaN;
            e[k][2] = k < 4 ? 1 : Double.NaN;
        }
        double[] q1 = ForecastEngine.quantiles(e, 0);
        double[] q3 = ForecastEngine.quantiles(e, 2);
        double[] q2 = ForecastEngine.quantiles(e, 1);
        // h=3 has four errors: h=2's quantiles × √(3/2).
        for (int i = 0; i < 4; i++) {
            assertThat(q3[i]).isCloseTo(q2[i] * Math.sqrt(1.5), within(1e-9));
        }
        // Type-7 quantiles of −2.5…2.5 step 1: q10 = −2.0, q90 = 2.0.
        assertThat(q1[1]).isCloseTo(-2.0, within(1e-9));
        assertThat(q1[2]).isCloseTo(2.0, within(1e-9));
    }

    @Test
    @DisplayName("DC-RULE-3: the same input gives the same result hash")
    void deterministic() {
        double[] season = {0, 5, 9, 3, -2, -8, -4, 1, 6, 2, -6, -6};
        Input in = series("rev", 30, i -> 200 + 3 * i + season[i % 12] + (i % 5), "B", 12, true);
        String a = DcHash.sha256(DcHash.canonical(ForecastEngine.run(in)));
        String b = DcHash.sha256(DcHash.canonical(ForecastEngine.run(DcHash.read(DcHash.canonical(in), Input.class))));
        assertThat(a).isEqualTo(b);
    }

    @Test
    @DisplayName("DC-FC-10: three tracked months in a row outside the 80 % range is drift")
    void drift() {
        List<DcForecastService.Tracked> months = new ArrayList<>();
        months.add(tracked("2026-01", 100, 90, 110, 105));
        months.add(tracked("2026-02", 100, 90, 110, 130));
        months.add(tracked("2026-03", 100, 90, 110, 80));
        DcForecastService.Monitor m = DcForecastService.monitor("revenue", "Net revenue", months);
        assertThat(m.drift()).isFalse();
        months.add(tracked("2026-04", 100, 90, 110, 140));
        m = DcForecastService.monitor("revenue", "Net revenue", months);
        assertThat(m.drift()).isTrue();
        // |5| + |30| + |20| + |40| = 95 over 4 months; Σ actual = 455; one of four inside.
        assertThat(m.mae()).isEqualByComparingTo("23.75");
        assertThat(m.wape()).isEqualByComparingTo("0.2088");
        assertThat(m.coverage80()).isEqualByComparingTo("0.2500");
    }

    static DcForecastService.Tracked tracked(String month, int point, int lo, int hi, int actual) {
        BigDecimal a = BigDecimal.valueOf(actual);
        boolean in = actual >= lo && actual <= hi;
        return new DcForecastService.Tracked(month, "r", 1, BigDecimal.valueOf(point), BigDecimal.valueOf(lo),
                BigDecimal.valueOf(hi), BigDecimal.valueOf(lo - 10), BigDecimal.valueOf(hi + 10), a, in,
                actual >= lo - 10 && actual <= hi + 10);
    }
}
