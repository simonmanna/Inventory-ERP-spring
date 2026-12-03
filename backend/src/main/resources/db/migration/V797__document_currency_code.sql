-- SF-14: customer documents carry their currency as the ISO code, which receipts, FX settlement and revaluation read.
-- Sales invoices, proformas and quotation invoices stored the Currency row id instead, so a foreign-currency sales
-- invoice could not be paid. Readers that join "Currency" now accept either form; existing customer documents move to
-- the code (vendor bills are left as procurement wrote them).
UPDATE "Document" d SET "currencyId" = c.code
  FROM "Currency" c
 WHERE d."currencyId" = c.id
   AND d."documentType"::text IN ('sales_invoice', 'credit_note', 'debit_note', 'proforma_invoice');
