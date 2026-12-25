package com.inventoryerp.crm.application;

import java.time.Duration;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Sends marketing messages every quarter of a minute and looks for due follow-ups every quarter of an hour (ADR-S109). */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
class CrmMarketingJobs {

    /** A run ends by itself after this time; what is left waits for the next one. */
    private static final Duration BUDGET = Duration.ofSeconds(50);

    private final CrmMarketingDispatcher dispatcher;

    CrmMarketingJobs(CrmMarketingDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Scheduled(cron = "${app.crm.marketing.send-cron:*/15 * * * * *}")
    @SchedulerLock(name = "crm-marketing-send", lockAtMostFor = "PT5M")
    public void send() {
        dispatcher.run(BUDGET);
    }

    @Scheduled(cron = "${app.crm.marketing.follow-up-cron:20 */15 * * * *}")
    @SchedulerLock(name = "crm-marketing-follow-ups", lockAtMostFor = "PT10M")
    public void followUps() {
        dispatcher.runFollowUps();
    }
}
