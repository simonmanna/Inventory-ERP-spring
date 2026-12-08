-- ADR-S103: the fixed-asset ledger. The register and the general ledger were written by separate code paths and drifted
-- (readiness review 2026-12-08, F1-F11). From now on every movement of an asset's book value writes one AssetBookEntry
-- row in the same transaction as its journal entry; the register, the reconciliation report and integrity check I10
-- sum these rows. Rows are never changed or deleted: a correction is a 'reversal' row that negates the original.

CREATE TABLE "AssetBookEntry" (
    id                      TEXT PRIMARY KEY,
    "organizationId"        TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "assetId"               TEXT           NOT NULL REFERENCES "Asset" (id) ON DELETE CASCADE,
    kind                    TEXT           NOT NULL,
    "entryDate"             DATE           NOT NULL,
    -- Depreciation month (YYYY-MM) of a 'depreciation' row; for an 'opening' row, the month depreciation is recorded
    -- through; for a 'revaluation' row, the last month settled before it (later months depreciate the revalued
    -- amount). Rows back-filled from free-text periods keep their text (the first 7 characters are the month).
    period                  TEXT,
    -- Deltas of the asset's balances: gross carrying amount (cost or revalued amount), accumulated depreciation,
    -- accumulated impairment, revaluation surplus (equity) and losses recognised in profit or loss that a later
    -- revaluation increase or impairment reversal gives back through profit or loss (IAS 16.39, IAS 36.119).
    gross                   NUMERIC(18, 2) NOT NULL DEFAULT 0,
    depreciation            NUMERIC(18, 2) NOT NULL DEFAULT 0,
    impairment              NUMERIC(18, 2) NOT NULL DEFAULT 0,
    surplus                 NUMERIC(18, 2) NOT NULL DEFAULT 0,
    "lossInProfit"          NUMERIC(18, 2) NOT NULL DEFAULT 0,
    -- Useful life consumed: months charged, and units for units of production.
    months                  INTEGER        NOT NULL DEFAULT 0,
    units                   NUMERIC(18, 6) NOT NULL DEFAULT 0,
    -- The accounts the gross, the accumulated depreciation and the accumulated impairment of this row sit on.
    "costAccountId"         TEXT REFERENCES "Account" (id),
    "depreciationAccountId" TEXT REFERENCES "Account" (id),
    "impairmentAccountId"   TEXT REFERENCES "Account" (id),
    "sourceType"            TEXT           NOT NULL,
    "sourceId"              TEXT,
    "journalEntryId"        TEXT REFERENCES "JournalEntry" (id),
    "reversalOfId"          TEXT REFERENCES "AssetBookEntry" (id),
    "reversedAt"            TIMESTAMP(3),
    notes                   TEXT,
    "createdBy"             TEXT,
    "createdAt"             TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- Recording order (rows written in one transaction share its timestamp): "latest movement" = max (createdAt, seq).
    seq                     BIGSERIAL      NOT NULL,
    CONSTRAINT "AssetBookEntry_kind" CHECK (kind IN ('capitalisation', 'cost_adjustment', 'opening', 'depreciation',
        'impairment', 'impairment_reversal', 'revaluation', 'disposal', 'reversal')),
    CONSTRAINT "AssetBookEntry_period" CHECK (period IS NULL OR period ~ '^\d{4}-\d{2}'),
    CONSTRAINT "AssetBookEntry_reversal" CHECK ((kind = 'reversal') = ("reversalOfId" IS NOT NULL))
);
CREATE INDEX "AssetBookEntry_asset_idx" ON "AssetBookEntry" ("organizationId", "assetId", "entryDate");
CREATE INDEX "AssetBookEntry_source_idx" ON "AssetBookEntry" ("sourceType", "sourceId");
CREATE INDEX "AssetBookEntry_journal_idx" ON "AssetBookEntry" ("journalEntryId");
-- One reversal per row; one live depreciation row per asset and month; one live capitalisation per asset. (A disposal
-- or revaluation may write one row per account it clears; AssetDisposal keeps one live disposal per asset.)
CREATE UNIQUE INDEX "AssetBookEntry_reversal_key" ON "AssetBookEntry" ("reversalOfId") WHERE "reversalOfId" IS NOT NULL;
CREATE UNIQUE INDEX "AssetBookEntry_month_key" ON "AssetBookEntry" ("assetId", period)
    WHERE kind = 'depreciation' AND "reversedAt" IS NULL;
CREATE UNIQUE INDEX "AssetBookEntry_capitalisation_key" ON "AssetBookEntry" ("assetId")
    WHERE kind IN ('capitalisation', 'opening') AND "reversedAt" IS NULL;

ALTER TABLE "AssetBookEntry" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "AssetBookEntry"
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true));

-- Append-only: an update may only stamp "reversedAt" once (the reversal row carries the correction); no delete. The
-- maintenance purge bypass is the one used by every evidence table (V470).
CREATE OR REPLACE FUNCTION public.guard_asset_book_entry() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  IF TG_OP = 'UPDATE' AND OLD."reversedAt" IS NULL AND NEW."reversedAt" IS NOT NULL
     AND (NEW.id, NEW."organizationId", NEW."assetId", NEW.kind, NEW."entryDate", NEW.period, NEW.gross,
          NEW.depreciation, NEW.impairment, NEW.surplus, NEW."lossInProfit", NEW.months, NEW.units,
          NEW."costAccountId", NEW."depreciationAccountId", NEW."impairmentAccountId", NEW."sourceType",
          NEW."sourceId", NEW."journalEntryId", NEW."reversalOfId", NEW.notes, NEW."createdBy", NEW."createdAt", NEW.seq)
         IS NOT DISTINCT FROM
         (OLD.id, OLD."organizationId", OLD."assetId", OLD.kind, OLD."entryDate", OLD.period, OLD.gross,
          OLD.depreciation, OLD.impairment, OLD.surplus, OLD."lossInProfit", OLD.months, OLD.units,
          OLD."costAccountId", OLD."depreciationAccountId", OLD."impairmentAccountId", OLD."sourceType",
          OLD."sourceId", OLD."journalEntryId", OLD."reversalOfId", OLD.notes, OLD."createdBy", OLD."createdAt", OLD.seq) THEN
    RETURN NEW;
  END IF;
  RAISE EXCEPTION 'AssetBookEntry % is fixed-asset ledger evidence and cannot be %; record a reversal instead',
    OLD.id, lower(TG_OP) USING ERRCODE = 'integrity_constraint_violation';
END $$;
CREATE TRIGGER asset_book_entry_guard BEFORE UPDATE OR DELETE ON "AssetBookEntry"
    FOR EACH ROW EXECUTE FUNCTION public.guard_asset_book_entry();

-- An asset is capitalised when its cost is on the books (acquisition, CIP capitalisation, go-live import, or an
-- acquisition stating the cost was already posted). Only capitalised assets depreciate, revalue, impair or post a
-- disposal; the others are register-only (custody tracking).
ALTER TABLE "Asset" ADD COLUMN capitalised BOOLEAN NOT NULL DEFAULT false;

-- Per-category GL accounts (fallback: the account mappings fixed_asset_valuation, accumulated_depreciation,
-- depreciation_expense).
ALTER TABLE "AssetCategory" ADD COLUMN "assetAccountId" TEXT REFERENCES "Account" (id);
ALTER TABLE "AssetCategory" ADD COLUMN "accumulatedDepreciationAccountId" TEXT REFERENCES "Account" (id);
ALTER TABLE "AssetCategory" ADD COLUMN "depreciationExpenseAccountId" TEXT REFERENCES "Account" (id);

-- Acquisition: foreign-currency cost, and the "cost already posted" mode (the supplier bill debited the fixed asset
-- account itself, so capitalising posts no second entry).
ALTER TABLE "AssetAcquisition" ADD COLUMN "currencyId" TEXT REFERENCES "Currency" (id);
ALTER TABLE "AssetAcquisition" ADD COLUMN "exchangeRate" NUMERIC(20, 10);
ALTER TABLE "AssetAcquisition" ADD COLUMN "costAlreadyPosted" BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE "AssetAcquisition" ADD COLUMN "journalEntryId" TEXT REFERENCES "JournalEntry" (id);

-- Disposal: where the proceeds went (owner decision D3: a bank / cash account, or the disposal clearing account that
-- the buyer's invoice clears), the journal entry, and a reversal. A reversed disposal no longer blocks a new one.
ALTER TABLE "AssetDisposal" ADD COLUMN "proceedsMode" TEXT;
ALTER TABLE "AssetDisposal" ADD COLUMN "proceedsAccountId" TEXT REFERENCES "Account" (id);
ALTER TABLE "AssetDisposal" ADD COLUMN "buyerId" TEXT REFERENCES "Partner" (id);
ALTER TABLE "AssetDisposal" ADD COLUMN "taxId" TEXT;
ALTER TABLE "AssetDisposal" ADD COLUMN "invoiceId" TEXT;
ALTER TABLE "AssetDisposal" ADD COLUMN "journalEntryId" TEXT REFERENCES "JournalEntry" (id);
ALTER TABLE "AssetDisposal" ADD COLUMN "statusBefore" TEXT;
ALTER TABLE "AssetDisposal" ADD COLUMN "reversedAt" TIMESTAMP(3);
ALTER TABLE "AssetDisposal" ADD COLUMN "reversedBy" TEXT;
ALTER TABLE "AssetDisposal" ADD COLUMN "reversalEntryId" TEXT REFERENCES "JournalEntry" (id);
ALTER TABLE "AssetDisposal" ADD CONSTRAINT "AssetDisposal_proceeds_mode" CHECK ("proceedsMode" IS NULL
    OR "proceedsMode" IN ('cash', 'invoice'));
DROP INDEX IF EXISTS "AssetDisposal_assetId_key";
CREATE UNIQUE INDEX "AssetDisposal_assetId_key" ON "AssetDisposal" ("assetId") WHERE "reversedAt" IS NULL;

-- Revaluation: the journal entry, the surplus / loss split, and a reversal.
ALTER TABLE "AssetRevaluation" ADD COLUMN "journalEntryId" TEXT REFERENCES "JournalEntry" (id);
ALTER TABLE "AssetRevaluation" ADD COLUMN "reversedAt" TIMESTAMP(3);
ALTER TABLE "AssetRevaluation" ADD COLUMN "reversedBy" TEXT;
ALTER TABLE "AssetRevaluation" ADD COLUMN "reversalEntryId" TEXT REFERENCES "JournalEntry" (id);

-- The buyer's invoice of a disposal (decision D3) is a customer document owned by the fixed-asset module.
ALTER TABLE "Document" DROP CONSTRAINT IF EXISTS "Document_source_kind_value_check";
ALTER TABLE "Document" ADD CONSTRAINT "Document_source_kind_value_check" CHECK ("sourceKind" IS NULL OR "sourceKind" IN (
    'sale', 'sale_down_payment', 'sale_milestone', 'quotation', 'project_contract', 'collections_fee', 'fleet_delivery',
    'fleet_charges', 'recurring', 'opening_balance', 'counterpart', 'credit', 'manual', 'asset_disposal'));
