-- SF-18: a sales projection that failed on an event (invoice posted, receipt voided, trip delivered, ...) is retried
-- by SalesEventRetryJob every few minutes instead of waiting for the nightly reconciliation.
ALTER TABLE "SalesProcessedEvent" ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE "SalesProcessedEvent" ADD COLUMN "retriedAt" TIMESTAMP(3);

CREATE INDEX "SalesProcessedEvent_failed_idx" ON "SalesProcessedEvent" ("organizationId", "processedAt")
    WHERE status = 'failed';
