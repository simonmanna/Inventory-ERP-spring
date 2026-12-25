-- Decision Center DC-5 (ADR-S107, docs/spec/decision-center.md): insights (anomalies, profit leakage, early warnings)
-- and the Business Health Scorecard, written by the nightly scoring job; health weights per company. New tables only;
-- no existing row changes.

-- DC-INS-1..9: one row per finding of one scoring job. "audience" says which permission may read it (finance figures,
-- customer data, or stock only); "evidence" holds the series, the rule's numbers and record links.
CREATE TABLE "DcInsight" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "jobId"          TEXT          NOT NULL REFERENCES "DcJob" (id) ON DELETE CASCADE,
    "asOf"           DATE          NOT NULL,
    kind             TEXT          NOT NULL CHECK (kind IN ('anomaly', 'leakage', 'warning')),
    rule             TEXT          NOT NULL,
    severity         TEXT          NOT NULL CHECK (severity IN ('info', 'warning', 'critical')),
    audience         TEXT          NOT NULL CHECK (audience IN ('finance', 'customers', 'view')),
    "subjectType"    TEXT          NOT NULL,
    "subjectId"      TEXT          NOT NULL,
    "subjectName"    TEXT,
    period           TEXT,
    value            NUMERIC(20,4),
    expected         NUMERIC(20,4),
    impact           NUMERIC(18,2),
    evidence         JSONB         NOT NULL DEFAULT '{}'::jsonb,
    "formulaVersion" TEXT          NOT NULL,
    UNIQUE ("jobId", rule, "subjectId")
);
CREATE INDEX "DcInsight_org_job_idx" ON "DcInsight" ("organizationId", "jobId", severity);

-- DC-HLT-1..6: the scorecard of one scoring job: per area its KPIs (value, score 0-100, the formula's anchors) and
-- score. The overall score is computed when read, from the areas and the company's current weights (DC-HLT-4). A row
-- outlives its job (the month-on-month trend needs last month's card); retention keeps the newest card of each month.
CREATE TABLE "DcHealthScore" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "jobId"          TEXT          UNIQUE REFERENCES "DcJob" (id) ON DELETE SET NULL,
    "asOf"           DATE          NOT NULL,
    month            TEXT          NOT NULL,
    areas            JSONB         NOT NULL,
    overall          NUMERIC(5,1),
    coverage         NUMERIC(5,4)  NOT NULL,
    "formulaVersion" TEXT          NOT NULL
);
CREATE INDEX "DcHealthScore_org_month_idx" ON "DcHealthScore" ("organizationId", month);

-- DC-HLT-4: weight of each area in the overall score; a row exists only where somebody changed the default.
CREATE TABLE "DcHealthWeight" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    area             TEXT          NOT NULL CHECK (area IN ('financial', 'sales', 'inventory', 'customer',
                                                            'operational', 'supplier', 'growth')),
    weight           SMALLINT      NOT NULL CHECK (weight BETWEEN 0 AND 100),
    "updatedAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT,
    UNIQUE ("organizationId", area)
);

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcInsight', 'DcHealthScore', 'DcHealthWeight'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
