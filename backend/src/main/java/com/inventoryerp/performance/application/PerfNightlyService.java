package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The night of one company (OPS-1): decisions whose event was lost, periods that ended, the figures up to yesterday, what
 * the sources say about closed scorecards, and reminders. Running it again changes nothing, because each goal has one
 * value per day and each reminder is noted.
 */
@Service
public class PerfNightlyService {

    private static final Logger log = LoggerFactory.getLogger(PerfNightlyService.class);

    private final PerfDb db;
    private final PerfFigures figures;
    private final PerfComparisons comparisons;
    private final PerfEvaluations evaluations;
    private final PerfReminders reminders;
    private final PerfNotices notices;
    private final PerfLifecycle life;
    private final AuditService audit;
    private final TransactionTemplate tx;

    PerfNightlyService(PerfDb db, PerfFigures figures, PerfComparisons comparisons, PerfEvaluations evaluations,
            PerfReminders reminders, PerfNotices notices, PerfLifecycle life, AuditService audit,
            PlatformTransactionManager txm) {
        this.db = db;
        this.figures = figures;
        this.comparisons = comparisons;
        this.evaluations = evaluations;
        this.reminders = reminders;
        this.notices = notices;
        this.life = life;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    /** Everything that is due in the current company; returns how many scorecards were calculated. */
    public int run() {
        LocalDate today = BusinessZone.today();
        tx.execute(s -> db.strings("SELECT s.id FROM \"PerfScorecard\" s JOIN \"ApprovalRequest\" r ON r.id = s.\"requestId\""
                + " WHERE s.\"organizationId\" = ? AND r.status <> 'pending'", org())).forEach(life::settle);
        tx.executeWithoutResult(s -> endPeriods(today));
        // calculated since the company's midnight, by this job or by Refresh after it: nothing new to add
        List<String> due = tx.execute(s -> db.strings("SELECT id FROM \"PerfScorecard\" WHERE \"organizationId\" = ? AND"
                + " status IN ('active', 'review') AND \"startDate\" < ? AND (\"figuresAt\" IS NULL OR \"figuresAt\" < ?)"
                + " ORDER BY \"startDate\", id", org(), today, BusinessZone.start(today)));
        if (!due.isEmpty()) {
            Set<String> failed = figures.calculate(due, today.minusDays(1));
            log.info("performance: {} scorecard(s) calculated{}", due.size(), failed.isEmpty() ? "" : ", not updated: "
                    + failed);
        }
        comparisons.calculate(tx.execute(s -> comparisons.due(null)));
        evaluations.check(tx.execute(s -> evaluations.dueForCheck()));
        reminders.send(today);
        return due.size();
    }

    /** Active → Review on the day after the last one (EVA-1). */
    private void endPeriods(LocalDate today) {
        for (String id : db.strings("UPDATE \"PerfScorecard\" SET status = 'review', \"reviewAt\" = " + PerfDb.NOW + ","
                + " version = version + 1, \"updatedAt\" = " + PerfDb.NOW + " WHERE \"organizationId\" = ? AND status = 'active' AND \"endDate\" < ? RETURNING id", org(),
                today)) {
            audit.recordWithCommand(AuditInput.of("PerfScorecard", id, "update", Obj.of("status", "active"),
                    Obj.of("status", "review")));
            notices.evaluationDue(id);
        }
    }
}
