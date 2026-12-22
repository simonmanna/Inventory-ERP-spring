-- Decision Center DC-6 (ADR-S107, docs/spec/decision-center.md): Monte Carlo runs as background jobs, the Decision
-- Register with expected / baseline / actual figures per month, and the recommendations of the Action Board. New tables
-- and one widened CHECK on a Decision Center table; no existing row changes.

ALTER TABLE "DcJob" DROP CONSTRAINT IF EXISTS "DcJob_kind_check";
ALTER TABLE "DcJob" ADD CONSTRAINT "DcJob_kind_check" CHECK (kind IN ('forecast', 'scores', 'montecarlo'));

-- DC-ACT-1..5: one row per recommendation source (an insight's rule and subject, a weak health area); kept across
-- nightly runs so that a dismissal or acceptance stays. "active" = produced by the latest scoring run.
CREATE TABLE "DcRecommendation" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "sourceKey"      TEXT          NOT NULL,
    source           TEXT          NOT NULL CHECK (source IN ('insight', 'health')),
    action           TEXT          NOT NULL,
    audience         TEXT          NOT NULL CHECK (audience IN ('finance', 'customers', 'view')),
    "subjectType"    TEXT,
    "subjectId"      TEXT,
    "subjectName"    TEXT,
    "horizonMonths"  SMALLINT      NOT NULL CHECK ("horizonMonths" IN (3, 6, 12)),
    impact           NUMERIC(18,2),
    confidence       TEXT          NOT NULL CHECK (confidence IN ('low', 'medium', 'high')),
    urgency          TEXT          NOT NULL CHECK (urgency IN ('info', 'warning', 'critical')),
    rank             NUMERIC(20,4) NOT NULL,
    evidence         JSONB         NOT NULL DEFAULT '{}'::jsonb,
    status           TEXT          NOT NULL DEFAULT 'proposed' CHECK (status IN ('proposed', 'accepted', 'dismissed',
                                                                                 'registered')),
    active           BOOLEAN       NOT NULL DEFAULT true,
    "lastJobId"      TEXT,
    note             TEXT,
    "decisionId"     TEXT,
    "statusAt"       TIMESTAMP(3),
    "statusBy"       TEXT,
    "createdAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "formulaVersion" TEXT          NOT NULL,
    UNIQUE ("organizationId", "sourceKey")
);
CREATE INDEX "DcRecommendation_org_active_idx" ON "DcRecommendation" ("organizationId", active, status, rank DESC);

-- DC-DEC-1..8: a decision and its life: draft → submitted → approved / rejected → implemented → reviewed (or
-- cancelled before approval). With an approval workflow for entity type "decision" the approvals inbox decides
-- ("approvalRequestId"); without one the approver is never the person who submitted it.
CREATE TABLE "DcDecision" (
    id                   TEXT          NOT NULL PRIMARY KEY,
    "organizationId"     TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    title                TEXT          NOT NULL CHECK (length(title) BETWEEN 1 AND 200),
    justification        TEXT,
    "ownerId"            TEXT,
    "scenarioRunId"      TEXT          REFERENCES "DcScenarioRun" (id) ON DELETE SET NULL,
    "recommendationId"   TEXT          REFERENCES "DcRecommendation" (id) ON DELETE SET NULL,
    status               TEXT          NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'submitted', 'approved',
                                                                                 'rejected', 'implemented', 'reviewed',
                                                                                 'cancelled')),
    "implementationDate" DATE,
    "reviewDate"         DATE,
    "submittedAt"        TIMESTAMP(3),
    "submittedBy"        TEXT,
    "approvalRequestId"  TEXT,
    "decidedAt"          TIMESTAMP(3),
    "decidedBy"          TEXT,
    "decisionNote"       TEXT,
    "implementedAt"      TIMESTAMP(3),
    "implementedBy"      TEXT,
    "reviewedAt"         TIMESTAMP(3),
    "reviewedBy"         TEXT,
    outcome              TEXT,
    lessons              TEXT,
    "createdAt"          TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"          TEXT,
    "updatedAt"          TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "DcDecision_org_status_idx" ON "DcDecision" ("organizationId", status, "reviewDate");

-- DC-DEC-3..6: expected figure per metric and month (with the decision), the baseline forecast frozen at approval
-- (what was expected without it) and the actual, frozen at review.
CREATE TABLE "DcDecisionMetric" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "decisionId"     TEXT          NOT NULL REFERENCES "DcDecision" (id) ON DELETE CASCADE,
    metric           TEXT          NOT NULL CHECK (metric IN ('net_revenue', 'gross_profit', 'net_profit',
                                                              'operating_expense')),
    month            TEXT          NOT NULL CHECK (month ~ '^[0-9]{4}-[0-9]{2}$'),
    expected         NUMERIC(18,2) NOT NULL,
    baseline         NUMERIC(18,2),
    "baselineSource" TEXT,
    actual           NUMERIC(18,2),
    "actualAt"       TIMESTAMP(3),
    UNIQUE ("decisionId", metric, month)
);

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcRecommendation', 'DcDecision', 'DcDecisionMetric'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
