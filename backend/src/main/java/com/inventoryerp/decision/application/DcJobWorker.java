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

/**
 * The scheduled side of the Decision Center jobs: polls the queue (several instances may poll; each job goes to one,
 * SKIP LOCKED), recovers expired leases (DC-JOB-3) and queues the nightly forecast of every company that uses the
 * module (DC-FC-9) and the nightly scoring of demand and customers (DC-DEM, DC-CUS).
 */
@Component
@ConditionalOnExpression("${app.jobs.enabled:true} and ${app.modules.decision:false}")
public class DcJobWorker {

    private static final Logger log = LoggerFactory.getLogger(DcJobWorker.class);
    private static final int PER_POLL = 5;

    private final DcJobRunner runner;
    private final DcJobs jobs;
    private final DcForecastService forecasts;
    private final DcIntelligenceService intelligence;
    private final JdbcClient jdbc;
    private final ModuleAccess modules;
    private final JobMetrics metrics;

    public DcJobWorker(DcJobRunner runner, DcJobs jobs, DcForecastService forecasts,
            DcIntelligenceService intelligence, JdbcClient jdbc, ModuleAccess modules, JobMetrics metrics) {
        this.runner = runner;
        this.jobs = jobs;
        this.forecasts = forecasts;
        this.intelligence = intelligence;
        this.jdbc = jdbc;
        this.modules = modules;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${app.decision.job-poll:PT15S}", initialDelayString = "PT30S")
    public void poll() {
        for (int i = 0; i < PER_POLL && runner.runOnce(); i++) {
            // one job per round
        }
    }

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
    @SchedulerLock(name = "decision-job-recovery", lockAtMostFor = "PT5M")
    public void recover() {
        int n = jobs.recover();
        if (n > 0) {
            log.warn("decision jobs: {} expired lease(s) taken back", n);
        }
    }

    @Scheduled(cron = "${app.decision.forecast-cron:0 10 4 * * *}")
    @SchedulerLock(name = "decision-forecast-nightly", lockAtMostFor = "PT30M")
    public void nightly() {
        List<String> orgs = jdbc.sql("""
                SELECT o.id FROM "Organization" o
                 WHERE o."deletedAt" IS NULL
                   AND EXISTS (SELECT 1 FROM "DcBaselineSnapshot" b WHERE b."organizationId" = o.id)
                 ORDER BY o.id""").query(String.class).list();
        for (String org : orgs) {
            try {
                TenantContext.run(TenantStore.organization(org), () -> {
                    if (modules.allowed("decision") && !jobs.active(DcForecastService.KIND)) {
                        forecasts.request(null);
                    }
                    if (modules.allowed("decision") && !jobs.active(DcIntelligenceService.KIND)) {
                        intelligence.request();
                    }
                });
            } catch (RuntimeException err) {
                log.error("decision nightly forecast failed for org {}: {}", org, err.toString());
                metrics.jobFailed("decision-forecast");
            }
        }
    }
}
