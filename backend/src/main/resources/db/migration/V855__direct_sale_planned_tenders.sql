-- Direct sales (owner request 2026-12-14; docs/spec/sales-direct.md): the payment typed when a sale was sent for a
-- commercial or credit approval. It is kept here until the sale is completed, when it becomes the receipts; before, it
-- was dropped and the sale ended unpaid. {"tenders": [{paymentModeId, label, amount, reference}], "takenById", "takenAt"}
ALTER TABLE "SalesOrder" ADD COLUMN "plannedTenders" JSONB;
