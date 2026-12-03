package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.lossprevention.application.LpCashierVisionEngine.Correlation;
import com.inventoryerp.lossprevention.application.LpCashierVisionEngine.CorrelationResult;
import com.inventoryerp.lossprevention.application.LpCommands.ReportQuery;
import com.inventoryerp.lossprevention.application.LpEngine.Finding;
import com.inventoryerp.lossprevention.application.LpEngine.Input;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI-4 (ADR-S102 §8): the replay regression that must pass before the cashier-vision engine may read correlations.
 *
 * <p>For every branch and day of a period with a cashier-vision window, the engine's findings (V-C1, V-C2, V-C3) are
 * compared, by rule and key event, with the findings the correlations imply: an {@code unmatched} correlation of a rule
 * that is switched on. Both sides are recomputed from the ledger as it stands, and the correlations stored for the day
 * are compared too, so a stored run that drifted shows. A day is {@code identical} only when all three agree;
 * {@code not_correlated} when the day has observations but no stored correlation.
 *
 * <p>The verdict is {@code fail} when any day is not identical, {@code no_data} when every day is but nothing was
 * observed, and {@code pass} otherwise. Read-only apart from the run it records: engines still do not read
 * correlations, whatever the verdict. Switching over is the owner's decision.
 */
@Service
public class LpCorrelationReplayService {

    /** The longest period one replay covers. */
    static final int MAX_DAYS = 92;

    /** Correlation type → the engine rule it stands for. */
    static final Map<String, String> RULE_OF = Map.of("drawer_open", "V-C1", "reversal_presence", "V-C2", "service",
            "V-C3");

    private final JdbcClient jdbc;
    private final LpReconService recon;
    private final LpCashierVisionEngine engine;
    private final LpScope scope;

    public LpCorrelationReplayService(JdbcClient jdbc, LpReconService recon, LpCashierVisionEngine engine,
            LpScope scope) {
        this.jdbc = jdbc;
        this.recon = recon;
        this.engine = engine;
        this.scope = scope;
    }

    /**
     * One day compared.
     *
     * @param engine the engine's findings, {@code rule|keyEventId}
     * @param correlated the findings the recomputed correlations imply
     * @param stored the findings the stored correlations imply; {@code null} when the day has no stored correlation
     * @param observations correlations recomputed for the day (any status)
     */
    public record DayComparison(String status, Set<String> engine, Set<String> correlated, Set<String> stored,
            int observations, int salesAtCameraTills, int salesCovered) {

        /** In the engine's findings only (missing from the correlations). */
        public List<String> onlyEngine() {
            Set<String> s = new TreeSet<>(engine);
            s.removeAll(correlated);
            if (stored != null) {
                s.removeAll(stored);
            }
            return List.copyOf(s);
        }

        /** Implied by the correlations (recomputed or stored) but not found by the engine. */
        public List<String> onlyCorrelation() {
            Set<String> s = new TreeSet<>(correlated);
            if (stored != null) {
                s.addAll(stored);
            }
            s.removeAll(engine);
            return List.copyOf(s);
        }

        /** Recomputed and stored correlations disagree (a stored run is stale). */
        public boolean storedDrift() {
            return stored != null && !stored.equals(correlated);
        }
    }

    /**
     * Compares one day. Pure: {@code storedUnmatched} holds the stored {@code unmatched} correlations as
     * {@code type|keyEventId} ({@code null} when nothing was stored for the day).
     */
    public static DayComparison compareDay(LpCashierVisionEngine engine, Input in, Set<String> storedUnmatched) {
        Set<String> found = new TreeSet<>();
        for (Finding f : engine.evaluate(in)) {
            if (RULE_OF.containsValue(f.ruleCode())) {
                found.add(f.ruleCode() + "|" + f.key());
            }
        }
        CorrelationResult r = LpCashierVisionEngine.correlate(in);
        Set<String> correlated = new TreeSet<>();
        for (Correlation c : r.correlations()) {
            String rule = RULE_OF.get(c.type());
            if ("unmatched".equals(c.status()) && rule != null && in.active(rule) != null) {
                correlated.add(rule + "|" + c.keyEventId());
            }
        }
        Set<String> stored = null;
        if (storedUnmatched != null) {
            stored = new TreeSet<>();
            for (String k : storedUnmatched) {
                int bar = k.indexOf('|');
                String rule = bar < 0 ? null : RULE_OF.get(k.substring(0, bar));
                if (rule != null && in.active(rule) != null) {
                    stored.add(rule + k.substring(bar));
                }
            }
        }
        int observations = r.correlations().size();
        String status;
        if (stored == null && observations > 0) {
            status = "not_correlated";
        } else if (found.equals(correlated) && (stored == null || stored.equals(correlated))) {
            status = "identical";
        } else {
            status = "differs";
        }
        return new DayComparison(status, found, correlated, stored, observations, r.salesAtCameraTills(),
                r.salesCovered());
    }

    /**
     * {@code fail} when any day is not identical; otherwise {@code no_data} when nothing was observed, else
     * {@code pass}.
     */
    public static String verdict(List<DayComparison> days) {
        if (!days.stream().allMatch(d -> "identical".equals(d.status()))) {
            return "fail";
        }
        return days.stream().mapToInt(DayComparison::observations).sum() == 0 ? "no_data" : "pass";
    }

    /** Replays a period (default: the last 30 days) for one branch or every branch in scope, and records the run. */
    @Transactional
    public Map<String, Object> replay(ReportQuery q) {
        LpReportService.Period p = LpReportService.period(q);
        if (ChronoUnit.DAYS.between(p.from(), p.to()) + 1 > MAX_DAYS) {
            throw ApiException.badRequest("A replay covers at most " + MAX_DAYS + " days");
        }
        scope.assertBranch(q.branchId());
        List<Object> params = new ArrayList<>();
        StringBuilder w = new StringBuilder(scope.where("w", params)).append(" AND w.engine = ? AND w.\"businessDate\""
                + " BETWEEN ? AND ?");
        params.add(LpRuleCatalog.CASHIER_VISION);
        params.add(java.sql.Date.valueOf(p.from()));
        params.add(java.sql.Date.valueOf(p.to()));
        if (LpScope.has(q.branchId())) {
            w.append(" AND w.\"branchId\" = ?");
            params.add(q.branchId());
        }
        List<DayComparison> compared = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> d : SqlRows.list(jdbc.sql("SELECT DISTINCT w.\"branchId\", w.\"businessDate\" FROM"
                + " \"LpWindow\" w" + w + " ORDER BY w.\"businessDate\", w.\"branchId\"").params(params))) {
            String branch = (String) d.get("branchId");
            LocalDate day = d.get("businessDate") instanceof java.sql.Date sd ? sd.toLocalDate()
                    : (LocalDate) d.get("businessDate");
            DayComparison c = compareDay(engine, recon.inputFor(LpRuleCatalog.CASHIER_VISION, branch, day),
                    stored(branch, day));
            compared.add(c);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("branchId", branch);
            row.put("businessDate", day.toString());
            row.put("status", c.status());
            row.put("findings", c.engine().size());
            row.put("observations", c.observations());
            row.put("onlyEngine", c.onlyEngine());
            row.put("onlyCorrelation", c.onlyCorrelation());
            row.put("storedDrift", c.storedDrift());
            row.put("salesAtCameraTills", c.salesAtCameraTills());
            row.put("salesCovered", c.salesCovered());
            rows.add(row);
        }
        String verdict = verdict(compared);
        int identical = count(compared, "identical");
        int differing = count(compared, "differs");
        int notCorrelated = count(compared, "not_correlated");
        int observations = compared.stream().mapToInt(DayComparison::observations).sum();
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LpReplayRun\" (id, \"organizationId\", \"branchId\", \"fromDate\", \"toDate\", verdict,"
                + " days, \"identicalDays\", \"differingDays\", \"notCorrelatedDays\", observations, \"engineVersion\","
                + " \"policyVersion\", result, \"createdById\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb,"
                + " ?)")
                .params(java.util.Arrays.asList(id, LpScope.org(), LpScope.has(q.branchId()) ? q.branchId() : null,
                        java.sql.Date.valueOf(p.from()), java.sql.Date.valueOf(p.to()), verdict, compared.size(),
                        identical, differing, notCorrelated, observations, LpCashierVisionEngine.VERSION,
                        LpCashierVisionEngine.CORRELATION_POLICY, scope.json(rows), TenantContext.userId()))
                .update();
        return get(id);
    }

    /** The stored {@code unmatched} correlations of a day as {@code type|keyEventId}; null when none was stored. */
    private Set<String> stored(String branch, LocalDate day) {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT type, status, \"keyEventId\" FROM"
                + " \"LpCorrelation\" WHERE \"organizationId\" = ? AND \"branchId\" = ? AND \"businessDate\" = ? AND"
                + " status <> 'superseded'").params(LpScope.org(), branch, java.sql.Date.valueOf(day)));
        if (rows.isEmpty()) {
            return null;
        }
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> r : rows) {
            if ("unmatched".equals(r.get("status"))) {
                out.add(r.get("type") + "|" + r.get("keyEventId"));
            }
        }
        return out;
    }

    private static int count(List<DayComparison> days, String status) {
        return (int) days.stream().filter(d -> status.equals(d.status())).count();
    }

    /** The latest runs (summary only), newest first, at most 20. */
    @Transactional(readOnly = true)
    public Map<String, Object> list() {
        List<Object> params = new ArrayList<>();
        String w = scopeWhere(params);
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT r.id, r.\"branchId\", r.\"fromDate\","
                + " r.\"toDate\", r.verdict, r.days, r.\"identicalDays\", r.\"differingDays\", r.\"notCorrelatedDays\","
                + " r.observations, r.\"engineVersion\", r.\"policyVersion\", r.\"createdById\", r.\"createdAt\" FROM"
                + " \"LpReplayRun\" r" + w + " ORDER BY r.\"createdAt\" DESC LIMIT 20").params(params));
        return Obj.of("rows", rows, "mode", "shadow");
    }

    /** One run with its per-day result. */
    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        List<Object> params = new ArrayList<>();
        String w = scopeWhere(params) + " AND r.id = ?";
        params.add(id);
        Map<String, Object> r = SqlRows.list(jdbc.sql("SELECT r.* FROM \"LpReplayRun\" r" + w).params(params)).stream()
                .findFirst().orElseThrow(() -> ApiException.notFound("Replay run not found"));
        Map<String, Object> out = new LinkedHashMap<>(r);
        out.put("result", LpJson.list(r.get("result")));
        out.put("mode", "shadow");
        out.put("note", "pass".equals(r.get("verdict"))
                ? "Every replayed day agrees. Engines still do not read correlations: switching over is the owner's"
                        + " decision."
                : "Engines do not read correlations. A switch-over needs a passing replay and the owner's approval.");
        return out;
    }

    /**
     * Organization, and for a branch-restricted caller only runs of one of their branches (a run over every branch
     * is outside a restricted scope).
     */
    private String scopeWhere(List<Object> params) {
        return scope.where("r", params);
    }
}
