-- V814: AI-4 (ADR-S102). Correlation of what was recorded with what was observed, in shadow mode: written beside the
-- engines, read by a comparison report and the POS-to-Service compliance figure, never by an engine (yet).
ALTER TABLE "LpEvent" ADD COLUMN "correlationId" TEXT;
ALTER TABLE "LpEvent" ADD COLUMN "causationId" TEXT;
CREATE INDEX "LpEvent_correlation_idx" ON "LpEvent" ("organizationId", "correlationId") WHERE "correlationId" IS NOT NULL;

CREATE TABLE "LpCorrelation" (
    id                 TEXT          NOT NULL PRIMARY KEY,
    "organizationId"   TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "branchId"         TEXT          NOT NULL,
    "businessDate"     DATE          NOT NULL,
    -- drawer_open: a drawer seen open; service: a customer seen served; reversal_presence: a refund/void/cancel at a
    -- till with a checkout camera.
    type               TEXT          NOT NULL CHECK (type IN ('drawer_open', 'service', 'reversal_presence')),
    status             TEXT          NOT NULL CHECK (status IN ('pending', 'matched', 'partially_matched', 'unmatched',
                                         'requires_review', 'expired', 'superseded')),
    "matchScore"       NUMERIC(5, 4) NOT NULL CHECK ("matchScore" >= 0 AND "matchScore" <= 1),
    "keyEventId"       TEXT          NOT NULL,
    "tillId"           TEXT,
    "occurredAt"       TIMESTAMP(3)  NOT NULL,
    observed           NUMERIC(20, 6),
    recorded           NUMERIC(20, 6),
    variance           NUMERIC(20, 6),
    explanation        TEXT          NOT NULL,
    detail             JSONB         NOT NULL DEFAULT '{}'::jsonb,
    "policyVersion"    TEXT          NOT NULL,
    "evaluatedAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "LpCorrelation_window_idx" ON "LpCorrelation" ("organizationId", "branchId", "businessDate", status);

CREATE TABLE "LpCorrelationItem" (
    id                 TEXT          NOT NULL PRIMARY KEY,
    "organizationId"   TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "correlationId"    TEXT          NOT NULL REFERENCES "LpCorrelation" (id) ON DELETE CASCADE,
    "eventId"          TEXT          NOT NULL REFERENCES "LpEvent" (id) ON DELETE CASCADE,
    role               TEXT          NOT NULL CHECK (role IN ('observation', 'record', 'explanation', 'context')),
    contribution       NUMERIC(5, 4)
);
CREATE INDEX "LpCorrelationItem_correlation_idx" ON "LpCorrelationItem" ("correlationId");
CREATE INDEX "LpCorrelationItem_event_idx" ON "LpCorrelationItem" ("eventId");

ALTER TABLE "LpCorrelation" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "LpCorrelation"
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));
ALTER TABLE "LpCorrelationItem" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "LpCorrelationItem"
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));
