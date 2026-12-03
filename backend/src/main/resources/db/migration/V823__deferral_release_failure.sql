-- Wave C (C4, accounting readiness 2026-12-03): a deferral slice that fails to post (closed period, locked account,
-- missing mapping) keeps the reason on the slice. Before, it was only logged at WARN and failed again every night
-- unseen. A posted slice clears both columns.
ALTER TABLE "DeferralRelease"
    ADD COLUMN IF NOT EXISTS "lastError"    TEXT,
    ADD COLUMN IF NOT EXISTS "lastFailedAt" TIMESTAMP(3);
