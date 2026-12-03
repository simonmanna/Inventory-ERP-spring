-- V816: AI-4 (ADR-S102). Replay regression of the shadow correlation: for every cashier-vision day of a period, the
-- engine's findings against the findings the correlations imply, recomputed and as stored. A run is evidence for the
-- owner's switch-over decision; nothing reads it to change engine behaviour. Append-only.
CREATE TABLE "LpReplayRun" (
    id                   TEXT         NOT NULL PRIMARY KEY,
    "organizationId"     TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    -- Null: every branch in the caller's scope.
    "branchId"           TEXT,
    "fromDate"           DATE         NOT NULL,
    "toDate"             DATE         NOT NULL,
    verdict              TEXT         NOT NULL CHECK (verdict IN ('pass', 'fail', 'no_data')),
    days                 INTEGER      NOT NULL,
    "identicalDays"      INTEGER      NOT NULL,
    "differingDays"      INTEGER      NOT NULL,
    "notCorrelatedDays"  INTEGER      NOT NULL,
    observations         INTEGER      NOT NULL,
    "engineVersion"      TEXT         NOT NULL,
    "policyVersion"      TEXT         NOT NULL,
    result               JSONB        NOT NULL DEFAULT '[]'::jsonb,
    "createdById"        TEXT,
    "createdAt"          TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "LpReplayRun_org_idx" ON "LpReplayRun" ("organizationId", "createdAt" DESC);

ALTER TABLE "LpReplayRun" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "LpReplayRun"
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));
CREATE TRIGGER "LpReplayRun_append_only" BEFORE UPDATE ON "LpReplayRun"
    FOR EACH ROW EXECUTE FUNCTION lp_append_only();
