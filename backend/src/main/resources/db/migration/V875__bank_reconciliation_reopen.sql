-- Bank readiness (owner decision 2026-12-22): the latest locked bank reconciliation can be reopened, as a new audited
-- event on the lock. The lock row stays: it is marked reopened, once, and never deleted or rewritten; locking again adds
-- a new row. A reopened row locks nothing.
ALTER TABLE "BankReconciliationStatement"
    ADD COLUMN "reopenedAt"      TIMESTAMP(3),
    ADD COLUMN "reopenedBy"      TEXT,
    ADD COLUMN "reopenReason"    TEXT,
    ADD COLUMN "reopenRequestId" TEXT,
    ADD CONSTRAINT "BankReconciliationStatement_reopen_reason_check"
        CHECK ("reopenedAt" IS NULL OR length(btrim(coalesce("reopenReason", ''))) > 0);

-- One lock in force per account and day; the reopened ones stay beside it as history.
DROP INDEX "BankReconciliationStatement_account_date_key";
CREATE UNIQUE INDEX "BankReconciliationStatement_account_date_key"
    ON "BankReconciliationStatement" ("organizationId", "bankAccountId", "statementDate") WHERE "reopenedAt" IS NULL;
CREATE INDEX "BankReconciliationStatement_reopened_idx"
    ON "BankReconciliationStatement" ("organizationId", "reopenedAt") WHERE "reopenedAt" IS NOT NULL;

-- SECURITY DEFINER: whether the organization is being removed is read whatever the caller's tenant.
CREATE OR REPLACE FUNCTION public.guard_bank_reconciliation_history() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public
    AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    -- removing the whole organization cascades here after its row is gone
    IF EXISTS (SELECT 1 FROM public."Organization" o WHERE o.id = OLD."organizationId") THEN
      RAISE EXCEPTION 'A locked bank reconciliation cannot be deleted' USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN OLD;
  END IF;
  IF OLD."reopenedAt" IS NOT NULL
     OR (to_jsonb(NEW) - ARRAY['reopenedAt', 'reopenedBy', 'reopenReason', 'reopenRequestId'])
        IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['reopenedAt', 'reopenedBy', 'reopenReason', 'reopenRequestId']) THEN
    RAISE EXCEPTION 'A locked bank reconciliation cannot be changed, only reopened once'
        USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER bank_reconciliation_history BEFORE UPDATE OR DELETE ON "BankReconciliationStatement"
    FOR EACH ROW EXECUTE FUNCTION public.guard_bank_reconciliation_history();

-- Reopening is its own permission, and so is approving it (named in a workflow step for bank_reconciliation_reopen).
-- Nobody could reopen before, so only Administrator and the Finance Manager template get them.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, split_part(k, ':', 1), split_part(k, ':', 2), CURRENT_TIMESTAMP
FROM unnest(ARRAY['bank_reconciliation:reopen', 'bank_reconciliation:reopen_approve']) AS k
ON CONFLICT (key) DO NOTHING;

UPDATE "Role" r
SET permissions = (SELECT array_agg(DISTINCT p) FROM unnest(coalesce(r.permissions, ARRAY[]::text[])
                       || ARRAY['bank_reconciliation:reopen', 'bank_reconciliation:reopen_approve']) AS p),
    "updatedAt" = CURRENT_TIMESTAMP
WHERE r."deletedAt" IS NULL
  AND (r.name = 'Administrator'
       OR (r.name = 'Finance Manager' AND coalesce(r.permissions, ARRAY[]::text[]) @> ARRAY['fiscal_period:reopen']));
