-- Sales invoices made from a sales order did not copy the order's payment mode (cash / credit), so the Cash Sales
-- report never showed them and Credit Sales counted invoices of cash orders. New invoices now carry it; this fills
-- it in on existing order invoices (final, down-payment and milestone invoices are all linked to their order by
-- sourceType 'sales_order' + sourceId). Invoices that already have a mode are left as they are.
UPDATE "Document" d
   SET "paymentMode" = o."paymentMode"::"InvoicePaymentMode"
  FROM "SalesOrder" o
 WHERE d."documentType" = 'sales_invoice'
   AND d."sourceType" = 'sales_order'
   AND d."sourceId" = o.id
   AND d."organizationId" = o."organizationId"
   AND d."paymentMode" IS NULL;
