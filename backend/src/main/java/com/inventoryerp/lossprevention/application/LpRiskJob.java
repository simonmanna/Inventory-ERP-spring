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
 * Nightly investigation-priority assessments (AI-1, ADR-S102): the last 30 days up to yesterday, for every active
 * organization with POS events in that time. ShedLock-guarded; one failing organization never stops the others.
 */
@Component
@ConditionalOnExpression("${app.jobs.enabled:true} and ${app.modules.lossprevention:false}")
public class LpRiskJob {

    private static final Logger log = LoggerFactory.getLogger(LpRiskJob.class);

    private final JdbcClient jdbc;
    private final LpRiskService risk;
    private final JobMetrics metrics;

    public LpRiskJob(JdbcClient jdbc, LpRiskService risk, JobMetrics metrics) {
        this.jdbc = jdbc;
        this.risk = risk;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${app.lossprevention.risk-cron:0 30 3 * * *}")
    @SchedulerLock(name = "loss-prevention-risk", lockAtMostFor = "PT30M")
    public void tick() {
        List<String> orgs = jdbc.sql("SELECT DISTINCT e.\"organizationId\" FROM \"LpEvent\" e JOIN \"Organization\" o"
                + " ON o.id = e.\"organizationId\" WHERE e.type = 'sale.completed' AND e.\"businessDate\" >="
                + " company_today() - 31 AND o.\"deletedAt\" IS NULL AND o.status::text = 'active'")
                .query(String.class).list();
        for (String orgId : orgs) {
            try {
                TenantContext.run(TenantContext.TenantStore.organization(orgId), () -> {
                    Object assessed = risk.computeRecent().get("assessed");
                    log.info("loss prevention risk org {}: {} assessment(s)", orgId, assessed);
                });
            } catch (RuntimeException err) {
                log.error("loss prevention risk failed for org {}: {}", orgId, err.toString());
                metrics.jobFailed("loss-prevention-risk");
            }
        }
    }
}
