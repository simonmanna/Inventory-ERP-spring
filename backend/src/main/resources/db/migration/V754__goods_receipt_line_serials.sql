-- IIP E7 (deviation from Nest, documented in docs/spec/procurement.md): the serial numbers captured on a goods-receipt
-- line, so a draft receipt keeps them until it posts and inventory.serialPolicy=required works on purchase receipts.
-- A JSON array of strings; NULL = none captured. No existing row changes.
ALTER TABLE "GoodsReceiptLine" ADD COLUMN IF NOT EXISTS "serialNumbers" JSONB;
