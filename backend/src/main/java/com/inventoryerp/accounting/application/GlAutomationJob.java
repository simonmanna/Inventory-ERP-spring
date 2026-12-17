package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.health.JobMetrics;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily GL automation (ADR-S073): generates due recurring journal entries and releases due deferral slices for every
 * active organization, each in its own tenant scope; one failing organization never stops the others. Both bodies
 * are idempotent (posting keys + unique run / release rows), so a second run the same day books nothing.
 * ShedLock-guarded, gated by {@code app.jobs.enabled}.
 */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class GlAutomationJob {

    private static final Logger log = LoggerFactory.getLogger(GlAutomationJob.class);

    private final JdbcClient jdbc;
    private final RecurringJournalService recurring;
    private final DeferralService deferrals;
    private final JobMetrics metrics;

    public GlAutomationJob(JdbcClient jdbc, RecurringJournalService recurring, DeferralService deferrals,
            JobMetrics metrics) {
        this.jdbc = jdbc;
        this.recurring = recurring;
        this.deferrals = deferrals;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${app.accounting.recurring-cron:0 30 1 * * *}")
    @SchedulerLock(name = "accounting-recurring-entries", lockAtMostFor = "PT1H")
    public void recurringEntries() {
        each("accounting-recurring-entries", recurring::runDue);
    }

    @Scheduled(cron = "${app.accounting.deferral-cron:0 40 1 * * *}")
    @SchedulerLock(name = "accounting-deferral-releases", lockAtMostFor = "PT1H")
    public void deferralReleases() {
        each("accounting-deferral-releases", deferrals::releaseDue);
    }

    private void each(String job, Function<LocalDate, Map<String, Object>> body) {
        List<String> orgs = jdbc.sql("SELECT id FROM \"Organization\" WHERE \"deletedAt\" IS NULL AND status::text ="
                + " 'active'").query(String.class).list();
        for (String orgId : orgs) {
            try {
                Map<String, Object> result = TenantContext.run(TenantContext.TenantStore.organization(orgId),
                        () -> body.apply(LocalDate.now(AccountingDay.zone(jdbc))));
                log.debug("{} org {}: {}", job, orgId, result);
                // Wave D (D3): an entry or a slice that failed is kept on its own row and the run goes on, so the
                // job itself never threw; each one still counts as a job failure
                int failed = failures(result);
                if (failed > 0) {
                    log.warn("{} org {}: {} failed (see the run history / the deferral slices)", job, orgId, failed);
                    for (int i = 0; i < failed; i++) {
                        metrics.jobFailed(job);
                    }
                }
            } catch (RuntimeException err) {
                log.error("{} failed for org {}: {}", job, orgId, err.toString());
                metrics.jobFailed(job);
            }
        }
    }

    /** Failures a job body reports: {@code failed} (a count, recurring entries) or {@code failures} (a list, deferrals). */
    static int failures(Map<String, Object> result) {
        if (result == null) {
            return 0;
        }
        int n = result.get("failed") instanceof Number failed ? failed.intValue() : 0;
        return n + (result.get("failures") instanceof java.util.Collection<?> list ? list.size() : 0);
    }
}
