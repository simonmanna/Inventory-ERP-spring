package com.inventoryerp.inventory.application;

import com.inventoryerp.kernel.health.JobMetrics;
import com.inventoryerp.kernel.tenancy.TenantContext;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * IIP E8: every night at 02:45 UTC, ABC classes are recomputed for the organizations that switched
 * {@code inventory.abcAutoRefresh} on (default off). The cycle-count-due alert itself runs with the alert scan.
 */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class AbcRefreshJob {

    private static final Logger log = LoggerFactory.getLogger(AbcRefreshJob.class);

    private final AbcAutomationService automation;
    private final JobMetrics metrics;

    public AbcRefreshJob(AbcAutomationService automation, JobMetrics metrics) {
        this.automation = automation;
        this.metrics = metrics;
    }

    @Scheduled(cron = "0 45 2 * * *", zone = "UTC")
    @SchedulerLock(name = "inventory-abc-refresh", lockAtMostFor = "PT1H")
    public void tick() {
        for (String orgId : automation.organizations()) {
            try {
                int n = TenantContext.run(TenantContext.TenantStore.organization(orgId), automation::refreshIfEnabled);
                if (n > 0) {
                    log.info("Nightly ABC refresh for {}: {} location(s)", orgId, n);
                }
            } catch (RuntimeException e) {
                log.warn("Nightly ABC refresh failed for {}: {}", orgId, e.toString());
                metrics.jobFailed("inventory-abc-refresh");
            }
        }
    }
}
