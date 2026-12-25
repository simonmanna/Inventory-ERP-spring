package com.inventoryerp.sales.application;

import com.inventoryerp.core.application.ProductSizingService;
import com.inventoryerp.core.application.ProductSizingService.Sizing;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Arithmetic and checks of site measurements (ADR-S111). Pure: no database. Sizes stay in the order they were written; a
 * quantity in metres or square metres is worked out by {@link ProductSizingService#compute}, the same code that prices a
 * line sold by size.
 */
public final class MeasurementMath {

    /** The narrow side is unlike the rest of the group, on a row nobody labelled (a size copied from another list). */
    public static final String UNUSUAL_WIDTH = "unusual_width";
    /** A side over 3.5 m: longer than a slab. */
    public static final String VERY_LONG = "very_long";
    /** A side under 5 cm. */
    public static final String VERY_NARROW = "very_narrow";
    /** The same sizes, pieces and label as a row above it in the group. */
    public static final String REPEATED = "repeated";

    static final BigDecimal LONG = new BigDecimal("3.5");
    static final BigDecimal NARROW = new BigDecimal("0.05");
    private static final BigDecimal UNLIKE = new BigDecimal("1.5");

    /** One measured row: {@code a} and {@code b} as written; {@code runSide} {@code a}, {@code b} or null (not chosen). */
    public record Size(BigDecimal a, BigDecimal b, int pieces, String label, String runSide) {}

    /** Totals of some rows. {@code run} counts a row nobody chose a side for by its first side; see {@code unchosen}. */
    public record Totals(int rows, int pieces, BigDecimal area, BigDecimal run, int unchosen) {}

    private MeasurementMath() {}

    static BigDecimal factor(String unit) {
        return switch (unit) {
            case "cm" -> new BigDecimal("0.01");
            case "mm" -> new BigDecimal("0.001");
            default -> BigDecimal.ONE;
        };
    }

    /** Square metres of a row. */
    public static BigDecimal area(String unit, Size s) {
        return ProductSizingService.compute("area", unit, new Sizing(BigDecimal.valueOf(s.pieces()), s.a(), s.b(), null,
                null)).quantity();
    }

    /** Running metres of a row along {@code side}. */
    public static BigDecimal run(String unit, Size s, String side) {
        return ProductSizingService.compute("length", unit, new Sizing(BigDecimal.valueOf(s.pieces()), "b".equals(side)
                ? s.b() : s.a(), null, null, null)).quantity();
    }

    /** True when the second side is the longer one, so which side runs is a question for a person. */
    public static boolean asksRunSide(Size s) {
        return s.b().compareTo(s.a()) > 0;
    }

    public static Totals totals(String unit, List<Size> rows) {
        int pieces = 0;
        int unchosen = 0;
        BigDecimal area = BigDecimal.ZERO;
        BigDecimal run = BigDecimal.ZERO;
        for (Size s : rows) {
            pieces += s.pieces();
            area = area.add(area(unit, s));
            run = run.add(run(unit, s, s.runSide()));
            if (s.runSide() == null) {
                unchosen++;
            }
        }
        return new Totals(rows.size(), pieces, area, run, unchosen);
    }

    /** The checks each row of one group fails, in row order. They are questions, never corrections. */
    public static List<List<String>> warnings(String unit, List<Size> group) {
        BigDecimal f = factor(unit);
        BigDecimal usual = group.size() < 3 ? null : median(group.stream().map(s -> s.a().min(s.b())).sorted().toList());
        Set<String> seen = new HashSet<>();
        List<List<String>> out = new ArrayList<>();
        for (Size s : group) {
            List<String> w = new ArrayList<>();
            BigDecimal narrow = s.a().min(s.b());
            boolean labelled = s.label() != null && !s.label().isBlank();
            if (usual != null && !labelled && (narrow.compareTo(usual.multiply(UNLIKE)) > 0
                    || narrow.multiply(UNLIKE).compareTo(usual) < 0)) {
                w.add(UNUSUAL_WIDTH);
            }
            if (s.a().max(s.b()).multiply(f).compareTo(LONG) > 0) {
                w.add(VERY_LONG);
            }
            if (narrow.multiply(f).compareTo(NARROW) < 0) {
                w.add(VERY_NARROW);
            }
            if (!seen.add(plain(s.a()) + "x" + plain(s.b()) + "x" + s.pieces() + "x" + (labelled
                    ? s.label().trim().toLowerCase(java.util.Locale.ROOT) : ""))) {
                w.add(REPEATED);
            }
            out.add(w);
        }
        return out;
    }

    private static BigDecimal median(List<BigDecimal> sorted) {
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : sorted.get(n / 2 - 1).add(sorted.get(n / 2)).divide(BigDecimal.TWO, 6,
                RoundingMode.HALF_UP);
    }

    /** A number as it is written: no trailing zeros, never in powers of ten. */
    public static String plain(BigDecimal v) {
        return v.signum() == 0 ? "0" : v.stripTrailingZeros().toPlainString();
    }
}
