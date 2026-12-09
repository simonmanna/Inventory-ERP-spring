-- POS readiness 2026-12-08, finding 1: the POS order line an invoice line was billed from.
-- A whole-line void keeps its "lineNumber" on the order while the invoice numbers the remaining lines 1..n, so
-- matching the two by number picked a neighbouring line (stock job unit, cost snapshot, restock refund).
-- Additive and nullable: invoices written before this migration keep NULL and are matched by position at run time
-- (PosInvoiceService.orderItemByInvoiceItem); sales invoices never set it.
ALTER TABLE "InvoiceItem" ADD COLUMN IF NOT EXISTS "orderItemId" TEXT;
