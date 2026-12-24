-- ADR-S110 (moving a company from QuickBooks Desktop): the lists, that is accounts, customers, vendors and items.
--
-- "QuickbooksImportRun" is one import a user started. "QuickbooksLink" says which record here stands for which
-- QuickBooks record, whether it was created or already there. The unique index makes a second import of the same list
-- find what the first one did; the import of old transactions will need the same links.
--
-- New tables only. No existing row changes.

CREATE TABLE "QuickbooksImportRun" (
    id                TEXT PRIMARY KEY,
    "organizationId"  TEXT NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "fileNames"       TEXT NOT NULL,
    "createdById"     TEXT,
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "QuickbooksImportRun_organizationId_createdAt_idx" ON "QuickbooksImportRun" ("organizationId", "createdAt");

CREATE TABLE "QuickbooksLink" (
    id                TEXT PRIMARY KEY,
    "organizationId"  TEXT NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "runId"           TEXT NOT NULL REFERENCES "QuickbooksImportRun" (id) ON DELETE CASCADE,
    kind              TEXT NOT NULL,
    -- the full QuickBooks name ("Parent:Child"), and the same in small letters: QuickBooks does not tell them apart
    name              TEXT NOT NULL,
    "nameKey"         TEXT NOT NULL,
    "quickbooksType"  TEXT,
    -- the Account, Partner or Product
    "recordId"        TEXT NOT NULL,
    created           BOOLEAN NOT NULL,
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "QuickbooksLink_kind_check" CHECK (kind IN ('account', 'customer', 'vendor', 'item'))
);
CREATE UNIQUE INDEX "QuickbooksLink_organizationId_kind_nameKey_key" ON "QuickbooksLink" ("organizationId", kind, "nameKey");
CREATE INDEX "QuickbooksLink_runId_idx" ON "QuickbooksLink" ("runId");

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['QuickbooksImportRun', 'QuickbooksLink'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
