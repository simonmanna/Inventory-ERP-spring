-- V766 (R-series, docs/spec/pos-retail.md): what a retail till captures on a sale line, and tax-exempt customers.
-- Additive only: nullable columns / a defaulted flag; no existing row changes.
--   OrderItem."serialNumbers"       serial numbers scanned at the till for a serial-tracked product (one per unit);
--                                   the stock issue takes exactly these units.
--   OrderItem."lotId"               the lot (InventoryBatch.id) the cashier picked when retail.lotCapture = prompt.
--   OrderItem."originalUnitPrice"   the catalog / pricelist price before a manual price override.
--   OrderItem."priceOverrideReason" why the cashier changed the price; "priceOverrideBy" who approved it.
--   Partner."taxExempt"             with retail.taxExemptCustomers on, the POS sells to this customer without output tax.
ALTER TABLE "OrderItem" ADD COLUMN IF NOT EXISTS "serialNumbers" TEXT[];
ALTER TABLE "OrderItem" ADD COLUMN IF NOT EXISTS "lotId" TEXT;
ALTER TABLE "OrderItem" ADD COLUMN IF NOT EXISTS "originalUnitPrice" NUMERIC(20, 6);
ALTER TABLE "OrderItem" ADD COLUMN IF NOT EXISTS "priceOverrideReason" TEXT;
ALTER TABLE "OrderItem" ADD COLUMN IF NOT EXISTS "priceOverrideBy" TEXT;
ALTER TABLE "Partner" ADD COLUMN IF NOT EXISTS "taxExempt" BOOLEAN NOT NULL DEFAULT false;
--   CashDrawerOpening."approvedById" the manager who approved a no-sale opening (retail.noSaleRequiresApproval).
ALTER TABLE "CashDrawerOpening" ADD COLUMN IF NOT EXISTS "approvedById" TEXT;
