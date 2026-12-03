package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.lossprevention.application.LpCommands.CaseQuery;
import com.inventoryerp.lossprevention.application.LpCommands.CloseInput;
import com.inventoryerp.lossprevention.application.LpCommands.LossInput;
import com.inventoryerp.lossprevention.application.LpEngine.Finding;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cases (ADR-S077 §6): one per finding, reviewed by a person and closed with a factual outcome. A case never records
 * misconduct, the person it is about never sees it, and its timeline is append-only.
 */
@Service
public class LpCaseService {

    public static final List<String> OUTCOMES = List.of("explained", "confirmed_variance", "false_alarm",
            "inconclusive");
    public static final List<String> CAUSE_CODES = List.of("spillage", "breakage", "complimentary", "staff_drink",
            "unrecorded_sale", "bottle_transfer", "measurement_error", "unexplained", "remake", "waste", "late_sync",
            "training");

    private static final String USER_NAME = "nullif(trim(coalesce(%1$s.\"firstName\", '') || ' ' ||"
            + " coalesce(%1$s.\"lastName\", '')), '')";
    private static final String SELECT = "SELECT c.*, coalesce(" + USER_NAME.formatted("su") + ", su.email) AS"
            + " \"subjectName\", coalesce(" + USER_NAME.formatted("au") + ", au.email) AS \"assigneeName\" FROM"
            + " \"LpCase\" c LEFT JOIN \"User\" su ON su.id = c.\"subjectUserId\" LEFT JOIN \"User\" au ON au.id ="
            + " c.\"assigneeId\"";

    /** A finding as the run stored it. */
    public record StoredFinding(String discrepancyId, String fingerprint, String engine, String branchId,
            LocalDate businessDate, String severity, Finding finding) {}

    private final JdbcClient jdbc;
    private final LpScope scope;
    private final AuditService audit;
    private final EventBus events;
    private final LpSettingsService settings;

    public LpCaseService(JdbcClient jdbc, LpScope scope, AuditService audit, EventBus events,
            LpSettingsService settings) {
        this.jdbc = jdbc;
        this.scope = scope;
        this.audit = audit;
        this.events = events;
        this.settings = settings;
    }

    private void timeline(String caseId, String kind, String actorId, String note, Map<String, Object> data) {
        jdbc.sql("INSERT INTO \"LpCaseEvent\" (id, \"organizationId\", \"caseId\", kind, \"actorId\", note, data)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)")
                .params(java.util.Arrays.asList(UUID.randomUUID().toString(), LpScope.org(), caseId, kind, actorId,
                        note, scope.json(data == null ? Map.of() : data)))
                .update();
    }

    // ------------------------------------------------------------------ written by reconciliation

    /**
     * Brings cases into line with a run. A new finding opens a case. A finding that is still there updates its open
     * case. A finding that is gone is noted on its case, and closes it as a false alarm when nobody had started on it.
     * A case a person closed is never changed here.
     */
    @Transactional
    public void sync(String runId, List<StoredFinding> findings, Collection<String> withdrawn) {
        String org = LpScope.org();
        for (StoredFinding f : findings) {
            Map<String, Object> existing = SqlRows.one(jdbc.sql("SELECT * FROM \"LpCase\" WHERE \"organizationId\" = ?"
                    + " AND fingerprint = ?").params(org, f.fingerprint()));
            if (existing == null) {
                open(runId, f);
                continue;
            }
            String id = (String) existing.get("id");
            if ("closed".equals(existing.get("state"))) {
                if (existing.get("closedBy") != null) {
                    continue;
                }
                jdbc.sql("UPDATE \"LpCase\" SET state = 'open', outcome = NULL, \"causeCode\" = NULL, \"closedAt\" ="
                        + " NULL, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?").param(id).update();
                timeline(id, "reopened", null, "The variance was found again by a later reconciliation run.",
                        Obj.of("runId", runId));
            }
            Map<String, Object> before = existing.get("currentDiscrepancyId") == null ? null : SqlRows.one(jdbc.sql(
                    "SELECT expected, observed, delta FROM \"LpDiscrepancy\" WHERE id = ?")
                    .param(existing.get("currentDiscrepancyId")));
            Finding now = f.finding();
            if (before != null && !(same(before.get("expected"), now.expected())
                    && same(before.get("observed"), now.observed()) && same(before.get("delta"), now.delta()))) {
                timeline(id, "finding_changed", null, "A later reconciliation run changed the figures.",
                        Obj.of("runId", runId, "before", before, "after", Obj.of("expected", now.expected(),
                                "observed", now.observed(), "delta", now.delta())));
            }
            jdbc.sql("UPDATE \"LpCase\" SET \"currentDiscrepancyId\" = ?, \"exposureAmount\" = ?, \"exposureMethod\" ="
                    + " ?, severity = ?, title = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                    .params(java.util.Arrays.asList(f.discrepancyId(), now.exposureAmount(), now.exposureMethod(),
                            f.severity(), now.title(), id))
                    .update();
        }
        for (String fingerprint : withdrawn) {
            Map<String, Object> c = SqlRows.one(jdbc.sql("SELECT id, state FROM \"LpCase\" WHERE \"organizationId\" = ?"
                    + " AND fingerprint = ? AND state <> 'closed'").params(org, fingerprint));
            if (c == null) {
                continue;
            }
            String id = (String) c.get("id");
            timeline(id, "finding_withdrawn", null, "A later reconciliation run no longer finds this variance.",
                    Obj.of("runId", runId));
            if ("open".equals(c.get("state"))) {
                jdbc.sql("UPDATE \"LpCase\" SET state = 'closed', outcome = 'false_alarm', \"closedAt\" ="
                        + " CURRENT_TIMESTAMP, \"closedBy\" = NULL, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                        .param(id).update();
                timeline(id, "closed", null, "Closed automatically: nobody had started the review and the variance"
                        + " is no longer found.", Obj.of("outcome", "false_alarm", "runId", runId));
            }
        }
    }

    private static boolean same(Object stored, BigDecimal now) {
        BigDecimal a = LpNumbers.decimal(stored);
        if (a == null || now == null) {
            return a == null && now == null;
        }
        return a.compareTo(now) == 0;
    }

    private void open(String runId, StoredFinding f) {
        String org = LpScope.org();
        Finding finding = f.finding();
        // One number sequence per organization; the lock holds until this transaction ends.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))").param("lp-case:" + org).query(Object.class).optional();
        int seq = jdbc.sql("SELECT coalesce(max(\"caseSeq\"), 0) + 1 FROM \"LpCase\" WHERE \"organizationId\" = ?")
                .param(org).query(Integer.class).single();
        String number = "LP-" + String.format("%06d", seq);
        String subjectUser = null;
        if ("actor".equals(finding.subjectType()) && finding.subjectId() != null) {
            subjectUser = jdbc.sql("SELECT id FROM \"User\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(finding.subjectId(), org).query(String.class).optional().orElse(null);
        }
        String id = UUID.randomUUID().toString();
        java.time.Instant due = dueAt(f.branchId(), f.severity(), java.time.Instant.now());
        jdbc.sql("INSERT INTO \"LpCase\" (id, \"organizationId\", \"caseSeq\", \"caseNumber\", fingerprint, engine,"
                + " \"ruleCode\", \"branchId\", \"businessDate\", title, severity, \"subjectType\", \"subjectId\","
                + " \"subjectUserId\", \"currentDiscrepancyId\", \"exposureAmount\", \"exposureMethod\", \"dueAt\")"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(java.util.Arrays.asList(id, org, seq, number, f.fingerprint(), f.engine(), finding.ruleCode(),
                        f.branchId(), java.sql.Date.valueOf(f.businessDate()), finding.title(), f.severity(),
                        finding.subjectType(), finding.subjectId(), subjectUser, f.discrepancyId(),
                        finding.exposureAmount(), finding.exposureMethod(), due == null ? null : SqlRows.ts(due)))
                .update();
        timeline(id, "opened", null, null, Obj.of("runId", runId, "discrepancyId", f.discrepancyId()));
        events.publishOnCommit(DomainEvents.LP_CASE_OPENED, Obj.of("organizationId", org, "caseId", id,
                "caseNumber", number, "ruleCode", finding.ruleCode(), "severity", f.severity(), "branchId",
                f.branchId().isEmpty() ? null : f.branchId(), "title", finding.title()));
    }

    /** Opened + the SLA hours of the severity (branch setting over organization over default); null when 0. */
    java.time.Instant dueAt(String branchId, String severity, java.time.Instant openedAt) {
        Map<String, Integer> s = settings.effective(branchId == null || branchId.isEmpty() ? null : branchId);
        String key = switch (severity == null ? "" : severity) {
            case "critical" -> LpSettingsService.SLA_CRITICAL_HOURS;
            case "warning" -> LpSettingsService.SLA_WARNING_HOURS;
            default -> LpSettingsService.SLA_INFO_HOURS;
        };
        int hours = s.getOrDefault(key, 0);
        return hours <= 0 ? null : openedAt.plus(java.time.Duration.ofHours(hours));
    }

    // ------------------------------------------------------------------ reads

    private static LocalDate day(String v, String field) {
        LocalDate d = v.length() == 10 ? LpEventValidator.date(v) : null;
        if (d == null) {
            throw ApiException.badRequest(field + " must be an ISO date (YYYY-MM-DD)");
        }
        return d;
    }

    /** Latest first. Cases about the caller are left out, as are branches outside their data scope. */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(CaseQuery q) {
        int page = q.page() == null ? 1 : Math.max(1, q.page());
        int size = q.pageSize() == null ? 50 : Math.min(200, Math.max(1, q.pageSize()));
        List<Object> params = new ArrayList<>();
        scope.assertBranch(q.branchId());
        StringBuilder w = new StringBuilder(scope.caseWhere("c", params));
        String[][] equals = {{"state", q.state()}, {"outcome", q.outcome()}, {"engine", q.engine()},
            {"ruleCode", q.ruleCode()}, {"branchId", q.branchId()}, {"subjectId", q.subjectId()},
            {"assigneeId", q.assigneeId()}, {"severity", q.severity()}};
        for (String[] f : equals) {
            if (LpScope.has(f[1])) {
                w.append(" AND c.\"").append(f[0]).append("\" = ?");
                params.add(f[1]);
            }
        }
        if (q.acknowledged() != null) {
            w.append(q.acknowledged() ? " AND c.\"acknowledgedAt\" IS NOT NULL" : " AND c.\"acknowledgedAt\" IS NULL");
        }
        if (Boolean.TRUE.equals(q.overdue())) {
            w.append(" AND c.state <> 'closed' AND c.\"acknowledgedAt\" IS NULL AND c.\"dueAt\" < CURRENT_TIMESTAMP");
        }
        if (LpScope.has(q.q())) {
            String like = "%" + q.q().trim().toLowerCase(java.util.Locale.ROOT).replace("\\", "\\\\")
                    .replace("%", "\\%").replace("_", "\\_") + "%";
            w.append(" AND (lower(c.\"caseNumber\") LIKE ? OR lower(c.title) LIKE ? OR lower(c.\"ruleCode\") LIKE ?)");
            params.add(like);
            params.add(like);
            params.add(like);
        }
        if (LpScope.has(q.from())) {
            w.append(" AND c.\"businessDate\" >= ?");
            params.add(java.sql.Date.valueOf(day(q.from(), "from")));
        }
        if (LpScope.has(q.to())) {
            w.append(" AND c.\"businessDate\" <= ?");
            params.add(java.sql.Date.valueOf(day(q.to(), "to")));
        }
        long total = jdbc.sql("SELECT count(*) FROM \"LpCase\" c" + w).params(params).query(Long.class).single();
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((page - 1) * size);
        return PageResult.of(SqlRows.list(jdbc.sql(SELECT + w + " ORDER BY c.\"openedAt\" DESC, c.\"caseSeq\" DESC"
                + " LIMIT ? OFFSET ?").params(pageParams)), page, size, total);
    }

    /** The case when the caller may see it; otherwise 404, so its existence is not disclosed. */
    private Map<String, Object> load(String id) {
        List<Object> params = new ArrayList<>();
        String w = scope.caseWhere("c", params) + " AND c.id = ?";
        params.add(id);
        Map<String, Object> row = SqlRows.one(jdbc.sql(SELECT + w).params(params));
        if (row == null) {
            throw ApiException.notFound("Case not found");
        }
        return row;
    }

    /** The case with its findings, the ledger events behind the current one, and its timeline. Records the view. */
    @Transactional
    public Map<String, Object> get(String id) {
        Map<String, Object> c = load(id);
        timeline(id, "viewed", TenantContext.userId(), null, null);
        List<Map<String, Object>> findings = SqlRows.list(jdbc.sql("SELECT * FROM \"LpDiscrepancy\" WHERE"
                + " \"organizationId\" = ? AND fingerprint = ? ORDER BY \"createdAt\" DESC, id LIMIT 50")
                .params(LpScope.org(), c.get("fingerprint")));
        List<Map<String, Object>> ledger = List.of();
        if (c.get("currentDiscrepancyId") != null) {
            ledger = SqlRows.list(jdbc.sql("SELECT e.* FROM \"LpEvent\" e WHERE e.\"organizationId\" = ? AND e.id ="
                    + " ANY(SELECT unnest(d.\"evidenceEventIds\") FROM \"LpDiscrepancy\" d WHERE d.id = ?)"
                    + " ORDER BY e.\"occurredAt\", e.seq LIMIT 200")
                    .params(LpScope.org(), c.get("currentDiscrepancyId")));
        }
        List<Map<String, Object>> timeline = SqlRows.list(jdbc.sql("SELECT t.*, coalesce(" + USER_NAME.formatted("u")
                + ", u.email) AS \"actorName\" FROM \"LpCaseEvent\" t LEFT JOIN \"User\" u ON u.id = t.\"actorId\""
                + " WHERE t.\"caseId\" = ? ORDER BY t.\"createdAt\", t.id").param(id));
        Map<String, Object> out = new java.util.LinkedHashMap<>(c);
        out.put("findings", findings);
        out.put("events", ledger);
        out.put("timeline", timeline);
        return out;
    }

    // ------------------------------------------------------------------ review

    private Map<String, Object> open(String id) {
        Map<String, Object> c = load(id);
        if ("closed".equals(c.get("state"))) {
            throw ApiException.badRequest("A closed case cannot be changed; reopen it first");
        }
        return c;
    }

    @Transactional
    public Map<String, Object> assign(String id, String assigneeId) {
        Map<String, Object> c = open(id);
        String assignee = LpScope.has(assigneeId) ? assigneeId : null;
        if (assignee != null) {
            if (jdbc.sql("SELECT count(*) FROM \"User\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS"
                    + " NULL").params(assignee, LpScope.org()).query(Long.class).single() == 0) {
                throw ApiException.badRequest("Assignee not found");
            }
            if (assignee.equals(c.get("subjectUserId"))) {
                throw ApiException.badRequest("The subject of a case cannot be assigned to it");
            }
            if (jdbc.sql("SELECT count(*) FROM \"User\" u JOIN \"_UserRoles\" ur ON ur.\"B\" = u.id JOIN \"Role\" r ON"
                    + " r.id = ur.\"A\" WHERE u.id = ? AND u.\"isActive\" AND 'lp:investigate' = ANY(r.permissions)")
                    .param(assignee).query(Long.class).single() == 0) {
                throw ApiException.badRequest("The assignee must hold the lp:investigate permission");
            }
            String branch = (String) c.get("branchId");
            if (branch != null && !branch.isEmpty()) {
                List<String> scoped = jdbc.sql("SELECT DISTINCT coalesce(s.\"branchId\", l.\"branchId\") FROM"
                        + " \"UserDataScope\" s LEFT JOIN \"InventoryLocation\" l ON l.id = s.\"locationId\" WHERE"
                        + " s.\"organizationId\" = ? AND s.\"userId\" = ?").params(LpScope.org(), assignee)
                        .query(String.class).list();
                boolean restricted = jdbc.sql("SELECT count(*) FROM \"UserDataScope\" WHERE \"organizationId\" = ? AND"
                        + " \"userId\" = ?").params(LpScope.org(), assignee).query(Long.class).single() > 0;
                if (restricted && !scoped.contains(branch)) {
                    throw ApiException.badRequest("The case's branch is outside the assignee's data scope");
                }
            }
        }
        jdbc.sql("UPDATE \"LpCase\" SET \"assigneeId\" = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                .params(java.util.Arrays.asList(assignee, id)).update();
        timeline(id, "assigned", TenantContext.userId(), null, Obj.of("assigneeId", assignee, "previous",
                c.get("assigneeId")));
        audit.recordInTx(AuditInput.of("LpCase", id, "assign", Obj.of("assigneeId", c.get("assigneeId")),
                Obj.of("assigneeId", assignee)));
        events.publishOnCommit(DomainEvents.LP_CASE_ASSIGNED, Obj.of("organizationId", LpScope.org(), "caseId", id,
                "caseNumber", c.get("caseNumber"), "assigneeId", assignee, "branchId", blankToNull(c.get("branchId")),
                "severity", c.get("severity"), "title", c.get("title")));
        return load(id);
    }

    private static Object blankToNull(Object v) {
        return v == null || v.toString().isEmpty() ? null : v;
    }

    /**
     * AI-2: someone has seen the case and owns its next step. Stops the SLA clock; a second acknowledgement is refused.
     * A closed case needs no acknowledgement.
     */
    @Transactional
    public Map<String, Object> acknowledge(String id) {
        Map<String, Object> c = open(id);
        if (c.get("acknowledgedAt") != null) {
            throw ApiException.badRequest("The case is already acknowledged");
        }
        String user = TenantContext.userId();
        jdbc.sql("UPDATE \"LpCase\" SET \"acknowledgedAt\" = CURRENT_TIMESTAMP, \"acknowledgedBy\" = ?, \"updatedAt\" ="
                + " CURRENT_TIMESTAMP WHERE id = ?").params(java.util.Arrays.asList(user, id)).update();
        timeline(id, "acknowledged", user, null, Obj.of("dueAt", c.get("dueAt") == null ? null
                : c.get("dueAt").toString(), "late", c.get("slaBreachedAt") != null));
        events.publishOnCommit(DomainEvents.LP_CASE_ACKNOWLEDGED, Obj.of("organizationId", LpScope.org(), "caseId", id,
                "caseNumber", c.get("caseNumber"), "userId", user));
        return load(id);
    }

    /**
     * AI-2: the loss the investigation confirmed and what was recovered. Allowed on a closed case too (recovery often
     * comes later). Recovered may not exceed the confirmed loss.
     */
    @Transactional
    public Map<String, Object> recordLoss(String id, LossInput dto) {
        Map<String, Object> c = load(id);
        writeLoss(id, c, dto.confirmedLoss(), dto.recoveredAmount(), dto.note());
        return load(id);
    }

    private void writeLoss(String id, Map<String, Object> c, BigDecimal confirmed, BigDecimal recovered, String note) {
        if (confirmed == null && recovered == null) {
            return;
        }
        BigDecimal newConfirmed = confirmed != null ? confirmed : LpNumbers.decimal(c.get("confirmedLoss"));
        BigDecimal newRecovered = recovered != null ? recovered : LpNumbers.decimal(c.get("recoveredAmount"));
        if (newRecovered != null && newRecovered.signum() > 0
                && (newConfirmed == null || newRecovered.compareTo(newConfirmed) > 0)) {
            throw ApiException.badRequest("recoveredAmount cannot exceed confirmedLoss");
        }
        String currency = jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(LpScope.org())
                .query(String.class).optional().orElse(null);
        jdbc.sql("UPDATE \"LpCase\" SET \"confirmedLoss\" = ?, \"recoveredAmount\" = ?, currency = ?, \"updatedAt\" ="
                + " CURRENT_TIMESTAMP WHERE id = ?").params(java.util.Arrays.asList(newConfirmed, newRecovered,
                        currency != null && currency.matches("[A-Z]{3}") ? currency : null, id)).update();
        timeline(id, "loss_recorded", TenantContext.userId(), note, Obj.of("confirmedLoss", newConfirmed,
                "recoveredAmount", newRecovered, "previousConfirmedLoss", c.get("confirmedLoss"),
                "previousRecoveredAmount", c.get("recoveredAmount"), "currency", currency));
        audit.recordInTx(AuditInput.of("LpCase", id, "update", Obj.of("confirmedLoss", c.get("confirmedLoss"),
                "recoveredAmount", c.get("recoveredAmount")), Obj.of("confirmedLoss", newConfirmed,
                "recoveredAmount", newRecovered)));
    }

    /**
     * AI-2: marks open cases nobody acknowledged by their due time, once each, and announces them. Runs per
     * organization from {@link LpCaseSlaJob}. Returns the number marked.
     */
    @Transactional
    public int markSlaBreaches() {
        List<Map<String, Object>> due = SqlRows.list(jdbc.sql("SELECT id, \"caseNumber\", \"branchId\", severity,"
                + " \"assigneeId\", title, \"dueAt\" FROM \"LpCase\" WHERE \"organizationId\" = ? AND state <> 'closed'"
                + " AND \"acknowledgedAt\" IS NULL AND \"slaBreachedAt\" IS NULL AND \"dueAt\" < CURRENT_TIMESTAMP"
                + " ORDER BY \"dueAt\" LIMIT 500 FOR UPDATE SKIP LOCKED").param(LpScope.org()));
        for (Map<String, Object> c : due) {
            String id = (String) c.get("id");
            jdbc.sql("UPDATE \"LpCase\" SET \"slaBreachedAt\" = CURRENT_TIMESTAMP, \"updatedAt\" = CURRENT_TIMESTAMP"
                    + " WHERE id = ?").param(id).update();
            timeline(id, "sla_breached", null, "Not acknowledged by its due time.", Obj.of("dueAt",
                    c.get("dueAt").toString()));
            events.publishOnCommit(DomainEvents.LP_CASE_SLA_BREACHED, Obj.of("organizationId", LpScope.org(),
                    "caseId", id, "caseNumber", c.get("caseNumber"), "branchId", blankToNull(c.get("branchId")),
                    "severity", c.get("severity"), "assigneeId", c.get("assigneeId"), "title", c.get("title")));
        }
        return due.size();
    }

    /** AI-2: the timeline records who was told about a case, and on which channels (never the message text). */
    @Transactional
    public void notified(String caseId, String event, List<String> userIds, List<String> channels, int written) {
        timeline(caseId, "notified", null, null, Obj.of("event", event, "recipients", userIds, "channels", channels,
                "written", written));
    }

    @Transactional
    public Map<String, Object> note(String id, String note) {
        load(id);
        timeline(id, "note", TenantContext.userId(), note, null);
        jdbc.sql("UPDATE \"LpCase\" SET \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?").param(id).update();
        return load(id);
    }

    @Transactional
    public Map<String, Object> startReview(String id) {
        Map<String, Object> c = open(id);
        if ("reviewing".equals(c.get("state"))) {
            throw ApiException.badRequest("Only an open or escalated case can go to review");
        }
        jdbc.sql("UPDATE \"LpCase\" SET state = 'reviewing', \"reviewStartedAt\" = coalesce(\"reviewStartedAt\","
                + " CURRENT_TIMESTAMP), \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?").param(id).update();
        timeline(id, "review_started", TenantContext.userId(), null, Obj.of("from", c.get("state")));
        return load(id);
    }

    @Transactional
    public Map<String, Object> escalate(String id, String reason) {
        Map<String, Object> c = open(id);
        if ("escalated".equals(c.get("state"))) {
            throw ApiException.badRequest("Only an open or reviewing case can be escalated");
        }
        jdbc.sql("UPDATE \"LpCase\" SET state = 'escalated', \"reviewStartedAt\" = coalesce(\"reviewStartedAt\","
                + " CURRENT_TIMESTAMP), \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?").param(id).update();
        timeline(id, "escalated", TenantContext.userId(), reason, Obj.of("from", c.get("state")));
        events.publishOnCommit(DomainEvents.LP_CASE_ESCALATED, Obj.of("organizationId", LpScope.org(), "caseId", id,
                "caseNumber", c.get("caseNumber"), "branchId", blankToNull(c.get("branchId")), "severity",
                c.get("severity"), "reason", reason, "title", c.get("title")));
        return load(id);
    }

    /** Closes with a factual outcome. {@code explained} needs the cause; no outcome states misconduct. */
    @Transactional
    public Map<String, Object> close(String id, CloseInput dto) {
        Map<String, Object> c = open(id);
        if (!OUTCOMES.contains(dto.outcome())) {
            throw ApiException.badRequest("outcome must be one of: " + String.join(", ", OUTCOMES));
        }
        String cause = LpScope.has(dto.causeCode()) ? dto.causeCode() : null;
        if ("explained".equals(dto.outcome()) && cause == null) {
            throw ApiException.badRequest("causeCode is required for an explained case");
        }
        if (cause != null && !CAUSE_CODES.contains(cause)) {
            throw ApiException.badRequest("causeCode must be one of: " + String.join(", ", CAUSE_CODES));
        }
        String user = TenantContext.userId();
        jdbc.sql("UPDATE \"LpCase\" SET state = 'closed', outcome = ?, \"causeCode\" = ?, \"closedAt\" ="
                + " CURRENT_TIMESTAMP, \"closedBy\" = ?, \"reviewStartedAt\" = coalesce(\"reviewStartedAt\","
                + " CURRENT_TIMESTAMP), \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                .params(java.util.Arrays.asList(dto.outcome(), cause, Objects.requireNonNullElse(user, "api-client"),
                        id))
                .update();
        timeline(id, "closed", user, dto.note(), Obj.of("outcome", dto.outcome(), "causeCode", cause, "from",
                c.get("state")));
        audit.recordInTx(AuditInput.of("LpCase", id, "update", Obj.of("state", c.get("state")), Obj.of("state",
                "closed", "outcome", dto.outcome(), "causeCode", cause)));
        writeLoss(id, c, dto.confirmedLoss(), dto.recoveredAmount(), null);
        events.publishOnCommit(DomainEvents.LP_CASE_CLOSED, Obj.of("organizationId", LpScope.org(), "caseId", id,
                "caseNumber", c.get("caseNumber"), "outcome", dto.outcome()));
        return load(id);
    }

    @Transactional
    public Map<String, Object> reopen(String id, String reason) {
        Map<String, Object> c = load(id);
        if (!"closed".equals(c.get("state"))) {
            throw ApiException.badRequest("Only a closed case can be reopened");
        }
        jdbc.sql("UPDATE \"LpCase\" SET state = 'reviewing', outcome = NULL, \"causeCode\" = NULL, \"closedAt\" = NULL,"
                + " \"closedBy\" = NULL, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?").param(id).update();
        timeline(id, "reopened", TenantContext.userId(), reason, Obj.of("outcome", c.get("outcome"), "causeCode",
                c.get("causeCode")));
        audit.recordInTx(AuditInput.of("LpCase", id, "reopen", Obj.of("state", "closed", "outcome",
                c.get("outcome")), Obj.of("state", "reviewing")));
        return load(id);
    }
}
