-- V812: AI-2 (ADR-S102). Case workflow: acknowledgement, a due date by severity, the loss confirmed and recovered,
-- new timeline kinds, and the permissions lp:assign and lp:close (owner decision 2026-12-01). Additive: new nullable
-- columns, a wider CHECK, and two permissions granted to every role that already investigates.

ALTER TABLE "LpCase" ADD COLUMN "acknowledgedAt" TIMESTAMP(3);
ALTER TABLE "LpCase" ADD COLUMN "acknowledgedBy" TEXT;
-- When the case should be acknowledged by (opened + the SLA hours of its severity). Null on cases opened before V812.
ALTER TABLE "LpCase" ADD COLUMN "dueAt" TIMESTAMP(3);
ALTER TABLE "LpCase" ADD COLUMN "slaBreachedAt" TIMESTAMP(3);
-- What the investigation confirmed was lost, and what was got back (in the organization's currency).
ALTER TABLE "LpCase" ADD COLUMN "confirmedLoss" NUMERIC(20, 6) CHECK ("confirmedLoss" IS NULL OR "confirmedLoss" >= 0);
ALTER TABLE "LpCase" ADD COLUMN "recoveredAmount" NUMERIC(20, 6)
    CHECK ("recoveredAmount" IS NULL OR "recoveredAmount" >= 0);
ALTER TABLE "LpCase" ADD COLUMN currency TEXT CHECK (currency IS NULL OR currency ~ '^[A-Z]{3}$');

-- The SLA job looks for open, unacknowledged cases past their due time.
CREATE INDEX "LpCase_sla_idx" ON "LpCase" ("dueAt")
    WHERE "acknowledgedAt" IS NULL AND "slaBreachedAt" IS NULL AND state <> 'closed';

ALTER TABLE "LpCaseEvent" DROP CONSTRAINT IF EXISTS "LpCaseEvent_kind_check";
ALTER TABLE "LpCaseEvent" ADD CONSTRAINT "LpCaseEvent_kind_check" CHECK (kind IN ('opened', 'viewed', 'assigned', 'note',
    'review_started', 'escalated', 'finding_changed', 'finding_withdrawn', 'closed', 'reopened', 'evidence_linked',
    'acknowledged', 'sla_breached', 'loss_recorded', 'notified'));

-- lp:assign and lp:close: every role that holds lp:investigate keeps being able to assign and close.
UPDATE "Role" SET permissions = array_append(permissions, 'lp:assign'), "updatedAt" = CURRENT_TIMESTAMP
WHERE 'lp:investigate' = ANY (permissions) AND NOT ('lp:assign' = ANY (permissions));
UPDATE "Role" SET permissions = array_append(permissions, 'lp:close'), "updatedAt" = CURRENT_TIMESTAMP
WHERE 'lp:investigate' = ANY (permissions) AND NOT ('lp:close' = ANY (permissions));
