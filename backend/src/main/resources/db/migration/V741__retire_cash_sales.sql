-- V741: retire cash sales (ADR-S095). Users sell through sales orders only.
--
-- Removes both cash-sale implementations: the legacy branch cash sale (ADR-S056: SalesSubmission*, BranchSalesProfile)
-- and the cash Sale on the sales order (ADR-S094 §5 / §7.4: saleType 'cash', SalesOrderPayment, SalesOrderEvent and
-- the cash-only SalesOrder columns). The fiscal outbox stays for order invoices and credit notes (ownerKind
-- 'document'); its provider moves from the branch profile to SalesSettings."fiscalProvider" (organization level).
--
-- The owner chose to clear old cash-sale data. A database that still holds cash-sale transactions (submissions, cash
-- Sales, cash-sale deposits, invoices, gate passes, stock-ledger or journal rows) is refused instead: their journals and
-- stock moves would be orphaned. Clear them through the application first.

DO $$
DECLARE
    n bigint;
BEGIN
    SELECT (SELECT count(*) FROM "SalesSubmission")
         + (SELECT count(*) FROM "SalesOrder" WHERE "saleType" = 'cash')
         + (SELECT count(*) FROM "CustomerDeposit" WHERE source = 'cash_sale' OR "cashSaleId" IS NOT NULL)
         + (SELECT count(*) FROM "Document" WHERE "sourceType" = 'cash_sale' OR "sourceKind" = 'cash_sale')
         + (SELECT count(*) FROM "GatePass" WHERE "sourceType" = 'cash_sale')
         + (SELECT count(*) FROM "InventoryLedger" WHERE "referenceType" IN ('cash_sale', 'cash_sale_void'))
         + (SELECT count(*) FROM "JournalEntry" WHERE "sourceType" LIKE 'cash_sale%')
      INTO n;
    IF n > 0 THEN
        RAISE EXCEPTION 'V741: % cash-sale record(s) remain (submissions, cash Sales, deposits, invoices, gate passes, stock or journal rows);'
            ' clear them before retiring cash sales', n;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------- fiscal provider

ALTER TABLE "SalesSettings" ADD COLUMN "fiscalProvider" TEXT NOT NULL DEFAULT 'none';

UPDATE "SalesSettings" s
   SET "fiscalProvider" = p."fiscalProvider"
  FROM (SELECT DISTINCT ON ("organizationId") "organizationId", "fiscalProvider"
          FROM "BranchSalesProfile"
         WHERE "fiscalProvider" IS NOT NULL AND "fiscalProvider" <> 'none'
         ORDER BY "organizationId", "updatedAt" DESC) p
 WHERE p."organizationId" = s."organizationId";

ALTER TABLE "SalesSettings" DROP COLUMN "showroomTaxPoint";

-- ---------------------------------------------------------------------------------------------- fiscal outbox

DELETE FROM "FiscalDocument" WHERE "ownerKind" <> 'document';

DROP INDEX IF EXISTS "FiscalDocument_live_op_key";
DROP INDEX IF EXISTS "FiscalDocument_sale_live_op_key";
ALTER TABLE "FiscalDocument"
    DROP CONSTRAINT IF EXISTS "FiscalDocument_owner_check",
    DROP CONSTRAINT IF EXISTS "FiscalDocument_owner_kind_check",
    DROP CONSTRAINT IF EXISTS "FiscalDocument_owner_operation_check",
    DROP CONSTRAINT IF EXISTS "FiscalDocument_operation_check",
    DROP COLUMN "submissionId";
ALTER TABLE "FiscalDocument"
    ADD CONSTRAINT "FiscalDocument_owner_kind_check"
        CHECK ("ownerKind" = 'document' AND "salesOrderId" IS NOT NULL AND "invoiceId" IS NOT NULL),
    ADD CONSTRAINT "FiscalDocument_operation_check" CHECK (operation IN ('issue', 'cancel', 'credit_note'));

-- ---------------------------------------------------------------------------------------------- deposits

DROP INDEX IF EXISTS "CustomerDeposit_cash_sale_idx";
ALTER TABLE "CustomerDeposit"
    DROP CONSTRAINT IF EXISTS "CustomerDeposit_cash_sale_link_check",
    DROP CONSTRAINT IF EXISTS "CustomerDeposit_source_check",
    DROP COLUMN "cashSaleId";
ALTER TABLE "CustomerDeposit"
    ADD CONSTRAINT "CustomerDeposit_source_check" CHECK (source IN ('receipt', 'down_payment_invoice'));

-- ---------------------------------------------------------------------------------------------- source kinds

ALTER TABLE "Document" DROP CONSTRAINT IF EXISTS "Document_source_kind_value_check";
ALTER TABLE "Document" ADD CONSTRAINT "Document_source_kind_value_check" CHECK ("sourceKind" IS NULL OR "sourceKind" IN (
    'sale', 'sale_down_payment', 'sale_milestone', 'quotation', 'project_contract', 'collections_fee', 'fleet_delivery',
    'fleet_charges', 'recurring', 'opening_balance', 'counterpart', 'credit', 'manual'));

ALTER TABLE "GatePass" DROP CONSTRAINT IF EXISTS "GatePass_sourceType_check";
ALTER TABLE "GatePass" ADD CONSTRAINT "GatePass_sourceType_check" CHECK ("sourceType" IN (
    'delivery', 'sales_order', 'invoice', 'stock_transfer', 'pick_order', 'rental', 'repair', 'supplier_return'));

-- ---------------------------------------------------------------------------------------------- reporting views
-- V739's sale-line views read cash-only columns; recreated with the same output columns (saleDate from the confirm,
-- customerName from the customer, reversedAt always null) so a Superset dataset keeps working.

DROP VIEW IF EXISTS reporting.sales_orders;
DROP VIEW IF EXISTS bi.sales_orders;

-- ---------------------------------------------------------------------------------------------- sales order

DROP INDEX IF EXISTS "SalesOrder_cash_idx";
ALTER TABLE "SalesOrder"
    DROP CONSTRAINT IF EXISTS "SalesOrder_cash_check",
    DROP CONSTRAINT IF EXISTS "SalesOrder_cash_profile_check",
    DROP CONSTRAINT IF EXISTS "SalesOrder_cash_reversal_check",
    DROP CONSTRAINT IF EXISTS "SalesOrder_reversed_check",
    DROP CONSTRAINT IF EXISTS "SalesOrder_saleType_check",
    DROP CONSTRAINT IF EXISTS "SalesOrder_profileId_fkey",
    DROP CONSTRAINT IF EXISTS "SalesOrder_reversalCreditNoteId_fkey",
    DROP CONSTRAINT IF EXISTS "SalesOrder_reversalReturnId_fkey",
    DROP COLUMN "profileId",
    DROP COLUMN "saleDate",
    DROP COLUMN "customerName",
    DROP COLUMN "customerPhone",
    DROP COLUMN "customerTin",
    DROP COLUMN "customerAddress",
    DROP COLUMN "fiscalStatus",
    DROP COLUMN "reversalRequestedAt",
    DROP COLUMN "reversalRequestedById",
    DROP COLUMN "reversalReason",
    DROP COLUMN "reversalCreditNoteId",
    DROP COLUMN "reversalReturnId",
    DROP COLUMN "reversedAt",
    DROP COLUMN "reversedById";
ALTER TABLE "SalesOrder" ADD CONSTRAINT "SalesOrder_saleType_check" CHECK ("saleType" = 'order');

CREATE VIEW reporting.sales_orders AS
SELECT o."organizationId", o.id AS "saleId", o.number, o."saleType", o.status, o."approvalStatus",
       o."deliveryStatus", o."invoiceStatus", o."paymentStatus", o."settlementStatus",
       COALESCE(o."confirmedAt"::date, o."createdAt"::date) AS "saleDate", o."confirmedAt", o."doneAt",
       o."cancelledAt", NULL::timestamp(3) AS "reversedAt", o."branchId", b.name AS "branchName", o."partnerId",
       c.name AS "customerName", o."ownerId" AS "salespersonId", o."teamId",
       l.id AS "lineId", l."sortOrder", l."productId", p.code AS "productCode", p.name AS "productName", l.description,
       l.quantity, COALESCE(l."uomFactor", 1) AS "uomFactor", l."unitPrice", l."discountPercent",
       l."lineSubtotal" AS subtotal, l."lineTax" AS "taxAmount", l."lineTotal" AS total,
       COALESCE(l."qtyCancelled", 0) AS "qtyCancelled", COALESCE(l."qtyDelivered", 0) AS "qtyDelivered",
       COALESCE(l."qtyInvoiced", 0) AS "qtyInvoiced", COALESCE(l."qtyReturned", 0) AS "qtyReturned",
       COALESCE(l."qtyCredited", 0) AS "qtyCredited",
       GREATEST(l.quantity - COALESCE(l."qtyCancelled", 0) - COALESCE(l."qtyDelivered", 0), 0) AS "qtyBacklog",
       o."currencyCode", COALESCE(o."exchangeRate", 1) AS "exchangeRate",
       l."lineSubtotal" * COALESCE(o."exchangeRate", 1) AS "functionalSubtotal"
FROM "SalesOrder" o
JOIN "SalesOrderLine" l ON l."orderId" = o.id
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "Partner" c ON c.id = o."partnerId"
LEFT JOIN "Branch" b ON b.id = o."branchId"
WHERE o."organizationId" = current_setting('app.org_id', true)
  AND o."deletedAt" IS NULL;

CREATE VIEW bi.sales_orders AS
SELECT o."organizationId", o.id AS "saleId", o.number, o."saleType", o.status, o."deliveryStatus",
       o."invoiceStatus", o."paymentStatus", COALESCE(o."confirmedAt"::date, o."createdAt"::date) AS "saleDate",
       o."branchId", b.name AS "branchName", o."partnerId", c.name AS "customerName",
       NULLIF(TRIM(CONCAT(u."firstName", ' ', u."lastName")), '') AS "salespersonName", l."productId",
       p.code AS "productCode", p.name AS "productName", COALESCE(pc.name, 'Uncategorised') AS "categoryName",
       l.quantity, COALESCE(l."qtyCancelled", 0) AS "qtyCancelled", COALESCE(l."qtyDelivered", 0) AS "qtyDelivered",
       COALESCE(l."qtyInvoiced", 0) AS "qtyInvoiced",
       GREATEST(l.quantity - COALESCE(l."qtyCancelled", 0) - COALESCE(l."qtyDelivered", 0), 0) AS "qtyBacklog",
       l."lineSubtotal" AS subtotal, l."lineTax" AS "taxAmount", o."currencyCode",
       COALESCE(o."exchangeRate", 1) AS "exchangeRate", l."lineSubtotal" * COALESCE(o."exchangeRate", 1) AS "functionalSubtotal"
FROM "SalesOrder" o
JOIN "SalesOrderLine" l ON l."orderId" = o.id
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "ProductCategory" pc ON pc.id = p."categoryId"
LEFT JOIN "Partner" c ON c.id = o."partnerId"
LEFT JOIN "Branch" b ON b.id = o."branchId"
LEFT JOIN "User" u ON u.id = o."ownerId"
WHERE o."deletedAt" IS NULL
  AND o.status IN ('confirmed', 'done', 'cancelled');

-- ---------------------------------------------------------------------------------------------- tables

DROP TABLE IF EXISTS "SalesSubmissionEvent";
DROP TABLE IF EXISTS "SalesSubmissionInvoice";
DROP TABLE IF EXISTS "SalesSubmissionPayment";
DROP TABLE IF EXISTS "SalesSubmissionLine";
DROP TABLE IF EXISTS "SalesSubmission";
DROP TABLE IF EXISTS "SalesOrderPayment";
DROP TABLE IF EXISTS "SalesOrderEvent";
DROP TABLE IF EXISTS "BranchSalesProfile";

-- ---------------------------------------------------------------------------------------------- permissions, routes

UPDATE "Role" SET permissions = ARRAY(SELECT x FROM unnest(permissions) x
                                       WHERE x NOT LIKE 'sales:cash_sale:%' AND x <> 'sales:branch_profile:manage')
 WHERE permissions && ARRAY(SELECT key FROM "Permission"
                             WHERE key LIKE 'sales:cash_sale:%' OR key = 'sales:branch_profile:manage')
    OR EXISTS (SELECT 1 FROM unnest(permissions) x WHERE x LIKE 'sales:cash_sale:%' OR x = 'sales:branch_profile:manage');
UPDATE "ApprovalPolicy" SET "approverPermissions" = ARRAY(SELECT x FROM unnest("approverPermissions") x
                                                           WHERE x NOT LIKE 'sales:cash_sale:%')
 WHERE EXISTS (SELECT 1 FROM unnest("approverPermissions") x WHERE x LIKE 'sales:cash_sale:%');
UPDATE "ApprovalStep" SET "approverPermissions" = ARRAY(SELECT x FROM unnest("approverPermissions") x
                                                         WHERE x NOT LIKE 'sales:cash_sale:%')
 WHERE EXISTS (SELECT 1 FROM unnest("approverPermissions") x WHERE x LIKE 'sales:cash_sale:%');
UPDATE "Conversation" SET "visibleToPermissions" = ARRAY(SELECT x FROM unnest("visibleToPermissions") x
                                                          WHERE x NOT LIKE 'sales:cash_sale:%')
 WHERE EXISTS (SELECT 1 FROM unnest("visibleToPermissions") x WHERE x LIKE 'sales:cash_sale:%');
DELETE FROM "Permission" WHERE key LIKE 'sales:cash_sale:%' OR key = 'sales:branch_profile:manage';
DELETE FROM "NotificationRoute" WHERE "eventName" LIKE 'sales.cash_sale.%';
