package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.performance.application.PerfScorecards.Filter;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The targets of a scorecard (spec sections 9 and 10): its draft, submitting it, target changes while it runs, and its
 * figures. What every command shares is in {@link PerfLifecycle}; the evaluation is in {@link PerfEvaluationService}.
 */
@Service
public class PerfScorecardService {

    /**
     * One line of the goal list.
     *
     * @param id an existing goal, null for a new one
     * @param scope people or company; null takes what the KPI can do, the owner's people first (KPI-8)
     * @param filters ids by {@link com.inventoryerp.performance.spi.KpiFilter#key()}
     * @param rollUp a typed-in goal that takes its figure from the goals handed down from it (LIF-10)
     * @param source where the target was copied from; null when somebody typed it in (LIF-11)
     */
    public record GoalInput(String id, String kpiId, String scope, Map<String, String> filters, String expectation,
            BigDecimal target, BigDecimal weight, boolean rollUp, SourceInput source) {}

    /** A sales target or budget, as {@link com.inventoryerp.performance.spi.KpiTarget} names it. */
    public record SourceInput(String kind, String id) {}

    private final PerfDb db;
    private final PerfSetup setup;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfGoals goals;
    private final PerfEvaluations evaluations;
    private final PerfLifecycle life;
    private final TransactionTemplate tx;

    PerfScorecardService(PerfDb db, PerfSetup setup, PerfAccess access, PerfScorecards scorecards, PerfGoals goals,
            PerfEvaluations evaluations, PerfLifecycle life, PlatformTransactionManager txm) {
        this.db = db;
        this.setup = setup;
        this.access = access;
        this.scorecards = scorecards;
        this.goals = goals;
        this.evaluations = evaluations;
        this.life = life;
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
        life.settle(id);
        return scorecards.detail(id);
    }

    public record Pdf(String filename, byte[] content) {}

    /** One scorecard to print, with what its reader may see (REP-6). */
    public Pdf pdf(String id) {
        Map<String, Object> card = get(id);
        Map<String, Object> company = db.row("SELECT name, COALESCE(\"currencyCode\", '') AS currency FROM \"Organization\""
                + " WHERE id = ?", org());
        List<String> reader = db.strings("SELECT " + PerfScorecards.user("u") + " FROM \"User\" u WHERE u.id = ?", PerfDb
                .user());
        return new Pdf(PerfScorecardPdf.filename(card), PerfScorecardPdf.of(card, (String) company.get("name"), (String) company
                .get("currency"), reader.isEmpty() ? null : "by " + reader.getFirst()));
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

    PerfPeriod period(String periodType, LocalDate day) {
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
                    throw ApiException.forbidden(PerfLifecycle.noManager(level));
                }
                String card = insertDraft(level, owner, period, expectations, List.of(PerfDb.user()));
                goals.replace(scorecards.find(card), inputs == null ? List.of() : inputs, viewer);
                return card;
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("There is already a scorecard for this owner and period");
        }
        life.compare(id);
        return scorecards.detail(id);
    }

    /** An empty draft. {@code editors} are the people who may not approve its targets (APR-4). */
    String insertDraft(String level, String owner, PerfPeriod period, String expectations, List<String> editors) {
        String card = db.insert("PerfScorecard", Obj.of("level", level, "departmentId", "department".equals(level) ? owner
                : null, "teamId", "team".equals(level) ? owner : null, "employeeId", "employee".equals(level) ? owner : null,
                "periodType", period.type().value(), "startDate", period.start(), "endDate", period.end(), "responsibleId",
                life.responsible(level, owner), "expectations", PerfKpiService.blankToNull(expectations), "editorIds", editors,
                "createdBy", PerfDb.user(), "updatedBy", PerfDb.user()));
        life.audit(card, "create", null, Obj.of("level", level, "ownerId", owner, "period", period.label()));
        return card;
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

    /** Edits a draft: the expectations and the whole goal list. {@code goals} null leaves the goals alone. */
    public Map<String, Object> update(String id, int version, String expectations, List<GoalInput> inputs) {
        life.change(id, version, (card, viewer) -> {
            PerfLifecycle.assertManages(viewer, card);
            PerfLifecycle.assertStatus(card, "draft", "Only a draft can be edited. Ask for a target change instead");
            if (inputs != null) {
                goals.replace(card, inputs, viewer);
            }
            life.save(card, Obj.of("expectations", PerfKpiService.blankToNull(expectations), "editorIds",
                    PerfLifecycle.with(card.get("editorIds"), PerfDb.user())));
            life.audit(id, "update", Obj.of("expectations", card.get("expectations")), Obj.of("expectations", expectations,
                    "goals", inputs == null ? null : inputs.size()));
        });
        life.compare(id);
        return scorecards.detail(id);
    }

    /** A draft that was never submitted can go without a trace; everything else is cancelled. */
    public void delete(String id) {
        tx.executeWithoutResult(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> card = life.lock(id, viewer);
            PerfLifecycle.assertManages(viewer, card);
            if (!"draft".equals(card.get("status")) || !scorecards.neverSubmitted(card)) {
                throw ApiException.badRequest("This scorecard was submitted before, so it stays in the history. Cancel it"
                        + " instead");
            }
            db.update("DELETE FROM \"PerfScorecard\" WHERE id = ? AND \"organizationId\" = ?", id, org());
            life.audit(id, "delete", Obj.of("level", card.get("level"), "ownerId", card.get("ownerId"), "startDate",
                    String.valueOf(card.get("startDate"))), null);
        });
    }

    // ---- approval --------------------------------------------------------------------------------------------------

    /** Draft → Submitted (LIF-2). */
    public Map<String, Object> submit(String id, int version) {
        life.change(id, version, (card, viewer) -> {
            PerfLifecycle.assertManages(viewer, card);
            PerfLifecycle.assertStatus(card, "draft", "Only a draft can be submitted");
            goals.assertComplete(id);
            String responsibleId = life.assertResponsible(card);
            Set<String> makers = new LinkedHashSet<>(PerfLifecycle.with(card.get("editorIds"), PerfDb.user()));
            String requestId = life.request(card, PerfApprovals.TARGETS, responsibleId, makers);
            int proposed = goals.propose(id, requestId, null);
            life.save(card, Obj.of("status", "submitted", "responsibleId", responsibleId, "requestId", requestId,
                    "requestKind", "targets", "proposedVersion", proposed, "submittedAt", PerfDb.now(), "submittedById",
                    PerfDb.user()));
            life.audit(id, "update", Obj.of("status", "draft"), Obj.of("status", "submitted", "targetVersion", proposed));
        });
        return scorecards.detail(id);
    }

    /** Takes back what waits for a decision: targets, a target change or an evaluation. */
    public Map<String, Object> withdraw(String id, int version, String reason) {
        life.change(id, version, (card, viewer) -> {
            PerfLifecycle.assertManages(viewer, card);
            if (card.get("requestId") == null) {
                throw ApiException.badRequest("Nothing is waiting for a decision");
            }
            life.withdrawRequest(card, reason == null || reason.isBlank() ? "Withdrawn by the manager" : reason);
            life.drop(card, "withdrawn");
            life.audit(id, "update", Obj.of("requestKind", card.get("requestKind")), Obj.of("withdrawn", true, "reason",
                    reason));
        });
        return scorecards.detail(id);
    }

    /** Draft, Submitted → Cancelled by the manager; Active, Review → Cancelled by a holder of performance:approve. */
    public Map<String, Object> cancel(String id, int version, String reason) {
        life.change(id, version, (card, viewer) -> {
            String status = (String) card.get("status");
            if (Set.of("draft", "submitted").contains(status)) {
                PerfLifecycle.assertManages(viewer, card);
            } else if (!PerfScorecards.LIVE.contains(status)) {
                throw ApiException.badRequest("A scorecard that is " + status + " cannot be cancelled");
            } else if (!viewer.has(Permissions.PERFORMANCE__APPROVE)) {
                throw ApiException.forbidden("Missing required permission(s): " + Permissions.PERFORMANCE__APPROVE);
            }
            if (card.get("requestId") != null) {
                life.withdrawRequest(card, "The scorecard was cancelled");
                goals.drop(id, ((Number) card.get("proposedVersion")).intValue(), "withdrawn");
            }
            life.save(card, Obj.of("status", "cancelled", "requestId", null, "requestKind", null, "proposedVersion", null,
                    "cancelReason", reason.trim(), "cancelledAt", PerfDb.now(), "cancelledById", PerfDb.user()));
            life.audit(id, "cancel", Obj.of("status", status), Obj.of("status", "cancelled", "reason", reason));
        });
        return scorecards.detail(id);
    }

    /** LIF-3: asks for other targets, weights or goals; the ones in force stay until the approver agrees. */
    public Map<String, Object> changeTargets(String id, int version, String reason, List<GoalInput> inputs) {
        life.change(id, version, (card, viewer) -> {
            PerfLifecycle.assertManages(viewer, card);
            if (card.get("requestId") != null) {
                throw ApiException.badRequest("Something is already waiting for a decision. Withdraw it first");
            }
            PerfLifecycle.assertStatus(card, "active", "Targets can be changed only while the scorecard is active");
            String responsibleId = life.assertResponsible(card);
            int proposed = goals.proposeChange(card, inputs, reason.trim(), viewer);
            String requestId = life.request(card, PerfApprovals.TARGET_CHANGE, responsibleId, Set.of(PerfDb.user()));
            goals.setRequest(id, proposed, requestId);
            life.save(card, Obj.of("responsibleId", responsibleId, "requestId", requestId, "requestKind", "target_change",
                    "proposedVersion", proposed));
            life.audit(id, "update", Obj.of("targetVersion", card.get("targetVersion")), Obj.of("proposedVersion", proposed,
                    "reason", reason));
        });
        return scorecards.detail(id);
    }

    void settle(String id) {
        life.settle(id);
    }

    // ---- figures ---------------------------------------------------------------------------------------------------

    /** OPS-2: calculates one scorecard now, today's records included; a closed one is only checked (LIF-5). */
    public Map<String, Object> refresh(String id) {
        life.settle(id);
        Map<String, Object> card = tx.execute(s -> scorecards.require(id, access.viewer()));
        if ("closed".equals(card.get("status"))) {
            evaluations.check(List.of(id));
        } else if (PerfScorecards.LIVE.contains(card.get("status"))) {
            life.calculate(id, BusinessZone.today());
        } else {
            throw ApiException.badRequest("Figures are calculated while a scorecard is active or in review");
        }
        return scorecards.detail(id);
    }
}
