package com.inventoryerp.performance.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.application.PerfAccess.Viewer;
import com.inventoryerp.shared.web.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The second half of a scorecard's life (spec sections 9 and 11): review, evaluation, and opening a closed one again. */
@Service
public class PerfEvaluationService {

    /** What the manager writes about one goal (EVA-2, EVA-4). */
    public record Judgement(String goalId, String reasonId, String explanation, String noActionNote) {}

    private final PerfSetup setup;
    private final PerfAccess access;
    private final PerfScorecards scorecards;
    private final PerfEvaluations evaluations;
    private final PerfComparisons comparisons;
    private final PerfLifecycle life;
    private final TransactionTemplate tx;

    PerfEvaluationService(PerfSetup setup, PerfAccess access, PerfScorecards scorecards,
            PerfEvaluations evaluations, PerfComparisons comparisons, PerfLifecycle life, PlatformTransactionManager txm) {
        this.setup = setup;
        this.access = access;
        this.scorecards = scorecards;
        this.evaluations = evaluations;
        this.comparisons = comparisons;
        this.life = life;
        this.tx = new TransactionTemplate(txm);
    }

    /** Saves the summary, reasons and explanations; they can be incomplete until the evaluation is submitted. */
    public Map<String, Object> write(String id, int version, String summary, List<Judgement> goals) {
        setup.ensure();
        life.change(id, version, (card, viewer) -> {
            PerfLifecycle.assertManages(viewer, card);
            assertReview(card);
            evaluations.write(card, summary, goals);
            life.save(card, Map.of());
        });
        return scorecards.detail(id);
    }

    private static void assertReview(Map<String, Object> card) {
        PerfLifecycle.assertStatus(card, "review", "The evaluation is written while the scorecard is in review");
    }

    /** EVA-6. It does not raise the version, so the manager's open form can still be saved. */
    public Map<String, Object> comment(String id, String comment) {
        life.settle(id);
        tx.executeWithoutResult(s -> {
            Viewer viewer = access.viewer();
            Map<String, Object> card = life.lock(id, viewer);
            if (viewer.employeeId() == null || !viewer.employeeId().equals(card.get("responsibleId"))) {
                throw ApiException.forbidden("Only the responsible person can add this comment");
            }
            PerfLifecycle.assertStatus(card, "review", "Comments can be added while the scorecard is in review");
            evaluations.comment(id, comment);
        });
        return scorecards.detail(id);
    }

    /**
     * Review → Evaluated (EVA-2 to EVA-4, LIF-4): calculates once more and fixes the figures the approver decides on. The
     * sources are read without a lock on the scorecard, so what changed meanwhile is found when they are fixed.
     */
    public Map<String, Object> submit(String id, int version) {
        life.settle(id);
        Instant since = PerfDb.now();
        tx.executeWithoutResult(s -> ready(id, version));
        Set<String> failed = life.calculate(id, BusinessZone.today());
        if (!failed.isEmpty()) {
            throw ApiException.badRequest("These figures cannot be calculated at the moment: " + String.join(", ", failed)
                    + ". Try again later");
        }
        tx.executeWithoutResult(s -> {
            Map<String, Object> card = ready(id, version);
            String responsibleId = life.assertResponsible(card);
            Map<String, Object> evaluation = evaluations.fix(card, since);
            Set<String> makers = new LinkedHashSet<>(PerfLifecycle.with(evaluation.get("editorIds"), PerfDb.user()));
            String requestId = life.request(card, PerfApprovals.EVALUATION, responsibleId, makers);
            evaluations.submitted((String) evaluation.get("id"), requestId);
            life.save(card, Obj.of("status", "evaluated", "responsibleId", responsibleId, "requestId", requestId,
                    "requestKind", "evaluation"));
            life.audit(id, "update", Obj.of("status", "review"), Obj.of("status", "evaluated", "revision",
                    evaluation.get("revision"), "overall", String.valueOf(card.get("overall")), "rating", card.get("rating")));
        });
        return scorecards.detail(id);
    }

    /** Locks the scorecard and checks everything that does not need the figures. */
    private Map<String, Object> ready(String id, int version) {
        Viewer viewer = access.viewer();
        Map<String, Object> card = life.lock(id, viewer);
        PerfLifecycle.assertVersion(card, version);
        PerfLifecycle.assertManages(viewer, card);
        PerfLifecycle.assertStatus(card, "review", "An evaluation can be submitted while the scorecard is in review");
        if (card.get("requestId") != null) {
            throw ApiException.badRequest("A target change is still waiting for a decision. Have it decided or withdraw it"
                    + " first");
        }
        return card;
    }

    /** Closed → Review (LIF-6). */
    public Map<String, Object> reopen(String id, int version, String reason) {
        life.change(id, version, (card, viewer) -> {
            if (!viewer.has(Permissions.PERFORMANCE__APPROVE)) {
                throw ApiException.forbidden("Missing required permission(s): " + Permissions.PERFORMANCE__APPROVE);
            }
            PerfLifecycle.assertStatus(card, "closed", "Only a closed scorecard can be opened again");
            evaluations.reopen(id, reason);
            life.save(card, Obj.of("status", "review", "reviewAt", PerfDb.now()));
            comparisons.renewAfter(card);
            life.audit(id, "reopen", Obj.of("status", "closed"), Obj.of("status", "review", "reason", reason));
        });
        life.calculate(id, BusinessZone.today());
        return scorecards.detail(id);
    }

    /** Active → Review before the period ends, because the person has left (LIF-8). Figures stop at their last day. */
    public Map<String, Object> endEarly(String id, int version) {
        life.change(id, version, (card, viewer) -> {
            PerfLifecycle.assertManages(viewer, card);
            PerfLifecycle.assertStatus(card, "active", "Only an active scorecard can be ended");
            if (!PerfScorecards.left(card)) {
                throw ApiException.badRequest("This ends only the scorecard of somebody who left during the period. Enter the"
                        + " last working day in HR > Employees first");
            }
            LocalDate last = (LocalDate) card.get("leftOn");
            life.save(card, Obj.of("status", "review", "reviewAt", PerfDb.now(), "lastDay", last));
            life.audit(id, "update", Obj.of("status", "active"), Obj.of("status", "review", "lastDay", last.toString()));
        });
        life.calculate(id, BusinessZone.today());
        return scorecards.detail(id);
    }
}
