-- V811: AI-1 (ADR-S102). A reconciliation engine for cashier actions judged in context (C12–C19), and the
-- append-only investigation-priority assessments of cashiers (docs/spec/loss-prevention.md "Investigation priority").
-- Additive: the engine list grows; one new table.
ALTER TABLE "LpWindow" DROP CONSTRAINT IF EXISTS "LpWindow_engine_check";
ALTER TABLE "LpWindow" ADD CONSTRAINT "LpWindow_engine_check"
    CHECK (engine IN ('cashier', 'bar', 'cashier_vision', 'bar_pour', 'kitchen_flow', 'service_vision',
        'retail_vision', 'cashier_context'));

-- One assessment of one person over one period, against peers of the same branch and role. A rate per opportunity
-- (per sale handled), never a raw count; fewer opportunities than the minimum is "insufficient_data", not a score.
-- It is an investigation priority, never proof of wrongdoing. Recomputing a period adds a row; the latest counts.
CREATE TABLE "LpRiskAssessment" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "branchId"       TEXT          NOT NULL,
    "subjectType"    TEXT          NOT NULL DEFAULT 'actor' CHECK ("subjectType" IN ('actor')),
    "subjectId"      TEXT          NOT NULL,
    "periodFrom"     DATE          NOT NULL,
    "periodTo"       DATE          NOT NULL,
    "peerGroup"      TEXT          NOT NULL,
    opportunities    INTEGER       NOT NULL CHECK (opportunities >= 0),
    score            NUMERIC(6, 2) CHECK (score IS NULL OR (score >= 0 AND score <= 100)),
    level            TEXT          NOT NULL CHECK (level IN ('insufficient_data', 'low', 'medium', 'high')),
    -- Per metric: rate, peer median, robust z, weight, contribution, and the ledger events behind it.
    contributions    JSONB         NOT NULL DEFAULT '[]'::jsonb,
    "policyVersion"  TEXT          NOT NULL,
    "computedAt"     TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "LpRiskAssessment_period_order_check" CHECK ("periodTo" >= "periodFrom"),
    CONSTRAINT "LpRiskAssessment_level_score_check" CHECK ((level = 'insufficient_data') = (score IS NULL))
);
CREATE INDEX "LpRiskAssessment_lookup_idx" ON "LpRiskAssessment"
    ("organizationId", "branchId", "periodFrom", "periodTo", "subjectId", "computedAt" DESC);

CREATE TRIGGER "LpRiskAssessment_append_only" BEFORE UPDATE ON "LpRiskAssessment"
    FOR EACH ROW EXECUTE FUNCTION lp_append_only();

ALTER TABLE "LpRiskAssessment" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "LpRiskAssessment"
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));
