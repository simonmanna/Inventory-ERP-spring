package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sales targets beyond monthly revenue (SG-12): gross profit, collections, new customers and orders, over any period, with
 * alerts that fire once. Each actual is the report center's figure: revenue and gross profit from the sales fact, new
 * customers by their first sale, collections as the cash collected of the performance module.
 */
@Service
public class SalesTargetService {

    private static final Set<String> METRICS = Set.of("revenue", "gross_profit", "collection", "new_customers", "order_count", "order_value");
    private static final Set<String> PERIODS = Set.of("week", "month", "quarter", "year", "custom");
    /** Last day of target {@code t}, as {@link #end} calculates it. */
    static final String PERIOD_END = "COALESCE(t.\"periodEnd\", (t.month + CASE t.\"periodType\" WHEN 'week' THEN interval '7 days' WHEN 'quarter' THEN interval '3 months' WHEN 'year'"
            + " THEN interval '1 year' ELSE interval '1 month' END - interval '1 day')::date)";

    private final SalesDb db;
    private final SalesReportFacts facts;
    private final SalesAlerts alerts;
    private final SalesAccess access;

    public SalesTargetService(SalesDb db, SalesReportFacts facts, SalesAlerts alerts, SalesAccess access) {
        this.db = db;
        this.facts = facts;
        this.alerts = alerts;
        this.access = access;
    }

    static void validate(Map<String, Object> d) {
        if (d.get("metric") != null && !METRICS.contains(d.get("metric"))) {
            throw ApiException.badRequest("metric must be one of: " + String.join(", ", new java.util.TreeSet<>(METRICS)));
        }
        if (d.get("periodType") != null && !PERIODS.contains(d.get("periodType"))) {
            throw ApiException.badRequest("periodType must be one of: " + String.join(", ", new java.util.TreeSet<>(PERIODS)));
        }
        if (d.get("periodEnd") instanceof LocalDate e && d.get("month") instanceof LocalDate s && e.isBefore(s)) {
            throw ApiException.badRequest("The period end cannot be before its start");
        }
    }

    static LocalDate start(Map<String, Object> t) {
        return BusinessZone.date(String.valueOf(t.get("month")));
    }

    static LocalDate end(Map<String, Object> t) {
        return t.get("periodEnd") != null ? BusinessZone.date(String.valueOf(t.get("periodEnd"))) : ownEnd(t);
    }

    /** Last day of the week, month, quarter or year target {@code t} is set for, whatever end was stored with it. */
    private static LocalDate ownEnd(Map<String, Object> t) {
        LocalDate s = start(t);
        return switch (t.get("periodType") == null ? "month" : str(t.get("periodType"))) {
            case "week" -> s.plusWeeks(1).minusDays(1);
            case "quarter" -> s.plusMonths(3).minusDays(1);
            case "year" -> s.plusYears(1).minusDays(1);
            default -> s.plusMonths(1).minusDays(1);
        };
    }

    /**
     * What target {@code t} is set for: {@code week, month, quarter, year}, or {@code custom} when it has dates of its own. A
     * month is a calendar month: one that starts on another day is no share of any.
     */
    static String kind(Map<String, Object> t) {
        String type = t.get("periodType") == null ? "month" : str(t.get("periodType"));
        return end(t).equals(ownEnd(t)) && ("week".equals(type) || start(t).getDayOfMonth() == 1) ? type : "custom";
    }

    /** The period {@code d} leaves target {@code now} with must not end before it starts. */
    static void validatePeriod(Map<String, Object> now, Map<String, Object> d) {
        Map<String, Object> t = new java.util.HashMap<>(now);
        t.putAll(d);
        if (t.get("month") != null && end(t).isBefore(start(t))) {
            throw ApiException.badRequest("The period end cannot be before its start");
        }
    }

    private static boolean match(Object want, Object have) {
        return want == null || want.equals(have);
    }

    /** A product category means something for what was sold, not for orders, customers or money received. */
    static void validateScope(Object metric, Object productCategoryId) {
        if (productCategoryId != null && !Set.of("revenue", "gross_profit").contains(String.valueOf(metric))) {
            throw ApiException.badRequest("Only revenue and gross profit targets can be set for a product category");
        }
    }

    /**
     * Targets overlapping {@code [from, to]} (all of them without dates) with the names of what they are set for. Somebody
     * limited to some branches gets the targets of those and their own, and nobody without cost access a gross profit
     * target.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(LocalDate from, LocalDate to) {
        List<Object> params = new ArrayList<>(List.of(org()));
        String filter = "";
        if (from != null) {
            filter = " AND t.month <= ? AND " + PERIOD_END + " >= ?";
            params.add(to);
            params.add(from);
        }
        String branches = access.branchClause("t.\"branchId\"", params);
        if (!branches.isEmpty()) {
            filter += " AND (" + branches.substring(" AND ".length()) + " OR t.\"branchId\" IS NULL AND t.\"salespersonId\" = ?)";
            params.add(SalesDb.user());
        }
        List<Map<String, Object>> rows = db.rows("SELECT t.*, " + SalesReportFacts.personName("t.\"salespersonId\"")
                + " AS \"salespersonName\", tm.name AS \"teamName\", b.name AS \"branchName\", COALESCE(c.name, mc.name ||"
                + " ' (menu)') AS \"productCategoryName\""
                + " FROM \"SalesTarget\" t LEFT JOIN \"CrmTeam\" tm ON tm.id = t.\"teamId\" LEFT JOIN \"Branch\" b ON b.id ="
                + " t.\"branchId\" LEFT JOIN \"ProductCategory\" c ON c.id = t.\"productCategoryId\" LEFT JOIN"
                + " \"MenuCategory\" mc ON mc.id = t.\"productCategoryId\" WHERE"
                + " t.\"organizationId\" = ?" + filter + " ORDER BY t.month DESC, \"salespersonName\", tm.name, t.id", params);
        if (!access.canSeeCost()) {
            rows.removeIf(t -> "gross_profit".equals(t.get("metric")));
        }
        return rows;
    }

    /**
     * {@link #list} with the actual and achievement % of each target over its own period, what is due by today and where that
     * leaves it.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> achievement(LocalDate from, LocalDate to) {
        List<Map<String, Object>> out = list(from, to);
        fillAll(out);
        LocalDate today = BusinessZone.today();
        for (Map<String, Object> t : out) {
            BigDecimal due = due(t, today);
            t.put("dueAmount", JsNumbers.js(due.setScale(2, RoundingMode.HALF_UP)));
            t.put("status", status(dec(t.get("amount")), dec(t.get("actualAmount")), due, !end(t).isBefore(today)));
        }
        return out;
    }

    /** The part of target {@code t} that is due by {@code today}: its amount by the days of its period that have passed. */
    static BigDecimal due(Map<String, Object> t, LocalDate today) {
        LocalDate from = start(t);
        long days = Math.max(1, ChronoUnit.DAYS.between(from, end(t)) + 1);
        long passed = Math.max(0, Math.min(days, ChronoUnit.DAYS.between(from, today) + 1));
        return dec(t.get("amount")).multiply(BigDecimal.valueOf(passed)).divide(BigDecimal.valueOf(days), 6,
                RoundingMode.HALF_UP);
    }

    /** Whether a target is reached, and while its period is {@code open}, whether enough is for the days that have passed. */
    static String status(BigDecimal target, BigDecimal actual, BigDecimal due, boolean open) {
        if (target.signum() == 0) {
            return "no_target";
        }
        return actual.compareTo(target) >= 0 ? "achieved" : !open ? "missed" : actual.compareTo(due) >= 0 ? "on_track"
                : "behind";
    }

    /** Fills targets with the actual of their own measure over their own period; one read per measure and period. */
    void fillAll(List<Map<String, Object>> targets) {
        Map<String, List<Map<String, Object>>> read = new java.util.HashMap<>();
        targets.forEach(t -> fill(t, read));
    }

    private void fill(Map<String, Object> t, Map<String, List<Map<String, Object>>> read) {
        LocalDate from = start(t);
        LocalDate to = end(t);
        String metric = t.get("metric") == null ? "revenue" : str(t.get("metric"));
        BigDecimal amount = BigDecimal.ZERO;
        BigDecimal quantity = BigDecimal.ZERO;
        for (Map<String, Object> r : read.computeIfAbsent(metric + "/" + from + "/" + to, k -> actuals(metric, from, to))) {
            if (match(t.get("salespersonId"), r.get("salespersonId")) && match(t.get("teamId"), r.get("teamId"))
                    && match(t.get("branchId"), r.get("branchId"))
                    // a category that was set on another measure before it was refused is ignored
                    && (!r.containsKey("productCategoryId") || match(t.get("productCategoryId"), r.get("productCategoryId")))) {
                amount = amount.add(dec(r.get("amount")));
                quantity = quantity.add(dec(r.get("quantity")));
            }
        }
        BigDecimal target = dec(t.get("amount"));
        t.put("periodEndDate", to);
        t.put("actualAmount", JsNumbers.js(amount.setScale(2, RoundingMode.HALF_UP)));
        t.put("actualQuantity", JsNumbers.js(quantity));
        t.put("achievementPercent", target.signum() == 0 ? null : JsNumbers.js(amount.multiply(BigDecimal.valueOf(100)).divide(target, 1, RoundingMode.HALF_UP)));
    }

    /** An order counts in the period it was confirmed in, unless it was cancelled; also in the performance module. */
    static final String CONFIRMED = "company_between(\"confirmedAt\", ?, ?) AND status <> 'cancelled' AND"
            + " \"deletedAt\" IS NULL";

    /** {@code metric} over {@code [from, to]} by salesperson, team, branch and, for what was sold, product category. */
    private List<Map<String, Object>> actuals(String metric, LocalDate from, LocalDate to) {
        Filter f = Filter.of(from, to);
        Sql s = switch (metric) {
            case "collection" -> new Sql("SELECT x.\"salespersonId\", x.\"teamId\", x.\"branchId\", sum(x.amount) AS amount FROM ")
                    .add(SalesBillingReports.cashCollected(from, to)).add(" x GROUP BY 1, 2, 3");
            case "new_customers" -> SalesReportFacts.newCustomers(f, "SELECT f.sp AS \"salespersonId\", f.team AS \"teamId\","
                    + " f.\"branchId\", count(*) AS amount").add(" GROUP BY 1, 2, 3");
            case "order_count", "order_value" -> new Sql("SELECT o.\"ownerId\" AS \"salespersonId\", o.\"teamId\", o.\"branchId\", "
                    + ("order_count".equals(metric) ? "count(*)" : "sum(o.total * " + SalesReportFacts.offerRate("o",
                            "company_day(o.\"confirmedAt\")") + ")") + " AS amount FROM \"SalesOrder\" o WHERE o.\"organizationId\" ="
                    + " ? AND " + CONFIRMED + " GROUP BY 1, 2, 3", org(), from, to.plusDays(1));
            default -> {
                String select = "SELECT f.\"salespersonId\", f.\"teamId\", f.\"branchId\", f.\"categoryId\" AS"
                        + " \"productCategoryId\", sum(f.\"baseQty\") AS quantity, sum(%s) AS amount";
                yield ("gross_profit".equals(metric) ? facts.base(f, select.formatted("f.revenue - f.cost"))
                        : facts.plain(f, select.formatted("f.revenue"))).add(" GROUP BY 1, 2, 3, 4");
            }
        };
        db.forReports();
        return db.rows(s.toString(), s.params);
    }

    /**
     * Job body: each target tells its owner once per threshold reached, and once when its period ends short. The unique key on
     * target and kind is what makes "once" true, also under two runs at the same time.
     */
    @Transactional
    public int runAlerts(LocalDate today) {
        int fired = 0;
        Map<String, List<Map<String, Object>>> read = new java.util.HashMap<>();
        for (Map<String, Object> t : db.rows("SELECT * FROM \"SalesTarget\" WHERE \"organizationId\" = ? AND month <= ? AND amount > 0", org(), today)) {
            LocalDate to = end(t);
            if (to.isBefore(today.minusDays(31))) {
                continue;
            }
            fill(t, read);
            BigDecimal pct = dec(t.get("achievementPercent"));
            List<Integer> levels = new ArrayList<>();
            if (t.get("alertPercents") instanceof java.sql.Array a) {
                try {
                    for (Object o : (Object[]) a.getArray()) {
                        levels.add(((Number) o).intValue());
                    }
                } catch (java.sql.SQLException e) {
                    levels = List.of(80, 100);
                }
            } else if (t.get("alertPercents") instanceof List<?> l) {
                for (Object o : l) {
                    levels.add(((Number) o).intValue());
                }
            } else {
                levels = List.of(80, 100);
            }
            for (int level : levels) {
                if (pct.compareTo(BigDecimal.valueOf(level)) >= 0) {
                    fired += fire(t, "reached_" + level, "Target " + level + "% reached", pct);
                }
            }
            if (to.isBefore(today) && pct.compareTo(BigDecimal.valueOf(100)) < 0) {
                fired += fire(t, "missed", "Target period ended at " + pct.stripTrailingZeros().toPlainString() + "%", pct);
            }
        }
        return fired;
    }

    private int fire(Map<String, Object> t, String kind, String title, BigDecimal pct) {
        int n = db.update("INSERT INTO \"SalesTargetAlert\" (id, \"organizationId\", \"targetId\", kind, actual) VALUES (?, ?, ?, ?, ?) ON CONFLICT (\"targetId\", kind) DO NOTHING",
                SalesDb.newId(), org(), t.get("id"), kind, pct);
        if (n > 0) {
            alerts.send(str(t.get("salespersonId")), "sales_target_alert", title, str(t.get("metric")) + " target for the period from " + t.get("month"), Obj.of("entityType", "sales_target",
                    "entityId", t.get("id")));
        }
        return n;
    }
}
