package com.inventoryerp.decision.application;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleUnaryOperator;

/**
 * DC-GS-1..3: robust one-dimensional goal seek (ADR-S107). Pure, no Spring.
 *
 * <p>The lever's range is scanned on a grid; every grid point that meets the target and every interval where
 * {@code f − target} changes sign is refined by bisection, so a result that is not monotonic (price with elasticity)
 * gives all its roots. The root needing the smallest change (nearest 0) is chosen. When no point of the range meets
 * the target, the closest achievable value is returned (refined by golden-section search around the best grid point)
 * with the bound that stops it ({@code lower}, {@code upper}) or {@code interior} for a local best inside the range.
 */
public final class GoalSeekEngine {

    public static final String VERSION = "goalseek-1";
    public static final int GRID = 41;
    static final int MAX_BISECT = 60;
    static final double PHI = (Math.sqrt(5) - 1) / 2;

    /**
     * @param status {@code reached} or {@code closest}
     * @param x the lever value chosen
     * @param value f at x
     * @param roots every lever value that meets the target, ascending
     * @param binding for {@code closest}: {@code lower}, {@code upper} or {@code interior}
     */
    public record Solution(String status, double x, double value, List<Double> roots, String binding,
            int evaluations) {}

    private GoalSeekEngine() {}

    public static Solution solve(DoubleUnaryOperator f, double target, double lo, double hi, double tolerance) {
        if (!(hi > lo)) {
            throw new IllegalArgumentException("the range is empty");
        }
        int[] evals = {0};
        DoubleUnaryOperator g = x -> {
            evals[0]++;
            return f.applyAsDouble(x) - target;
        };
        double step = (hi - lo) / (GRID - 1);
        double[] xs = new double[GRID];
        double[] gs = new double[GRID];
        for (int k = 0; k < GRID; k++) {
            xs[k] = k == GRID - 1 ? hi : lo + k * step;
            gs[k] = g.applyAsDouble(xs[k]);
        }
        double tolY = Math.max(1e-9, Math.abs(target) * 1e-9);
        List<Double> roots = new ArrayList<>();
        for (int k = 0; k < GRID; k++) {
            if (Math.abs(gs[k]) <= tolY) {
                roots.add(xs[k]);
            } else if (k < GRID - 1 && Math.abs(gs[k + 1]) > tolY && Math.signum(gs[k]) != Math.signum(gs[k + 1])) {
                double a = xs[k];
                double b = xs[k + 1];
                double ga = gs[k];
                for (int i = 0; i < MAX_BISECT && b - a > tolerance; i++) {
                    double m = (a + b) / 2;
                    double gm = g.applyAsDouble(m);
                    if (Math.abs(gm) <= tolY) {
                        a = m;
                        b = m;
                        break;
                    }
                    if (Math.signum(gm) == Math.signum(ga)) {
                        a = m;
                        ga = gm;
                    } else {
                        b = m;
                    }
                }
                roots.add((a + b) / 2);
            }
        }
        if (!roots.isEmpty()) {
            double best = roots.getFirst();
            for (double r : roots) {
                if (Math.abs(r) < Math.abs(best) - 1e-12) {
                    best = r;
                }
            }
            return new Solution("reached", best, g.applyAsDouble(best) + target, List.copyOf(roots), null, evals[0]);
        }
        int bk = 0;
        for (int k = 1; k < GRID; k++) {
            if (Math.abs(gs[k]) < Math.abs(gs[bk])) {
                bk = k;
            }
        }
        double x = xs[bk];
        String binding = bk == 0 ? "lower" : bk == GRID - 1 ? "upper" : "interior";
        if (bk > 0 && bk < GRID - 1) {
            double a = xs[bk - 1];
            double b = xs[bk + 1];
            double c = b - PHI * (b - a);
            double d = a + PHI * (b - a);
            for (int i = 0; i < 60 && b - a > tolerance; i++) {
                if (Math.abs(g.applyAsDouble(c)) < Math.abs(g.applyAsDouble(d))) {
                    b = d;
                } else {
                    a = c;
                }
                c = b - PHI * (b - a);
                d = a + PHI * (b - a);
            }
            x = (a + b) / 2;
        }
        return new Solution("closest", x, g.applyAsDouble(x) + target, List.of(), binding, evals[0]);
    }
}
