package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.Pnl;
import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.DbEnum;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-DEC-1..9, the Decision Register (ADR-S107). A decision records what was decided, why, by whom, and the figures
 * it was expected to give per month; at approval the forecast without it is frozen next to them, at review the
 * actuals from the books. Comparing the three shows whether the decision worked as expected; it does not prove cause.
 * A decision changes no other module: carrying it out is done in the owning module, by its own rules.
 */
@Service
public class DcDecisionService {

    public static final List<String> STATUSES = List.of("draft", "submitted", "approved", "rejected", "implemented",
            "reviewed", "cancelled");
    public static final List<String> METRICS = List.of("net_revenue", "gross_profit", "net_profit",
            "operating_expense");
    public static final int MAX_METRIC_ROWS = 240;
    /** DC-DEC-3: approval entity type; an approval workflow for it sends decisions to the approvals inbox. */
    public static final String APPROVAL_ENTITY = "decision";

    public record MetricInput(String metric, String month, BigDecimal expected) {}

    public record Input(String title, String justification, String ownerId, String scenarioRunId,
            String recommendationId, LocalDate implementationDate, LocalDate reviewDate, List<MetricInput> metrics) {}

    /**
     * One metric in one month. {@code lift} = actual − baseline (what changed against the forecast without the
     * decision); {@code variance} = actual − expected.
     */
    public record Metric(String metric, String month, BigDecimal expected, BigDecimal baseline, String baselineSource,
            BigDecimal actual, boolean actualFrozen, BigDecimal variance, BigDecimal lift) {}

    public record Totals(String metric, BigDecimal expected, BigDecimal baseline, BigDecimal actual, int monthsWithActual,
            BigDecimal expectedLift, BigDecimal actualLift) {}

    public record Summary(String id, String title, String status, String ownerId, String scenarioRunId,
            String recommendationId, LocalDate implementationDate, LocalDate reviewDate, boolean reviewDue,
            Instant createdAt, String createdBy, Instant updatedAt) {}

    public record Detail(Summary decision, String justification, String submittedBy, Instant submittedAt,
            String decidedBy, Instant decidedAt, String decisionNote, String implementedBy, Instant implementedAt,
            String reviewedBy, Instant reviewedAt, String outcome, String lessons, String approvalRequestId,
            boolean approvalPending, boolean valuesVisible, List<Metric> metrics, List<Totals> totals,
            List<String> allowed) {}

    private final DcDb db;
    private final DcAudit audit;
    private final BaselineService baselines;
    private final DcSettingsService settings;
    private final DcActionService actions;
    private final ApprovalsService approvals;

    DcDecisionService(DcDb db, DcAudit audit, BaselineService baselines, DcSettingsService settings,
            DcActionService actions, ApprovalsService approvals) {
        this.db = db;
        this.audit = audit;
        this.baselines = baselines;
        this.settings = settings;
        this.actions = actions;
        this.approvals = approvals;
    }

    // ------------------------------------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public List<Summary> list(String status) {
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("status must be one of " + String.join(", ", STATUSES));
        }
        LocalDate today = today();
        List<Summary> out = new ArrayList<>();
        for (Map<String, Object> r : db.rows("SELECT * FROM \"DcDecision\" WHERE \"organizationId\" = ? AND (?::text IS"
                + " NULL OR status = ?) ORDER BY \"updatedAt\" DESC, id LIMIT 500", DcDb.org(), status, status)) {
            out.add(summary(r, today));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Detail get(String id) {
        Map<String, Object> r = row(id, false);
        LocalDate today = today();
        boolean finance = TenantContext.has(Permissions.DECISION__FINANCE);
        String status = (String) r.get("status");
        List<Metric> metrics = new ArrayList<>();
        Map<String, Map<String, BigDecimal>> live = List.of("approved", "implemented").contains(status) ? actuals(today)
                : Map.of();
        for (Map<String, Object> m : db.rows("SELECT * FROM \"DcDecisionMetric\" WHERE \"organizationId\" = ? AND"
                + " \"decisionId\" = ? ORDER BY metric, month", DcDb.org(), id)) {
            BigDecimal expected = (BigDecimal) m.get("expected");
            BigDecimal baseline = (BigDecimal) m.get("baseline");
            BigDecimal actual = (BigDecimal) m.get("actual");
            boolean frozen = actual != null;
            if (!frozen) {
                actual = live.getOrDefault((String) m.get("metric"), Map.of()).get((String) m.get("month"));
            }
            metrics.add(new Metric((String) m.get("metric"), (String) m.get("month"), expected, baseline, (String) m
                    .get("baselineSource"), actual, frozen, actual == null ? null : actual.subtract(expected),
                    actual == null || baseline == null ? null : actual.subtract(baseline)));
        }
        List<Totals> totals = totals(metrics);
        if (!finance) {
            metrics = List.of();
            totals = totals.stream().map(t -> new Totals(t.metric(), null, null, null, t.monthsWithActual(), null,
                    null)).toList();
        }
        boolean pending = "submitted".equals(status) && pending(id, (String) r.get("approvalRequestId"));
        return new Detail(summary(r, today), (String) r.get("justification"), (String) r.get("submittedBy"), instant(r
                .get("submittedAt")), (String) r.get("decidedBy"), instant(r.get("decidedAt")), (String) r.get(
                        "decisionNote"), (String) r.get("implementedBy"), instant(r.get("implementedAt")), (String) r
                                .get("reviewedBy"), instant(r.get("reviewedAt")), (String) r.get("outcome"), (String) r
                                        .get("lessons"), (String) r.get("approvalRequestId"), pending, finance,
                metrics, totals, allowed(r, pending));
    }

    /** DC-DEC-6: totals per metric over the months; lifts only over months that have both figures. */
    static List<Totals> totals(List<Metric> metrics) {
        Map<String, List<Metric>> by = new LinkedHashMap<>();
        for (Metric m : metrics) {
            by.computeIfAbsent(m.metric(), k -> new ArrayList<>()).add(m);
        }
        List<Totals> out = new ArrayList<>();
        for (Map.Entry<String, List<Metric>> e : by.entrySet()) {
            BigDecimal exp = BigDecimal.ZERO;
            BigDecimal base = null;
            BigDecimal act = null;
            BigDecimal expLift = null;
            BigDecimal actLift = null;
            int withActual = 0;
            for (Metric m : e.getValue()) {
                exp = exp.add(m.expected());
                if (m.baseline() != null) {
                    base = (base == null ? BigDecimal.ZERO : base).add(m.baseline());
                    expLift = (expLift == null ? BigDecimal.ZERO : expLift).add(m.expected().subtract(m.baseline()));
                }
                if (m.actual() != null) {
                    withActual++;
                    act = (act == null ? BigDecimal.ZERO : act).add(m.actual());
                    if (m.lift() != null) {
                        actLift = (actLift == null ? BigDecimal.ZERO : actLift).add(m.lift());
                    }
                }
            }
            out.add(new Totals(e.getKey(), exp, base, act, withActual, expLift, actLift));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------ writes

    /** DC-DEC-1/2: a new draft; expected figures from the scenario run, or entered by hand. */
    @Transactional
    public Detail create(Input in) {
        validate(in);
        owner(in.ownerId());
        DcActionService.Recommendation rec = null;
        if (in.recommendationId() != null) {
            rec = actions.get(in.recommendationId());
            if (rec.status().equals("registered")) {
                throw ApiException.conflict("A decision is already registered for this recommendation");
            }
        }
        List<MetricInput> metrics = in.scenarioRunId() != null ? fromRun(in.scenarioRunId()) : metrics(in.metrics());
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("title", in.title().trim());
        row.put("justification", in.justification());
        row.put("ownerId", in.ownerId() == null ? DcDb.user() : in.ownerId());
        row.put("scenarioRunId", in.scenarioRunId());
        row.put("recommendationId", in.recommendationId());
        row.put("implementationDate", in.implementationDate());
        row.put("reviewDate", in.reviewDate());
        row.put("createdBy", DcDb.user());
        String id = db.insert("DcDecision", row);
        writeMetrics(id, metrics);
        if (rec != null) {
            actions.registered(rec.id(), id);
        }
        audit.record("DcDecision", id, "create", Map.of("metrics", metrics.size(), "fromRun", in.scenarioRunId() !=
                null));
        return get(id);
    }

    /** DC-DEC-2: a draft can be edited; the figures are replaced when given. */
    @Transactional
    public Detail update(String id, Input in) {
        Map<String, Object> r = row(id);
        need(r, "draft");
        validate(in);
        owner(in.ownerId());
        db.update("UPDATE \"DcDecision\" SET title = ?, justification = ?, \"ownerId\" = coalesce(?, \"ownerId\"),"
                + " \"implementationDate\" = ?, \"reviewDate\" = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE"
                + " \"organizationId\" = ? AND id = ?", in.title().trim(), in.justification(), in.ownerId(), in
                        .implementationDate(), in.reviewDate(), DcDb.org(), id);
        if (in.scenarioRunId() != null || in.metrics() != null) {
            List<MetricInput> m = in.scenarioRunId() != null ? fromRun(in.scenarioRunId()) : metrics(in.metrics());
            db.update("DELETE FROM \"DcDecisionMetric\" WHERE \"organizationId\" = ? AND \"decisionId\" = ?",
                    DcDb.org(), id);
            writeMetrics(id, m);
            db.update("UPDATE \"DcDecision\" SET \"scenarioRunId\" = ? WHERE \"organizationId\" = ? AND id = ?", in
                    .scenarioRunId(), DcDb.org(), id);
        }
        audit.record("DcDecision", id, "update", Map.of());
        return get(id);
    }

    @Transactional
    public Detail submit(String id) {
        Map<String, Object> r = row(id);
        need(r, "draft");
        if (db.count("SELECT count(*) FROM \"DcDecisionMetric\" WHERE \"organizationId\" = ? AND \"decisionId\" = ?",
                DcDb.org(), id) == 0) {
            throw ApiException.badRequest("Add the expected figures before submitting");
        }
        move(id, "submitted", "\"submittedAt\" = CURRENT_TIMESTAMP, \"submittedBy\" = ?", DcDb.user());
        Map<String, Object> gate = approvals.checkOrRequestApproval(APPROVAL_ENTITY, id, approvalSnapshot(id, r));
        if (gate != null && Boolean.TRUE.equals(gate.get("needsApproval"))) {
            db.update("UPDATE \"DcDecision\" SET \"approvalRequestId\" = ? WHERE \"organizationId\" = ? AND id = ?",
                    gate.get("requestId"), DcDb.org(), id);
        }
        return get(id);
    }

    /** DC-DEC-3: what the approver sees in the inbox; {@code amount} = expected net profit over the months. */
    private Map<String, Object> approvalSnapshot(String id, Map<String, Object> r) {
        BigDecimal amount = BigDecimal.ZERO;
        for (Map<String, Object> m : db.rows("SELECT expected FROM \"DcDecisionMetric\" WHERE \"organizationId\" = ?"
                + " AND \"decisionId\" = ? AND metric = 'net_profit'", DcDb.org(), id)) {
            amount = amount.add((BigDecimal) m.get("expected"));
        }
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("amount", amount.abs().doubleValue());
        snap.put("title", r.get("title"));
        snap.put("reviewDate", r.get("reviewDate") == null ? null : String.valueOf(r.get("reviewDate")));
        snap.put("createdBy", DcDb.user());
        return snap;
    }

    /** True when the decision's approval request is still waiting in the inbox. */
    private boolean pending(String decisionId, String requestId) {
        if (requestId == null) {
            return false;
        }
        Map<String, Object> req = approvals.latestRequest(APPROVAL_ENTITY, decisionId);
        return req != null && requestId.equals(req.get("id")) && "pending".equals(statusOf(req.get("status")));
    }

    static String statusOf(Object s) {
        return s instanceof DbEnum e ? e.value() : s == null ? null : String.valueOf(s).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * DC-DEC-3: applies the approvals inbox's final answer (from {@code approval.decided}); idempotent — a decision no
     * longer submitted, or asked under another request, is left alone.
     */
    @Transactional
    public void applyApproval(String id, String requestId, boolean approved, String decider, String comment) {
        Map<String, Object> r = db.row("SELECT * FROM \"DcDecision\" WHERE \"organizationId\" = ? AND id = ? FOR"
                + " UPDATE", DcDb.org(), id);
        if (r == null || !"submitted".equals(r.get("status")) || !requestId.equals(r.get("approvalRequestId"))) {
            return;
        }
        if (approved) {
            freezeBaseline(id, (String) r.get("scenarioRunId"));
        }
        move(id, approved ? "approved" : "rejected", "\"decidedAt\" = CURRENT_TIMESTAMP, \"decidedBy\" = ?,"
                + " \"decisionNote\" = ?", decider, comment);
    }

    /**
     * DC-DEC-3/4: approve or reject. The person who submitted cannot decide; on approval the forecast without the
     * decision is frozen per metric and month.
     */
    @Transactional
    public Detail decide(String id, boolean approve, String note) {
        Map<String, Object> r = row(id);
        need(r, "submitted");
        String requestId = (String) r.get("approvalRequestId");
        if (approve && pending(id, requestId)) {
            throw ApiException.conflict("This decision is waiting in the approvals inbox; it is approved there");
        }
        if (!approve && requestId != null) {
            approvals.withdraw(requestId, "decision rejected");
        }
        if (DcDb.user() != null && DcDb.user().equals(r.get("submittedBy"))) {
            throw ApiException.forbidden("The person who submitted a decision cannot approve or reject it");
        }
        if (!approve && (note == null || note.isBlank())) {
            throw ApiException.badRequest("Say why the decision is rejected");
        }
        if (approve) {
            freezeBaseline(id, (String) r.get("scenarioRunId"));
        }
        move(id, approve ? "approved" : "rejected", "\"decidedAt\" = CURRENT_TIMESTAMP, \"decidedBy\" = ?,"
                + " \"decisionNote\" = ?", DcDb.user(), note);
        return get(id);
    }

    @Transactional
    public Detail implement(String id, LocalDate date) {
        Map<String, Object> r = row(id);
        need(r, "approved");
        move(id, "implemented", "\"implementedAt\" = CURRENT_TIMESTAMP, \"implementedBy\" = ?, \"implementationDate\" ="
                + " coalesce(?, \"implementationDate\", CURRENT_DATE)", DcDb.user(), date);
        return get(id);
    }

    /** DC-DEC-5: review — actuals of the completed months are frozen with the outcome and lessons. */
    @Transactional
    public Detail review(String id, String outcome, String lessons) {
        Map<String, Object> r = row(id);
        need(r, "implemented");
        if (outcome == null || outcome.isBlank()) {
            throw ApiException.badRequest("Describe the outcome");
        }
        Map<String, Map<String, BigDecimal>> act = actuals(today());
        int frozen = 0;
        for (Map<String, Object> m : db.rows("SELECT id, metric, month FROM \"DcDecisionMetric\" WHERE"
                + " \"organizationId\" = ? AND \"decisionId\" = ?", DcDb.org(), id)) {
            BigDecimal a = act.getOrDefault((String) m.get("metric"), Map.of()).get((String) m.get("month"));
            if (a != null) {
                frozen += db.update("UPDATE \"DcDecisionMetric\" SET actual = ?, \"actualAt\" = CURRENT_TIMESTAMP"
                        + " WHERE \"organizationId\" = ? AND id = ?", a, DcDb.org(), m.get("id"));
            }
        }
        move(id, "reviewed", "\"reviewedAt\" = CURRENT_TIMESTAMP, \"reviewedBy\" = ?, outcome = ?, lessons = ?",
                DcDb.user(), outcome, lessons);
        audit.record("DcDecision", id, "freeze_actuals", Map.of("months", frozen));
        return get(id);
    }

    @Transactional
    public Detail cancel(String id, String note) {
        Map<String, Object> r = row(id);
        String status = (String) r.get("status");
        if (!List.of("draft", "submitted").contains(status)) {
            throw ApiException.conflict("Only a draft or submitted decision can be cancelled");
        }
        if (r.get("approvalRequestId") != null) {
            approvals.withdraw((String) r.get("approvalRequestId"), "decision cancelled");
        }
        move(id, "cancelled", "\"decisionNote\" = coalesce(?, \"decisionNote\")", note);
        return get(id);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private void move(String id, String to, String set, Object... params) {
        Map<String, Object> r = row(id);
        List<Object> p = new ArrayList<>(List.of(to));
        p.addAll(java.util.Arrays.asList(params));
        p.add(DcDb.org());
        p.add(id);
        p.add(r.get("status"));
        int n = db.update("UPDATE \"DcDecision\" SET status = ?, " + set + ", \"updatedAt\" = CURRENT_TIMESTAMP WHERE"
                + " \"organizationId\" = ? AND id = ? AND status = ?", p.toArray());
        if (n == 0) {
            throw ApiException.conflict("The decision was changed by someone else: reload it");
        }
        audit.record("DcDecision", id, to, Map.of("from", r.get("status")));
    }

    private static void need(Map<String, Object> r, String status) {
        if (!status.equals(r.get("status"))) {
            throw ApiException.conflict("The decision is " + r.get("status") + ", not " + status);
        }
    }

    private Map<String, Object> row(String id) {
        return row(id, true);
    }

    private Map<String, Object> row(String id, boolean lock) {
        Map<String, Object> r = db.row("SELECT * FROM \"DcDecision\" WHERE \"organizationId\" = ? AND id = ?" + (lock
                ? " FOR UPDATE" : ""), DcDb.org(), id);
        if (r == null) {
            throw ApiException.notFound("Decision not found");
        }
        return r;
    }

    /** The owner is an active user of this company. */
    private void owner(String ownerId) {
        if (ownerId != null && db.count("SELECT count(*) FROM \"User\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL AND \"isActive\"", ownerId, DcDb.org()) == 0) {
            throw ApiException.badRequest("ownerId must be an active user of this company");
        }
    }

    private static void validate(Input in) {
        if (in.title() == null || in.title().isBlank() || in.title().length() > 200) {
            throw ApiException.badRequest("title is required (at most 200 characters)");
        }
        if (in.justification() != null && in.justification().length() > 4000) {
            throw ApiException.badRequest("justification is at most 4000 characters");
        }
        if (in.implementationDate() != null && in.reviewDate() != null && in.reviewDate().isBefore(in
                .implementationDate())) {
            throw ApiException.badRequest("The review date must not be before the implementation date");
        }
        if (in.scenarioRunId() != null && in.metrics() != null && !in.metrics().isEmpty()) {
            throw ApiException.badRequest("Give either a scenario run or expected figures, not both");
        }
    }

    private static List<MetricInput> metrics(List<MetricInput> in) {
        if (in == null) {
            return List.of();
        }
        if (in.size() > MAX_METRIC_ROWS) {
            throw ApiException.badRequest("At most " + MAX_METRIC_ROWS + " expected figures");
        }
        List<String> seen = new ArrayList<>();
        for (MetricInput m : in) {
            if (m.metric() == null || !METRICS.contains(m.metric())) {
                throw ApiException.badRequest("metric must be one of " + String.join(", ", METRICS));
            }
            if (m.month() == null || !m.month().matches("\\d{4}-(0[1-9]|1[0-2])")) {
                throw ApiException.badRequest("month must be YYYY-MM");
            }
            if (m.expected() == null) {
                throw ApiException.badRequest("expected is required");
            }
            String k = m.metric() + "|" + m.month();
            if (seen.contains(k)) {
                throw ApiException.badRequest("Each metric may appear once per month");
            }
            seen.add(k);
        }
        return in;
    }

    /** DC-DEC-2: expected figures per month from a stored business scenario run (its scenario side). */
    private List<MetricInput> fromRun(String runId) {
        Map<String, Object> r = db.row("SELECT r.result::text AS result, s.kind FROM \"DcScenarioRun\" r JOIN"
                + " \"DcScenario\" s ON s.id = r.\"scenarioId\" WHERE r.\"organizationId\" = ? AND r.id = ?",
                DcDb.org(), runId);
        if (r == null) {
            throw ApiException.notFound("Scenario run not found");
        }
        if (!"business".equals(r.get("kind"))) {
            throw ApiException.badRequest("Only a business scenario run gives expected figures per month");
        }
        ScenarioEngine.Result res = DcHash.read((String) r.get("result"), ScenarioEngine.Result.class);
        List<MetricInput> out = new ArrayList<>();
        for (ScenarioEngine.MonthRow m : res.months()) {
            for (String metric : METRICS) {
                out.add(new MetricInput(metric, m.month(), pick(m.scenario(), metric)));
            }
        }
        return out;
    }

    private void writeMetrics(String id, List<MetricInput> metrics) {
        for (MetricInput m : metrics) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("decisionId", id);
            row.put("metric", m.metric());
            row.put("month", m.month());
            row.put("expected", m.expected().setScale(2, RoundingMode.HALF_UP));
            db.insert("DcDecisionMetric", row);
        }
    }

    /**
     * DC-DEC-4: the forecast without the decision. From the scenario run's baseline side when the decision came from
     * one; else from the latest usable stored forecast of the series (net revenue, gross profit, net profit).
     */
    private void freezeBaseline(String id, String runId) {
        Map<String, Map<String, BigDecimal>> base = new LinkedHashMap<>();
        Map<String, String> sources = new LinkedHashMap<>();
        if (runId != null) {
            Map<String, Object> r = db.row("SELECT result::text AS result FROM \"DcScenarioRun\" WHERE"
                    + " \"organizationId\" = ? AND id = ?", DcDb.org(), runId);
            if (r != null) {
                ScenarioEngine.Result res = DcHash.read((String) r.get("result"), ScenarioEngine.Result.class);
                for (ScenarioEngine.MonthRow m : res.months()) {
                    for (String metric : METRICS) {
                        base.computeIfAbsent(metric, k -> new LinkedHashMap<>()).put(m.month(), pick(m.baseline(),
                                metric));
                        sources.put(metric, "scenario_run:" + runId);
                    }
                }
            }
        }
        if (sources.isEmpty()) {
            Map<String, String> series = Map.of("net_revenue", "revenue", "gross_profit", "gross_profit", "net_profit",
                    "net_profit");
            for (Map.Entry<String, String> e : series.entrySet()) {
                Map<String, Object> run = db.row("SELECT id FROM \"DcForecastRun\" WHERE \"organizationId\" = ? AND"
                        + " \"seriesKey\" = ? AND reliability <> 'withheld' ORDER BY \"createdAt\" DESC, id DESC LIMIT 1",
                        DcDb.org(), e.getValue());
                if (run == null) {
                    continue;
                }
                for (Map<String, Object> p : db.rows("SELECT month, point FROM \"DcForecastPoint\" WHERE"
                        + " \"organizationId\" = ? AND \"runId\" = ?", DcDb.org(), run.get("id"))) {
                    base.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>()).put((String) p.get("month"),
                            (BigDecimal) p.get("point"));
                }
                sources.put(e.getKey(), "forecast:" + run.get("id"));
            }
        }
        for (Map<String, Object> m : db.rows("SELECT id, metric, month FROM \"DcDecisionMetric\" WHERE"
                + " \"organizationId\" = ? AND \"decisionId\" = ?", DcDb.org(), id)) {
            String metric = (String) m.get("metric");
            BigDecimal v = base.getOrDefault(metric, Map.of()).get((String) m.get("month"));
            if (v != null) {
                db.update("UPDATE \"DcDecisionMetric\" SET baseline = ?, \"baselineSource\" = ? WHERE"
                        + " \"organizationId\" = ? AND id = ?", v.setScale(2, RoundingMode.HALF_UP), sources.get(metric),
                        DcDb.org(), m.get("id"));
            }
        }
    }

    /** Actuals per metric and complete month from the books (the company's whole ledger, all branches). */
    private Map<String, Map<String, BigDecimal>> actuals(LocalDate today) {
        BusinessState s = baselines.build(today, Math.max(24, settings.get().historyMonths()), List.of());
        String current = YearMonth.from(today).toString();
        Map<String, Map<String, BigDecimal>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Pnl> e : s.pnl().entrySet()) {
            if (e.getKey().compareTo(current) >= 0) {
                continue;
            }
            for (String metric : METRICS) {
                out.computeIfAbsent(metric, k -> new LinkedHashMap<>()).put(e.getKey(), pick(e.getValue(), metric)
                        .setScale(2, RoundingMode.HALF_UP));
            }
        }
        return out;
    }

    static BigDecimal pick(Pnl p, String metric) {
        return switch (metric) {
            case "net_revenue" -> p.netRevenue();
            case "gross_profit" -> p.grossProfit();
            case "operating_expense" -> p.operatingExpense();
            default -> p.netProfit();
        };
    }

    private LocalDate today() {
        return baselines.today();
    }

    private Summary summary(Map<String, Object> r, LocalDate today) {
        LocalDate review = date(r.get("reviewDate"));
        return new Summary((String) r.get("id"), (String) r.get("title"), (String) r.get("status"), (String) r.get(
                "ownerId"), (String) r.get("scenarioRunId"), (String) r.get("recommendationId"), date(r.get(
                        "implementationDate")), review, "implemented".equals(r.get("status")) && review != null
                                && !review.isAfter(today), instant(r.get("createdAt")), (String) r.get("createdBy"),
                instant(r.get("updatedAt")));
    }

    /** What the caller may do next (the web shows these buttons only). */
    private static List<String> allowed(Map<String, Object> r, boolean pending) {
        boolean simulate = TenantContext.has(Permissions.DECISION__SIMULATE);
        boolean approve = TenantContext.has(Permissions.DECISION__APPROVE);
        String me = DcDb.user();
        List<String> out = new ArrayList<>();
        switch ((String) r.get("status")) {
            case "draft" -> {
                if (simulate) {
                    out.addAll(List.of("update", "submit", "cancel"));
                }
            }
            case "submitted" -> {
                if (approve && !pending && (me == null || !me.equals(r.get("submittedBy")))) {
                    out.addAll(List.of("approve", "reject"));
                }
                if (simulate) {
                    out.add("cancel");
                }
            }
            case "approved" -> {
                if (approve) {
                    out.add("implement");
                }
            }
            case "implemented" -> {
                if (approve) {
                    out.add("review");
                }
            }
            default -> {}
        }
        return out;
    }

    static LocalDate date(Object v) {
        return v == null ? null : v instanceof java.sql.Date d ? d.toLocalDate() : (LocalDate) v;
    }

    static Instant instant(Object v) {
        return DcActionService.instant(v);
    }
}
