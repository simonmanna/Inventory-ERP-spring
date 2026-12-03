-- SF-28 (sales flow audit 2026-12-01): refunding a credit note took its open credit (amountResidual -> 0) and paid it
-- out, but voiding that refund did not give the credit back: the reversal put the credit back on the receivable while
-- the note showed none left. Each refund now records the credit note it paid out, so a void restores it. Payment rows
-- are evidence (guard_payment), so the link lives in its own table.
CREATE TABLE "CreditNoteRefund" (
    "paymentId"      TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "creditNoteId"   TEXT          NOT NULL,
    amount           NUMERIC(20, 6) NOT NULL,
    "createdAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "CreditNoteRefund_creditNoteId_idx" ON "CreditNoteRefund" ("organizationId", "creditNoteId");
ALTER TABLE "CreditNoteRefund" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "CreditNoteRefund"
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true));
