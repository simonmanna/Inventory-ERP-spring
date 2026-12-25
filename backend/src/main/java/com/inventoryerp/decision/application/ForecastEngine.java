package com.inventoryerp.decision.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DC-3 forecast engine (ADR-S107, DC-FC-1..8): pure, deterministic, no Spring. Monthly series only.
 *
 * <p>Methods: naive, seasonal naive (season 12), Holt (level + trend, the same recursion and start as
 * {@code manufacturing DemandForecastCalculator}: level = first value, trend 0) and Holt-Winters additive and
 * multiplicative. Smoothing parameters come from a fixed grid by the lowest one-step squared error; ties keep the
 * first grid point. Every method is tried by a rolling-origin backtest on the same origins; the method with the lowest
 * mean absolute error over the first {@link #SELECTION_HORIZON} months ahead is chosen, and it must beat the benchmark
 * (seasonal naive when it can run, else naive) strictly, else the benchmark is used and the reason says so.
 *
 * <p>Intervals: empirical quantiles of the backtest errors at each horizon; past the last horizon with at least
 * {@link #MIN_RESIDUALS} errors, the last such quantiles grow with the square root of the horizon. Coverage is measured
 * out of sample inside the backtest: each origin's interval uses only errors whose month was known at that origin.
 *
 * <p>Arithmetic is in doubles (Java's IEEE arithmetic is the same on every machine); every figure leaving the engine is
 * rounded to 2 decimals HALF_UP, ratios to 4.
 */
public final class ForecastEngine {

    public static final String NAME = "forecast";
    public static final String VERSION = "forecast-1";
    public static final int SEASON = 12;
    /** A method is tried only when it can be backtested from at least this many origins. */
    public static final int MIN_ORIGINS = 6;
    /** Errors needed at a horizon to give an interval from them. */
    public static final int MIN_RESIDUALS = 5;
    /** Methods are compared on 1..this many months ahead. */
    public static final int SELECTION_HORIZON = 3;
    /** Two seasons: below this, no seasonal method and the forecast is labelled low reliability. */
    public static final int SEASONAL_HISTORY = 2 * SEASON;

    public static final String OK = "ok";
    public static final String LOW = "low";
    public static final String WITHHELD = "withheld";

    private static final double[] GRID_HOLT = {0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9};
    private static final double[] GRID_HW = {0.1, 0.3, 0.5, 0.7, 0.9};

    /** The methods with the training months each needs at least. */
    public enum Method {
        NAIVE("naive", 1),
        SEASONAL_NAIVE("seasonal_naive", SEASON),
        HOLT("holt", 4),
        HOLT_WINTERS_ADDITIVE("holt_winters_additive", SEASONAL_HISTORY),
        HOLT_WINTERS_MULTIPLICATIVE("holt_winters_multiplicative", SEASONAL_HISTORY);

        public final String code;
        final int minTrain;

        Method(String code, int minTrain) {
            this.code = code;
            this.minTrain = minTrain;
        }
    }

    /**
     * One series to forecast.
     *
     * @param months complete months of history, oldest first, consecutive
     * @param values one value per month
     * @param grade data-quality grade of the books (DC-DQ-9)
     * @param nonNegative the series cannot go below zero (revenue, expenses, quantities): points and bounds are cut at
     *     zero
     */
    public record Input(String seriesKey, String label, List<String> months, List<BigDecimal> values, String grade,
            int horizonMonths, boolean nonNegative) {}

    public record Point(String month, int ahead, BigDecimal point, BigDecimal lo80, BigDecimal hi80, BigDecimal lo95,
            BigDecimal hi95) {}

    /** Backtest accuracy of one method at one horizon; ratios null when undefined. */
    public record Accuracy(String method, int horizon, int n, BigDecimal mae, BigDecimal wape, BigDecimal mase,
            BigDecimal coverage80, BigDecimal coverage95, boolean chosen) {}

    /** A method tried: its selection score (mean absolute error, 1..{@link #SELECTION_HORIZON} ahead). */
    public record Tried(String method, BigDecimal score, Map<String, BigDecimal> parameters) {}

    public record Result(String engine, String engineVersion, String seriesKey, String label, String reliability,
            List<String> reasons, String method, String benchmark, Map<String, BigDecimal> parameters,
            List<String> historyMonths, List<BigDecimal> history, String firstMonth, int horizonMonths,
            int backtestOrigins, List<Tried> tried, List<Point> points, List<Accuracy> accuracy) {}

    private ForecastEngine() {}

    /** The month after the last history month. */
    public static String firstMonth(List<String> months) {
        return YearMonth.parse(months.getLast()).plusMonths(1).toString();
    }

    /** DC-FC-1..8. */
    public static Result run(Input in) {
        List<String> reasons = new ArrayList<>();
        int n = in.values().size();
        String first = n == 0 ? null : firstMonth(in.months());
        double[] y = new double[n];
        boolean allZero = true;
        boolean allPositive = n > 0;
        for (int i = 0; i < n; i++) {
            y[i] = in.values().get(i).doubleValue();
            allZero &= y[i] == 0;
            allPositive &= y[i] > 0;
        }
        if ("D".equals(in.grade())) {
            reasons.add("DATA_GRADE_D");
        }
        if (n < Method.NAIVE.minTrain + MIN_ORIGINS) {
            reasons.add("INSUFFICIENT_HISTORY");
        } else if (allZero) {
            reasons.add("NO_ACTIVITY");
        }
        if (!reasons.isEmpty()) {
            return new Result(NAME, VERSION, in.seriesKey(), in.label(), WITHHELD, reasons, null, null, Map.of(),
                    in.months(), in.values(), first, in.horizonMonths(), 0, List.of(), List.of(), List.of());
        }

        List<Method> eligible = new ArrayList<>();
        for (Method m : Method.values()) {
            boolean enough = n - m.minTrain >= MIN_ORIGINS;
            if (enough && (m != Method.HOLT_WINTERS_MULTIPLICATIVE || allPositive)) {
                eligible.add(m);
            }
        }
        int start = eligible.stream().mapToInt(m -> m.minTrain).max().orElseThrow();
        int origins = n - start;
        int horizon = in.horizonMonths();
        Method benchmark = eligible.contains(Method.SEASONAL_NAIVE) ? Method.SEASONAL_NAIVE : Method.NAIVE;
        double scale = maseScale(y);

        Map<Method, double[][]> errors = new LinkedHashMap<>();
        for (Method m : eligible) {
            double[][] e = new double[origins][horizon];
            for (int k = 0; k < origins; k++) {
                int o = start + k;
                double[] f = forecast(m, Arrays.copyOf(y, o), horizon).values();
                for (int h = 0; h < horizon; h++) {
                    e[k][h] = o + h < n ? y[o + h] - f[h] : Double.NaN;
                }
            }
            errors.put(m, e);
        }

        int sel = Math.min(SELECTION_HORIZON, horizon);
        Method chosen = benchmark;
        double best = score(errors.get(benchmark), sel);
        List<Tried> tried = new ArrayList<>();
        for (Method m : eligible) {
            double s = score(errors.get(m), sel);
            tried.add(new Tried(m.code, money(s), parameters(forecast(m, y, 1))));
            if (m != benchmark && s < best) {
                best = s;
                chosen = m;
            }
        }
        if (chosen == benchmark) {
            reasons.add("BENCHMARK_NOT_BEATEN");
        }

        List<Accuracy> accuracy = new ArrayList<>();
        for (Method m : eligible) {
            double[][] e = errors.get(m);
            for (int h = 0; h < horizon; h++) {
                accuracy.add(accuracy(m, h, e, y, start, scale, m == chosen));
            }
        }

        Fit fit = forecast(chosen, y, horizon);
        double[][] ce = errors.get(chosen);
        List<Point> points = new ArrayList<>();
        YearMonth month = YearMonth.parse(first);
        for (int h = 0; h < horizon; h++) {
            double[] q = quantiles(ce, h);
            double f = fit.values()[h];
            double lo80 = Math.min(f, f + q[1]);
            double hi80 = Math.max(f, f + q[2]);
            double lo95 = Math.min(lo80, f + q[0]);
            double hi95 = Math.max(hi80, f + q[3]);
            if (in.nonNegative()) {
                f = Math.max(0, f);
                lo80 = Math.max(0, lo80);
                lo95 = Math.max(0, lo95);
                hi80 = Math.max(f, hi80);
                hi95 = Math.max(hi80, hi95);
            }
            points.add(new Point(month.plusMonths(h).toString(), h + 1, money(f), money(lo80), money(hi80),
                    money(lo95), money(hi95)));
        }

        String reliability = OK;
        if (n < SEASONAL_HISTORY) {
            reasons.add("SHORT_HISTORY");
            reliability = LOW;
        }
        if ("C".equals(in.grade())) {
            reasons.add("DATA_GRADE_C");
            reliability = LOW;
        }
        Accuracy one = accuracy.stream().filter(a -> a.chosen() && a.horizon() == 1).findFirst().orElseThrow();
        if (one.wape() != null && one.wape().compareTo(new BigDecimal("0.5")) > 0) {
            reasons.add("HIGH_ERROR");
            reliability = LOW;
        }
        if (one.coverage80() != null && one.coverage80().compareTo(new BigDecimal("0.6")) < 0) {
            reasons.add("INTERVALS_TOO_NARROW");
            reliability = LOW;
        }
        return new Result(NAME, VERSION, in.seriesKey(), in.label(), reliability, reasons, chosen.code,
                benchmark.code, parameters(fit), in.months(), in.values(), first, horizon, origins, tried, points,
                accuracy);
    }

    // ------------------------------------------------------------------------------------------------ methods

    /** Forecasts of a method fitted on {@code y}, with the parameters it chose. */
    record Fit(double[] values, double alpha, double beta, double gamma) {}

    static Fit forecast(Method m, double[] y, int horizon) {
        return switch (m) {
            case NAIVE -> {
                double[] f = new double[horizon];
                Arrays.fill(f, y[y.length - 1]);
                yield new Fit(f, Double.NaN, Double.NaN, Double.NaN);
            }
            case SEASONAL_NAIVE -> {
                double[] f = new double[horizon];
                for (int h = 0; h < horizon; h++) {
                    f[h] = y[y.length - SEASON + (h % SEASON)];
                }
                yield new Fit(f, Double.NaN, Double.NaN, Double.NaN);
            }
            case HOLT -> holtBest(y, horizon);
            case HOLT_WINTERS_ADDITIVE -> holtWintersBest(y, horizon, false);
            case HOLT_WINTERS_MULTIPLICATIVE -> holtWintersBest(y, horizon, true);
        };
    }

    /** Holt with level = first value and trend 0, as manufacturing's weekly forecast; returns {sse, level, trend}. */
    static double[] holt(double[] y, double alpha, double beta) {
        double level = y[0];
        double trend = 0;
        double sse = 0;
        for (int i = 1; i < y.length; i++) {
            double expected = level + trend;
            double e = y[i] - expected;
            sse += e * e;
            double next = alpha * y[i] + (1 - alpha) * expected;
            trend = beta * (next - level) + (1 - beta) * trend;
            level = next;
        }
        return new double[] {sse, level, trend};
    }

    private static Fit holtBest(double[] y, int horizon) {
        double bestSse = Double.POSITIVE_INFINITY;
        double[] best = null;
        double ba = 0;
        double bb = 0;
        for (double a : GRID_HOLT) {
            for (double b : GRID_HOLT) {
                double[] r = holt(y, a, b);
                if (r[0] < bestSse) {
                    bestSse = r[0];
                    best = r;
                    ba = a;
                    bb = b;
                }
            }
        }
        double[] f = new double[horizon];
        for (int h = 0; h < horizon; h++) {
            f[h] = best[1] + (h + 1) * best[2];
        }
        return new Fit(f, ba, bb, Double.NaN);
    }

    /**
     * Holt-Winters, season 12. Start: level = mean of the first season, trend = (mean of the second season − mean of
     * the first) ÷ 12, seasonal = value − level (additive) or value ÷ level (multiplicative) in the first season.
     * Returns {sse, level, trend, s_0..s_{n-1}}.
     */
    static double[] holtWinters(double[] y, double alpha, double beta, double gamma, boolean mult) {
        int n = y.length;
        double m1 = 0;
        double m2 = 0;
        for (int i = 0; i < SEASON; i++) {
            m1 += y[i];
            m2 += y[i + SEASON];
        }
        m1 /= SEASON;
        m2 /= SEASON;
        double level = m1;
        double trend = (m2 - m1) / SEASON;
        double[] s = new double[n];
        for (int i = 0; i < SEASON; i++) {
            s[i] = mult ? y[i] / m1 : y[i] - m1;
        }
        double sse = 0;
        for (int i = SEASON; i < n; i++) {
            double si = s[i - SEASON];
            double expected = mult ? (level + trend) * si : level + trend + si;
            double e = y[i] - expected;
            sse += e * e;
            double next = alpha * (mult ? y[i] / si : y[i] - si) + (1 - alpha) * (level + trend);
            trend = beta * (next - level) + (1 - beta) * trend;
            level = next;
            s[i] = gamma * (mult ? y[i] / level : y[i] - level) + (1 - gamma) * si;
        }
        double[] out = new double[n + 3];
        out[0] = sse;
        out[1] = level;
        out[2] = trend;
        System.arraycopy(s, 0, out, 3, n);
        return out;
    }

    private static Fit holtWintersBest(double[] y, int horizon, boolean mult) {
        double bestSse = Double.POSITIVE_INFINITY;
        double[] best = null;
        double[] abc = new double[3];
        for (double a : GRID_HW) {
            for (double b : GRID_HW) {
                for (double g : GRID_HW) {
                    double[] r = holtWinters(y, a, b, g, mult);
                    if (Double.isFinite(r[0]) && r[0] < bestSse) {
                        bestSse = r[0];
                        best = r;
                        abc = new double[] {a, b, g};
                    }
                }
            }
        }
        if (best == null) {
            return holtBest(y, horizon);
        }
        int n = y.length;
        double[] f = new double[horizon];
        for (int h = 0; h < horizon; h++) {
            double season = best[3 + n - SEASON + (h % SEASON)];
            double base = best[1] + (h + 1) * best[2];
            f[h] = mult ? base * season : base + season;
        }
        return new Fit(f, abc[0], abc[1], abc[2]);
    }

    // ------------------------------------------------------------------------------------------------ accuracy

    /** Mean absolute error over horizons 1..sel and every origin whose month is known. */
    private static double score(double[][] e, int sel) {
        double sum = 0;
        int count = 0;
        for (double[] row : e) {
            for (int h = 0; h < sel; h++) {
                if (!Double.isNaN(row[h])) {
                    sum += Math.abs(row[h]);
                    count++;
                }
            }
        }
        return count == 0 ? Double.POSITIVE_INFINITY : sum / count;
    }

    /** MASE scale: in-sample mean absolute seasonal difference (one-step difference below two seasons' data). */
    static double maseScale(double[] y) {
        int lag = y.length > SEASON ? SEASON : 1;
        double sum = 0;
        for (int i = lag; i < y.length; i++) {
            sum += Math.abs(y[i] - y[i - lag]);
        }
        return y.length > lag ? sum / (y.length - lag) : 0;
    }

    private static Accuracy accuracy(Method m, int h, double[][] e, double[] y, int start, double scale,
            boolean chosen) {
        double abs = 0;
        double actual = 0;
        int n = 0;
        int in80 = 0;
        int in95 = 0;
        int checked = 0;
        for (int k = 0; k < e.length; k++) {
            if (Double.isNaN(e[k][h])) {
                continue;
            }
            abs += Math.abs(e[k][h]);
            actual += Math.abs(y[start + k + h]);
            n++;
            // Out of sample: only errors whose month (origin k' + h) was before origin k.
            List<Double> known = new ArrayList<>();
            for (int j = 0; j < e.length && j + h < k; j++) {
                if (!Double.isNaN(e[j][h])) {
                    known.add(e[j][h]);
                }
            }
            if (known.size() >= MIN_RESIDUALS) {
                double[] r = known.stream().mapToDouble(Double::doubleValue).sorted().toArray();
                checked++;
                if (e[k][h] >= quantile(r, 0.10) && e[k][h] <= quantile(r, 0.90)) {
                    in80++;
                }
                if (e[k][h] >= quantile(r, 0.025) && e[k][h] <= quantile(r, 0.975)) {
                    in95++;
                }
            }
        }
        BigDecimal mae = n == 0 ? null : money(abs / n);
        BigDecimal wape = n == 0 || actual == 0 ? null : ratio(abs / actual);
        BigDecimal mase = n == 0 || scale == 0 ? null : ratio(abs / n / scale);
        BigDecimal c80 = checked == 0 ? null : ratio((double) in80 / checked);
        BigDecimal c95 = checked == 0 ? null : ratio((double) in95 / checked);
        return new Accuracy(m.code, h + 1, n, mae, wape, mase, c80, c95, chosen);
    }

    /** {q2.5, q10, q90, q97.5} of the errors at horizon h (index), widened by √(h/h') past the last usable one. */
    static double[] quantiles(double[][] e, int h) {
        for (int g = h; g >= 0; g--) {
            List<Double> r = new ArrayList<>();
            for (double[] row : e) {
                if (!Double.isNaN(row[g])) {
                    r.add(row[g]);
                }
            }
            if (r.size() >= MIN_RESIDUALS) {
                double[] s = r.stream().mapToDouble(Double::doubleValue).sorted().toArray();
                double grow = Math.sqrt((h + 1.0) / (g + 1.0));
                return new double[] {quantile(s, 0.025) * grow, quantile(s, 0.10) * grow, quantile(s, 0.90) * grow,
                    quantile(s, 0.975) * grow};
            }
        }
        throw new IllegalStateException("too few backtest errors for an interval");
    }

    /** Linear interpolation between order statistics (Hyndman–Fan type 7) of a sorted array. */
    static double quantile(double[] sorted, double p) {
        double pos = p * (sorted.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(lo + 1, sorted.length - 1);
        return sorted[lo] + (pos - lo) * (sorted[hi] - sorted[lo]);
    }

    private static Map<String, BigDecimal> parameters(Fit f) {
        Map<String, BigDecimal> p = new LinkedHashMap<>();
        if (!Double.isNaN(f.alpha())) {
            p.put("alpha", BigDecimal.valueOf(f.alpha()).setScale(2, RoundingMode.HALF_UP));
        }
        if (!Double.isNaN(f.beta())) {
            p.put("beta", BigDecimal.valueOf(f.beta()).setScale(2, RoundingMode.HALF_UP));
        }
        if (!Double.isNaN(f.gamma())) {
            p.put("gamma", BigDecimal.valueOf(f.gamma()).setScale(2, RoundingMode.HALF_UP));
        }
        return p;
    }

    static BigDecimal money(double v) {
        if (!Double.isFinite(v)) {
            return null;
        }
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal ratio(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP);
    }
}
