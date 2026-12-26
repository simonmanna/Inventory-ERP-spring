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
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What every command on a scorecard shares (spec sections 9 and 10): a decision that was taken takes effect first, the
 * scorecard is locked, the caller's version is checked (LIF-9), and one audit row is written. Also files, withdraws and
 * applies the approvals of the three document types. Only the changes of state of LIF-1 exist.
 */
@Component
class PerfLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PerfLifecycle.class);
    private static final String CHANGED = "This scorecard was changed by someone else. Reload it and try again.";

    private final PerfDb db;
    private final PerfSetup setup;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfGoals goals;
    private final PerfEvaluations evaluations;
    private final PerfFigures figures;
    private final PerfComparisons comparisons;
    private final PerfNotices notices;
    private final ApprovalsService approvals;
    private final AuditService audit;
    private final TransactionTemplate tx;

    PerfLifecycle(PerfDb db, PerfSetup setup, PerfAccess access, PerfScorecards scorecards, PerfGoals goals,
            PerfEvaluations evaluations, PerfFigures figures, PerfComparisons comparisons, PerfNotices notices,
            ApprovalsService approvals, AuditService audit, PlatformTransactionManager txm) {
        this.db = db;
        this.setup = setup;
        this.access = access;
        this.scorecards = scorecards;
        this.goals = goals;
        this.evaluations = evaluations;
        this.figures = figures;
        this.comparisons = comparisons;
        this.notices = notices;
        this.approvals = approvals;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    // ---- commands --------------------------------------------------------------------------------------------------

    interface Change {
        void apply(Map<String, Object> card, Viewer viewer);
    }

    /** One command on one scorecard that the caller may open: lock, version check, change. */
    void change(String id, int version, Change change) {
        settle(id);
        tx.executeWithoutResult(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> card = lock(id, viewer);
            assertVersion(card, version);
            change.apply(card, viewer);
        });
    }

    static void assertVersion(Map<String, Object> card, int version) {
        if (((Number) card.get("version")).intValue() != version) {
            throw ApiException.conflict(CHANGED);
        }
    }

    Map<String, Object> lock(String id, Viewer viewer) {
        db.rows("SELECT 1 FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        return scorecards.require(id, viewer);
    }

    /** Writes the row and raises its version (LIF-9). */
    void save(Map<String, Object> card, Map<String, Object> data) {
        Map<String, Object> row = new LinkedHashMap<>(data);
        row.put("version", ((Number) card.get("version")).intValue() + 1);
        if (PerfDb.user() != null) {
            row.put("updatedBy", PerfDb.user());
        }
        db.patch("PerfScorecard", (String) card.get("id"), row);
    }

    void audit(String id, String action, Map<String, Object> before, Map<String, Object> after) {
        audit.recordWithCommand(AuditInput.of("PerfScorecard", id, action, before, after));
    }

    // ---- who -------------------------------------------------------------------------------------------------------

    static void assertManages(Viewer viewer, Map<String, Object> card) {
        if (!viewer.manages(card)) {
            throw ApiException.forbidden(noManager((String) card.get("level")));
        }
    }

    /** For reopening a closed scorecard and cancelling one whose targets are in force. */
    static void assertUndoes(Viewer viewer, Map<String, Object> card) {
        if (!viewer.has(Permissions.PERFORMANCE__APPROVE)) {
            throw ApiException.forbidden("Missing required permission(s): " + Permissions.PERFORMANCE__APPROVE);
        }
        if (!viewer.undoes(card)) {
            throw ApiException.forbidden("You answer for this scorecard, so somebody else has to do this");
        }
    }

    static String noManager(String level) {
        return switch (level) {
            case "employee" -> "Only the line manager of this employee can prepare a scorecard for them";
            case "team" -> "Only the leader of this team can prepare its scorecard";
            case "department" -> "Only the manager of this department can prepare its scorecard";
            default -> "Only the general manager chosen in Performance setup can prepare the company's scorecard";
        };
    }

    static void assertStatus(Map<String, Object> card, String status, String message) {
        if (!status.equals(card.get("status"))) {
            throw ApiException.badRequest(message);
        }
    }

    /** ORG-7, as the organisation is now; null when the position is empty. */
    String responsible(String level, String ownerId) {
        return switch (level) {
            case "employee" -> ownerId;
            case "team" -> one("SELECT e.id FROM \"HrTeam\" t JOIN \"HrEmployee\" e ON e.id = t.\"leaderId\" WHERE t.id = ?"
                    + " AND t.\"organizationId\" = ? AND e.\"deletedAt\" IS NULL", ownerId, org());
            case "department" -> one("SELECT e.id FROM \"HrDepartment\" d JOIN \"HrEmployee\" e ON e.id = d.\"managerId\""
                    + " WHERE d.id = ? AND d.\"organizationId\" = ? AND e.\"deletedAt\" IS NULL", ownerId, org());
            default -> setup.settings().generalManagerId();
        };
    }

    String assertResponsible(Map<String, Object> card) {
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

    private String one(String sql, Object... params) {
        return db.strings(sql, params).stream().findFirst().orElse(null);
    }

    /** {@code ids} and {@code id}, each once. */
    static List<String> with(Object ids, String id) {
        Set<String> out = new LinkedHashSet<>();
        if (ids instanceof List<?> l) {
            l.forEach(v -> out.add(String.valueOf(v)));
        }
        if (id != null) {
            out.add(id);
        }
        return List.copyOf(out);
    }

    // ---- approval --------------------------------------------------------------------------------------------------

    /**
     * Files the request. {@code makers} and the responsible person never decide (APR-4). The snapshot carries no figures:
     * somebody who may read requests is not somebody who may open the scorecard.
     */
    String request(Map<String, Object> card, String entityType, String responsibleId, Set<String> makers) {
        Map<String, Object> snapshot = snapshot(card, entityType, responsibleId, makers);
        String nobody = approvals.nobodyApproves(entityType, snapshot, PerfDb.user());
        if (nobody != null) {
            throw ApiException.badRequest("Nobody can approve this yet. Ask your administrator to choose an approver for "
                    + card.get("level") + " scorecards in Performance setup. Reason: " + nobody + ".");
        }
        return (String) approvals.requestApproval(entityType, (String) card.get("id"), snapshot, null).get("id");
    }

    private Map<String, Object> snapshot(Map<String, Object> card, String entityType, String responsibleId,
            Set<String> makers) {
        Set<String> excluded = new LinkedHashSet<>(makers);
        String responsibleUser = one("SELECT \"userId\" FROM \"HrEmployee\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"userId\" IS NOT NULL", responsibleId, org());
        if (responsibleUser != null) {
            excluded.add(responsibleUser);
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("reference", PerfNotices.reference(card));
        snapshot.put("title", PerfApprovals.title(entityType));
        snapshot.put("level", card.get("level"));
        snapshot.put("departmentId", card.get("ownerDepartmentId"));
        snapshot.put("makerIds", String.join(",", excluded));
        return snapshot;
    }

    /** The people who would decide first on the evaluation if its manager submitted it now (OPS-4); may be empty. */
    Set<String> approversOf(Map<String, Object> card, String managerUserId) {
        return managerUserId == null || card.get("responsibleId") == null ? Set.of() : approvals.firstDeciders(
                PerfApprovals.EVALUATION, snapshot(card, PerfApprovals.EVALUATION, (String) card.get("responsibleId"),
                        Set.of(managerUserId)), managerUserId);
    }

    /** Ends the request that waits, or 409 when somebody decided in the same moment. */
    void withdrawRequest(Map<String, Object> card, String reason) {
        String requestId = (String) card.get("requestId");
        approvals.withdraw(requestId, reason);
        String status = one("SELECT status::text FROM \"ApprovalRequest\" WHERE id = ? AND \"organizationId\" = ?",
                requestId, org());
        if (!"cancelled".equals(status)) {
            throw ApiException.conflict("This was decided in the meantime. Reload it.");
        }
    }

    /**
     * What waited is not going to happen: targets go back to draft, a target change is dropped, an evaluation goes back to
     * review. {@code state} is what becomes of the target version: rejected or withdrawn.
     */
    void drop(Map<String, Object> card, String state) {
        String id = (String) card.get("id");
        Map<String, Object> data = Obj.of("requestId", null, "requestKind", null, "proposedVersion", null);
        if ("evaluation".equals(card.get("requestKind"))) {
            evaluations.decided(id, false);
            data.put("status", "review");
            data.put("reviewAt", PerfDb.now());
        } else {
            goals.drop(id, ((Number) card.get("proposedVersion")).intValue(), state);
            if ("submitted".equals(card.get("status"))) {
                data.put("status", "draft");
            }
        }
        save(card, data);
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
        String status = TenantContext.run(by == null || "cancelled".equals(outcome) ? TenantStore.organization(org())
                : TenantStore.user(org(), by), () -> tx.execute(s -> apply(id, (String) decided.get("id"), outcome,
                        (String) decided.get("comment"))));
        if (status != null && PerfScorecards.LIVE.contains(status)) {
            calculate(id, BusinessZone.today());
        }
    }

    /**
     * {@code outcome} is approved, rejected or cancelled. Returns the new state, null when somebody else applied it
     * already.
     */
    private String apply(String id, String requestId, String outcome, String comment) {
        db.rows("SELECT 1 FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        Map<String, Object> card = scorecards.find(id);
        if (card == null || !requestId.equals(card.get("requestId"))) {
            return null;
        }
        String kind = (String) card.get("requestKind");
        if (!"approved".equals(outcome)) {
            boolean rejected = "rejected".equals(outcome);
            drop(card, rejected ? "rejected" : "withdrawn");
            audit(id, rejected ? "reject" : "update", Obj.of("requestKind", kind), Obj.of("comment", comment, "withdrawn",
                    !rejected));
        } else if ("evaluation".equals(kind)) {
            evaluations.decided(id, true);
            save(card, Obj.of("status", "closed", "requestId", null, "requestKind", null));
            comparisons.renewAfter(card);
            audit(id, "approve", Obj.of("status", "evaluated"), Obj.of("status", "closed", "overall", card.get("overall"),
                    "rating", card.get("rating"), "comment", comment));
        } else {
            putInForce(card, comment);
        }
        if (!"cancelled".equals(outcome)) {
            notices.decided(card, outcome, comment);
        }
        return (String) scorecards.find(id).get("status");
    }

    /** The approved targets take effect. */
    private void putInForce(Map<String, Object> card, String comment) {
        String id = (String) card.get("id");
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
    }

    // ---- figures ---------------------------------------------------------------------------------------------------

    /** Calculates one scorecard now; outside a transaction. Returns the KPIs that could not be measured. */
    Set<String> calculate(String id, LocalDate upTo) {
        Set<String> failed = figures.calculate(List.of(id), upTo);
        if (!failed.isEmpty()) {
            log.warn("Scorecard {}: not updated: {}", id, failed);
        }
        compare(id);
        return failed;
    }

    /**
     * Earlier periods change rarely: their figures are read once a day, for a goal that is new or changed, and after an
     * earlier scorecard was closed or opened again.
     */
    void compare(String id) {
        List<String> due = tx.execute(s -> comparisons.due(id));
        comparisons.calculate(due);
    }
}
