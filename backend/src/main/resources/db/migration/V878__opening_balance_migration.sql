-- ADR-S108 (opening balances and financial migration, PR 1): a company's move from its old books.
--
-- "OpeningBalanceMigration" holds the cut-off date, one per company. "OpeningBalanceBatch" is one entry (OB-2026-00007)
-- with who entered, approved and reversed it. "OpeningBalanceLine" is one old invoice, one advance, one balance. Every
-- area a company moves is a kind of line, so suppliers, bank, stock and the others need no tables of their own later.
--
-- New tables, one more value in a check, and a trigger on "JournalEntry" that only acts in a company with a cut-off
-- date. No existing row changes; opening balances that were posted before stay where they are.

CREATE TABLE "OpeningBalanceMigration" (
    id                TEXT PRIMARY KEY,
    "organizationId"  TEXT NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    -- the first day in the ERP: everything before 00:00 on it, in the company's time zone, belongs to the old system
    "cutOffDate"      DATE NOT NULL,
    status            TEXT NOT NULL DEFAULT 'open',
    -- 1, and one more each time a finished migration is opened again
    round             INTEGER NOT NULL DEFAULT 1,
    -- where its opening entries go: kept here, so a later change of the account mapping cannot split a migration
    "equityAccountId" TEXT NOT NULL REFERENCES "Account" (id),
    "journalId"       TEXT NOT NULL REFERENCES "Journal" (id),
    "createdById"     TEXT,
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedById"     TEXT,
    "updatedAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "OpeningBalanceMigration_status_check" CHECK (status IN ('open', 'finished')),
    CONSTRAINT "OpeningBalanceMigration_round_check" CHECK (round >= 1)
);
CREATE UNIQUE INDEX "OpeningBalanceMigration_organizationId_key" ON "OpeningBalanceMigration" ("organizationId");

CREATE TABLE "OpeningBalanceBatch" (
    id                  TEXT PRIMARY KEY,
    "organizationId"    TEXT NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "migrationId"       TEXT NOT NULL REFERENCES "OpeningBalanceMigration" (id) ON DELETE CASCADE,
    round               INTEGER NOT NULL,
    number              TEXT NOT NULL,
    status              TEXT NOT NULL DEFAULT 'waiting_approval',
    -- one more each time its lines change: an approver approves what they have read, not what it became meanwhile
    version             INTEGER NOT NULL DEFAULT 1,
    -- the cut-off date it was entered for: the balances of one day are not those of another
    "cutOffDate"        DATE NOT NULL,
    -- the branch of whoever entered it, as on every document of a user limited to a branch
    "branchId"          TEXT REFERENCES "Branch" (id),
    reference           TEXT,
    notes               TEXT,
    -- everyone who entered or corrected it: with the two-person rule none of them approves it
    "makerIds"          TEXT[] NOT NULL DEFAULT ARRAY[]::TEXT[],
    "approvalRequestId" TEXT,
    "createdById"       TEXT,
    "createdAt"         TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "approvedById"      TEXT,
    "approvedAt"        TIMESTAMP(3),
    "returnedById"      TEXT,
    "returnedAt"        TIMESTAMP(3),
    "returnReason"      TEXT,
    "cancelledById"     TEXT,
    "cancelledAt"       TIMESTAMP(3),
    "cancelReason"      TEXT,
    "reversedById"      TEXT,
    "reversedAt"        TIMESTAMP(3),
    "reversalReason"    TEXT,
    "updatedAt"         TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "OpeningBalanceBatch_status_check"
        CHECK (status IN ('waiting_approval', 'returned', 'posted', 'reversed', 'cancelled')),
    CONSTRAINT "OpeningBalanceBatch_approved_check"
        CHECK (status NOT IN ('posted', 'reversed') OR "approvedAt" IS NOT NULL)
);
CREATE UNIQUE INDEX "OpeningBalanceBatch_org_number_key" ON "OpeningBalanceBatch" ("organizationId", number);
CREATE INDEX "OpeningBalanceBatch_org_status_idx" ON "OpeningBalanceBatch" ("organizationId", status, "createdAt");

CREATE TABLE "OpeningBalanceLine" (
    id                 TEXT PRIMARY KEY,
    "organizationId"   TEXT NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "batchId"          TEXT NOT NULL REFERENCES "OpeningBalanceBatch" (id) ON DELETE CASCADE,
    "lineNumber"       INTEGER NOT NULL,
    area               TEXT NOT NULL,
    status             TEXT NOT NULL DEFAULT 'waiting',
    "partnerId"        TEXT REFERENCES "Partner" (id),
    "accountId"        TEXT REFERENCES "Account" (id),
    -- what the old books show, in its own currency; "baseAmount" is what it posts, in the company's currency at the
    -- cut-off date (an advance whose VAT was declared already posts without that VAT)
    amount             NUMERIC(20, 6) NOT NULL,
    "currencyCode"     TEXT NOT NULL,
    "exchangeRate"     NUMERIC(18, 8) NOT NULL DEFAULT 1,
    "baseAmount"       NUMERIC(20, 6) NOT NULL,
    -- as they were in the old system
    reference          TEXT,
    "oldDate"          DATE,
    "dueDate"          DATE,
    description        TEXT,
    -- an advance: was its VAT declared already, and the evidence for it
    "vatStatus"        TEXT,
    "vatTaxId"         TEXT REFERENCES "Tax" (id),
    "vatAmount"        NUMERIC(20, 6),
    "vatInvoiceNumber" TEXT,
    "vatMonth"         TEXT,
    "vatDecidedById"   TEXT,
    "vatDecidedAt"     TIMESTAMP(3),
    -- a second lump sum of the same customer, asked for in so many words
    "addToExisting"    BOOLEAN NOT NULL DEFAULT false,
    "duplicateKey"     TEXT,
    -- what it posted
    "documentId"       TEXT REFERENCES "Document" (id),
    "depositId"        TEXT REFERENCES "CustomerDeposit" (id),
    "journalEntryId"   TEXT REFERENCES "JournalEntry" (id),
    "reversedById"     TEXT,
    "reversedAt"       TIMESTAMP(3),
    "reversalReason"   TEXT,
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "OpeningBalanceLine_area_check" CHECK (area IN ('customer_debt', 'customer_advance', 'supplier_debt',
        'supplier_advance', 'bank', 'cash', 'stock', 'fixed_asset', 'tax', 'account')),
    CONSTRAINT "OpeningBalanceLine_status_check" CHECK (status IN ('waiting', 'posted', 'reversed', 'cancelled')),
    CONSTRAINT "OpeningBalanceLine_amount_check" CHECK (amount > 0 AND "baseAmount" > 0 AND "exchangeRate" > 0),
    CONSTRAINT "OpeningBalanceLine_partner_check" CHECK (area NOT IN ('customer_debt', 'customer_advance',
        'supplier_debt', 'supplier_advance') OR "partnerId" IS NOT NULL),
    CONSTRAINT "OpeningBalanceLine_posted_check" CHECK (status NOT IN ('posted', 'reversed')
        OR "journalEntryId" IS NOT NULL),
    -- an advance always says where its VAT stands; nothing else does
    CONSTRAINT "OpeningBalanceLine_vat_status_check" CHECK ((area = 'customer_advance') = ("vatStatus" IS NOT NULL)
        AND ("vatStatus" IS NULL OR "vatStatus" IN ('not_declared', 'not_applicable', 'declared', 'unknown'))),
    CONSTRAINT "OpeningBalanceLine_vat_evidence_check" CHECK (CASE WHEN "vatStatus" = 'declared'
        THEN "vatTaxId" IS NOT NULL AND "vatAmount" > 0 AND "vatAmount" < amount
             AND btrim(coalesce("vatInvoiceNumber", '')) <> '' AND "vatMonth" ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'
        ELSE "vatTaxId" IS NULL AND "vatAmount" IS NULL AND "vatInvoiceNumber" IS NULL AND "vatMonth" IS NULL END)
);
CREATE UNIQUE INDEX "OpeningBalanceLine_batch_number_key" ON "OpeningBalanceLine" ("batchId", "lineNumber");
-- The same old invoice is accepted once. A cancelled or reversed line gives its key back, so it can be entered again.
CREATE UNIQUE INDEX "OpeningBalanceLine_duplicate_key" ON "OpeningBalanceLine" ("organizationId", "duplicateKey")
    WHERE "duplicateKey" IS NOT NULL AND status IN ('waiting', 'posted');
CREATE UNIQUE INDEX "OpeningBalanceLine_document_key" ON "OpeningBalanceLine" ("documentId")
    WHERE "documentId" IS NOT NULL;
CREATE UNIQUE INDEX "OpeningBalanceLine_deposit_key" ON "OpeningBalanceLine" ("depositId")
    WHERE "depositId" IS NOT NULL;
CREATE INDEX "OpeningBalanceLine_org_partner_idx" ON "OpeningBalanceLine" ("organizationId", "partnerId");

-- A posted line is evidence of the old books. It is reversed, never edited or deleted; only its reversal and the VAT
-- decision on an advance are written afterwards. SECURITY DEFINER: whether the company itself is being removed is read
-- whatever the caller's tenant.
CREATE FUNCTION public.guard_opening_balance_line() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public
    AS $$
BEGIN
  IF OLD.status NOT IN ('posted', 'reversed') THEN RETURN COALESCE(NEW, OLD); END IF;
  IF TG_OP = 'DELETE' THEN
    IF EXISTS (SELECT 1 FROM public."Organization" o WHERE o.id = OLD."organizationId") THEN
      RAISE EXCEPTION 'A posted opening balance cannot be deleted; reverse it'
          USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN OLD;
  END IF;
  IF NOT (NEW.status = OLD.status OR (OLD.status = 'posted' AND NEW.status = 'reversed')) THEN
    RAISE EXCEPTION 'A posted opening balance cannot move from % to %', OLD.status, NEW.status
        USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF public.evidence_row_changed(to_jsonb(OLD), to_jsonb(NEW), ARRAY['status', 'reversedById', 'reversedAt',
        'reversalReason', 'vatStatus', 'vatTaxId', 'vatAmount', 'vatInvoiceNumber', 'vatMonth', 'vatDecidedById',
        'vatDecidedAt', 'updatedAt']) THEN
    RAISE EXCEPTION 'A posted opening balance cannot be changed; reverse it and enter it again'
        USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER opening_balance_line_evidence BEFORE UPDATE OR DELETE ON "OpeningBalanceLine"
    FOR EACH ROW EXECUTE FUNCTION public.guard_opening_balance_line();

-- The first opening balance of a company looks that nothing else lies before the cut-off date, and locks the books
-- through the day before. An entry whose transaction is still running escapes that look, because nobody else can see it
-- yet, and it read the books lock before it was set. So once a company has a cut-off date, every other entry dated
-- before it is held against the books lock once more when its transaction ends. It holds the company's row for that, as
-- the first balance does: either the balance finds the entry, or the entry finds the books locked. It then fails like a
-- collision (40001, answered with 409); tried again, it hears that the books are locked. An entry from the cut-off date
-- on holds nothing, so the work of the day never waits here. journal_wall_clock (V861) gives NULL for a time zone this
-- database does not know for sure; a company with a cut-off date never has one (OpeningMigrationService, TimeZoneLock).
-- SECURITY DEFINER: as journal_entry_closed_books.
CREATE FUNCTION public.check_journal_entry_opening_lock() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public
    AS $$
DECLARE
  cut_off date;
  org_zone text;
  wall timestamp;
  books_lock timestamp;
BEGIN
  IF TG_OP = 'UPDATE' AND OLD.status::text <> 'draft' THEN RETURN NULL; END IF;
  SELECT m."cutOffDate", o.timezone INTO cut_off, org_zone
    FROM public."OpeningBalanceMigration" m JOIN public."Organization" o ON o.id = m."organizationId"
   WHERE m."organizationId" = NEW."organizationId";
  IF cut_off IS NULL OR public.evidence_purge_enabled() THEN RETURN NULL; END IF;
  wall := public.journal_wall_clock(NEW."postingDate", org_zone);
  IF wall IS NULL OR wall >= cut_off THEN RETURN NULL; END IF;
  SELECT o."booksLockDate" INTO books_lock
    FROM public."Organization" o WHERE o.id = NEW."organizationId" FOR SHARE;
  IF wall <= books_lock THEN
    RAISE EXCEPTION 'Books are locked through %; journal entry % cannot be posted', books_lock::date,
        NEW."entryNumber" USING ERRCODE = 'serialization_failure';
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER journal_entry_opening_lock
    AFTER INSERT OR UPDATE OF status ON "JournalEntry"
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (NEW.status::text <> 'draft' AND NEW."balanceDate" IS NULL)
    EXECUTE FUNCTION public.check_journal_entry_opening_lock();

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['OpeningBalanceMigration', 'OpeningBalanceBatch', 'OpeningBalanceLine'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;

-- An advance from the old books is a customer deposit like any other; its money never came in through this system.
ALTER TABLE "CustomerDeposit" DROP CONSTRAINT "CustomerDeposit_source_check";
ALTER TABLE "CustomerDeposit" ADD CONSTRAINT "CustomerDeposit_source_check"
    CHECK (source IN ('receipt', 'down_payment_invoice', 'opening_balance'));
