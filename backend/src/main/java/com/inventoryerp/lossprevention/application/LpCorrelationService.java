package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.lossprevention.application.LpCashierVisionEngine.Correlation;
import com.inventoryerp.lossprevention.application.LpCashierVisionEngine.CorrelationItem;
import com.inventoryerp.lossprevention.application.LpCashierVisionEngine.CorrelationResult;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI-4 (ADR-S102), shadow mode: writes {@code LpCorrelation} beside the cashier-vision engine and compares the two.
 * Engines do not read correlations: switching them over needs the replay regression and the owner's approval.
 *
 * <p>POS-to-Service compliance = matched service observations ÷ eligible service observations, always shown with
 * observation coverage (sales at tills with a checkout camera whose moment the camera fully saw). Below
 * {@link #MIN_COVERAGE} the figure is withheld: "insufficient coverage".
 */
@Service
public class LpCorrelationService {

    static final BigDecimal MIN_COVERAGE = new BigDecimal("0.80");

    private final JdbcClient jdbc;
    private final LpReconService recon;
    private final LpReportService reports;
    private final LpScope scope;

    public LpCorrelationService(JdbcClient jdbc, LpReconService recon, LpReportService reports, LpScope scope) {
        this.jdbc = jdbc;
        this.recon = recon;
        this.reports = reports;
        this.scope = scope;
    }

    /** {@link #run(String, LocalDate)} from the route's ISO date. */
    @Transactional
    public Map<String, Object> run(String branchId, String businessDate) {
        LocalDate day = businessDate != null && businessDate.length() == 10 ? LpEventValidator.date(businessDate)
                : null;
        if (day == null) {
            throw com.inventoryerp.shared.web.ApiException.badRequest("businessDate must be an ISO date (YYYY-MM-DD)");
        }
        return run(branchId, day);
    }

    /** Correlates one branch and day; earlier correlations of that day become {@code superseded}. */
    @Transactional
    public Map<String, Object> run(String branchId, LocalDate date) {
        scope.assertBranch(branchId);
        String org = LpScope.org();
        CorrelationResult r = LpCashierVisionEngine.correlate(recon.inputFor(LpRuleCatalog.CASHIER_VISION, branchId,
                date));
        jdbc.sql("UPDATE \"LpCorrelation\" SET status = 'superseded' WHERE \"organizationId\" = ? AND \"branchId\" = ?"
                + " AND \"businessDate\" = ? AND status <> 'superseded'")
                .params(org, branchId, java.sql.Date.valueOf(date)).update();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Correlation c : r.correlations()) {
            String id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"LpCorrelation\" (id, \"organizationId\", \"branchId\", \"businessDate\", type, status,"
                    + " \"matchScore\", \"keyEventId\", \"tillId\", \"occurredAt\", observed, recorded, variance,"
                    + " explanation, detail, \"policyVersion\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                    + " ?::jsonb, ?)")
                    .params(java.util.Arrays.asList(id, org, branchId, java.sql.Date.valueOf(date), c.type(),
                            c.status(), c.matchScore(), c.keyEventId(), c.tillId(), SqlRows.ts(c.occurredAt()),
                            observed(c), recorded(c), observed(c).subtract(recorded(c)), c.explanation(),
                            scope.json(c.detail()), LpCashierVisionEngine.CORRELATION_POLICY))
                    .update();
            for (CorrelationItem i : c.items()) {
                jdbc.sql("INSERT INTO \"LpCorrelationItem\" (id, \"organizationId\", \"correlationId\", \"eventId\","
                        + " role, contribution) VALUES (?, ?, ?, ?, ?, ?)").params(UUID.randomUUID().toString(), org,
                                id, i.eventId(), i.role(), i.contribution()).update();
            }
            counts.merge(c.type() + ":" + c.status(), 1, Integer::sum);
        }
        return Obj.of("branchId", branchId, "businessDate", date.toString(), "correlations", r.correlations().size(),
                "byTypeAndStatus", counts, "salesAtCameraTills", r.salesAtCameraTills(), "salesCovered",
                r.salesCovered(), "policyVersion", LpCashierVisionEngine.CORRELATION_POLICY);
    }

    /** What was observed: one observation, except a POS reversal checked for a customer (none observed). */
    private static BigDecimal observed(Correlation c) {
        return "reversal_presence".equals(c.type()) ? ("matched".equals(c.status()) ? BigDecimal.ONE : BigDecimal.ZERO)
                : BigDecimal.ONE;
    }

    private static BigDecimal recorded(Correlation c) {
        return "reversal_presence".equals(c.type()) || !"unmatched".equals(c.status()) ? BigDecimal.ONE
                : BigDecimal.ZERO;
    }

    /** Correlations of a period (current ones only), newest first, at most 500. */
    @Transactional(readOnly = true)
    public Map<String, Object> list(ReportQuery q, String status, String type) {
        LpReportService.Period p = LpReportService.period(q);
        List<Object> params = new ArrayList<>();
        StringBuilder w = base(q, p, "c.status <> 'superseded'", params);
        if (LpScope.has(status)) {
            w.append(" AND c.status = ?");
            params.add(status);
        }
        if (LpScope.has(type)) {
            w.append(" AND c.type = ?");
            params.add(type);
        }
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT c.*, (SELECT coalesce(json_agg(json_build_object("
                + "'eventId', i.\"eventId\", 'role', i.role) ORDER BY i.role), '[]') FROM \"LpCorrelationItem\" i WHERE"
                + " i.\"correlationId\" = c.id) AS items FROM \"LpCorrelation\" c" + w + " ORDER BY c.\"occurredAt\" DESC"
                + " LIMIT 500").params(params));
        return Obj.of("from", p.from().toString(), "to", p.to().toString(), "rows", rows, "mode", "shadow");
    }

    /** Scope-filtered (organization and the caller's branches), then the period, the branch and {@code extra}. */
    private StringBuilder base(ReportQuery q, LpReportService.Period p, String extra, List<Object> params) {
        scope.assertBranch(q.branchId());
        StringBuilder w = new StringBuilder(scope.where("c", params));
        w.append(" AND c.\"businessDate\" BETWEEN ? AND ?");
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        if (LpScope.has(q.branchId())) {
            w.append(" AND c.\"branchId\" = ?");
            params.add(q.branchId());
        }
        if (!extra.isEmpty()) {
            w.append(" AND ").append(extra);
        }
        return w;
    }

    /**
     * The shadow comparison per day: unmatched correlations against the cashier-vision engine's active findings
     * (V-C1 drawer, V-C2 reversal, V-C3 service), matched by the observation or record they are about.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> compare(ReportQuery q) {
        LpReportService.Period p = LpReportService.period(q);
        List<Object> params = new ArrayList<>();
        StringBuilder w = base(q, p, "c.status = 'unmatched'", params);
        Map<String, String> rule = Map.of("drawer_open", "V-C1", "reversal_presence", "V-C2", "service", "V-C3");
        Set<String> correlated = new LinkedHashSet<>();
        for (Map<String, Object> c : SqlRows.list(jdbc.sql("SELECT type, \"keyEventId\" FROM \"LpCorrelation\" c" + w)
                .params(params))) {
            correlated.add(rule.get((String) c.get("type")) + "|" + c.get("keyEventId"));
        }
        List<Object> dp = new ArrayList<>();
        StringBuilder dw = base(q, p, "c.status = 'active' AND c.\"ruleCode\" IN ('V-C1', 'V-C2', 'V-C3')", dp);
        Set<String> engine = new LinkedHashSet<>();
        for (Map<String, Object> d : SqlRows.list(jdbc.sql("SELECT c.\"ruleCode\", c.\"evidenceEventIds\"[1] AS key FROM"
                + " \"LpDiscrepancy\" c" + dw).params(dp))) {
            engine.add(d.get("ruleCode") + "|" + d.get("key"));
        }
        Set<String> both = new LinkedHashSet<>(correlated);
        both.retainAll(engine);
        Set<String> onlyCorrelation = new LinkedHashSet<>(correlated);
        onlyCorrelation.removeAll(engine);
        Set<String> onlyEngine = new LinkedHashSet<>(engine);
        onlyEngine.removeAll(correlated);
        return Obj.of("from", p.from().toString(), "to", p.to().toString(), "agree", both.size(),
                "onlyCorrelation", List.copyOf(onlyCorrelation), "onlyEngine", List.copyOf(onlyEngine),
                "note", "Shadow mode: engines do not read correlations. A difference is expected where a rule is"
                        + " switched off or the camera window was not fully observed.");
    }

    /** POS-to-Service compliance with its coverage; withheld below the minimum coverage. */
    @Transactional(readOnly = true)
    public Map<String, Object> compliance(ReportQuery q) {
        LpReportService.Period p = LpReportService.period(q);
        List<Object> params = new ArrayList<>();
        StringBuilder w = base(q, p, "c.status <> 'superseded' AND c.type = 'service'", params);
        Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT count(*) AS eligible, count(*) FILTER (WHERE status ="
                + " 'matched') AS matched, count(*) FILTER (WHERE status = 'unmatched') AS unmatched FROM"
                + " \"LpCorrelation\" c" + w).params(params));
        long eligible = ((Number) s.get("eligible")).longValue();
        long matched = ((Number) s.get("matched")).longValue();
        // Coverage from each day's latest run, as stored in its result (re-derived here from the items' sales).
        Map<String, Long> cov = coverage(q, p);
        long atCamera = cov.get("salesAtCameraTills");
        long covered = cov.get("salesCovered");
        BigDecimal coverage = atCamera == 0 ? null : BigDecimal.valueOf(covered).divide(BigDecimal.valueOf(atCamera),
                4, RoundingMode.HALF_UP);
        boolean enough = coverage != null && coverage.compareTo(MIN_COVERAGE) >= 0 && eligible > 0;
        return Obj.of("from", p.from().toString(), "to", p.to().toString(), "eligible", eligible, "matched", matched,
                "unmatched", ((Number) s.get("unmatched")).longValue(), "coverage", coverage, "minCoverage",
                MIN_COVERAGE, "status", enough ? "ok" : "insufficient_coverage", "compliance", enough
                        ? BigDecimal.valueOf(matched).divide(BigDecimal.valueOf(eligible), 4, RoundingMode.HALF_UP)
                        : null);
    }

    /** Sales at tills with a checkout camera and how many the camera saw, per day, recomputed from the ledger. */
    private Map<String, Long> coverage(ReportQuery q, LpReportService.Period p) {
        long atCamera = 0;
        long covered = 0;
        List<Object> params = new ArrayList<>();
        StringBuilder w = base(q, p, "c.status <> 'superseded'", params);
        for (Map<String, Object> d : SqlRows.list(jdbc.sql("SELECT DISTINCT c.\"branchId\", c.\"businessDate\" FROM"
                + " \"LpCorrelation\" c" + w).params(params))) {
            LocalDate day = d.get("businessDate") instanceof java.sql.Date sd ? sd.toLocalDate()
                    : (LocalDate) d.get("businessDate");
            CorrelationResult r = LpCashierVisionEngine.correlate(recon.inputFor(LpRuleCatalog.CASHIER_VISION,
                    (String) d.get("branchId"), day));
            atCamera += r.salesAtCameraTills();
            covered += r.salesCovered();
        }
        return Map.of("salesAtCameraTills", atCamera, "salesCovered", covered);
    }

    /** Correlates yesterday and today for every branch with a cashier-vision window lately (nightly job). */
    @Transactional
    public int runRecent() {
        int n = 0;
        for (Map<String, Object> w : SqlRows.list(jdbc.sql("SELECT DISTINCT \"branchId\", \"businessDate\" FROM"
                + " \"LpWindow\" WHERE \"organizationId\" = ? AND engine = ? AND \"businessDate\" >= company_today() - 2")
                .params(LpScope.org(), LpRuleCatalog.CASHIER_VISION))) {
            LocalDate day = w.get("businessDate") instanceof java.sql.Date sd ? sd.toLocalDate()
                    : (LocalDate) w.get("businessDate");
            run((String) w.get("branchId"), day);
            n++;
        }
        return n;
    }
}
