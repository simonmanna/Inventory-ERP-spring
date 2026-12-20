package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The reminders of OPS-4. Each one is written down where it belongs when it is sent, so running the job again says nothing
 * twice.
 */
@Component
class PerfReminders {

    /** An action is announced this many days before it is due. */
    private static final int ACTION_NOTICE_DAYS = 3;

    private final PerfDb db;
    private final PerfSetup setup;
    private final PerfScorecards scorecards;
    private final PerfLifecycle life;
    private final PerfNotices notices;

    PerfReminders(PerfDb db, PerfSetup setup, PerfScorecards scorecards, PerfLifecycle life, PerfNotices notices) {
        this.db = db;
        this.setup = setup;
        this.scorecards = scorecards;
        this.life = life;
        this.notices = notices;
    }

    @Transactional
    public void send(LocalDate today) {
        entries(today);
        evaluations(today);
        actions(today);
    }

    /**
     * Typed-in goals without a new entry since the last one, the approval of the targets or the last reminder. A goal that
     * adds up what was handed down has no entries of its own.
     */
    private void entries(LocalDate today) {
        for (Map<String, Object> g : db.rows("""
                UPDATE "PerfGoal" g SET "entryRemindedOn" = ?
                  FROM "PerfScorecard" s
                 WHERE s.id = g."scorecardId" AND s.status = 'active' AND g."organizationId" = ? AND g.state = 'active'
                   AND g."sourceKey" IS NULL AND NOT g."rollUp"
                   AND GREATEST(s."startDate", company_day(s."approvedAt"), g."entryRemindedOn", company_day((
                           SELECT max(e."createdAt") FROM "PerfEntry" e WHERE e."goalId" = g.id))) <= ?
                 RETURNING g.id, g."scorecardId\"""", today, org(), today.minusDays(setup.settings().entryReminderDays()))) {
            notices.entryMissing((String) g.get("scorecardId"), (String) g.get("id"));
        }
    }

    /** Evaluations that were not submitted some days after the scorecard went to review; once per review. */
    private void evaluations(LocalDate today) {
        List<String> late = db.strings("""
                UPDATE "PerfScorecard" SET "lateToldAt" = ?
                 WHERE "organizationId" = ? AND status = 'review' AND COALESCE(company_day("reviewAt"), "endDate") <= ?
                   AND ("lateToldAt" IS NULL OR "lateToldAt" < "reviewAt")
                 RETURNING id""", PerfDb.now(), org(), today.minusDays(setup.settings().evaluationReminderDays()));
        for (String id : late) {
            Map<String, Object> card = scorecards.find(id);
            String manager = db.strings(PerfNotificationRoutes.MANAGER.replace(":org", "?") + "?", org(), id).stream()
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            notices.evaluationOverdue(card, life.approversOf(card, manager));
        }
    }

    /** The marker holds the due date, so an action that gets a new one is announced again. */
    private void actions(LocalDate today) {
        tell(false, "\"dueDate\" >= ? AND \"dueDate\" <= ? AND \"dueToldFor\" IS DISTINCT FROM \"dueDate\"", "dueToldFor", today,
                today.plusDays(ACTION_NOTICE_DAYS));
        tell(true, "\"dueDate\" < ? AND \"overdueToldFor\" IS DISTINCT FROM \"dueDate\"", "overdueToldFor", today);
    }

    private void tell(boolean overdue, String when, String marker, LocalDate... days) {
        Object[] params = new Object[days.length + 1];
        params[0] = org();
        System.arraycopy(days, 0, params, 1, days.length);
        for (Map<String, Object> a : db.rows("UPDATE \"PerfAction\" SET \"" + marker + "\" = \"dueDate\" WHERE"
                + " \"organizationId\" = ? AND status = 'open' AND " + when + " RETURNING id, \"dueDate\"", params)) {
            notices.actionDue((String) a.get("id"), a.get("dueDate"), overdue);
        }
    }
}
