-- ADR-S108 (opening balances and financial migration, PR 1): the second date of an opening entry.
--
-- Every journal entry has a posting date: it decides the period, the locks and the ledger balance. An opening entry also
-- says which position it describes: 00:00 of the company's cut-off date, in its own time zone. Reports tell an opening
-- balance from a movement by this date, never by the type of the journal. It is empty on every other entry, and on every
-- entry that exists today.
--
-- Only PostingService writes it. guard_journal_entry (V1) already protects it on a posted entry: that guard lets only
-- the status, the link to the reversal, the posting key and "updatedAt" change.
ALTER TABLE "JournalEntry" ADD COLUMN "balanceDate" TIMESTAMP(3);

-- A position can be posted late (its period may be closed already), never early.
ALTER TABLE "JournalEntry" ADD CONSTRAINT "JournalEntry_balance_date_check"
    CHECK ("balanceDate" IS NULL OR "balanceDate" <= "postingDate");

-- Opening entries are few: the reports read them with a small query of their own.
CREATE INDEX "JournalEntry_org_balance_date_idx" ON "JournalEntry" ("organizationId", "balanceDate")
    WHERE "balanceDate" IS NOT NULL;
