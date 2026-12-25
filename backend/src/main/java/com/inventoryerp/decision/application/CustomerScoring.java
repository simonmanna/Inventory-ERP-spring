package com.inventoryerp.decision.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DC-4 customer scores (ADR-S107, DC-CUS-1..7): pure, rule-based assessments, not validated ratings or probabilities.
 *
 * <p><b>Late-payment risk points</b> (0–100, needs {@link #MIN_PAID} paid invoices due in the last 12 months, else
 * "insufficient"): average days late (amount-weighted, early = 0) 0 → 0, 1–15 → 10, 16–30 → 20, 31–60 → 30, over 60 →
 * 40; share of invoices paid late × 20; share of today's open receivable that is overdue × 20; any open item over 90
 * days overdue +10; worsening (invoices due in the last 90 days late on average more than 10 days longer than the
 * earlier ones, at least 2 of each) +10. Bands: under 25 low, under 50 medium, under 75 high, else very high.
 *
 * <p><b>Credit in 30 days</b>: exposure now + average monthly sales of the last 3 complete months − open items due
 * within 30 days × the share paid on time; a breach when it exceeds a limit above zero.
 *
 * <p><b>Churn</b> (needs {@link #MIN_PURCHASES} purchase days in 24 months): days since the last purchase ÷ the median
 * days between purchases; up to 1.5 active, up to 3 slipping, else lapsed. <b>Value, next 12 months</b>: gross profit
 * of the last 12 months × 1 (active), 0.5 (slipping), 0 (lapsed); none when insufficient.
 *
 * <p><b>RFM</b>: among customers who bought in the last 12 months, each of recency, purchase days and net sales scored
 * 1–5 = 1 + ⌊5 × (customers strictly worse) ÷ customers⌋, at most 5. Segments, first that applies: champion (all ≥ 4),
 * loyal (F ≥ 4), new (F = 1 and R ≥ 4), at risk (R ≤ 2 and F ≥ 3), lost (R = 1), regular.
 */
public final class CustomerScoring {

    public static final String VERSION = "customer-1";
    public static final int MIN_PAID = 3;
    public static final int MIN_PURCHASES = 3;

    /** A paid invoice: due date, the day it was paid in full and its amount. */
    public record Paid(String id, String kind, String number, LocalDate due, LocalDate paid, BigDecimal amount) {
        long daysLate() {
            return Math.max(0, ChronoUnit.DAYS.between(due, paid));
        }
    }

    /** An open receivable item today. */
    /** An open item; {@code due} is null for a balance from other books without a due date (ADR-S108). */
    public record Open(String id, String kind, String number, LocalDate due, BigDecimal residual) {}

    public record Input(String partnerId, LocalDate asOf, List<Paid> paid, List<Open> open, BigDecimal creditLimit,
            BigDecimal exposure, BigDecimal sales3m, List<LocalDate> purchaseDays, BigDecimal revenue12m,
            BigDecimal grossProfit12m, int purchases12m) {}

    public record Risk(Integer score, String band, BigDecimal avgDaysLate, Map<String, Object> factors) {}

    public record Credit(BigDecimal projected30, boolean breach30) {}

    public record Churn(String band, Long recencyDays, BigDecimal medianIntervalDays, BigDecimal ratio,
            BigDecimal value12m) {}

    private CustomerScoring() {}

    /**
     * Open item {@code o} is past its due date at {@code asOf}. A balance from other books without a due date is open
     * but never overdue (ADR-S108), so it is not.
     */
    static boolean overdue(Open o, LocalDate asOf) {
        return o.due() != null && o.due().isBefore(asOf);
    }

    public static Risk risk(Input in) {
        Map<String, Object> f = new LinkedHashMap<>();
        BigDecimal openTotal = in.open().stream().map(Open::residual).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal overdue = in.open().stream().filter(o -> overdue(o, in.asOf())).map(Open::residual)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean over90 = in.open().stream().anyMatch(o -> o.due() != null
                && ChronoUnit.DAYS.between(o.due(), in.asOf()) > 90
                && o.residual().signum() > 0);
        f.put("paidInvoices", in.paid().size());
        f.put("openAmount", money(openTotal));
        f.put("overdueAmount", money(overdue));
        f.put("over90", over90);
        if (in.paid().size() < MIN_PAID) {
            return new Risk(null, "insufficient", avgLate(in.paid()), f);
        }
        BigDecimal avg = avgLate(in.paid());
        int pAvg = avg.signum() == 0 ? 0 : avg.compareTo(BigDecimal.valueOf(15)) <= 0 ? 10
                : avg.compareTo(BigDecimal.valueOf(30)) <= 0 ? 20 : avg.compareTo(BigDecimal.valueOf(60)) <= 0 ? 30 : 40;
        long late = in.paid().stream().filter(p -> p.daysLate() > 0).count();
        BigDecimal share = BigDecimal.valueOf(late).divide(BigDecimal.valueOf(in.paid().size()), 4,
                RoundingMode.HALF_UP);
        int pShare = share.multiply(BigDecimal.valueOf(20)).setScale(0, RoundingMode.HALF_UP).intValue();
        BigDecimal overdueShare = openTotal.signum() <= 0 ? BigDecimal.ZERO
                : overdue.divide(openTotal, 4, RoundingMode.HALF_UP);
        int pOverdue = overdueShare.multiply(BigDecimal.valueOf(20)).setScale(0, RoundingMode.HALF_UP).intValue();
        int p90 = over90 ? 10 : 0;
        LocalDate split = in.asOf().minusDays(90);
        List<Paid> recent = in.paid().stream().filter(p -> p.due().isAfter(split)).toList();
        List<Paid> earlier = in.paid().stream().filter(p -> !p.due().isAfter(split)).toList();
        BigDecimal recentAvg = recent.isEmpty() ? null : avgLate(recent);
        BigDecimal earlierAvg = earlier.isEmpty() ? null : avgLate(earlier);
        boolean worse = recent.size() >= 2 && earlier.size() >= 2
                && recentAvg.subtract(earlierAvg).compareTo(BigDecimal.TEN) > 0;
        int pTrend = worse ? 10 : 0;
        int score = Math.min(100, pAvg + pShare + pOverdue + p90 + pTrend);
        f.put("avgDaysLate", avg);
        f.put("pointsAvgDaysLate", pAvg);
        f.put("lateShare", share);
        f.put("pointsLateShare", pShare);
        f.put("overdueShare", overdueShare);
        f.put("pointsOverdue", pOverdue);
        f.put("pointsOver90", p90);
        f.put("recentAvgDaysLate", recentAvg);
        f.put("earlierAvgDaysLate", earlierAvg);
        f.put("pointsWorsening", pTrend);
        String band = score < 25 ? "low" : score < 50 ? "medium" : score < 75 ? "high" : "very_high";
        return new Risk(score, band, avg, f);
    }

    /** Amount-weighted average days late (early counts as 0), one decimal; 0 for no invoices. */
    static BigDecimal avgLate(List<Paid> paid) {
        BigDecimal w = BigDecimal.ZERO;
        BigDecimal total = BigDecimal.ZERO;
        for (Paid p : paid) {
            w = w.add(p.amount().abs().multiply(BigDecimal.valueOf(p.daysLate())));
            total = total.add(p.amount().abs());
        }
        return total.signum() == 0 ? BigDecimal.ZERO.setScale(1) : w.divide(total, 1, RoundingMode.HALF_UP);
    }

    public static Credit credit(Input in) {
        if (in.exposure() == null) {
            return new Credit(null, false);
        }
        long onTime = in.paid().stream().filter(p -> p.daysLate() == 0).count();
        BigDecimal onTimeShare = in.paid().isEmpty() ? BigDecimal.ZERO
                : BigDecimal.valueOf(onTime).divide(BigDecimal.valueOf(in.paid().size()), 4, RoundingMode.HALF_UP);
        LocalDate horizon = in.asOf().plusDays(30);
        BigDecimal dueSoon = in.open().stream().filter(o -> o.due() != null && !o.due().isAfter(horizon))
                .map(Open::residual)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal monthly = in.sales3m().divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP);
        BigDecimal projected = in.exposure().add(monthly).subtract(dueSoon.multiply(onTimeShare))
                .setScale(2, RoundingMode.HALF_UP);
        boolean breach = in.creditLimit() != null && in.creditLimit().signum() > 0
                && projected.compareTo(in.creditLimit()) > 0;
        return new Credit(projected, breach);
    }

    public static Churn churn(Input in) {
        List<LocalDate> days = in.purchaseDays().stream().sorted().distinct().toList();
        if (days.size() < MIN_PURCHASES) {
            Long rec = days.isEmpty() ? null : ChronoUnit.DAYS.between(days.getLast(), in.asOf());
            return new Churn("insufficient", rec, null, null, null);
        }
        List<Long> gaps = new ArrayList<>();
        for (int i = 1; i < days.size(); i++) {
            gaps.add(ChronoUnit.DAYS.between(days.get(i - 1), days.get(i)));
        }
        gaps.sort(Long::compare);
        int n = gaps.size();
        BigDecimal median = n % 2 == 1 ? BigDecimal.valueOf(gaps.get(n / 2))
                : BigDecimal.valueOf(gaps.get(n / 2 - 1) + gaps.get(n / 2)).divide(BigDecimal.valueOf(2), 1,
                        RoundingMode.HALF_UP);
        long recency = ChronoUnit.DAYS.between(days.getLast(), in.asOf());
        BigDecimal ratio = median.signum() == 0 ? BigDecimal.valueOf(recency == 0 ? 0 : 999)
                : BigDecimal.valueOf(recency).divide(median, 2, RoundingMode.HALF_UP);
        String band = ratio.compareTo(new BigDecimal("1.5")) <= 0 ? "active"
                : ratio.compareTo(BigDecimal.valueOf(3)) <= 0 ? "slipping" : "lapsed";
        BigDecimal factor = band.equals("active") ? BigDecimal.ONE : band.equals("slipping") ? new BigDecimal("0.5")
                : BigDecimal.ZERO;
        return new Churn(band, recency, median.setScale(1, RoundingMode.HALF_UP), ratio,
                money(in.grossProfit12m().max(BigDecimal.ZERO).multiply(factor)));
    }

    /** RFM scores {R, F, M} of one customer among all (index-aligned arrays; recency lower is better). */
    public static int[] rfm(long recency, int frequency, BigDecimal monetary, long[] recencies, int[] frequencies,
            BigDecimal[] monetaries) {
        int n = recencies.length;
        int r = 0;
        int f = 0;
        int m = 0;
        for (int i = 0; i < n; i++) {
            r += recencies[i] > recency ? 1 : 0;
            f += frequencies[i] < frequency ? 1 : 0;
            m += monetaries[i].compareTo(monetary) < 0 ? 1 : 0;
        }
        return new int[] {quintile(r, n), quintile(f, n), quintile(m, n)};
    }

    static int quintile(int worse, int n) {
        return Math.min(5, 1 + (5 * worse) / n);
    }

    public static String segment(int r, int f, int m) {
        if (r >= 4 && f >= 4 && m >= 4) {
            return "champion";
        }
        if (f >= 4) {
            return "loyal";
        }
        if (f == 1 && r >= 4) {
            return "new";
        }
        if (r <= 2 && f >= 3) {
            return "at_risk";
        }
        if (r == 1) {
            return "lost";
        }
        return "regular";
    }

    static BigDecimal money(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }
}
