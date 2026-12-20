package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.application.PerfScorecards.Filter;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The life of a scorecard (spec sections 9 and 10): draft, submitted, active and review, with target changes on the way.
 * Every command locks the scorecard, checks who asks and the version they saw (LIF-9), and writes one audit row. Only the
 * changes of state of LIF-1 exist.
 */
@Service
public class PerfScorecardService {

    /**
     * One line of the goal list.
     *
     * @param id an existing goal, null for a new one
     * @param scope people or company; null takes what the KPI can do, the owner's people first (KPI-8)
     * @param filters ids by {@link com.inventoryerp.performance.spi.KpiFilter#key()}
     */
    public record GoalInput(String id, String kpiId, String scope, Map<String, String> filters, String expectation,
            BigDecimal target, BigDecimal weight) {}

    private static final Logger log = LoggerFactory.getLogger(PerfScorecardService.class);
    private static final String CHANGED = "This scorecard was changed by someone else. Reload it and try again.";

    private final PerfDb db;
    private final PerfSetup setup;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfGoals goals;
    private final PerfFigures figures;
    private final PerfComparisons comparisons;
    private final ApprovalsService approvals;
    private final AuditService audit;
    private final TransactionTemplate tx;

    PerfScorecardService(PerfDb db, PerfSetup setup, PerfAccess access, PerfScorecards scorecards, PerfGoals goals,
            PerfFigures figures, PerfComparisons comparisons, ApprovalsService approvals, AuditService audit,
            PlatformTransactionManager txm) {
        this.db = db;
        this.setup = setup;
        this.access = access;
        this.scorecards = scorecards;
        this.goals = goals;
        this.figures = figures;
        this.comparisons = comparisons;
        this.approvals = approvals;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    // ---- reading ---------------------------------------------------------------------------------------------------

    public PageResult<Map<String, Object>> list(String periodType, LocalDate startDate, String level, String ownerId,
            String departmentId, String status, String search, int page, int pageSize) {
        setup.ensure();
        return scorecards.list(new Filter(periodType, startDate, level, ownerId, departmentId, status, search), page,
                pageSize);
    }

    /** One scorecard. A decision that was taken but not applied yet takes effect first. */
    public Map<String, Object> get(String id) {
        settle(id);
        return scorecards.detail(id);
    }

    /** The figures of each day, for the charts of one scorecard. */
    public Map<String, Object> progress(String id) {
        return tx.execute(s -> scorecards.progress(id));
    }

    public Map<String, Object> company(String periodType, LocalDate day) {
        setup.ensure();
        return scorecards.company(period(periodType, day));
    }

    public Map<String, Object> mine() {
        setup.ensure();
        return scorecards.mine();
    }

    /** The period of a type that contains a day, today without one; for the pickers of the screens. */
    public Map<String, Object> periodOf(String periodType, LocalDate day) {
        return PerfScorecards.period(period(periodType, day));
    }

    private PerfPeriod period(String periodType, LocalDate day) {
        PerfPeriod.Calendar calendar = tx.execute(s -> setup.calendar());
        return PerfPeriod.containing(PerfPeriod.Type.of(periodType == null ? "month" : periodType),
                day == null ? BusinessZone.today() : day, calendar);
    }

    // ---- draft -----------------------------------------------------------------------------------------------------

    /** New → Draft (PER-5). {@code day} is any day of the period. */
    public Map<String, Object> create(String level, String ownerId, String periodType, LocalDate day,
            String expectations, List<GoalInput> inputs) {
        setup.ensure();
        PerfPeriod period = period(periodType, day);
        String id;
        try {
            id = tx.execute(s -> {
                Viewer viewer = access.viewer();
                String owner = "company".equals(level) ? "company" : ownerId;
                assertOwner(level, owner);
                if (!viewer.manages(level, owner)) {
                    throw ApiException.forbidden(noManager(level));
                }
                String card = db.insert("PerfScorecard", Obj.of("level", level, "departmentId",
                        "department".equals(level) ? owner : null, "teamId", "team".equals(level) ? owner : null,
                        "employeeId", "employee".equals(level) ? owner : null, "periodType", period.type().value(),
                        "startDate", period.start(), "endDate", period.end(), "responsibleId", responsible(level, owner),
                        "expectations", PerfKpiService.blankToNull(expectations), "editorIds", List.of(PerfDb.user()),
                        "createdBy", PerfDb.user(), "updatedBy", PerfDb.user()));
                goals.replace(scorecards.find(card), inputs == null ? List.of() : inputs, viewer);
                audit(card, "create", null, Obj.of("level", level, "ownerId", owner, "period", period.label()));
                return card;
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("There is already a scorecard for this owner and period");
        }
        compare(id);
        return scorecards.detail(id);
    }

    private static String noManager(String level) {
        return switch (level) {
            case "employee" -> "Only the line manager of this employee can prepare a scorecard for them";
            case "team" -> "Only the leader of this team can prepare its scorecard";
            case "department" -> "Only the manager of this department can prepare its scorecard";
            default -> "Only the general manager chosen in Performance setup can prepare the company's scorecard";
        };
    }

    private void assertOwner(String level, String ownerId) {
        boolean found = switch (level) {
            case "employee" -> ownerId != null && db.exists("SELECT 1 FROM \"HrEmployee\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", ownerId, org());
            case "team" -> ownerId != null && db.exists("SELECT 1 FROM \"HrTeam\" WHERE id = ? AND \"organizationId\" = ?",
                    ownerId, org());
            case "department" -> ownerId != null && db.exists("SELECT 1 FROM \"HrDepartment\" WHERE id = ? AND"
                    + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", ownerId, org());
            case "company" -> true;
            default -> throw ApiException.badRequest("level must be one of: company, department, team, employee");
        };
        if (!found) {
            throw ApiException.notFound("The owner of the scorecard was not found");
        }
    }

    /** ORG-7, as the organisation is now; null when the position is empty. */
    private String responsible(String level, String ownerId) {
        return switch (level) {
            case "employee" -> ownerId;
            case "team" -> one("SELECT e.id FROM \"HrTeam\" t JOIN \"HrEmployee\" e ON e.id = t.\"leaderId\" WHERE t.id = ?"
                    + " AND t.\"organizationId\" = ? AND e.\"deletedAt\" IS NULL", ownerId, org());
            case "department" -> one("SELECT e.id FROM \"HrDepartment\" d JOIN \"HrEmployee\" e ON e.id = d.\"managerId\""
                    + " WHERE d.id = ? AND d.\"organizationId\" = ? AND e.\"deletedAt\" IS NULL", ownerId, org());
            default -> setup.settings().generalManagerId();
        };
    }

    private String one(String sql, Object... params) {
        return db.strings(sql, params).stream().findFirst().orElse(null);
    }

    /** Edits a draft: the expectations and the whole goal list. {@code goals} null leaves the goals alone. */
    public Map<String, Object> update(String id, int version, String expectations, List<GoalInput> inputs) {
        change(id, version, (card, viewer) -> {
            assertManages(viewer, card);
            assertStatus(card, "draft", "Only a draft can be edited. Ask for a target change instead");
            if (inputs != null) {
                goals.replace(card, inputs, viewer);
            }
            save(card, Obj.of("expectations", PerfKpiService.blankToNull(expectations), "editorIds",
                    with(card.get("editorIds"), PerfDb.user())));
            audit(id, "update", Obj.of("expectations", card.get("expectations")), Obj.of("expectations", expectations,
                    "goals", inputs == null ? null : inputs.size()));
        });
        compare(id);
        return scorecards.detail(id);
    }

    /** A draft that was never submitted can go without a trace; everything else is cancelled. */
    public void delete(String id) {
        tx.executeWithoutResult(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> card = lock(id, viewer);
            assertManages(viewer, card);
            if (!"draft".equals(card.get("status")) || !scorecards.neverSubmitted(card)) {
                throw ApiException.badRequest("This scorecard was submitted before, so it stays in the history. Cancel it"
                        + " instead");
            }
            db.update("DELETE FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ?", id, org());
            audit(id, "delete", Obj.of("level", card.get("level"), "ownerId", card.get("ownerId"), "startDate",
                    String.valueOf(card.get("startDate"))), null);
        });
    }

    // ---- approval --------------------------------------------------------------------------------------------------

    /** Draft → Submitted (LIF-2). */
    public Map<String, Object> submit(String id, int version) {
        change(id, version, (card, viewer) -> {
            assertManages(viewer, card);
            assertStatus(card, "draft", "Only a draft can be submitted");
            goals.assertComplete(id);
            String responsibleId = assertResponsible(card);
            Set<String> makers = new LinkedHashSet<>(with(card.get("editorIds"), PerfDb.user()));
            String requestId = request(card, PerfApprovals.TARGETS, responsibleId, makers);
            int proposed = goals.propose(id, requestId, null);
            save(card, Obj.of("status", "submitted", "responsibleId", responsibleId, "requestId", requestId, "requestKind",
                    "targets", "proposedVersion", proposed, "submittedAt", PerfDb.now(), "submittedById", PerfDb.user()));
            audit(id, "update", Obj.of("status", "draft"), Obj.of("status", "submitted", "targetVersion", proposed));
        });
        return scorecards.detail(id);
    }

    private String assertResponsible(Map<String, Object> card) {
        String level = (String) card.get("level");
        String responsibleId = responsible(level, (String) card.get("ownerId"));
        if (responsibleId == null) {
            throw ApiException.badRequest(switch (level) {
                case "team" -> "This team has no leader. Choose one in HR > Teams";
                case "department" -> "This department has no manager. Choose one in HR > Departments";
                case "company" -> "No general manager is chosen. Choose one in Performance setup";
                default -> "This employee no longer exists";
            });
        }
        return responsibleId;
    }

    /**
     * Files the request. {@code makers} and the responsible person never decide (APR-4). The snapshot carries no figures:
     * somebody who may read requests is not somebody who may open the scorecard.
     */
    private String request(Map<String, Object> card, String entityType, String responsibleId, Set<String> makers) {
        Set<String> excluded = new LinkedHashSet<>(makers);
        String responsibleUser = one("SELECT \"userId\" FROM \"HrEmployee\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"userId\" IS NOT NULL", responsibleId, org());
        if (responsibleUser != null) {
            excluded.add(responsibleUser);
        }
        String level = (String) card.get("level");
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("reference", card.get("ownerName") + " – " + PerfFigures.period(card).label());
        snapshot.put("title", PerfApprovals.title(entityType));
        snapshot.put("level", level);
        snapshot.put("departmentId", card.get("ownerDepartmentId"));
        snapshot.put("makerIds", String.join(",", excluded));
        String nobody = approvals.nobodyApproves(entityType, snapshot, PerfDb.user());
        if (nobody != null) {
            throw ApiException.badRequest("Nobody can approve this yet. Ask your administrator to choose an approver for "
                    + level + " scorecards in Performance setup. Reason: " + nobody + ".");
        }
        return (String) approvals.requestApproval(entityType, (String) card.get("id"), snapshot, null).get("id");
    }

    /** Takes back what waits for a decision: the targets go back to draft, a target change is dropped. */
    public Map<String, Object> withdraw(String id, int version, String reason) {
        change(id, version, (card, viewer) -> {
            assertManages(viewer, card);
            if (card.get("requestId") == null) {
                throw ApiException.badRequest("Nothing is waiting for a decision");
            }
            withdrawRequest(card, reason == null || reason.isBlank() ? "Withdrawn by the manager" : reason);
            dropProposal(card, "withdrawn");
            audit(id, "update", Obj.of("requestKind", card.get("requestKind")), Obj.of("withdrawn", true, "reason",
                    reason));
        });
        return scorecards.detail(id);
    }

    /** Ends the request, or 409 when somebody decided in the same moment. */
    private void withdrawRequest(Map<String, Object> card, String reason) {
        String requestId = (String) card.get("requestId");
        approvals.withdraw(requestId, reason);
        String status = one("SELECT status::text FROM \"ApprovalRequest\" WHERE id = ? AND \"organizationId\" = ?",
                requestId, org());
        if (!"cancelled".equals(status)) {
            throw ApiException.conflict("This was decided in the meantime. Reload it.");
        }
    }

    private void dropProposal(Map<String, Object> card, String state) {
        goals.drop((String) card.get("id"), ((Number) card.get("proposedVersion")).intValue(), state);
        Map<String, Object> data = Obj.of("requestId", null, "requestKind", null, "proposedVersion", null);
        if ("submitted".equals(card.get("status"))) {
            data.put("status", "draft");
        }
        save(card, data);
    }

    /** Draft, Submitted → Cancelled by the manager; Active, Review → Cancelled by a holder of performance:approve. */
    public Map<String, Object> cancel(String id, int version, String reason) {
        change(id, version, (card, viewer) -> {
            String status = (String) card.get("status");
            if (Set.of("draft", "submitted").contains(status)) {
                assertManages(viewer, card);
            } else if (!PerfScorecards.LIVE.contains(status)) {
                throw ApiException.badRequest("A scorecard that is " + status + " cannot be cancelled");
            } else if (!viewer.has(Permissions.PERFORMANCE__APPROVE)) {
                throw ApiException.forbidden("Missing required permission(s): " + Permissions.PERFORMANCE__APPROVE);
            }
            if (card.get("requestId") != null) {
                withdrawRequest(card, "The scorecard was cancelled");
                goals.drop(id, ((Number) card.get("proposedVersion")).intValue(), "withdrawn");
            }
            save(card, Obj.of("status", "cancelled", "requestId", null, "requestKind", null, "proposedVersion", null,
                    "cancelReason", reason.trim(), "cancelledAt", PerfDb.now(), "cancelledById", PerfDb.user()));
            audit(id, "cancel", Obj.of("status", status), Obj.of("status", "cancelled", "reason", reason));
        });
        return scorecards.detail(id);
    }

    /** LIF-3: asks for other targets, weights or goals; the ones in force stay until the approver agrees. */
    public Map<String, Object> changeTargets(String id, int version, String reason, List<GoalInput> inputs) {
        change(id, version, (card, viewer) -> {
            assertManages(viewer, card);
            if (card.get("requestId") != null) {
                throw ApiException.badRequest("Something is already waiting for a decision. Withdraw it first");
            }
            assertStatus(card, "active", "Targets can be changed only while the scorecard is active");
            String responsibleId = assertResponsible(card);
            int proposed = goals.proposeChange(card, inputs, reason.trim(), viewer);
            String requestId = request(card, PerfApprovals.TARGET_CHANGE, responsibleId, Set.of(PerfDb.user()));
            goals.setRequest(id, proposed, requestId);
            save(card, Obj.of("responsibleId", responsibleId, "requestId", requestId, "requestKind", "target_change",
                    "proposedVersion", proposed));
            audit(id, "update", Obj.of("targetVersion", card.get("targetVersion")), Obj.of("proposedVersion", proposed,
                    "reason", reason));
        });
        return scorecards.detail(id);
    }

    // ---- decisions -------------------------------------------------------------------------------------------------

    /**
     * Applies the decision on what waits, once: called by the approval event, and before a scorecard is shown, so that a
     * lost event never leaves one behind. The change is written in the name of whoever decided.
     */
    void settle(String id) {
        Map<String, Object> decided = tx.execute(s -> db.row("SELECT r.id, r.status::text AS status, d.\"approverId\","
                + " d.comment FROM \"PerfScorecard\" s JOIN \"ApprovalRequest\" r ON r.id = s.\"requestId\" LEFT JOIN"
                + " LATERAL (SELECT \"approverId\", comment FROM \"ApprovalDecision\" WHERE \"requestId\" = r.id ORDER BY"
                + " \"decidedAt\" DESC LIMIT 1) d ON true WHERE s.id = ? AND s.\"organizationId\" = ? AND r.status <>"
                + " 'pending'", id, org()));
        if (decided == null) {
            return;
        }
        String outcome = (String) decided.get("status");
        String by = (String) decided.get("approverId");
        // a request that was cancelled outside this screen has no decision: nobody's name is on it
        boolean applied = TenantContext.run(by == null || "cancelled".equals(outcome) ? TenantStore.organization(org())
                : TenantStore.user(org(), by), () -> Boolean.TRUE.equals(tx.execute(s -> apply(id,
                        (String) decided.get("id"), outcome, (String) decided.get("comment")))));
        if (applied && "approved".equals(outcome)) {
            calculate(id, BusinessZone.today());
        }
    }

    /** {@code outcome} is approved, rejected or cancelled. False when somebody else applied it already. */
    private boolean apply(String id, String requestId, String outcome, String comment) {
        db.rows("SELECT 1 FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        Map<String, Object> card = scorecards.find(id);
        if (card == null || !requestId.equals(card.get("requestId"))) {
            return false;
        }
        if (!"approved".equals(outcome)) {
            boolean rejected = "rejected".equals(outcome);
            dropProposal(card, rejected ? "rejected" : "withdrawn");
            audit(id, rejected ? "reject" : "update", Obj.of("requestKind", card.get("requestKind")), Obj.of("comment",
                    comment, "withdrawn", !rejected));
            return true;
        }
        int version = ((Number) card.get("proposedVersion")).intValue();
        goals.putInForce(id, version);
        boolean late = BusinessZone.today().isAfter((LocalDate) card.get("endDate"));
        Map<String, Object> data = Obj.of("requestId", null, "requestKind", null, "proposedVersion", null, "targetVersion",
                version, "editorIds", List.of(), "setAfterPeriod", late || Boolean.TRUE.equals(card.get("setAfterPeriod")));
        if ("submitted".equals(card.get("status"))) {
            data.put("status", "active");
            data.put("approvedAt", PerfDb.now());
        }
        save(card, data);
        audit(id, "approve", Obj.of("targetVersion", card.get("targetVersion")), Obj.of("targetVersion", version, "comment",
                comment));
        return true;
    }

    // ---- figures ---------------------------------------------------------------------------------------------------

    /** OPS-2: calculates one scorecard now, today's records included. */
    public Map<String, Object> refresh(String id) {
        settle(id);
        Map<String, Object> card = tx.execute(s -> scorecards.require(id, access.viewer()));
        if (!PerfScorecards.LIVE.contains(card.get("status"))) {
            throw ApiException.badRequest("Figures are calculated while a scorecard is active or in review");
        }
        calculate(id, BusinessZone.today());
        return scorecards.detail(id);
    }

    private void calculate(String id, LocalDate upTo) {
        Set<String> failed = figures.calculate(List.of(id), upTo);
        if (!failed.isEmpty()) {
            log.warn("Scorecard {}: not updated: {}", id, failed);
        }
        compare(id);
    }

    /** Earlier periods change rarely: their figures are read once a day, and for a goal that is new or changed. */
    private void compare(String id) {
        List<String> due = tx.execute(s -> comparisons.due(id));
        comparisons.calculate(due);
    }

    // ---- shared ----------------------------------------------------------------------------------------------------

    private interface Change {
        void apply(Map<String, Object> card, Viewer viewer);
    }

    /** One command on one scorecard that the caller may open: lock, version check, change. */
    private void change(String id, int version, Change change) {
        settle(id);
        tx.executeWithoutResult(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> card = lock(id, viewer);
            if (((Number) card.get("version")).intValue() != version) {
                throw ApiException.conflict(CHANGED);
            }
            change.apply(card, viewer);
        });
    }

    private Map<String, Object> lock(String id, Viewer viewer) {
        db.rows("SELECT 1 FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        return scorecards.require(id, viewer);
    }

    /** Writes the row and raises its version (LIF-9). */
    private void save(Map<String, Object> card, Map<String, Object> data) {
        Map<String, Object> row = new LinkedHashMap<>(data);
        row.put("version", ((Number) card.get("version")).intValue() + 1);
        if (PerfDb.user() != null) {
            row.put("updatedBy", PerfDb.user());
        }
        db.patch("PerfScorecard", (String) card.get("id"), row);
    }

    private static void assertManages(Viewer viewer, Map<String, Object> card) {
        if (!viewer.manages(card)) {
            throw ApiException.forbidden(noManager((String) card.get("level")));
        }
    }

    private static void assertStatus(Map<String, Object> card, String status, String message) {
        if (!status.equals(card.get("status"))) {
            throw ApiException.badRequest(message);
        }
    }

    private static List<String> with(Object ids, String id) {
        Set<String> out = new LinkedHashSet<>();
        if (ids instanceof List<?> l) {
            l.forEach(v -> out.add(String.valueOf(v)));
        }
        out.add(id);
        return List.copyOf(out);
    }

    private void audit(String id, String action, Map<String, Object> before, Map<String, Object> after) {
        audit.recordWithCommand(AuditInput.of("PerfScorecard", id, action, before, after));
    }
}
