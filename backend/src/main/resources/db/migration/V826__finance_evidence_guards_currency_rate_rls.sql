-- Wave C (C5, accounting readiness 2026-12-03).
--
-- 1. Settlement, revaluation and reversal records are evidence of a posting: no application path edits or deletes them
--    except a VAT settlement being undone once (reversedAt / reversedBy / reversalJournalEntryId set while still empty)
--    and an FX revaluation re-stated while its period is open.
--    Same escape as the other evidence tables (an operator-run organization purge, app.evidence_purge).
CREATE OR REPLACE FUNCTION guard_tax_settlement() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  IF TG_OP = 'UPDATE' AND OLD."reversedAt" IS NULL
     AND NOT evidence_row_changed(to_jsonb(OLD), to_jsonb(NEW),
                                  ARRAY['reversedAt', 'reversedBy', 'reversalJournalEntryId']) THEN
    RETURN NEW;
  END IF;
  RAISE EXCEPTION 'TaxSettlement % is settlement evidence and cannot be %; reverse the settlement instead', OLD.id,
    lower(TG_OP) USING ERRCODE = 'integrity_constraint_violation';
END $$;

DROP TRIGGER IF EXISTS "TaxSettlement_evidence" ON "TaxSettlement";
CREATE TRIGGER "TaxSettlement_evidence" BEFORE UPDATE OR DELETE ON "TaxSettlement"
    FOR EACH ROW EXECUTE FUNCTION guard_tax_settlement();

CREATE OR REPLACE FUNCTION guard_finance_append_only() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  RAISE EXCEPTION '% % is posting evidence and cannot be %', TG_TABLE_NAME, OLD.id, lower(TG_OP)
    USING ERRCODE = 'integrity_constraint_violation';
END $$;

-- A period's revaluation row is re-stated by each run while the period is open (RevaluationService upserts it), so
-- FxRevaluation refuses a delete always and an update once its period is closed or locked.
CREATE OR REPLACE FUNCTION guard_fx_revaluation() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  IF TG_OP = 'UPDATE' AND NEW."fiscalPeriodId" IS NOT DISTINCT FROM OLD."fiscalPeriodId"
     AND NEW."organizationId" = OLD."organizationId"
     AND EXISTS (SELECT 1 FROM "FiscalPeriod" p WHERE p.id = OLD."fiscalPeriodId" AND p.status::text = 'open') THEN
    RETURN NEW;
  END IF;
  RAISE EXCEPTION 'FxRevaluation % is posting evidence and cannot be % (its period is closed, or rows are never deleted)',
    OLD.id, lower(TG_OP) USING ERRCODE = 'integrity_constraint_violation';
END $$;

DROP TRIGGER IF EXISTS "FxRevaluation_append_only" ON "FxRevaluation";
DROP TRIGGER IF EXISTS "FxRevaluation_evidence" ON "FxRevaluation";
CREATE TRIGGER "FxRevaluation_evidence" BEFORE UPDATE OR DELETE ON "FxRevaluation"
    FOR EACH ROW EXECUTE FUNCTION guard_fx_revaluation();

DROP TRIGGER IF EXISTS "DocumentReversal_append_only" ON "DocumentReversal";
CREATE TRIGGER "DocumentReversal_append_only" BEFORE UPDATE OR DELETE ON "DocumentReversal"
    FOR EACH ROW EXECUTE FUNCTION guard_finance_append_only();

-- 2. CurrencyRate (V320): the one policy let a company read the shared rates (organizationId NULL), and so also update
--    and delete them for every company. Reading stays as it was; writing is limited to the company's own rows (or a
--    system context without app.org_id, as the rate feed and the seed run).
DROP POLICY IF EXISTS tenant_isolation ON "CurrencyRate";
DROP POLICY IF EXISTS currency_rate_read ON "CurrencyRate";
DROP POLICY IF EXISTS currency_rate_write ON "CurrencyRate";
CREATE POLICY currency_rate_read ON "CurrencyRate" FOR SELECT
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true)
        OR "organizationId" IS NULL);
-- Named tenant_isolation like every tenant table's policy (TenantRowSecurityIT); permissive, so reads are
-- the union with currency_rate_read and writes are this policy alone.
CREATE POLICY tenant_isolation ON "CurrencyRate" FOR ALL
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));
