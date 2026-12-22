-- ADR-S106 (POS multi-currency tender), MC-2: a tender in a till currency, change and refund pay-outs.
--
-- Payment               the tender side, next to the functional amount (which every existing reader keeps using)
-- PosCashOutLine        money given out for a POS payment: each leg of the change, each leg of a refund pay-out
-- CashCurrencyMovement  the movements of a shift's drawer of another currency (the functional drawer keeps CashMovement)
--
-- Every new column is nullable and every new table is unused by an older build.

ALTER TABLE "Payment"
    ADD COLUMN "tenderCurrencyId"     TEXT REFERENCES "Currency" (code),
    ADD COLUMN "tenderAmount"         NUMERIC(20, 6),
    ADD COLUMN "tenderRate"           NUMERIC(18, 8),
    ADD COLUMN "tenderRateId"         TEXT,
    ADD COLUMN "tenderRefundedAmount" NUMERIC(20, 6),
    -- an offline sale keeps the rate its till used; true when that was not the rate in force at that moment
    ADD COLUMN "tenderRateReview"     BOOLEAN;

ALTER TABLE "Payment" ADD CONSTRAINT "Payment_tender_check" CHECK (
    ("tenderCurrencyId" IS NULL AND "tenderAmount" IS NULL AND "tenderRate" IS NULL AND "tenderRateId" IS NULL
        AND "tenderRefundedAmount" IS NULL AND "tenderRateReview" IS NULL)
    OR ("tenderCurrencyId" IS NOT NULL AND "tenderAmount" > 0 AND "tenderRate" > 0
        AND coalesce("tenderRefundedAmount", 0) >= 0 AND coalesce("tenderRefundedAmount", 0) <= "tenderAmount"));

CREATE INDEX "Payment_tender_currency_idx" ON "Payment" ("organizationId", "tenderCurrencyId")
    WHERE "tenderCurrencyId" IS NOT NULL;

-- Payment rows are evidence (guard_payment, V1 and V597): the tender columns are written with the row and never change.
-- The one figure that moves afterwards is "tenderRefundedAmount", next to "refundedAmount" which moves the same way: it
-- only grows, and the check above keeps it within what was received. Every other rule is exactly as in V597.
CREATE OR REPLACE FUNCTION public.guard_payment()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'Payment % cannot be deleted; void it', OLD."paymentNumber" USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF OLD."journalEntryId" IS NOT NULL AND NEW."journalEntryId" IS DISTINCT FROM OLD."journalEntryId" THEN
    RAISE EXCEPTION 'Payment % journal link is immutable', OLD."paymentNumber" USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF OLD.status = 'cancelled' AND NEW.status <> 'cancelled' THEN
    RAISE EXCEPTION 'Voided payment % cannot be restored', OLD."paymentNumber" USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF (NEW."recordedOffline" IS DISTINCT FROM OLD."recordedOffline" OR NEW."occurredAt" IS DISTINCT FROM OLD."occurredAt"
      OR NEW."offlineActorId" IS DISTINCT FROM OLD."offlineActorId")
     AND NOT (OLD."recordedOffline" = false AND OLD."occurredAt" IS NULL AND OLD."offlineActorId" IS NULL
              AND NEW."recordedOffline" = true) THEN
    RAISE EXCEPTION 'Payment % offline stamp is immutable', OLD."paymentNumber" USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF NEW."tenderRefundedAmount" IS DISTINCT FROM OLD."tenderRefundedAmount"
     AND (OLD."tenderCurrencyId" IS NULL OR NEW."tenderRefundedAmount" IS NULL
          OR NEW."tenderRefundedAmount" < coalesce(OLD."tenderRefundedAmount", 0)) THEN
    RAISE EXCEPTION 'Payment % refunded tender amount only grows', OLD."paymentNumber" USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF evidence_row_changed(to_jsonb(OLD), to_jsonb(NEW), ARRAY['status','journalEntryId','allocatedAmount','unallocatedAmount','refundedAmount','voidedAt','voidedById','voidReason','voidedAllocations','updatedAt','updatedBy','recordedOffline','occurredAt','offlineActorId','tenderRefundedAmount']) THEN
    RAISE EXCEPTION 'Payment % amount, tender, account and drawer are immutable', OLD."paymentNumber" USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END
$function$;

ALTER TABLE "CashMovement" DROP CONSTRAINT "CashMovement_amount_direction_check";
ALTER TABLE "CashMovement" ADD CONSTRAINT "CashMovement_amount_direction_check" CHECK (
    ("movementType" IN ('sale', 'refund', 'supplier_payment', 'pay_in', 'pay_out', 'change') AND amount > 0)
    OR ("movementType" = 'adjustment' AND amount <> 0));
ALTER TABLE "CashMovement" DROP CONSTRAINT "CashMovement_payment_link_check";
ALTER TABLE "CashMovement" ADD CONSTRAINT "CashMovement_payment_link_check" CHECK (
    ("movementType" IN ('sale', 'refund', 'supplier_payment', 'change') AND "paymentId" IS NOT NULL)
    OR ("movementType" IN ('pay_in', 'pay_out', 'adjustment') AND "paymentId" IS NULL));

CREATE TABLE "PosCashOutLine" (
    id               TEXT           PRIMARY KEY,
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    -- the payment whose journal entry carries the leg: the over-tendered receipt, or the refund
    "paymentId"      TEXT           NOT NULL REFERENCES "Payment" (id),
    "invoiceId"      TEXT,
    "cashSessionId"  TEXT,
    kind             TEXT           NOT NULL CHECK (kind IN ('change', 'refund')),
    "accountId"      TEXT           NOT NULL REFERENCES "Account" (id),
    "currencyCode"   TEXT           NOT NULL REFERENCES "Currency" (code),
    -- in the leg's currency
    amount           NUMERIC(20, 6) NOT NULL CHECK (amount > 0),
    -- functional units per unit of the leg's currency that valued it; 1 for the company's own currency
    rate             NUMERIC(18, 8) NOT NULL CHECK (rate > 0),
    "rateId"         TEXT,
    -- the value given to the customer, in the functional currency
    "baseAmount"     NUMERIC(20, 6) NOT NULL CHECK ("baseAmount" >= 0),
    -- what the ledger relieved from the account (its carrying value); equals baseAmount for the company's currency
    "carryingAmount" NUMERIC(20, 6) NOT NULL CHECK ("carryingAmount" >= 0),
    "refundPolicy"   TEXT           CHECK ("refundPolicy" IN ('base_original', 'tender_original', 'tender_current')),
    "createdAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "PosCashOutLine_payment_idx" ON "PosCashOutLine" ("paymentId");
CREATE INDEX "PosCashOutLine_invoice_idx" ON "PosCashOutLine" ("organizationId", "invoiceId");
CREATE INDEX "PosCashOutLine_session_idx" ON "PosCashOutLine" ("organizationId", "cashSessionId");

CREATE TABLE "CashCurrencyMovement" (
    id                     TEXT           PRIMARY KEY,
    "organizationId"       TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "cashSessionId"        TEXT           NOT NULL REFERENCES "CashSession" (id),
    "currencyCode"         TEXT           NOT NULL REFERENCES "Currency" (code),
    "accountId"            TEXT           NOT NULL REFERENCES "Account" (id),
    "movementType"         TEXT           NOT NULL
        CHECK ("movementType" IN ('sale', 'change', 'refund', 'pay_in', 'pay_out', 'adjustment')),
    -- in the currency; positive, the type gives the direction (an adjustment is signed)
    amount                 NUMERIC(20, 6) NOT NULL,
    -- what the ledger moved on the drawer account, in the functional currency (in: the value; out: the carrying value)
    "baseAmount"           NUMERIC(20, 6) NOT NULL,
    "paymentId"            TEXT           REFERENCES "Payment" (id),
    "journalEntryId"       TEXT,
    reason                 TEXT,
    "counterpartAccountId" TEXT,
    "performedBy"          TEXT,
    "createdAt"            TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "CashCurrencyMovement_amount_direction_check" CHECK (
        ("movementType" <> 'adjustment' AND amount > 0) OR ("movementType" = 'adjustment' AND amount <> 0)),
    CONSTRAINT "CashCurrencyMovement_payment_link_check" CHECK (
        ("movementType" IN ('sale', 'change', 'refund') AND "paymentId" IS NOT NULL)
        OR ("movementType" IN ('pay_in', 'pay_out', 'adjustment') AND "paymentId" IS NULL))
);
CREATE INDEX "CashCurrencyMovement_session_idx"
    ON "CashCurrencyMovement" ("organizationId", "cashSessionId", "currencyCode");
CREATE INDEX "CashCurrencyMovement_payment_idx" ON "CashCurrencyMovement" ("paymentId");

-- Both tables are evidence of a posting: rows are added, never edited or deleted (the escape of the other evidence
-- tables applies: an operator-run organization purge).
CREATE TRIGGER "PosCashOutLine_append_only" BEFORE UPDATE OR DELETE ON "PosCashOutLine"
    FOR EACH ROW EXECUTE FUNCTION guard_finance_append_only();
CREATE TRIGGER "CashCurrencyMovement_append_only" BEFORE UPDATE OR DELETE ON "CashCurrencyMovement"
    FOR EACH ROW EXECUTE FUNCTION guard_finance_append_only();

DO $$
DECLARE
    t    text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['PosCashOutLine', 'CashCurrencyMovement'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
