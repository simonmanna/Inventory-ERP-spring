-- Accounting Wave D (D7, readiness review 2026-12-14): the report of the last ledger integrity run, one row per
-- organisation. The nightly check (LedgerIntegrityMonitor) and POST /reports/accounting/integrity/run write it;
-- GET /reports/accounting/integrity reads it instead of scanning the ledger on every request. Each check keeps at
-- most 200 rows; its "failures" keeps the full count. Nothing here corrects data. The report is kept as written
-- (JSON, not JSONB): it is only stored and served, and the served text is then the text a live report would have.
CREATE TABLE "LedgerIntegrityRun" (
    "organizationId" TEXT PRIMARY KEY REFERENCES "Organization" (id) ON DELETE CASCADE,
    "checkedAt"      TIMESTAMP(3) NOT NULL,
    ok               BOOLEAN      NOT NULL,
    report           JSON         NOT NULL
);

-- Standard tenant policy (V214, as in V650), like every table with an organizationId column.
DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['LedgerIntegrityRun'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
