package com.inventoryerp.pos.application;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** ADR-S096: every 5 s, lost relay/server leases become {@code uncertain} and due server print jobs are sent. */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class PosPrintWorker {

    private final PosPrintJobService jobs;

    public PosPrintWorker(PosPrintJobService jobs) {
        this.jobs = jobs;
    }

    @Scheduled(cron = "*/5 * * * * *")
    @SchedulerLock(name = "pos-print-jobs", lockAtMostFor = "PT2M")
    public void run() {
        jobs.processDue();
    }
}
