-- Decision Center DC-1 (ADR-S107, docs/spec/decision-center.md): scenarios, their versions and their runs. Kinds
-- business and pricing come with DC-1; cashflow, working_capital and expansion with DC-2. New tables only; no
-- existing row changes.

-- DC-SCN-7: a scenario is a named set of assumptions on one frozen baseline. Draft scenarios change by new versions;
-- a final scenario is read-only and pins its baseline; archived scenarios are kept until the retention job removes
-- them (DC-RET-1).
CREATE TABLE "DcScenario" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    name             TEXT         NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    description      TEXT,
    kind             TEXT         NOT NULL CHECK (kind IN ('business', 'pricing', 'cashflow', 'working_capital',
                                                             'expansion')),
    status           TEXT         NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'final', 'archived')),
    "baselineId"     TEXT         NOT NULL REFERENCES "DcBaselineSnapshot" (id) ON DELETE RESTRICT,
    "currentVersion" INTEGER      NOT NULL DEFAULT 1 CHECK ("currentVersion" > 0),
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT,
    "finalizedAt"    TIMESTAMP(3),
    "finalizedBy"    TEXT,
    CHECK ((status = 'final') = ("finalizedAt" IS NOT NULL) OR status = 'archived')
);
CREATE INDEX "DcScenario_org_status_idx" ON "DcScenario" ("organizationId", status, "updatedAt" DESC);
CREATE INDEX "DcScenario_baseline_idx" ON "DcScenario" ("baselineId");

-- One row per saved set of assumptions; "assumptions" is canonical JSON, "assumptionsHash" its SHA-256.
CREATE TABLE "DcScenarioVersion" (
    id                TEXT         NOT NULL PRIMARY KEY,
    "organizationId"  TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "scenarioId"      TEXT         NOT NULL REFERENCES "DcScenario" (id) ON DELETE CASCADE,
    version           INTEGER      NOT NULL CHECK (version > 0),
    assumptions       JSONB        NOT NULL,
    "assumptionsHash" TEXT         NOT NULL CHECK (length("assumptionsHash") = 64),
    note              TEXT,
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"       TEXT,
    UNIQUE ("scenarioId", version)
);

-- DC-RULE-3: a run is reproducible. It names the baseline, the version, the engine and its version; "inputs" holds
-- anything else the engine read (pricing: the products' sales in the window), "result" the output; each with its
-- SHA-256. POST /decision/runs/{id}/verify runs it again and compares.
CREATE TABLE "DcScenarioRun" (
    id                TEXT         NOT NULL PRIMARY KEY,
    "organizationId"  TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "scenarioId"      TEXT         NOT NULL REFERENCES "DcScenario" (id) ON DELETE CASCADE,
    version           INTEGER      NOT NULL CHECK (version > 0),
    "baselineId"      TEXT         NOT NULL REFERENCES "DcBaselineSnapshot" (id) ON DELETE RESTRICT,
    engine            TEXT         NOT NULL,
    "engineVersion"   TEXT         NOT NULL,
    seed              BIGINT,
    "assumptionsHash" TEXT         NOT NULL CHECK (length("assumptionsHash") = 64),
    inputs            JSONB,
    "inputsHash"      TEXT         CHECK ("inputsHash" IS NULL OR length("inputsHash") = 64),
    result            JSONB        NOT NULL,
    "resultHash"      TEXT         NOT NULL CHECK (length("resultHash") = 64),
    "durationMs"      INTEGER      NOT NULL CHECK ("durationMs" >= 0),
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"       TEXT,
    FOREIGN KEY ("scenarioId", version) REFERENCES "DcScenarioVersion" ("scenarioId", version) ON DELETE CASCADE
);
CREATE INDEX "DcScenarioRun_scenario_idx" ON "DcScenarioRun" ("scenarioId", "createdAt" DESC);
CREATE INDEX "DcScenarioRun_baseline_idx" ON "DcScenarioRun" ("baselineId");

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcScenario', 'DcScenarioVersion', 'DcScenarioRun'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
