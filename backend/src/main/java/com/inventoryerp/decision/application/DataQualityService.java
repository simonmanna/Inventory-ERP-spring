package com.inventoryerp.decision.application;

import com.inventoryerp.accounting.application.LedgerQueries;
import com.inventoryerp.decision.application.DataQuality.Finding;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Data-quality checks run before anything is calculated from the books (DC-DQ-1..9). Counts only: nothing is changed.
 * The numbered rules and thresholds are in docs/spec/decision-center.md §Data quality.
 */
@Service
public class DataQualityService {

    /**
     * An opening entry (one with a balance date, ADR-S108) says where the company started, not that it was active in
     * the month it was posted: it is no history and no sign of fresh data.
     */
    private static final String OPENING_LEFT_OUT = LedgerQueries.movements("\"JournalEntry\"");

    /** DC-DQ-8: a month whose net revenue is further than this many MADs from the median is an outlier. */
    static final BigDecimal OUTLIER_MADS = new BigDecimal("5");

    private final DcDb db;

    DataQualityService(DcDb db) {
        this.db = db;
    }

    /** The checks of one business state (used when a baseline is frozen). */
    DataQuality evaluate(BusinessState s, LocalDate today, int staleDays) {
        String org = DcDb.org();
        List<Finding> out = new ArrayList<>();
        java.time.ZoneId zone = java.time.ZoneId.of(s.zone());
        java.time.Instant from = LocalDate.parse(s.months().getFirst() + "-01").atStartOfDay(zone).toInstant();
        java.time.Instant asOfEnd = s.asOf().plusDays(1).atStartOfDay(zone).toInstant();
        java.time.Instant todayEnd = today.plusDays(1).atStartOfDay(zone).toInstant();

        // DC-DQ-1 history, DC-DQ-3 gaps: months of the window with a posted entry
        List<String> posted = db.rows("SELECT DISTINCT to_char(\"postingDate\" AT TIME ZONE 'UTC' AT TIME ZONE ?,"
                + " 'YYYY-MM') AS m FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND status IN ('posted',"
                + " 'reversed') AND \"postingDate\" >= ? AND \"postingDate\" < ?" + OPENING_LEFT_OUT + " ORDER BY 1",
                s.zone(), org, from, asOfEnd).stream().map(r -> (String) r.get("m")).toList();
        int history = posted.size();
        if (history < 3) {
            out.add(new Finding("HISTORY_SHORT", "critical", "Fewer than 3 months of posted history: trends and"
                    + " forecasts cannot be calculated", history, posted));
        } else if (history < 13) {
            out.add(new Finding("HISTORY_SHORT", "warning", "Fewer than 13 months of posted history: no comparison"
                    + " with last year and no seasonal pattern", history, posted));
        } else if (history < 24) {
            out.add(new Finding("HISTORY_SHORT", "info", "Fewer than 24 months of posted history: a seasonal pattern"
                    + " rests on one year only", history, posted));
        }
        if (!posted.isEmpty()) {
            List<String> gaps = s.months().stream().filter(m -> m.compareTo(posted.getFirst()) > 0
                    && m.compareTo(posted.getLast()) < 0 && !posted.contains(m)).toList();
            if (!gaps.isEmpty()) {
                out.add(new Finding("HISTORY_GAPS", "warning", "Months without any posted entry between the first and"
                        + " the last posting", gaps.size(), gaps));
            }
        }

        // DC-DQ-2 stale data
        Map<String, Object> last = db.row("SELECT max(\"postingDate\") AS d FROM \"JournalEntry\" WHERE"
                + " \"organizationId\" = ? AND status IN ('posted', 'reversed') AND \"postingDate\" < ?" + OPENING_LEFT_OUT,
                org, todayEnd);
        if (last != null && last.get("d") != null) {
            LocalDate lastDay = toDate(last.get("d"), s.zone());
            long days = ChronoUnit.DAYS.between(lastDay, today);
            if (days > staleDays) {
                out.add(new Finding("STALE", "warning", "No entry posted for " + days + " days (more than " + staleDays
                        + ")", days, List.of(lastDay.toString())));
            }
        }

        // DC-DQ-4 postings dated after today
        Map<String, Object> future = db.row("SELECT count(*) AS n, min(\"postingDate\") AS a, max(\"postingDate\") AS b"
                + " FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND status IN ('posted', 'reversed') AND"
                + " \"postingDate\" >= ?", org, todayEnd);
        long futureCount = future == null ? 0 : ((Number) future.get("n")).longValue();
        if (futureCount > 0) {
            out.add(new Finding("FUTURE_POSTINGS", "warning", "Posted entries dated after today; they are left out"
                    + " of every figure until their date", futureCount, List.of(toDate(future.get("a"), s.zone())
                    .toString(), toDate(future.get("b"), s.zone()).toString())));
        }

        // DC-DQ-5 draft entries that do not count yet
        long drafts = db.count("SELECT count(*) FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND status ="
                + " 'draft' AND \"postingDate\" < ?", org, todayEnd);
        if (drafts > 0) {
            out.add(new Finding("DRAFT_ENTRIES", "warning", "Draft journal entries dated up to today are not in the"
                    + " figures", drafts, List.of()));
        }

        // DC-DQ-6 negative stock, DC-DQ-7 stock on hand without a cost
        long negative = db.count("SELECT count(*) FROM \"StockItem\" WHERE \"organizationId\" = ? AND quantity < 0",
                org);
        if (negative > 0) {
            out.add(new Finding("NEGATIVE_STOCK", "warning", "Stock lines with a negative quantity", negative,
                    List.of()));
        }
        long uncosted = db.count("SELECT count(*) FROM \"StockItem\" WHERE \"organizationId\" = ? AND quantity > 0"
                + " AND coalesce(\"runningAverageCost\", 0) = 0", org);
        if (uncosted > 0) {
            out.add(new Finding("UNCOSTED_STOCK", "info", "Stock lines on hand with no cost: stock value and cost of"
                    + " sales are understated", uncosted, List.of()));
        }

        // DC-DQ-8 outlier months of net revenue (complete months only)
        List<String> outliers = outliers(s);
        if (!outliers.isEmpty()) {
            out.add(new Finding("OUTLIER_MONTHS", "info", "Months whose net revenue is far from the usual level",
                    outliers.size(), outliers));
        }

        // DC-DQ-10 periods long over and still open
        long openOld = db.count("SELECT count(*) FROM \"FiscalPeriod\" WHERE \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL AND status = 'open' AND \"endDate\" < (?::date - 60)", org, today);
        if (openOld > 0) {
            out.add(new Finding("OPEN_OLD_PERIODS", "info", "Fiscal periods that ended more than 60 days ago are still"
                    + " open: their figures can still change", openOld, List.of()));
        }
        return new DataQuality(DataQuality.grade(out), history, List.copyOf(out));
    }

    /** DC-DQ-8: complete months whose net revenue lies more than {@link #OUTLIER_MADS} MADs from the median. */
    static List<String> outliers(BusinessState s) {
        List<String> complete = s.months().subList(0, Math.max(0, s.months().size() - 1));
        List<BigDecimal> values = complete.stream().map(m -> s.pnl().get(m)).filter(p -> p != null
                && p.netRevenue().signum() != 0).map(BusinessState.Pnl::netRevenue).toList();
        if (values.size() < 6) {
            return List.of();
        }
        BigDecimal median = median(values);
        BigDecimal mad = median(values.stream().map(v -> v.subtract(median).abs()).toList());
        if (mad.signum() == 0) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String m : complete) {
            BusinessState.Pnl p = s.pnl().get(m);
            if (p != null && p.netRevenue().signum() != 0 && p.netRevenue().subtract(median).abs()
                    .divide(mad, 6, RoundingMode.HALF_UP).compareTo(OUTLIER_MADS) > 0) {
                out.add(m);
            }
        }
        return out;
    }

    static BigDecimal median(List<BigDecimal> values) {
        List<BigDecimal> v = values.stream().sorted().toList();
        int n = v.size();
        return n % 2 == 1 ? v.get(n / 2) : v.get(n / 2 - 1).add(v.get(n / 2)).divide(BigDecimal.TWO, 6,
                RoundingMode.HALF_UP);
    }

    private static LocalDate toDate(Object v, String zone) {
        if (v instanceof java.sql.Timestamp t) {
            return t.toInstant().atZone(java.time.ZoneId.of(zone)).toLocalDate();
        }
        if (v instanceof java.time.Instant i) {
            return i.atZone(java.time.ZoneId.of(zone)).toLocalDate();
        }
        if (v instanceof java.time.LocalDateTime ldt) {
            return ldt.atZone(java.time.ZoneOffset.UTC).withZoneSameInstant(java.time.ZoneId.of(zone)).toLocalDate();
        }
        return LocalDate.parse(v.toString().substring(0, 10));
    }
}
