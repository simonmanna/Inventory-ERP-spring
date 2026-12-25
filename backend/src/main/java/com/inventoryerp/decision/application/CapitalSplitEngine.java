package com.inventoryerp.decision.application;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DC-OPT-1..4: capital allocation across options with user return curves (ADR-S107). Pure, no Spring, no solver
 * library.
 *
 * <p>Capital is split in equal steps; dynamic programming over the steps finds the allocation with the highest
 * objective, exactly on that step grid, whether or not the curves are concave (for concave curves this equals the
 * greedy marginal-return allocation). Each option's curve is piecewise linear through its points (amount, return over
 * the horizon), flat after the last point; it has a minimum and maximum amount and a downside share (its P10 return =
 * return × (1 − downside)). With a P10 floor, the objective is (1 − λ) × expected + λ × P10 for the smallest λ in
 * 0, 0.05, …, 1 whose allocation meets the floor; when even λ = 1 does not, the most cautious allocation is returned as
 * {@code infeasible}.
 */
public final class CapitalSplitEngine {

    public static final String VERSION = "allocation-1";
    public static final int MAX_STEPS = 400;
    public static final int MAX_OPTIONS = 12;

    public record Option(String key, List<double[]> curve, double min, double max, double downside) {}

    /**
     * @param status {@code optimal} or {@code infeasible}
     * @param binding what limits the result: {@code capital}, {@code curves} (every curve flat: capital left over),
     *     {@code risk_floor}
     */
    public record Result(String status, Map<String, Double> allocation, double expected, double p10, double unallocated,
            boolean concave, double lambda, String binding, double step) {}

    private CapitalSplitEngine() {}

    public static Result allocate(List<Option> options, double capital, double step, Double p10Floor) {
        if (options.isEmpty() || options.size() > MAX_OPTIONS) {
            throw new IllegalArgumentException("Between 1 and " + MAX_OPTIONS + " options are needed");
        }
        if (!(capital > 0) || !(step > 0)) {
            throw new IllegalArgumentException("Capital and step must be above 0");
        }
        int steps = (int) Math.floor(capital / step + 1e-9);
        if (steps > MAX_STEPS) {
            throw new IllegalArgumentException("Too many steps: use a step of at least " + Math.ceil(capital
                    / MAX_STEPS));
        }
        int n = options.size();
        int[] lo = new int[n];
        int[] hi = new int[n];
        int minSum = 0;
        boolean concave = true;
        for (int i = 0; i < n; i++) {
            Option o = options.get(i);
            validate(o);
            lo[i] = (int) Math.ceil(o.min() / step - 1e-9);
            hi[i] = Math.min(steps, (int) Math.floor(o.max() / step + 1e-9));
            if (lo[i] > hi[i]) {
                throw new IllegalArgumentException(o.key() + ": its minimum is above its maximum on this step");
            }
            minSum += lo[i];
            concave &= concave(o.curve());
        }
        if (minSum > steps) {
            return new Result("infeasible", Map.of(), 0, 0, capital, concave, 0, "capital", step);
        }
        double[][] value = new double[n][steps + 1];
        for (int i = 0; i < n; i++) {
            for (int k = 0; k <= steps; k++) {
                value[i][k] = value(options.get(i).curve(), k * step);
            }
        }
        int[] best = null;
        double lambda = 0;
        for (int li = 0; li <= 20; li++) {
            double lam = li / 20.0;
            int[] alloc = dp(options, value, lo, hi, steps, lam);
            best = alloc;
            lambda = lam;
            if (p10Floor == null || p10(options, value, alloc) >= p10Floor - 1e-9) {
                break;
            }
            if (li == 20) {
                return result("infeasible", options, value, alloc, step, capital, concave, lam, "risk_floor");
            }
        }
        int used = 0;
        for (int k : best) {
            used += k;
        }
        String binding = p10Floor != null && lambda > 0 ? "risk_floor" : used < steps ? "curves" : "capital";
        return result("optimal", options, value, best, step, capital, concave, lambda, binding);
    }

    private static Result result(String status, List<Option> options, double[][] value, int[] alloc, double step,
            double capital, boolean concave, double lambda, String binding) {
        Map<String, Double> m = new LinkedHashMap<>();
        double exp = 0;
        double used = 0;
        for (int i = 0; i < alloc.length; i++) {
            m.put(options.get(i).key(), alloc[i] * step);
            exp += value[i][alloc[i]];
            used += alloc[i] * step;
        }
        return new Result(status, m, exp, p10(options, value, alloc), capital - used, concave, lambda, binding, step);
    }

    private static int[] dp(List<Option> options, double[][] value, int[] lo, int[] hi, int steps, double lam) {
        int n = options.size();
        double neg = Double.NEGATIVE_INFINITY;
        double[][] f = new double[n + 1][steps + 1];
        int[][] pick = new int[n + 1][steps + 1];
        for (int s = 0; s <= steps; s++) {
            f[0][s] = 0; // capital not used stays as cash
        }
        for (int i = 1; i <= n; i++) {
            double down = options.get(i - 1).downside();
            for (int s = 0; s <= steps; s++) {
                f[i][s] = neg;
                for (int k = lo[i - 1]; k <= Math.min(hi[i - 1], s); k++) {
                    if (f[i - 1][s - k] == neg) {
                        continue;
                    }
                    double v = f[i - 1][s - k] + value[i - 1][k] * (1 - lam * down);
                    if (v > f[i][s] + 1e-9) {
                        f[i][s] = v;
                        pick[i][s] = k;
                    }
                }
            }
        }
        int bestS = 0;
        for (int s = 0; s <= steps; s++) {
            if (f[n][s] > f[n][bestS] + 1e-9) {
                bestS = s;
            }
        }
        int[] alloc = new int[n];
        int s = bestS;
        for (int i = n; i >= 1; i--) {
            alloc[i - 1] = pick[i][s];
            s -= pick[i][s];
        }
        return alloc;
    }

    private static double p10(List<Option> options, double[][] value, int[] alloc) {
        double p = 0;
        for (int i = 0; i < alloc.length; i++) {
            p += value[i][alloc[i]] * (1 - options.get(i).downside());
        }
        return p;
    }

    static void validate(Option o) {
        if (o.curve() == null || o.curve().isEmpty()) {
            throw new IllegalArgumentException(o.key() + ": a return curve is needed");
        }
        double prev = -1;
        for (double[] p : o.curve()) {
            if (p.length != 2 || p[0] < 0 || p[0] <= prev) {
                throw new IllegalArgumentException(o.key() + ": curve amounts must start at 0 or above and rise");
            }
            prev = p[0];
        }
        if (o.min() < 0 || o.max() < o.min() || o.downside() < 0 || o.downside() > 1) {
            throw new IllegalArgumentException(o.key() + ": needs 0 ≤ minimum ≤ maximum and a downside between 0"
                    + " and 1");
        }
    }

    /** Piecewise-linear return at {@code x} through (0, 0) and the curve's points; flat after the last. */
    static double value(List<double[]> curve, double x) {
        List<double[]> pts = new ArrayList<>();
        if (curve.getFirst()[0] > 0) {
            pts.add(new double[] {0, 0});
        }
        pts.addAll(curve);
        if (x <= pts.getFirst()[0]) {
            return pts.getFirst()[1];
        }
        for (int i = 1; i < pts.size(); i++) {
            double[] a = pts.get(i - 1);
            double[] b = pts.get(i);
            if (x <= b[0]) {
                return a[1] + (x - a[0]) * (b[1] - a[1]) / (b[0] - a[0]);
            }
        }
        return pts.getLast()[1];
    }

    /** Slopes that never rise (diminishing returns). */
    static boolean concave(List<double[]> curve) {
        double prevSlope = Double.POSITIVE_INFINITY;
        double[] prev = curve.getFirst()[0] > 0 ? new double[] {0, 0} : curve.getFirst();
        for (double[] p : curve) {
            if (p == prev) {
                continue;
            }
            double slope = (p[1] - prev[1]) / (p[0] - prev[0]);
            if (slope > prevSlope + 1e-12) {
                return false;
            }
            prevSlope = slope;
            prev = p;
        }
        return true;
    }
}
