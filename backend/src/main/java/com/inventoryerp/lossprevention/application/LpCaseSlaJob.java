package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.health.JobMetrics;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.util.List;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * AI-2 (ADR-S102): every 5 minutes, marks the open cases nobody acknowledged by their due time ({@code sla_breached}
 * on the timeline, {@code lp.case.sla_breached} for notifications). ShedLock-guarded; one organization's failure never
 * stops the others.
 */
@Component
@ConditionalOnExpression("${app.jobs.enabled:true} and ${app.modules.lossprevention:false}")
public class LpCaseSlaJob {

    private static final Logger log = LoggerFactory.getLogger(LpCaseSlaJob.class);

    private final JdbcClient jdbc;
    private final LpCaseService cases;
    private final JobMetrics metrics;

    public LpCaseSlaJob(JdbcClient jdbc, LpCaseService cases, JobMetrics metrics) {
        this.jdbc = jdbc;
        this.cases = cases;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${app.lossprevention.sla-cron:0 */5 * * * *}")
    @SchedulerLock(name = "loss-prevention-sla", lockAtMostFor = "PT4M")
    public void tick() {
        // Unscoped discovery of which organizations have something due (the index is partial on exactly this).
        List<String> orgs = jdbc.sql("SELECT DISTINCT \"organizationId\" FROM \"LpCase\" WHERE state <> 'closed' AND"
                + " \"acknowledgedAt\" IS NULL AND \"slaBreachedAt\" IS NULL AND \"dueAt\" < CURRENT_TIMESTAMP")
                .query(String.class).list();
        for (String orgId : orgs) {
            try {
                TenantContext.run(TenantContext.TenantStore.organization(orgId), () -> {
                    int marked = cases.markSlaBreaches();
                    if (marked > 0) {
                        log.info("loss prevention SLA org {}: {} case(s) past due", orgId, marked);
                    }
                });
            } catch (RuntimeException err) {
                log.error("loss prevention SLA failed for org {}: {}", orgId, err.toString());
                metrics.jobFailed("loss-prevention-sla");
            }
        }
    }
}
