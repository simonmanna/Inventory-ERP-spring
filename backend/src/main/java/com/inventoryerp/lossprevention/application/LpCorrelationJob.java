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

/** AI-4 (ADR-S102): shadow correlation of the last days with cashier-vision windows, nightly. */
@Component
@ConditionalOnExpression("${app.jobs.enabled:true} and ${app.modules.lossprevention:false}")
public class LpCorrelationJob {

    private static final Logger log = LoggerFactory.getLogger(LpCorrelationJob.class);

    private final JdbcClient jdbc;
    private final LpCorrelationService correlation;
    private final JobMetrics metrics;

    public LpCorrelationJob(JdbcClient jdbc, LpCorrelationService correlation, JobMetrics metrics) {
        this.jdbc = jdbc;
        this.correlation = correlation;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${app.lossprevention.correlation-cron:0 0 4 * * *}")
    @SchedulerLock(name = "loss-prevention-correlation", lockAtMostFor = "PT30M")
    public void tick() {
        List<String> orgs = jdbc.sql("SELECT DISTINCT \"organizationId\" FROM \"LpWindow\" WHERE engine = ? AND"
                + " \"businessDate\" >= company_today() - 2").param(LpRuleCatalog.CASHIER_VISION).query(String.class)
                .list();
        for (String orgId : orgs) {
            try {
                TenantContext.run(TenantContext.TenantStore.organization(orgId), () -> log.info(
                        "loss prevention correlation org {}: {} day(s)", orgId, correlation.runRecent()));
            } catch (RuntimeException err) {
                log.error("loss prevention correlation failed for org {}: {}", orgId, err.toString());
                metrics.jobFailed("loss-prevention-correlation");
            }
        }
    }
}
