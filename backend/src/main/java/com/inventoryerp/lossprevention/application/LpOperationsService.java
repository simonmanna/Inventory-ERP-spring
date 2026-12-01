package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI-5 (ADR-S102): operational efficiency from the ledger — service times per station and hour (P50/P90), queue
 * abandonment, staffing against footfall, a rule-based daily manager briefing and a branch comparison. Read only;
 * figures per role or branch, never per person. Everything is computed on request from {@code LpEvent} and the
 * case tables; nothing is stored.
 */
@Service
public class LpOperationsService {

    /** Minutes after leaving a queue within which a sale at the linked till counts as served. */
    static final int ABANDON_MINUTES = 5;
    /** Days of history below which staffing advice is withheld. */
    static final int MIN_STAFFING_DAYS = 7;

    private final JdbcClient jdbc;
    private final LpScope scope;

    public LpOperationsService(JdbcClient jdbc, LpScope scope) {
        this.jdbc = jdbc;
        this.scope = scope;
    }

    private record Base(String where, List<Object> params, LpReportService.Period period) {}

    /** Organization + caller's branch scope + period (+ branch). Alias {@code e}. */
    private Base base(ReportQuery q) {
        scope.assertBranch(q.branchId());
        LpReportService.Period p = LpReportService.period(q);
        List<Object> params = new ArrayList<>();
        StringBuilder w = new StringBuilder(scope.where("e", params));
        w.append(" AND e.\"businessDate\" BETWEEN ? AND ?");
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        if (LpScope.has(q.branchId())) {
            w.append(" AND e.\"branchId\" = ?");
            params.add(q.branchId());
        }
        return new Base(w.toString(), params, p);
    }

    private static BigDecimal seconds(Object v) {
        BigDecimal d = LpNumbers.decimal(v);
        return d == null ? null : d.setScale(1, RoundingMode.HALF_UP);
    }

    /**
     * Kitchen tickets per station and local hour of creation: count, P50 and P90 seconds to prepared and to
     * dispatched. A stage time before creation (a sender's clock) is left out.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> serviceTimes(ReportQuery q) {
        Base b = base(q);
        String stage = "(SELECT min(x.\"occurredAt\") FROM \"LpEvent\" x WHERE x.\"organizationId\" = e.\"organizationId\""
                + " AND x.\"ticketId\" = e.\"ticketId\" AND x.type = 'kitchen.stage' AND x.payload->>'stage' = ";
        String sql = "WITH t AS (SELECT DISTINCT ON (e.\"ticketId\") coalesce(e.payload->>'station', '') AS station, "
                + LpInsightsService.hourOf("e.\"occurredAt\"") + " AS hour, extract(epoch FROM " + stage
                + "'prepared') - e.\"occurredAt\") AS prep, extract(epoch FROM " + stage + "'dispatched') -"
                + " e.\"occurredAt\") AS serve FROM \"LpEvent\" e" + b.where() + " AND e.type = 'kitchen.ticket_created'"
                + " AND e.\"ticketId\" IS NOT NULL ORDER BY e.\"ticketId\", e.\"occurredAt\")"
                + " SELECT station, hour, count(*) AS tickets,"
                + " percentile_cont(0.5) WITHIN GROUP (ORDER BY prep) FILTER (WHERE prep >= 0) AS \"prepP50\","
                + " percentile_cont(0.9) WITHIN GROUP (ORDER BY prep) FILTER (WHERE prep >= 0) AS \"prepP90\","
                + " percentile_cont(0.5) WITHIN GROUP (ORDER BY serve) FILTER (WHERE serve >= 0) AS \"serveP50\","
                + " percentile_cont(0.9) WITHIN GROUP (ORDER BY serve) FILTER (WHERE serve >= 0) AS \"serveP90\""
                + " FROM t GROUP BY GROUPING SETS ((station, hour), (station)) ORDER BY station, hour NULLS FIRST";
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql(sql).params(b.params()))) {
            rows.add(Obj.of("station", r.get("station"), "hour", r.get("hour"), "tickets",
                    ((Number) r.get("tickets")).longValue(), "prepP50Seconds", seconds(r.get("prepP50")),
                    "prepP90Seconds", seconds(r.get("prepP90")), "serveP50Seconds", seconds(r.get("serveP50")),
                    "serveP90Seconds", seconds(r.get("serveP90"))));
        }
        return Obj.of("from", b.period().from().toString(), "to", b.period().to().toString(), "rows", rows, "note",
                "A row with no hour is the station over the whole period.");
    }

    /**
     * Queue abandonment per queue zone linked to a till: people who waited in the queue (a person dwell) and after
     * whom no sale was recorded at that till within {@value #ABANDON_MINUTES} minutes of leaving.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> abandonment(ReportQuery q) {
        Base b = base(q);
        String sql = "SELECT z.id AS \"zoneId\", z.name, z.\"linkedId\" AS \"tillId\", count(*) AS waits,"
                + " count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM \"LpEvent\" s WHERE s.\"organizationId\" ="
                + " e.\"organizationId\" AND s.type = 'sale.completed' AND s.payload->>'tillId' = z.\"linkedId\" AND"
                + " s.\"occurredAt\" BETWEEN ((e.payload->>'startedAt')::timestamptz AT TIME ZONE 'UTC') AND"
                + " ((e.payload->>'endedAt')::timestamptz AT TIME ZONE 'UTC') + make_interval(mins => ?))) AS"
                + " abandoned"
                + " FROM \"LpEvent\" e JOIN \"LpZone\" z ON z.id = e.\"deviceId\" AND z.\"organizationId\" = e.\"organizationId\"" + b.where()
                + " AND e.type = 'vision.dwell' AND e.\"observationStatus\" = 'observed' AND coalesce(e.payload->>'class',"
                + " 'person') = 'person' AND z.\"zoneType\" = 'queue' AND z.\"linkedType\" = 'till'"
                + " AND e.payload->>'startedAt' IS NOT NULL AND e.payload->>'endedAt' IS NOT NULL"
                + " GROUP BY z.id, z.name, z.\"linkedId\" ORDER BY z.name";
        List<Object> params = new ArrayList<>();
        params.add(ABANDON_MINUTES);
        params.addAll(b.params());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql(sql).params(params))) {
            long waits = ((Number) r.get("waits")).longValue();
            long abandoned = ((Number) r.get("abandoned")).longValue();
            rows.add(Obj.of("zoneId", r.get("zoneId"), "name", r.get("name"), "tillId", r.get("tillId"), "waits",
                    waits, "abandoned", abandoned, "abandonmentRate", waits == 0 ? null
                            : BigDecimal.valueOf(abandoned).divide(BigDecimal.valueOf(waits), 4, RoundingMode.HALF_UP)));
        }
        return Obj.of("from", b.period().from().toString(), "to", b.period().to().toString(), "rows", rows,
                "abandonMinutes", ABANDON_MINUTES, "note", "Someone who left the queue without a sale may have been"
                        + " served elsewhere or been staff; read it as a trend, not a count of lost customers.");
    }

    /**
     * Staffing against footfall per local hour of the day: people in (entrance line crossings), staff on the POS
     * (distinct people who recorded a sale that hour), and people in per staff. An hour well above the usual ratio
     * suggests one more person on shift; well below, one fewer. Withheld before {@value #MIN_STAFFING_DAYS} days.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> staffing(ReportQuery q) {
        Base b = base(q);
        String hour = LpInsightsService.hourOf("e.\"occurredAt\"");
        String sql = "SELECT " + hour + " AS hour, count(DISTINCT e.\"businessDate\") AS days,"
                + " coalesce(sum(CASE WHEN e.type = 'vision.line_crossed' AND e.payload->>'direction' = 'in' THEN"
                + " coalesce((e.payload->>'count')::numeric, 1) END), 0) AS \"peopleIn\","
                + " count(DISTINCT (e.\"businessDate\", e.\"actorId\")) FILTER (WHERE e.type = 'sale.completed' AND"
                + " e.\"actorId\" IS NOT NULL) AS \"staffHours\","
                + " count(*) FILTER (WHERE e.type = 'sale.completed') AS sales"
                + " FROM \"LpEvent\" e" + b.where() + " AND e.type IN ('vision.line_crossed', 'sale.completed')"
                + " GROUP BY 1 ORDER BY 1";
        List<Map<String, Object>> rows = new ArrayList<>();
        List<BigDecimal> ratios = new ArrayList<>();
        long days = jdbc.sql("SELECT count(DISTINCT e.\"businessDate\") FROM \"LpEvent\" e" + b.where()
                + " AND e.type = 'sale.completed'").params(b.params()).query(Long.class).single();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql(sql).params(b.params()))) {
            BigDecimal in = LpNumbers.zeroIfNull(LpNumbers.decimal(r.get("peopleIn")));
            long staffHours = ((Number) r.get("staffHours")).longValue();
            BigDecimal ratio = staffHours == 0 ? null : in.divide(BigDecimal.valueOf(staffHours), 2,
                    RoundingMode.HALF_UP);
            if (ratio != null && in.signum() > 0) {
                ratios.add(ratio);
            }
            Map<String, Object> row = new LinkedHashMap<>(Obj.of("hour", r.get("hour"), "peopleIn", in, "staffHours",
                    staffHours, "sales", ((Number) r.get("sales")).longValue(), "peoplePerStaff", ratio));
            rows.add(row);
        }
        BigDecimal median = median(ratios);
        boolean enough = days >= MIN_STAFFING_DAYS && median != null && median.signum() > 0;
        for (Map<String, Object> row : rows) {
            BigDecimal ratio = (BigDecimal) row.get("peoplePerStaff");
            String advice = null;
            if (enough && ratio != null) {
                if (ratio.compareTo(median.multiply(new BigDecimal("1.5"))) > 0) {
                    advice = "busier than usual per person on shift: consider one more";
                } else if (ratio.compareTo(median.multiply(new BigDecimal("0.5"))) < 0) {
                    advice = "quieter than usual per person on shift: one fewer may do";
                }
            }
            row.put("advice", advice);
        }
        return Obj.of("from", b.period().from().toString(), "to", b.period().to().toString(), "days", days, "rows",
                rows, "medianPeoplePerStaff", median, "status", enough ? "ok" : "insufficient_data", "note",
                "Staff on shift is counted as the people who recorded sales that hour; footfall needs an entrance"
                        + " camera. Advice is a suggestion for the rota, never applied.");
    }

    static BigDecimal median(List<BigDecimal> values) {
        if (values.isEmpty()) {
            return null;
        }
        List<BigDecimal> s = values.stream().sorted().toList();
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : s.get(n / 2 - 1).add(s.get(n / 2)).divide(BigDecimal.TWO, 2,
                RoundingMode.HALF_UP);
    }

    /** Per branch in scope: sales, average ticket, voids and refunds per 100 sales, kitchen P90, cases and loss. */
    @Transactional(readOnly = true)
    public Map<String, Object> branches(ReportQuery q) {
        Base b = base(q);
        String sql = "SELECT e.\"branchId\", br.name, count(*) FILTER (WHERE e.type = 'sale.completed') AS sales,"
                + " coalesce(sum((e.payload->>'total')::numeric) FILTER (WHERE e.type = 'sale.completed'), 0) AS total,"
                + " count(*) FILTER (WHERE e.type = 'sale.line_voided') AS voids,"
                + " count(*) FILTER (WHERE e.type = 'refund.issued') AS refunds,"
                + " count(*) FILTER (WHERE e.type = 'cash_drawer.opened' AND e.payload->>'reason' = 'no_sale') AS"
                + " \"noSales\" FROM \"LpEvent\" e LEFT JOIN \"Branch\" br ON br.id = e.\"branchId\"" + b.where()
                + " AND e.type IN ('sale.completed', 'sale.line_voided', 'refund.issued', 'cash_drawer.opened')"
                + " GROUP BY e.\"branchId\", br.name ORDER BY br.name";
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql(sql).params(b.params()))) {
            long sales = ((Number) r.get("sales")).longValue();
            BigDecimal total = LpNumbers.zeroIfNull(LpNumbers.decimal(r.get("total")));
            String branch = (String) r.get("branchId");
            Map<String, Object> cases = SqlRows.one(jdbc.sql("SELECT count(*) FILTER (WHERE state <> 'closed') AS open,"
                    + " count(*) FILTER (WHERE \"slaBreachedAt\" IS NOT NULL AND \"businessDate\" BETWEEN ? AND ?) AS"
                    + " breached, coalesce(sum(\"confirmedLoss\") FILTER (WHERE \"businessDate\" BETWEEN ? AND ?), 0)"
                    + " AS loss FROM \"LpCase\" WHERE \"organizationId\" = ? AND \"branchId\" = ?")
                    .params(java.sql.Date.valueOf(b.period().from()), java.sql.Date.valueOf(b.period().to()),
                            java.sql.Date.valueOf(b.period().from()), java.sql.Date.valueOf(b.period().to()),
                            LpScope.org(), branch));
            rows.add(Obj.of("branchId", branch, "name", r.get("name"), "sales", sales, "total", total.setScale(2,
                    RoundingMode.HALF_UP), "averageTicket", sales == 0 ? null : total.divide(BigDecimal.valueOf(sales),
                            2, RoundingMode.HALF_UP), "voidsPer100", per100(r.get("voids"), sales), "refundsPer100",
                    per100(r.get("refunds"), sales), "noSalesPer100", per100(r.get("noSales"), sales), "openCases",
                    ((Number) cases.get("open")).longValue(), "slaBreaches", ((Number) cases.get("breached"))
                            .longValue(), "confirmedLoss", LpNumbers.decimal(cases.get("loss"))));
        }
        return Obj.of("from", b.period().from().toString(), "to", b.period().to().toString(), "rows", rows);
    }

    private static BigDecimal per100(Object count, long sales) {
        return sales == 0 ? null : BigDecimal.valueOf(((Number) count).longValue() * 100L)
                .divide(BigDecimal.valueOf(sales), 2, RoundingMode.HALF_UP);
    }

    /**
     * The manager's daily briefing for one business day (default yesterday): plain sentences built by rules from the
     * day's figures against the same weekday of the four weeks before, the cases waiting, and the cameras. No model
     * writes it and it names no one.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> briefing(String date, String branchId) {
        LocalDate day = LpScope.has(date) ? (date.length() == 10 ? LpEventValidator.date(date) : null)
                : LocalDate.now(com.inventoryerp.kernel.common.BusinessZone.get()).minusDays(1);
        if (day == null) {
            throw com.inventoryerp.shared.web.ApiException.badRequest("date must be an ISO date (YYYY-MM-DD)");
        }
        ReportQuery q = new ReportQuery(day.toString(), day.toString(), branchId);
        Base b = base(q);
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Object> today = SqlRows.one(jdbc.sql("SELECT count(*) FILTER (WHERE e.type = 'sale.completed') AS"
                + " sales, coalesce(sum((e.payload->>'total')::numeric) FILTER (WHERE e.type = 'sale.completed'), 0) AS"
                + " total, count(*) FILTER (WHERE e.type = 'sale.line_voided') AS voids FROM \"LpEvent\" e" + b.where())
                .params(b.params()));
        List<Object> pp = new ArrayList<>();
        StringBuilder pw = new StringBuilder(scope.where("e", pp));
        pw.append(" AND e.\"businessDate\" IN (?, ?, ?, ?)");
        for (int w = 1; w <= 4; w++) {
            pp.add(java.sql.Date.valueOf(day.minusWeeks(w)));
        }
        if (LpScope.has(branchId)) {
            pw.append(" AND e.\"branchId\" = ?");
            pp.add(branchId);
        }
        Map<String, Object> before = SqlRows.one(jdbc.sql("SELECT count(*) FILTER (WHERE e.type = 'sale.completed') /"
                + " 4.0 AS sales, coalesce(sum((e.payload->>'total')::numeric) FILTER (WHERE e.type ="
                + " 'sale.completed'), 0) / 4.0 AS total FROM \"LpEvent\" e" + pw).params(pp));
        BigDecimal total = LpNumbers.zeroIfNull(LpNumbers.decimal(today.get("total"))).setScale(2, RoundingMode.HALF_UP);
        BigDecimal usual = LpNumbers.zeroIfNull(LpNumbers.decimal(before.get("total"))).setScale(2,
                RoundingMode.HALF_UP);
        long sales = ((Number) today.get("sales")).longValue();
        if (sales == 0) {
            items.add(item("sales", "warning", "No sale reached AI Operations for " + day + ". Check that the tills"
                    + " synced.", "/ai-operations?tab=overview"));
        } else {
            String trend = usual.signum() == 0 ? "" : " (" + change(total, usual) + " against the usual "
                    + day.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)
                    + ")";
            items.add(item("sales", "info", sales + " sales totalling " + total.toPlainString() + trend + ".",
                    "/ai-operations?tab=insights"));
        }
        long voids = ((Number) today.get("voids")).longValue();
        if (sales > 0 && voids * 100L / Math.max(1, sales) >= 5) {
            items.add(item("voids", "warning", voids + " voided lines, " + per100(voids, sales).toPlainString()
                    + " per 100 sales.", "/ai-operations?tab=reports"));
        }
        List<Object> cp = new ArrayList<>();
        String cw = scope.caseWhere("c", cp) + (LpScope.has(branchId) ? " AND c.\"branchId\" = ?" : "");
        if (LpScope.has(branchId)) {
            cp.add(branchId);
        }
        Map<String, Object> cases = SqlRows.one(jdbc.sql("SELECT count(*) FILTER (WHERE c.state <> 'closed' AND"
                + " c.\"acknowledgedAt\" IS NULL) AS waiting, count(*) FILTER (WHERE c.state <> 'closed' AND"
                + " c.\"acknowledgedAt\" IS NULL AND c.\"dueAt\" < CURRENT_TIMESTAMP) AS overdue, count(*) FILTER (WHERE"
                + " c.state <> 'closed' AND c.severity = 'critical') AS critical FROM \"LpCase\" c" + cw).params(cp));
        long waiting = ((Number) cases.get("waiting")).longValue();
        long overdue = ((Number) cases.get("overdue")).longValue();
        long critical = ((Number) cases.get("critical")).longValue();
        if (waiting > 0) {
            items.add(item("cases", overdue > 0 || critical > 0 ? "critical" : "warning", waiting
                    + " case(s) wait for acknowledgement" + (overdue > 0 ? ", " + overdue + " past due" : "")
                    + (critical > 0 ? "; " + critical + " open critical" : "") + ".",
                    "/ai-operations?tab=cases"));
        }
        Map<String, Object> kitchen = SqlRows.one(jdbc.sql("SELECT percentile_cont(0.9) WITHIN GROUP (ORDER BY"
                + " extract(epoch FROM x.\"occurredAt\" - e.\"occurredAt\")) AS p90 FROM \"LpEvent\" e JOIN"
                + " \"LpEvent\" x ON x.\"organizationId\" = e.\"organizationId\" AND x.\"ticketId\" = e.\"ticketId\" AND"
                + " x.type = 'kitchen.stage' AND x.payload->>'stage' = 'prepared' AND x.\"occurredAt\" >="
                + " e.\"occurredAt\"" + b.where().replace(" WHERE ", " WHERE e.type = 'kitchen.ticket_created' AND "))
                .params(b.params()));
        BigDecimal p90 = seconds(kitchen == null ? null : kitchen.get("p90"));
        if (p90 != null) {
            items.add(item("kitchen", p90.compareTo(BigDecimal.valueOf(1200)) > 0 ? "warning" : "info",
                    "Kitchen: 9 in 10 tickets were prepared within " + Math.round(p90.doubleValue() / 60) + " min.",
                    "/ai-operations?tab=insights"));
        }
        long offline = jdbc.sql("SELECT count(*) FROM \"LpAgent\" a WHERE a.\"organizationId\" = ? AND a.status ="
                + " 'active' AND a.health = 'offline'" + (LpScope.has(branchId) ? " AND a.\"branchId\" = ?" : ""))
                .params(LpScope.has(branchId) ? List.of(LpScope.org(), branchId) : List.of(LpScope.org()))
                .query(Long.class).single();
        if (offline > 0) {
            items.add(item("cameras", "critical", offline + " edge agent(s) offline: no camera observation is"
                    + " recorded while they are.", "/ai-operations?tab=cameras"));
        }
        return Obj.of("businessDate", day.toString(), "branchId", branchId, "items", items, "generatedFor",
                TenantContext.userId(), "note", "Built by fixed rules from the day's records; it states no cause.");
    }

    private static Map<String, Object> item(String kind, String severity, String text, String link) {
        return Obj.of("kind", kind, "severity", severity, "text", text, "link", link);
    }

    static String change(BigDecimal now, BigDecimal usual) {
        BigDecimal pct = now.subtract(usual).multiply(BigDecimal.valueOf(100)).divide(usual, 0, RoundingMode.HALF_UP);
        return (pct.signum() > 0 ? "+" : "") + pct.toPlainString() + " %";
    }
}
