package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.PricingModel.PricePoint;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;

/**
 * DC-PRC-5: price elasticity estimated from a product's own months, never assumed. A log-log least-squares fit of
 * units on the price paid; the estimate is offered only when every threshold holds, and always with its statistics.
 * The thresholds are proposals awaiting the owner's sign-off.
 */
public final class ElasticityEstimator {

    /** Fewest months with sales. */
    public static final int MIN_OBSERVATIONS = 8;
    /** Least variation of the price paid (coefficient of variation): without it there is nothing to learn from. */
    public static final double MIN_PRICE_CV = 0.05;
    /** Least share of the variation of volume the price explains. */
    public static final double MIN_R2 = 0.5;

    private ElasticityEstimator() {}

    /**
     * @param elasticity the fitted slope, null when it could not be fitted
     * @param accepted all thresholds hold and the slope is negative
     * @param reason why it is not accepted ({@code TOO_FEW_MONTHS}, {@code PRICE_TOO_STABLE}, {@code POOR_FIT},
     *     {@code NOT_NEGATIVE}), null when accepted
     */
    public record Estimate(BigDecimal elasticity, int observations, BigDecimal priceCv, BigDecimal r2,
            boolean accepted, String reason, int minObservations, BigDecimal minPriceCv, BigDecimal minR2) {}

    public static Estimate estimate(List<PricePoint> history) {
        List<PricePoint> pts = history.stream()
                .filter(p -> p.qty() != null && p.qty().signum() > 0 && p.price() != null && p.price().signum() > 0)
                .toList();
        int n = pts.size();
        if (n < 2) {
            return result(null, n, null, null, "TOO_FEW_MONTHS");
        }
        double[] x = new double[n];
        double[] y = new double[n];
        double sumP = 0;
        for (int i = 0; i < n; i++) {
            double p = pts.get(i).price().doubleValue();
            sumP += p;
            x[i] = StrictMath.log(p);
            y[i] = StrictMath.log(pts.get(i).qty().doubleValue());
        }
        double meanP = sumP / n;
        double varP = 0;
        for (PricePoint p : pts) {
            double d = p.price().doubleValue() - meanP;
            varP += d * d;
        }
        double cv = StrictMath.sqrt(varP / n) / meanP;
        double mx = mean(x);
        double my = mean(y);
        double sxy = 0;
        double sxx = 0;
        double syy = 0;
        for (int i = 0; i < n; i++) {
            sxy += (x[i] - mx) * (y[i] - my);
            sxx += (x[i] - mx) * (x[i] - mx);
            syy += (y[i] - my) * (y[i] - my);
        }
        if (sxx == 0) {
            return result(null, n, cv, null, n < MIN_OBSERVATIONS ? "TOO_FEW_MONTHS" : "PRICE_TOO_STABLE");
        }
        double slope = sxy / sxx;
        double r2 = syy == 0 ? 0 : (sxy * sxy) / (sxx * syy);
        String reason = n < MIN_OBSERVATIONS ? "TOO_FEW_MONTHS" : cv < MIN_PRICE_CV ? "PRICE_TOO_STABLE"
                : r2 < MIN_R2 ? "POOR_FIT" : slope >= 0 ? "NOT_NEGATIVE" : null;
        return result(slope, n, cv, r2, reason);
    }

    private static Estimate result(Double slope, int n, Double cv, Double r2, String reason) {
        return new Estimate(round(slope), n, round(cv), round(r2), reason == null, reason, MIN_OBSERVATIONS,
                BigDecimal.valueOf(MIN_PRICE_CV), BigDecimal.valueOf(MIN_R2));
    }

    private static BigDecimal round(Double v) {
        return v == null || v.isNaN() || v.isInfinite() ? null
                : new BigDecimal(v, MathContext.DECIMAL64).setScale(4, RoundingMode.HALF_UP);
    }

    private static double mean(double[] v) {
        double s = 0;
        for (double d : v) {
            s += d;
        }
        return s / v.length;
    }
}
