package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.kernel.events.EventBus;
import java.util.Collection;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Announces what people are told about (OPS-4). Who is told, and how, is decided by {@link PerfNotificationRoutes} and the
 * company's own routing. An event is dropped when the transaction it belongs to is rolled back.
 */
@Component
class PerfNotices {

    private final PerfDb db;
    private final EventBus events;

    PerfNotices(PerfDb db, EventBus events) {
        this.db = db;
        this.events = events;
    }

    /** "Daniel Okello – December 2026": the scorecard in a message. */
    static String reference(Map<String, Object> card) {
        return card.get("ownerName") + " – " + PerfFigures.period(card).label();
    }

    private String reference(String scorecardId) {
        return reference(db.row(PerfScorecards.NAMES + " WHERE s.id = ? AND s.\"organizationId\" = ?", scorecardId, org()));
    }

    private void publish(String event, Map<String, Object> payload) {
        events.publishOnCommit(event, Obj.merge(Obj.of("v", 1, "organizationId", org()), payload));
    }

    /**
     * A decision, for the responsible person. Whoever submitted is told by the approval engine. Rejected targets and
     * evaluations go back to the manager only: the person concerned cannot open them yet (SEC-2).
     */
    void decided(Map<String, Object> card, String outcome, String comment) {
        String kind = (String) card.get("requestKind");
        String user = (String) card.get("responsibleUserId");
        if (user == null || !"approved".equals(outcome) && !"target_change".equals(kind) || db.exists("SELECT 1 FROM"
                + " \"ApprovalRequest\" WHERE id = ? AND \"organizationId\" = ? AND \"createdById\" = ?", card.get("requestId"),
                org(), user)) {
            return;
        }
        publish(DomainEvents.PERFORMANCE_SCORECARD_DECIDED, Obj.of("scorecardId", card.get("id"), "kind", kind, "document",
                PerfApprovals.title("performance_" + kind), "outcome", outcome, "comment", comment, "reference",
                reference(card), "responsibleUserId", user));
    }

    void behind(String scorecardId, String goalId) {
        publish(DomainEvents.PERFORMANCE_GOAL_BEHIND, Obj.of("goalId", goalId, "reference", reference(scorecardId)));
    }

    void entryMissing(String scorecardId, String goalId) {
        publish(DomainEvents.PERFORMANCE_ENTRY_MISSING, Obj.of("goalId", goalId, "reference", reference(scorecardId)));
    }

    void evaluationDue(String scorecardId) {
        publish(DomainEvents.PERFORMANCE_EVALUATION_DUE, Obj.of("scorecardId", scorecardId, "reference",
                reference(scorecardId)));
    }

    void evaluationOverdue(Map<String, Object> card, Collection<String> approverIds) {
        publish(DomainEvents.PERFORMANCE_EVALUATION_OVERDUE, Obj.of("scorecardId", card.get("id"), "reference",
                reference(card), "approverIds", approverIds));
    }

    void actionDue(String actionId, Object dueDate, boolean overdue) {
        publish(overdue ? DomainEvents.PERFORMANCE_ACTION_OVERDUE : DomainEvents.PERFORMANCE_ACTION_DUE, Obj.of("actionId",
                actionId, "dueDate", String.valueOf(dueDate)));
    }
}
