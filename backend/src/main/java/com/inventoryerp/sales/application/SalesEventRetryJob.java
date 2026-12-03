package com.inventoryerp.sales.application;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** SF-18: runs {@link SalesEventRetryService} every {@code SALES_EVENT_RETRY_MS} (5 minutes by default). */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class SalesEventRetryJob {

    private final SalesEventRetryService retry;

    public SalesEventRetryJob(SalesEventRetryService retry) {
        this.retry = retry;
    }

    @Scheduled(fixedDelayString = "${SALES_EVENT_RETRY_MS:300000}", initialDelayString = "${SALES_EVENT_RETRY_MS:300000}")
    @SchedulerLock(name = "sales-event-retry", lockAtMostFor = "PT10M")
    public void tick() {
        retry.retryAll();
    }
}
