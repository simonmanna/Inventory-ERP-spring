-- V767 (R-series, docs/spec/pos-retail.md "EFRIS"): POS invoices and their refunds join the fiscal outbox.
-- Until now a POS invoice was only marked fiscalStatus = 'pending' when the FISCAL_PROVIDER env var was set, and nothing
-- sent it. An operation owned by a POS invoice is ownerKind = 'pos': no Sale (salesOrderId NULL), the invoice in
-- "invoiceId". Sale-document operations keep their rule. One live operation of each kind per POS invoice at a time.
-- Constraint / index change only; no existing row changes (every existing row is ownerKind = 'document').
ALTER TABLE "FiscalDocument" DROP CONSTRAINT IF EXISTS "FiscalDocument_owner_kind_check";
ALTER TABLE "FiscalDocument"
    ADD CONSTRAINT "FiscalDocument_owner_kind_check" CHECK (
        ("ownerKind" = 'document' AND "salesOrderId" IS NOT NULL AND "invoiceId" IS NOT NULL)
        OR ("ownerKind" = 'pos' AND "salesOrderId" IS NULL AND "invoiceId" IS NOT NULL));
CREATE UNIQUE INDEX IF NOT EXISTS "FiscalDocument_pos_live_op_key" ON "FiscalDocument"
    ("organizationId", "invoiceId", operation)
    WHERE "ownerKind" = 'pos' AND status IN ('pending', 'sent', 'unknown', 'review');
