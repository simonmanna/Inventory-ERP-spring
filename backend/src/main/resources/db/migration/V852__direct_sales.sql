-- Direct sales (owner request 2026-12-13; docs/spec/sales-direct.md). A direct sale is a sales order registered in one
-- step: the register call confirms it, delivers it (unless "deliver later"), invoices and posts it, and takes the
-- tenders of a cash sale, through the order's own services. No new sale engine: saleType 'direct' marks the row.

ALTER TABLE "SalesOrder" DROP CONSTRAINT IF EXISTS "SalesOrder_saleType_check";
ALTER TABLE "SalesOrder" ADD CONSTRAINT "SalesOrder_saleType_check" CHECK ("saleType" IN ('order', 'direct'));

-- the goods of a direct sale leave later, through the normal deliveries (default: at registration)
ALTER TABLE "SalesOrder" ADD COLUMN "deliverLater" BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX "SalesOrder_organizationId_saleType_createdAt_idx"
    ON "SalesOrder" ("organizationId", "saleType", "createdAt" DESC);

ALTER TABLE "SalesSettings"
    -- discount over the limit / approval amount on a direct sale: wait for approval, refuse, or skip those approvals
    ADD COLUMN "directSaleApproval" TEXT NOT NULL DEFAULT 'wait'
        CHECK ("directSaleApproval" IN ('wait', 'refuse', 'skip')),
    -- a credit direct sale over the customer's credit limit: wait for a credit approval, refuse, or allow (flagged)
    ADD COLUMN "directSaleCreditLimit" TEXT NOT NULL DEFAULT 'wait'
        CHECK ("directSaleCreditLimit" IN ('wait', 'refuse', 'allow')),
    ADD COLUMN "directSaleDefaultMode" TEXT NOT NULL DEFAULT 'cash'
        CHECK ("directSaleDefaultMode" IN ('cash', 'credit')),
    -- whether the cashier may tick "deliver later"
    ADD COLUMN "directSaleDeliverLater" BOOLEAN NOT NULL DEFAULT TRUE;
