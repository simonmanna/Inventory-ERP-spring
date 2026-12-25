package com.inventoryerp.decision.application;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * DC-INS-1: a robust outlier test for the latest value of a series against its own history (ADR-S107). Pure, no
 * Spring.
 *
 * <ul>
 *   <li>Fewer than the minimum sample of history values → never flagged ({@code SAMPLE_TOO_SMALL}).
 *   <li>Centre = median; spread = 1.4826 × median absolute deviation (MAD); when the MAD is 0, 1.2533 × mean absolute
 *       deviation; when that is 0 too the history is flat and any move at least as large as the materiality is
 *       flagged ({@code FLAT_HISTORY}).
 *   <li>Robust z = (latest − median) ÷ spread; flagged when it is beyond {@link #Z_LIMIT} in the watched direction
 *       and the move is at least the materiality (a large z on a trivial amount is not a finding).
 * </ul>
 */
public final class AnomalyEngine {

    public static final String VERSION = "anomaly-1";
    public static final BigDecimal Z_LIMIT = new BigDecimal("3.5");
    public static final int MIN_SAMPLE = 6;
    static final BigDecimal MAD_SCALE = new BigDecimal("1.4826");
    static final BigDecimal MEAN_AD_SCALE = new BigDecimal("1.2533");
    private static final MathContext MC = MathContext.DECIMAL64;

    public enum Direction { UP, DOWN, BOTH }

    /** The outcome, with every number the rule used. {@code z} is null for a flat history or a too-small sample. */
    public record Check(int n, BigDecimal latest, BigDecimal median, BigDecimal spread, BigDecimal z,
            BigDecimal deviation, boolean flagged, String reason) {}

    private AnomalyEngine() {}

    public static Check check(List<BigDecimal> history, BigDecimal latest, BigDecimal materiality, Direction dir,
            int minSample) {
        int n = history.size();
        if (n < minSample) {
            return new Check(n, latest, null, null, null, null, false, "SAMPLE_TOO_SMALL");
        }
        BigDecimal median = median(history);
        BigDecimal dev = latest.subtract(median);
        List<BigDecimal> abs = new ArrayList<>();
        BigDecimal sumAbs = BigDecimal.ZERO;
        for (BigDecimal v : history) {
            BigDecimal a = v.subtract(median).abs();
            abs.add(a);
            sumAbs = sumAbs.add(a);
        }
        BigDecimal spread = median(abs).multiply(MAD_SCALE, MC);
        if (spread.signum() == 0) {
            spread = sumAbs.divide(BigDecimal.valueOf(n), MC).multiply(MEAN_AD_SCALE, MC);
        }
        boolean material = dev.abs().compareTo(materiality) >= 0;
        boolean direction = switch (dir) {
            case UP -> dev.signum() > 0;
            case DOWN -> dev.signum() < 0;
            case BOTH -> dev.signum() != 0;
        };
        if (spread.signum() == 0) {
            return new Check(n, latest, r(median), BigDecimal.ZERO, null, r(dev), material && direction,
                    "FLAT_HISTORY");
        }
        BigDecimal z = dev.divide(spread, 2, RoundingMode.HALF_UP);
        boolean beyond = z.abs().compareTo(Z_LIMIT) > 0;
        return new Check(n, latest, r(median), r(spread), z, r(dev), beyond && material && direction, "ROBUST_Z");
    }

    /** Median of a non-empty list (average of the two middle values for an even count). */
    static BigDecimal median(List<BigDecimal> values) {
        List<BigDecimal> s = new ArrayList<>(values);
        s.sort(null);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : s.get(n / 2 - 1).add(s.get(n / 2)).divide(BigDecimal.valueOf(2), MC);
    }

    private static BigDecimal r(BigDecimal v) {
        return v.setScale(4, RoundingMode.HALF_UP);
    }
}
