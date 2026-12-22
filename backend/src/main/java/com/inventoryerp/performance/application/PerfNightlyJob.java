package com.inventoryerp.performance.application;

import com.inventoryerp.kernel.health.JobMetrics;
import com.inventoryerp.kernel.modules.ModuleAccess;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.util.List;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Starts the nightly calculation (OPS-1). It looks every hour, because companies have different midnights, and a company
 * is calculated in the first run after its own day has ended; a night that was missed is caught up in the next hour.
 * One company that fails never stops the others.
 */
@Component
@ConditionalOnExpression("${app.jobs.enabled:true} and ${app.modules.performance:false} and ${app.modules.hr:false}")
public class PerfNightlyJob {

    private static final Logger log = LoggerFactory.getLogger(PerfNightlyJob.class);

    private final JdbcClient jdbc;
    private final PerfNightlyService nightly;
    private final ModuleAccess modules;
    private final JobMetrics metrics;

    public PerfNightlyJob(JdbcClient jdbc, PerfNightlyService nightly, ModuleAccess modules, JobMetrics metrics) {
        this.jdbc = jdbc;
        this.nightly = nightly;
        this.modules = modules;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${app.performance.figures-cron:0 20 * * * *}")
    @SchedulerLock(name = "performance-figures", lockAtMostFor = "PT2H")
    public void tick() {
        List<String> orgs = jdbc.sql("""
                SELECT o.id FROM "Organization" o
                 WHERE o."deletedAt" IS NULL AND o.status::text = 'active'
                   AND (EXISTS (SELECT 1 FROM "PerfScorecard" s WHERE s."organizationId" = o.id
                                   AND s.status IN ('draft', 'submitted', 'active', 'review', 'evaluated'))
                        OR EXISTS (SELECT 1 FROM "PerfEvaluation" e WHERE e."organizationId" = o.id AND e.state = 'approved'
                                      AND e."approvedAt" > now() - interval '91 days')
                        OR EXISTS (SELECT 1 FROM "PerfAction" a WHERE a."organizationId" = o.id AND a.status = 'open'))
                 ORDER BY o.id""").query(String.class).list();
        for (String org : orgs) {
            try {
                TenantContext.run(TenantStore.organization(org), () -> {
                    if (modules.allowed(PerformanceModule.NAME)) {
                        nightly.run();
                    }
                });
            } catch (RuntimeException err) {
                log.error("performance figures failed for org {}: {}", org, err.toString());
                metrics.jobFailed("performance-figures");
            }
        }
    }
}
