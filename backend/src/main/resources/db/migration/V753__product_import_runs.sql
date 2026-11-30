-- IIP E3 (not in Nest): product-master import runs.
--
-- One row per imported file. The unique ("organizationId", "importHash") refuses the same rows twice; the whole file
-- creates / updates its products in one transaction, so a run row exists only for a file that applied completely.
-- New table only: no existing row changes.

CREATE TABLE "ProductImportRun" (
    id                 TEXT PRIMARY KEY,
    "organizationId"   TEXT NOT NULL REFERENCES "Organization" (id),
    "runCode"          TEXT NOT NULL,
    "importHash"       TEXT NOT NULL,
    "previewToken"     TEXT NOT NULL,
    "fileName"         TEXT,
    "rowCount"         INTEGER NOT NULL,
    "createdCount"     INTEGER NOT NULL,
    "updatedCount"     INTEGER NOT NULL,
    "createdBy"        TEXT,
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "ProductImportRun_counts" CHECK ("rowCount" > 0 AND "createdCount" >= 0 AND "updatedCount" >= 0)
);
CREATE UNIQUE INDEX "ProductImportRun_org_hash_key" ON "ProductImportRun" ("organizationId", "importHash");
CREATE UNIQUE INDEX "ProductImportRun_org_code_key" ON "ProductImportRun" ("organizationId", "runCode");
CREATE INDEX "ProductImportRun_org_created_idx" ON "ProductImportRun" ("organizationId", "createdAt");

DO $$
DECLARE
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    ALTER TABLE public."ProductImportRun" ENABLE ROW LEVEL SECURITY;
    DROP POLICY IF EXISTS tenant_isolation ON public."ProductImportRun";
    EXECUTE format('CREATE POLICY tenant_isolation ON public."ProductImportRun" USING (%s) WITH CHECK (%s)', expr, expr);
END $$;
