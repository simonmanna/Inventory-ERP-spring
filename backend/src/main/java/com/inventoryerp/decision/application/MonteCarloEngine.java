package com.inventoryerp.decision.application;

import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.Function;

/**
 * DC-MC-1..5: seeded Monte Carlo with correlated inputs (ADR-S107). Pure, no Spring.
 *
 * <p>Each iteration draws independent standard normals ε, correlates them with the Cholesky factor L of the user's
 * correlation matrix (z = L·ε, a Gaussian copula), turns each z into a uniform u = Φ(z) and each u into the variable's
 * value through the inverse of its distribution. The same seed, inputs and iteration count give the same result.
 * Structural links (price → volume by elasticity, inflation → costs) live in the model, not in the correlation matrix.
 */
public final class MonteCarloEngine {

    public static final String VERSION = "montecarlo-1";
    public static final int MAX_ITERATIONS = 10_000;

    /**
     * A variable. {@code dist}: {@code uniform} (min, max), {@code triangular} (min, mode, max), {@code normal} (mean,
     * sd; cut to min/max when given), {@code lognormal} (median = mode, sd = σ of the logarithm), {@code discrete}
     * (values with probabilities summing to 1).
     */
    public record Variable(String key, String dist, Double min, Double mode, Double max, Double mean, Double sd,
            double[] values, double[] probs) {}

    /** What the model returns for one draw. */
    public record Outcome(double metric, double minCash) {}

    public record Stats(int iterations, double mean, double p10, double p50, double p90, double min, double max,
            double chanceOfLoss, double chanceCashBelowMinimum, int[] histogram, double histogramFrom,
            double histogramStep) {}

    private MonteCarloEngine() {}

    /** Checks a variable's parameters; throws {@link IllegalArgumentException} with a reason. */
    public static void validate(Variable v) {
        switch (v.dist()) {
            case "uniform" -> need(v.min() != null && v.max() != null && v.max() > v.min(), v, "min < max");
            case "triangular" -> need(v.min() != null && v.mode() != null && v.max() != null && v.min() <= v.mode()
                    && v.mode() <= v.max() && v.max() > v.min(), v, "min ≤ mode ≤ max, min < max");
            case "normal" -> need(v.mean() != null && v.sd() != null && v.sd() > 0 && (v.min() == null || v.max() == null
                    || v.max() > v.min()), v, "sd > 0");
            case "lognormal" -> need(v.mode() != null && v.mode() > 0 && v.sd() != null && v.sd() > 0, v,
                    "median > 0, sd > 0");
            case "discrete" -> {
                need(v.values() != null && v.probs() != null && v.values().length > 0
                        && v.values().length == v.probs().length, v, "values and probabilities of equal length");
                double sum = 0;
                for (double p : v.probs()) {
                    need(p >= 0, v, "probabilities ≥ 0");
                    sum += p;
                }
                need(Math.abs(sum - 1) < 1e-6, v, "probabilities summing to 1");
            }
            default -> throw new IllegalArgumentException(v.key() + ": unknown distribution " + v.dist());
        }
    }

    private static void need(boolean ok, Variable v, String rule) {
        if (!ok) {
            throw new IllegalArgumentException(v.key() + " (" + v.dist() + "): needs " + rule);
        }
    }

    /**
     * Cholesky factor of a correlation matrix: symmetric, ones on the diagonal, entries in [−1, 1], positive
     * semi-definite (a pivot down to −1e-10 counts as 0).
     */
    public static double[][] cholesky(double[][] c) {
        int n = c.length;
        for (int i = 0; i < n; i++) {
            if (c[i].length != n) {
                throw new IllegalArgumentException("The correlation matrix must be square");
            }
            if (Math.abs(c[i][i] - 1) > 1e-9) {
                throw new IllegalArgumentException("The correlation matrix must have 1 on the diagonal");
            }
            for (int j = 0; j < n; j++) {
                if (Math.abs(c[i][j] - c[j][i]) > 1e-9 || c[i][j] < -1 || c[i][j] > 1) {
                    throw new IllegalArgumentException("The correlation matrix must be symmetric with values"
                            + " between -1 and 1");
                }
            }
        }
        double[][] l = new double[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j <= i; j++) {
                double s = c[i][j];
                for (int k = 0; k < j; k++) {
                    s -= l[i][k] * l[j][k];
                }
                if (i == j) {
                    if (s < -1e-10) {
                        throw new IllegalArgumentException("The correlations contradict each other (the matrix is"
                                + " not positive semi-definite)");
                    }
                    l[i][i] = Math.sqrt(Math.max(0, s));
                } else {
                    l[i][j] = l[j][j] == 0 ? 0 : s / l[j][j];
                }
            }
        }
        return l;
    }

    /** Draws {@code iterations} correlated input vectors (index-aligned with {@code vars}). */
    public static double[][] draws(List<Variable> vars, double[][] corr, int iterations, long seed) {
        int n = vars.size();
        double[][] l = cholesky(corr == null ? identity(n) : corr);
        SplittableRandom rnd = new SplittableRandom(seed);
        double[][] out = new double[iterations][n];
        double[] e = new double[n];
        for (int it = 0; it < iterations; it++) {
            for (int i = 0; i < n; i++) {
                e[i] = inverseNormal(open(rnd.nextDouble()));
            }
            for (int i = 0; i < n; i++) {
                double z = 0;
                for (int k = 0; k <= i; k++) {
                    z += l[i][k] * e[k];
                }
                out[it][i] = quantile(vars.get(i), open(normalCdf(z)));
            }
        }
        return out;
    }

    /** Runs the model on every draw and summarises the outcomes. */
    public static Stats run(List<Variable> vars, double[][] corr, int iterations, long seed, double minimumCash,
            Function<double[], Outcome> model) {
        if (iterations < 100 || iterations > MAX_ITERATIONS) {
            throw new IllegalArgumentException("iterations must be between 100 and " + MAX_ITERATIONS);
        }
        vars.forEach(MonteCarloEngine::validate);
        double[][] d = draws(vars, corr, iterations, seed);
        double[] m = new double[iterations];
        int loss = 0;
        int below = 0;
        double sum = 0;
        for (int it = 0; it < iterations; it++) {
            Outcome o = model.apply(d[it]);
            m[it] = o.metric();
            sum += o.metric();
            loss += o.metric() < 0 ? 1 : 0;
            below += o.minCash() < minimumCash ? 1 : 0;
        }
        double[] sorted = m.clone();
        Arrays.sort(sorted);
        double lo = sorted[0];
        double hi = sorted[iterations - 1];
        int bins = 20;
        double step = hi > lo ? (hi - lo) / bins : 1;
        int[] hist = new int[bins];
        for (double v : m) {
            hist[Math.min(bins - 1, (int) ((v - lo) / step))]++;
        }
        return new Stats(iterations, sum / iterations, quantile7(sorted, 0.10), quantile7(sorted, 0.50),
                quantile7(sorted, 0.90), lo, hi, (double) loss / iterations, (double) below / iterations, hist, lo,
                step);
    }

    /** Type-7 quantile of sorted values. */
    static double quantile7(double[] sorted, double p) {
        double h = (sorted.length - 1) * p;
        int i = (int) Math.floor(h);
        return i + 1 < sorted.length ? sorted[i] + (h - i) * (sorted[i + 1] - sorted[i]) : sorted[i];
    }

    /** The value of {@code v} at cumulative probability {@code u} ∈ (0, 1). */
    static double quantile(Variable v, double u) {
        return switch (v.dist()) {
            case "uniform" -> v.min() + u * (v.max() - v.min());
            case "triangular" -> {
                double a = v.min();
                double c = v.mode();
                double b = v.max();
                double fc = (c - a) / (b - a);
                yield u < fc ? a + Math.sqrt(u * (b - a) * (c - a)) : b - Math.sqrt((1 - u) * (b - a) * (b - c));
            }
            case "normal" -> {
                double lo = v.min() == null ? 0 : normalCdf((v.min() - v.mean()) / v.sd());
                double hi = v.max() == null ? 1 : normalCdf((v.max() - v.mean()) / v.sd());
                yield v.mean() + v.sd() * inverseNormal(open(lo + u * (hi - lo)));
            }
            case "lognormal" -> v.mode() * Math.exp(v.sd() * inverseNormal(u));
            case "discrete" -> {
                double acc = 0;
                for (int i = 0; i < v.values().length; i++) {
                    acc += v.probs()[i];
                    if (u <= acc) {
                        yield v.values()[i];
                    }
                }
                yield v.values()[v.values().length - 1];
            }
            default -> throw new IllegalArgumentException(v.dist());
        };
    }

    private static double open(double u) {
        return Math.min(1 - 1e-12, Math.max(1e-12, u));
    }

    private static double[][] identity(int n) {
        double[][] m = new double[n][n];
        for (int i = 0; i < n; i++) {
            m[i][i] = 1;
        }
        return m;
    }

    /** Φ(x), the standard normal distribution function (Numerical Recipes' erfcc, fractional error below 1.2e-7). */
    static double normalCdf(double x) {
        return 0.5 * erfc(-x / Math.sqrt(2));
    }

    private static double erfc(double x) {
        double z = Math.abs(x);
        double t = 1 / (1 + 0.5 * z);
        double r = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418
                + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 + t * (-0.82215223
                        + t * 0.17087277)))))))));
        return x >= 0 ? r : 2 - r;
    }

    /** Φ⁻¹(p) by P. J. Acklam's rational approximation (relative error below 1.2e-9), one Halley step. */
    static double inverseNormal(double p) {
        double[] a = {-3.969683028665376e+01, 2.209460984245205e+02, -2.759285104469687e+02, 1.383577518672690e+02,
            -3.066479806614716e+01, 2.506628277459239e+00};
        double[] b = {-5.447609879822406e+01, 1.615858368580409e+02, -1.556989798598866e+02, 6.680131188771972e+01,
            -1.328068155288572e+01};
        double[] c = {-7.784894002430293e-03, -3.223964580411365e-01, -2.400758277161838e+00, -2.549732539343734e+00,
            4.374664141464968e+00, 2.938163982698783e+00};
        double[] d = {7.784695709041462e-03, 3.224671290700398e-01, 2.445134137142996e+00, 3.754408661907416e+00};
        double pl = 0.02425;
        double x;
        if (p < pl) {
            double q = Math.sqrt(-2 * Math.log(p));
            x = (((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5])
                    / ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1);
        } else if (p <= 1 - pl) {
            double q = p - 0.5;
            double r = q * q;
            x = (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q
                    / (((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1);
        } else {
            double q = Math.sqrt(-2 * Math.log(1 - p));
            x = -(((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5])
                    / ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1);
        }
        double e = normalCdf(x) - p;
        double u = e * Math.sqrt(2 * Math.PI) * Math.exp(x * x / 2);
        return x - u / (1 + x * u / 2);
    }
}
