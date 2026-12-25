package com.inventoryerp.decision.application;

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

/** Runs {@link DcRetentionService} every night for each company that has Decision Center baselines (DC-RET-1). */
@Component
@ConditionalOnExpression("${app.jobs.enabled:true} and ${app.modules.decision:false}")
public class DcRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(DcRetentionJob.class);

    private final JdbcClient jdbc;
    private final DcRetentionService retention;
    private final ModuleAccess modules;
    private final JobMetrics metrics;

    public DcRetentionJob(JdbcClient jdbc, DcRetentionService retention, ModuleAccess modules, JobMetrics metrics) {
        this.jdbc = jdbc;
        this.retention = retention;
        this.modules = modules;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${app.decision.retention-cron:0 40 3 * * *}")
    @SchedulerLock(name = "decision-retention", lockAtMostFor = "PT1H")
    public void tick() {
        List<String> orgs = jdbc.sql("""
                SELECT o.id FROM "Organization" o
                 WHERE o."deletedAt" IS NULL
                   AND EXISTS (SELECT 1 FROM "DcBaselineSnapshot" b WHERE b."organizationId" = o.id)
                 ORDER BY o.id""").query(String.class).list();
        for (String org : orgs) {
            try {
                TenantContext.run(TenantStore.organization(org), () -> {
                    if (modules.allowed("decision")) {
                        retention.purge();
                    }
                });
            } catch (RuntimeException err) {
                log.error("decision retention failed for org {}: {}", org, err.toString());
                metrics.jobFailed("decision-retention");
            }
        }
    }
}
