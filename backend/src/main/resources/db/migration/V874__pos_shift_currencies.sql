-- ADR-S106 (MC-3, rule 11): a shift counts each currency its register keeps a drawer for. The functional currency
-- keeps its columns on "CashSession" ("openingFloat", "closingCounted", ...) with their present meaning; every other
-- currency has one row here: the float it opened with, and at close what the drawer should hold, what was counted and
-- the difference, in the currency and in its carrying value. New table only; no existing row changes.
CREATE TABLE "CashSessionCurrency" (
    id                       TEXT           NOT NULL PRIMARY KEY,
    "organizationId"         TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "cashSessionId"          TEXT           NOT NULL REFERENCES "CashSession" (id),
    "currencyCode"           TEXT           NOT NULL REFERENCES "Currency" (code),
    "accountId"              TEXT           NOT NULL REFERENCES "Account" (id),
    -- what the drawer held when the shift opened (its ledger balance after any opening entry); a drawer an offline
    -- replay overdrew opens below zero, so the count at close puts it right
    "openingFloat"           NUMERIC(20, 6) NOT NULL DEFAULT 0,
    "openingDenomination"    JSONB,
    "closingExpected"        NUMERIC(20, 6),
    "closingCounted"         NUMERIC(20, 6),
    "closingDifference"      NUMERIC(20, 6),
    -- the difference in the company's currency, at the value the ledger moved for it
    "closingDifferenceBase"  NUMERIC(20, 6),
    "closingDenomination"    JSONB,
    "varianceJournalEntryId" TEXT,
    "createdAt"              TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"              TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "CashSessionCurrency_session_currency_key" UNIQUE ("cashSessionId", "currencyCode"),
    CONSTRAINT "CashSessionCurrency_count_check" CHECK ("closingCounted" IS NULL OR "closingCounted" >= 0),
    CONSTRAINT "CashSessionCurrency_closing_check" CHECK (
        ("closingCounted" IS NULL AND "closingExpected" IS NULL AND "closingDifference" IS NULL
            AND "closingDifferenceBase" IS NULL)
        OR ("closingCounted" IS NOT NULL AND "closingExpected" IS NOT NULL
            AND "closingDifference" = "closingCounted" - "closingExpected" AND "closingDifferenceBase" IS NOT NULL))
);
CREATE INDEX "CashSessionCurrency_org_session_idx" ON "CashSessionCurrency" ("organizationId", "cashSessionId");
CREATE INDEX "CashSessionCurrency_account_idx" ON "CashSessionCurrency" ("organizationId", "accountId");

-- A count is evidence: the row of a shift is written at open, completed once at close and never changed after that.
CREATE OR REPLACE FUNCTION guard_cash_session_currency() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'CashSessionCurrency % is shift evidence and cannot be deleted', OLD.id
      USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF OLD."closingCounted" IS NOT NULL THEN
    RAISE EXCEPTION 'CashSessionCurrency %: the % count of a closed shift cannot be changed', OLD.id, OLD."currencyCode"
      USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF NEW."cashSessionId" IS DISTINCT FROM OLD."cashSessionId" OR NEW."currencyCode" IS DISTINCT FROM OLD."currencyCode"
     OR NEW."accountId" IS DISTINCT FROM OLD."accountId" OR NEW."openingFloat" IS DISTINCT FROM OLD."openingFloat"
     OR NEW."organizationId" IS DISTINCT FROM OLD."organizationId" THEN
    RAISE EXCEPTION 'CashSessionCurrency %: the shift, currency, drawer and opening float cannot be changed', OLD.id
      USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER "CashSessionCurrency_guard" BEFORE UPDATE OR DELETE ON "CashSessionCurrency"
    FOR EACH ROW EXECUTE FUNCTION guard_cash_session_currency();

ALTER TABLE "CashSessionCurrency" ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation ON "CashSessionCurrency";
CREATE POLICY tenant_isolation ON "CashSessionCurrency"
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true));
