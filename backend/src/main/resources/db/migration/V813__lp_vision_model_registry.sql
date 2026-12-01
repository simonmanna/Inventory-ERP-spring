-- V813: AI-3 (ADR-S102). Which detector models an organization evaluated and approved. The installation's catalog
-- (LP_VISION_MODELS) still says what exists and is signed; this table says whether this organization may run it: a model
-- is evaluated on the organization's own footage, approved by a second person at precision >= 0.90, or retired.
CREATE TABLE "LpVisionModel" (
    id                 TEXT         NOT NULL PRIMARY KEY,
    "organizationId"   TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    version            TEXT         NOT NULL,
    detector           TEXT,
    sha256             TEXT,
    classes            JSONB        NOT NULL DEFAULT '[]'::jsonb,
    -- precision, recall, f1, samples, perClass, dataset, tool (lp-edge-eval) as recorded.
    evaluation         JSONB,
    "evaluatedBy"      TEXT,
    "evaluatedAt"      TIMESTAMP(3),
    state              TEXT         NOT NULL DEFAULT 'draft' CHECK (state IN ('draft', 'approved', 'retired')),
    "approvedBy"       TEXT,
    "approvedAt"       TIMESTAMP(3),
    "retiredBy"        TEXT,
    "retiredAt"        TIMESTAMP(3),
    notes              TEXT,
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "LpVisionModel_org_version_key" UNIQUE ("organizationId", version),
    CONSTRAINT "LpVisionModel_approval_check" CHECK (state <> 'approved' OR ("approvedBy" IS NOT NULL AND evaluation IS NOT NULL))
);

ALTER TABLE "LpVisionModel" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "LpVisionModel"
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true));
