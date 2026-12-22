package com.inventoryerp.decision.application;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DC-ACT-1..6, the Action Board (ADR-S107): what to do today. Each nightly scoring run turns its insights and the
 * scorecard's weakest areas into recommendations, one row per source (rule + subject, or health area), so that a
 * dismissal or acceptance lasts across runs. A recommendation is advice: it changes nothing until someone simulates
 * it or registers a decision.
 */
@Service
public class DcActionService {

    public static final String VERSION = "action-1";
    public static final List<String> STATUSES = List.of("proposed", "accepted", "dismissed", "registered");

    /**
     * DC-ACT-2: what each insight rule recommends. {@code window} = months the insight's impact covers (0 = a one-off
     * figure, taken once); {@code horizon} = months the recommendation looks ahead.
     */
    record Rule(String action, int horizon, String confidence, int window) {}

    static final Map<String, Rule> RULES = Map.ofEntries(Map.entry("CASH_BELOW_MINIMUM", new Rule("protect_cash", 3,
            "high", 0)), Map.entry("STOCKOUT_RISK", new Rule("reorder_stock", 3, "high", 0)), Map.entry(
                    "CREDIT_LIMIT_BREACH", new Rule("review_credit", 3, "medium", 0)), Map.entry("BUDGET_OVERRUN",
                            new Rule("control_spend", 3, "medium", 0)), Map.entry("EXPENSE_SPIKE", new Rule(
                                    "investigate_expense", 3, "medium", 0)), Map.entry("DISCOUNT_SPIKE", new Rule(
                                            "tighten_discounts", 3, "medium", 0)), Map.entry("RETURNS_SPIKE",
                                                    new Rule("investigate_returns", 3, "medium", 0)), Map.entry(
                                                            "STOCK_LOSS_SPIKE", new Rule("reduce_stock_loss", 3,
                                                                    "medium", 0)), Map.entry("MANUAL_JOURNALS",
                                                                            new Rule("review_journals", 3, "low", 0)),
            Map.entry("SUPPLIER_PRICE_RISE", new Rule("renegotiate_supplier", 6, "low", 0)), Map.entry(
                    "STOCK_WRITE_OFFS", new Rule("reduce_stock_loss", 6, "medium", 3)), Map.entry("LOW_MARGIN_PRODUCT",
                            new Rule("reprice_product", 6, "medium", 3)), Map.entry("DISCOUNT_EXCESS_PRODUCT",
                                    new Rule("tighten_discounts", 6, "medium", 3)), Map.entry("LOSS_BRANCH", new Rule(
                                            "turn_around_branch", 12, "medium", 3)), Map.entry(
                                                    "UNPROFITABLE_CUSTOMER", new Rule("review_customer_terms", 6,
                                                            "low", 12)));

    static final Map<String, Integer> URGENCY = Map.of("critical", 100, "warning", 50, "info", 10);
    static final Map<String, BigDecimal> CONFIDENCE = Map.of("high", BigDecimal.ONE, "medium", new BigDecimal("0.7"),
            "low", new BigDecimal("0.4"));

    public record Recommendation(String id, String sourceKey, String source, String action, String audience,
            String subjectType, String subjectId, String subjectName, int horizonMonths, BigDecimal impact,
            String confidence, String urgency, BigDecimal rank, Map<String, Object> evidence, String status,
            boolean active, String note, String decisionId, Instant statusAt, Instant updatedAt) {}

    public record Board(DcJobs.Job lastJob, Map<String, Integer> counts, List<Recommendation> items) {}

    private final DcDb db;
    private final DcJobs jobs;
    private final DcAudit audit;

    DcActionService(DcDb db, DcJobs jobs, DcAudit audit) {
        this.db = db;
        this.jobs = jobs;
        this.audit = audit;
    }

    /** DC-ACT-3: expected impact over the horizon; null when the finding has no amount. */
    static BigDecimal impact(Rule r, DcInsightService.Insight i) {
        if (i.impact() == null) {
            return null;
        }
        BigDecimal amount = i.impact().abs();
        if (i.rule().equals("UNPROFITABLE_CUSTOMER") && "critical".equals(i.severity())) {
            return amount.setScale(2, RoundingMode.HALF_UP); // overdue balance, not a 12-month loss: once
        }
        if (r.window() == 0) {
            return amount.setScale(2, RoundingMode.HALF_UP);
        }
        return amount.multiply(BigDecimal.valueOf(r.horizon())).divide(BigDecimal.valueOf(r.window()), 2,
                RoundingMode.HALF_UP);
    }

    /** DC-ACT-4: rank = urgency points × confidence factor + 10 × log10(1 + impact). */
    static BigDecimal rank(String urgency, String confidence, BigDecimal impact) {
        double v = URGENCY.get(urgency) * CONFIDENCE.get(confidence).doubleValue() + 10 * Math.log10(1 + (impact == null
                ? 0 : impact.doubleValue()));
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP);
    }

    /** DC-ACT-1: refreshes the board from one scoring run; called inside that run's fenced write. */
    void refresh(String jobId, DcInsightService.Computed c, Map<String, Integer> weights) {
        List<String> seen = new ArrayList<>();
        for (DcInsightService.Insight i : c.insights()) {
            Rule r = RULES.get(i.rule());
            if (r == null) {
                continue;
            }
            String key = "insight:" + i.rule() + ":" + i.subjectId();
            if (seen.contains(key)) {
                continue;
            }
            seen.add(key);
            BigDecimal impact = impact(r, i);
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("rule", i.rule());
            ev.put("kind", i.kind());
            ev.put("period", i.period());
            ev.put("value", i.value());
            ev.put("expected", i.expected());
            ev.put("insightImpact", i.impact());
            ev.put("windowMonths", r.window());
            upsert(jobId, key, "insight", r.action(), i.audience(), i.subjectType(), i.subjectId(), i.subjectName(),
                    r.horizon(), impact, r.confidence(), i.severity(), ev);
        }
        HealthEngine.Overall o = HealthEngine.overall(c.areas(), weights);
        for (String area : o.weakest()) {
            HealthEngine.Area a = c.areas().stream().filter(x -> x.area().equals(area)).findFirst().orElse(null);
            if (a == null || a.score() == null || a.score().compareTo(BigDecimal.valueOf(60)) >= 0) {
                continue;
            }
            String key = "health:" + area;
            seen.add(key);
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("area", area);
            ev.put("score", a.score());
            ev.put("weakKpis", a.kpis().stream().filter(k -> k.score() != null && k.score().compareTo(BigDecimal
                    .valueOf(50)) < 0).map(HealthEngine.KpiScore::key).toList());
            upsert(jobId, key, "health", "improve_" + area, "view", "area", area, null, 12, null, "low", a.score()
                    .compareTo(BigDecimal.valueOf(30)) < 0 ? "warning" : "info", ev);
        }
        if (seen.isEmpty()) {
            db.update("UPDATE \"DcRecommendation\" SET active = false, \"updatedAt\" = CURRENT_TIMESTAMP WHERE"
                    + " \"organizationId\" = ? AND active", DcDb.org());
        } else {
            db.update("UPDATE \"DcRecommendation\" SET active = false, \"updatedAt\" = CURRENT_TIMESTAMP WHERE"
                    + " \"organizationId\" = ? AND active AND (\"lastJobId\" IS DISTINCT FROM ?)", DcDb.org(), jobId);
        }
    }

    private void upsert(String jobId, String key, String source, String action, String audience, String subjectType,
            String subjectId, String subjectName, int horizon, BigDecimal impact, String confidence, String urgency,
            Map<String, Object> ev) {
        BigDecimal rank = rank(urgency, confidence, impact);
        int n = db.update("UPDATE \"DcRecommendation\" SET action = ?, audience = ?, \"subjectType\" = ?, \"subjectId\""
                + " = ?, \"subjectName\" = ?, \"horizonMonths\" = ?, impact = ?, confidence = ?, urgency = ?, rank = ?,"
                + " evidence = ?, active = true, \"lastJobId\" = ?, \"formulaVersion\" = ?, \"updatedAt\" ="
                + " CURRENT_TIMESTAMP WHERE \"organizationId\" = ? AND \"sourceKey\" = ?", action, audience,
                subjectType, subjectId, subjectName, horizon, impact, confidence, urgency, rank, DcDb.jsonb(DcHash
                        .canonical(ev)), jobId, VERSION, DcDb.org(), key);
        if (n == 0) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sourceKey", key);
            row.put("source", source);
            row.put("action", action);
            row.put("audience", audience);
            row.put("subjectType", subjectType);
            row.put("subjectId", subjectId);
            row.put("subjectName", subjectName);
            row.put("horizonMonths", horizon);
            row.put("impact", impact);
            row.put("confidence", confidence);
            row.put("urgency", urgency);
            row.put("rank", rank);
            row.put("evidence", DcDb.jsonb(DcHash.canonical(ev)));
            row.put("lastJobId", jobId);
            row.put("formulaVersion", VERSION);
            db.insert("DcRecommendation", row);
        }
    }

    /** The audiences the caller may read (DC-INS-8 applies to recommendations too). */
    static List<String> audiences() {
        List<String> a = new ArrayList<>(List.of("view"));
        if (TenantContext.has(Permissions.DECISION__FINANCE)) {
            a.add("finance");
        }
        if (TenantContext.has(Permissions.DECISION__CUSTOMERS)) {
            a.add("customers");
        }
        return a;
    }

    /** DC-ACT-5: the board — active recommendations, best first; {@code status} filters (default: open ones). */
    @Transactional(readOnly = true)
    public Board board(String status, Integer horizon) {
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("status must be one of " + String.join(", ", STATUSES));
        }
        if (horizon != null && !List.of(3, 6, 12).contains(horizon)) {
            throw ApiException.badRequest("horizon must be 3, 6 or 12");
        }
        List<String> aud = audiences();
        StringBuilder sql = new StringBuilder("SELECT * , evidence::text AS ev FROM \"DcRecommendation\" WHERE"
                + " \"organizationId\" = ? AND active AND audience IN (");
        List<Object> params = new ArrayList<>(List.of(DcDb.org()));
        for (int k = 0; k < aud.size(); k++) {
            sql.append(k == 0 ? "?" : ", ?");
            params.add(aud.get(k));
        }
        sql.append(")");
        Map<String, Integer> counts = new LinkedHashMap<>();
        STATUSES.forEach(s -> counts.put(s, 0));
        List<Recommendation> items = new ArrayList<>();
        for (Map<String, Object> r : db.rows(sql + " ORDER BY rank DESC, \"sourceKey\"", params.toArray())) {
            Recommendation x = map(r);
            counts.merge(x.status(), 1, Integer::sum);
            boolean statusOk = status == null ? List.of("proposed", "accepted").contains(x.status())
                    : x.status().equals(status);
            if (statusOk && (horizon == null || x.horizonMonths() <= horizon)) {
                items.add(x);
            }
        }
        return new Board(jobs.latest(DcIntelligenceService.KIND), counts, items);
    }

    @Transactional(readOnly = true)
    public Recommendation get(String id) {
        Map<String, Object> r = db.row("SELECT *, evidence::text AS ev FROM \"DcRecommendation\" WHERE"
                + " \"organizationId\" = ? AND id = ?", DcDb.org(), id);
        if (r == null || !audiences().contains((String) r.get("audience"))) {
            throw ApiException.notFound("Recommendation not found");
        }
        return map(r);
    }

    /** DC-ACT-6: accept or dismiss (or reopen) a recommendation; a registered one is closed. */
    @Transactional
    public Recommendation setStatus(String id, String status, String note) {
        if (!List.of("proposed", "accepted", "dismissed").contains(status)) {
            throw ApiException.badRequest("status must be one of proposed, accepted, dismissed");
        }
        Recommendation cur = get(id);
        if (cur.status().equals("registered")) {
            throw ApiException.conflict("A decision is already registered for this recommendation");
        }
        if (status.equals("dismissed") && (note == null || note.isBlank())) {
            throw ApiException.badRequest("Say why the recommendation is dismissed");
        }
        db.update("UPDATE \"DcRecommendation\" SET status = ?, note = ?, \"statusAt\" = CURRENT_TIMESTAMP, \"statusBy\""
                + " = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE \"organizationId\" = ? AND id = ?", status, note,
                DcDb.user(), DcDb.org(), id);
        audit.record("DcRecommendation", id, "set_status", Map.of("from", cur.status(), "to", status));
        return get(id);
    }

    /** Called by the Decision Register when a decision is created from a recommendation. */
    void registered(String id, String decisionId) {
        db.update("UPDATE \"DcRecommendation\" SET status = 'registered', \"decisionId\" = ?, \"statusAt\" ="
                + " CURRENT_TIMESTAMP, \"statusBy\" = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE \"organizationId\" = ?"
                + " AND id = ?", decisionId, DcDb.user(), DcDb.org(), id);
    }

    @SuppressWarnings("unchecked")
    private static Recommendation map(Map<String, Object> r) {
        return new Recommendation((String) r.get("id"), (String) r.get("sourceKey"), (String) r.get("source"),
                (String) r.get("action"), (String) r.get("audience"), (String) r.get("subjectType"), (String) r.get(
                        "subjectId"), (String) r.get("subjectName"), ((Number) r.get("horizonMonths")).intValue(),
                r.get("impact") == null ? null : DcDb.dec(r.get("impact")), (String) r.get("confidence"), (String) r.get("urgency"), DcDb.dec(r.get(
                        "rank")), DcHash.read((String) r.get("ev"), Map.class), (String) r.get("status"),
                Boolean.TRUE.equals(r.get("active")), (String) r.get("note"), (String) r.get("decisionId"),
                instant(r.get("statusAt")), instant(r.get("updatedAt")));
    }

    static Instant instant(Object v) {
        return v == null ? null : v instanceof java.sql.Timestamp t ? t.toInstant() : (Instant) v;
    }
}
