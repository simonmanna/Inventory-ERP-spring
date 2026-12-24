-- V879.1 the reporting views follow ADR-S108: a balance taken over from other books is open money, not business of the day it
-- was entered. Same columns as before (V111, V581, V853, V864) with new ones at the end, so CREATE OR REPLACE keeps grants,
-- dependent views and saved charts. No table and no row changes.
--
-- The number is a part of V879 on purpose: V880-V889 belong to the Decision Center (open pull requests), and Flyway refuses
-- a lower number after a higher one has run.

-- ---- Sales: an old invoice was sold before this company used the ERP -------------------------------------------------
-- Only the old invoice itself is left out. A credit note on it is an event of its own day, in the ledger too, and stays.

CREATE OR REPLACE VIEW reporting.sales_lines AS
SELECT d."organizationId", d."documentNumber", d."documentType"::text AS "documentType", d.status::text AS status,
       d."issueDate", d."dueDate", d."branchId", b.name AS "branchName", d."partnerId", c.name AS "customerName",
       l."lineNumber", l."productId", p.code AS "productCode", p.name AS "productName", l.description, l.quantity,
       COALESCE(l."uomFactor", 1) AS "uomFactor", l."unitPrice", l."discountPercent", l.subtotal, l."taxAmount", l.total,
       d."exchangeRate"
FROM "Document" d
JOIN "DocumentLine" l ON l."documentId" = d.id
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "Partner" c ON c.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."organizationId" = current_setting('app.org_id', true)
  AND d."documentType"::text IN ('sales_invoice', 'credit_note')
  AND d.status::text NOT IN ('draft', 'cancelled', 'rejected')
  AND d."sourceType" IS DISTINCT FROM 'opening_balance';

CREATE OR REPLACE VIEW reporting.sales_register AS
SELECT d."organizationId", 'document' AS source, d.id AS "documentId", d."documentNumber",
       d."documentType"::text AS "documentType", d.status::text AS status, company_day(d."issueDate", z.zone) AS "issueDate",
       d."branchId", b.name AS "branchName", d."partnerId", c.name AS "customerName",
       CASE WHEN cd."sourceKind" IN ('sale', 'sale_down_payment', 'sale_milestone')
                 THEN CASE WHEN cd."sourceKind" = 'sale' AND EXISTS (SELECT 1 FROM "SalesOrder" x
                                WHERE x.id = cd."sourceId" AND x."saleType" = 'direct')
                      THEN 'direct_sale' ELSE 'order' END
            WHEN cd."sourceKind" = 'cash_sale' THEN 'cash'
            WHEN cd."sourceKind" IN ('fleet_delivery', 'fleet_charges') THEN 'fleet'
            WHEN cd."sourceKind" = 'project_contract' THEN 'project'
            WHEN cd."sourceKind" = 'collections_fee' THEN 'fee'
            WHEN cd."sourceKind" = 'recurring' THEN 'recurring'
            WHEN cd."sourceKind" = 'counterpart' THEN 'counterpart'
            WHEN cd."sourceKind" = 'opening_balance' THEN 'opening'
            WHEN EXISTS (SELECT 1 FROM "IntercompanyTransaction" x WHERE x."sourceDocumentId" = cd.id) THEN 'intercompany'
            WHEN cd."tableId" IS NOT NULL OR cd."sourceType" LIKE 'pos%' THEN 'pos'
            WHEN cd."sourceKind" IS NULL THEN 'direct'
            ELSE 'manual' END AS channel, d."sourceKind", l."lineNumber", l."productId",
       p.code AS "productCode", p.name AS "productName", l.description, l.quantity,
       COALESCE(l."uomFactor", 1) AS "uomFactor", l."unitPrice", l."discountPercent", l.subtotal,
       COALESCE(l."taxAmount", 0) AS "taxAmount", l.total, s.sg * l.subtotal AS "signedSubtotal",
       s.sg * COALESCE(l."taxAmount", 0) AS "signedTax", fx.rate AS "exchangeRate",
       s.sg * l.subtotal * fx.rate AS "functionalSubtotal",
       s.sg * COALESCE(l."taxAmount", 0) * fx.rate AS "functionalTax"
FROM "Document" d
JOIN bi.company_zones z ON z."organizationId" = d."organizationId"
JOIN "DocumentLine" l ON l."documentId" = d.id
CROSS JOIN LATERAL (SELECT CASE WHEN d."documentType"::text = 'credit_note' THEN -1 ELSE 1 END AS sg) s
CROSS JOIN LATERAL (SELECT CASE WHEN d."currencyId" IS NULL AND d."exchangeRate" = 1 THEN 1
                                ELSE COALESCE((SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" IN ('invoice', 'credit_note') AND fe."sourceId" = d.id
                                                  AND fe."reversedEntryId" IS NULL), d."exchangeRate") END AS rate) fx
LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
JOIN "Document" cd ON cd.id = COALESCE(rd.id, d.id)
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "Partner" c ON c.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."organizationId" = current_setting('app.org_id', true)
  AND d."documentType"::text IN ('sales_invoice', 'credit_note')
  AND d.status::text IN ('posted', 'paid')
  AND d."sourceType" IS DISTINCT FROM 'opening_balance'
UNION ALL
SELECT v."organizationId", 'pos', v.id, v."invoiceNumber", 'pos_invoice', v.status::text, company_day(v."issueDate", z.zone),
       v."branchId", b.name, v."partnerId", c.name, 'pos', NULL, i."lineNumber", i."productId", p.code, p.name,
       i.description, i.quantity, COALESCE(i."uomFactor", 1), i."unitPrice", i."discountPercent", i.subtotal,
       COALESCE(i."taxAmount", 0), i.total, i.subtotal, COALESCE(i."taxAmount", 0), fx.rate,
       i.subtotal * fx.rate, COALESCE(i."taxAmount", 0) * fx.rate
FROM "Invoice" v
JOIN bi.company_zones z ON z."organizationId" = v."organizationId"
JOIN "InvoiceItem" i ON i."invoiceId" = v.id
CROSS JOIN LATERAL (SELECT CASE WHEN v."currencyId" IS NULL AND v."exchangeRate" = 1 THEN 1
                                ELSE COALESCE((SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" IN ('pos_invoice') AND fe."sourceId" = v.id
                                                  AND fe."reversedEntryId" IS NULL), v."exchangeRate") END AS rate) fx
LEFT JOIN "Product" p ON p.id = i."productId"
LEFT JOIN "Partner" c ON c.id = v."partnerId"
LEFT JOIN "Branch" b ON b.id = v."branchId"
WHERE v."organizationId" = current_setting('app.org_id', true)
  AND v.status::text IN ('posted', 'paid', 'refunded')
UNION ALL
SELECT r."organizationId", 'pos', r.id, v."invoiceNumber", 'pos_refund', 'posted', company_day(r."createdAt", z.zone), v."branchId",
       b.name, v."partnerId", c.name, 'pos', NULL, i."lineNumber", i."productId", p.code, p.name, i.description, rq.qty,
       COALESCE(i."uomFactor", 1), i."unitPrice", i."discountPercent", rq.sub, rq.tax, rq.sub + rq.tax, -rq.sub,
       -rq.tax, fx.rate, -rq.sub * fx.rate, -rq.tax * fx.rate
FROM "PosRefund" r
JOIN bi.company_zones z ON z."organizationId" = r."organizationId"
JOIN "Invoice" v ON v.id = r."invoiceId"
CROSS JOIN LATERAL (SELECT CASE WHEN v."currencyId" IS NULL AND v."exchangeRate" = 1 THEN 1
                                ELSE COALESCE((SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" = 'pos_refund' AND fe."sourceId" = r.id
                                                  AND fe."reversedEntryId" IS NULL),
                                              (SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" = 'pos_invoice' AND fe."sourceId" = v.id
                                                  AND fe."reversedEntryId" IS NULL), v."exchangeRate") END AS rate) fx
CROSS JOIN LATERAL (SELECT e ->> 'lineId' AS line, COALESCE((e ->> 'quantity')::numeric, 0) AS qty,
                           COALESCE((e ->> 'subtotal')::numeric, 0) AS sub,
                           COALESCE((e ->> 'taxAmount')::numeric, 0) AS tax
                      FROM jsonb_array_elements(r.items::jsonb) e) rq
LEFT JOIN "InvoiceItem" i ON i.id = rq.line
LEFT JOIN "Product" p ON p.id = i."productId"
LEFT JOIN "Partner" c ON c.id = v."partnerId"
LEFT JOIN "Branch" b ON b.id = v."branchId"
WHERE r."organizationId" = current_setting('app.org_id', true);

CREATE OR REPLACE VIEW bi.sales_lines AS
SELECT d."organizationId", d.id AS "documentId", d."documentNumber", d."documentType"::text AS "documentType",
       d.status::text AS status, d."issueDate", d."dueDate", d."branchId", b.name AS "branchName", d."partnerId",
       c.name AS "customerName", d."salespersonName", l."lineNumber", l."productId", p.code AS "productCode",
       p.name AS "productName", l.description, l.quantity, COALESCE(l."uomFactor", 1) AS "uomFactor", l."unitPrice",
       l."discountPercent", l.subtotal, l."taxAmount", l.total,
       CASE WHEN d."documentType"::text = 'credit_note' THEN -l.subtotal ELSE l.subtotal END AS "signedSubtotal",
       d."exchangeRate",
       COALESCE(pc.name, 'Uncategorised') AS "categoryName",
       CASE WHEN cd."sourceKind" IN ('sale', 'sale_down_payment', 'sale_milestone')
                 THEN CASE WHEN cd."sourceKind" = 'sale' AND EXISTS (SELECT 1 FROM "SalesOrder" x
                                WHERE x.id = cd."sourceId" AND x."saleType" = 'direct')
                      THEN 'direct_sale' ELSE 'order' END
            WHEN cd."sourceKind" = 'cash_sale' THEN 'cash'
            WHEN cd."sourceKind" IN ('fleet_delivery', 'fleet_charges') THEN 'fleet'
            WHEN cd."sourceKind" = 'project_contract' THEN 'project'
            WHEN cd."sourceKind" = 'collections_fee' THEN 'fee'
            WHEN cd."sourceKind" = 'recurring' THEN 'recurring'
            WHEN cd."sourceKind" = 'counterpart' THEN 'counterpart'
            WHEN cd."sourceKind" = 'opening_balance' THEN 'opening'
            WHEN EXISTS (SELECT 1 FROM "IntercompanyTransaction" x WHERE x."sourceDocumentId" = cd.id) THEN 'intercompany'
            WHEN cd."tableId" IS NOT NULL OR cd."sourceType" LIKE 'pos%' THEN 'pos'
            WHEN cd."sourceKind" IS NULL THEN 'direct'
            ELSE 'manual' END AS channel,
       CASE WHEN d."documentType"::text = 'credit_note' THEN -l.subtotal ELSE l.subtotal END * fx.rate AS "functionalSubtotal"
FROM "Document" d
JOIN "DocumentLine" l ON l."documentId" = d.id
LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
JOIN "Document" cd ON cd.id = COALESCE(rd.id, d.id)
CROSS JOIN LATERAL (SELECT CASE WHEN d."currencyId" IS NULL AND d."exchangeRate" = 1 THEN 1
                                ELSE COALESCE((SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" IN ('invoice', 'credit_note') AND fe."sourceId" = d.id
                                                  AND fe."reversedEntryId" IS NULL), d."exchangeRate") END AS rate) fx
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "ProductCategory" pc ON pc.id = p."categoryId"
LEFT JOIN "Partner" c ON c.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."documentType"::text IN ('sales_invoice', 'credit_note')
  AND d.status::text NOT IN ('draft', 'cancelled', 'rejected')
  AND d."sourceType" IS DISTINCT FROM 'opening_balance';

-- ---- Open invoices and bills: old ones stay, because they are owed ---------------------------------------------------
-- "isOpeningBalance" lets a chart that counts invoices, not money owed, leave them out.

CREATE OR REPLACE VIEW bi.sales_invoices AS
SELECT d."organizationId", d.id AS "documentId", d."documentNumber", d."documentType"::text AS "documentType",
       d.status::text AS status, d."paymentStatus"::text AS "paymentStatus", d."issueDate", d."dueDate",
       d."branchId", b.name AS "branchName", d."partnerId", c.name AS "customerName", d."salespersonName",
       d.subtotal, d."taxAmount", d."totalAmount", d."amountPaid", d."amountResidual", d."exchangeRate",
       GREATEST(0, late.days) AS "daysOverdue",
       CASE WHEN COALESCE(d."amountResidual", 0) = 0 THEN 'settled'
            WHEN late.days IS NULL OR late.days <= 0 THEN 'current'
            WHEN late.days <= 30 THEN '1-30'
            WHEN late.days <= 60 THEN '31-60'
            WHEN late.days <= 90 THEN '61-90'
            ELSE '90+' END AS "agingBucket",
       d."sourceType" IS NOT DISTINCT FROM 'opening_balance' AS "isOpeningBalance"
FROM "Document" d
JOIN bi.company_zones z ON z."organizationId" = d."organizationId"
CROSS JOIN LATERAL (SELECT z.today - company_day(d."dueDate", z.zone) AS days) late
LEFT JOIN "Partner" c ON c.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."documentType"::text IN ('sales_invoice', 'credit_note')
  AND d.status::text NOT IN ('draft', 'cancelled', 'rejected');

CREATE OR REPLACE VIEW bi.vendor_bills AS
SELECT d."organizationId", d.id AS "documentId", d."documentNumber", d."documentType"::text AS "documentType",
       d.status::text AS status, d."paymentStatus"::text AS "paymentStatus", d."issueDate", d."dueDate",
       d."branchId", b.name AS "branchName", d."partnerId", s.name AS "supplierName", d.subtotal, d."taxAmount",
       d."totalAmount", d."amountPaid", d."amountResidual", d."exchangeRate",
       GREATEST(0, late.days) AS "daysOverdue",
       CASE WHEN COALESCE(d."amountResidual", 0) = 0 THEN 'settled'
            WHEN late.days IS NULL OR late.days <= 0 THEN 'current'
            WHEN late.days <= 30 THEN '1-30'
            WHEN late.days <= 60 THEN '31-60'
            WHEN late.days <= 90 THEN '61-90'
            ELSE '90+' END AS "agingBucket",
       d."sourceType" IS NOT DISTINCT FROM 'opening_balance' AS "isOpeningBalance"
FROM "Document" d
JOIN bi.company_zones z ON z."organizationId" = d."organizationId"
CROSS JOIN LATERAL (SELECT z.today - company_day(d."dueDate", z.zone) AS days) late
LEFT JOIN "Partner" s ON s.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."documentType"::text IN ('vendor_bill', 'debit_note')
  AND d.status::text NOT IN ('draft', 'cancelled', 'rejected');

-- ---- Ledger lines ----------------------------------------------------------------------------------------------------
-- "balanceDate" is empty on every normal entry. A line that has one belongs to an opening figure, never to the movement of
-- its posting date.

CREATE OR REPLACE VIEW reporting.journal_lines AS
SELECT l."organizationId", e."entryNumber", e."postingDate", e.status::text AS status, e."sourceType", e."sourceId",
       l."accountId", a.code AS "accountCode", a.name AS "accountName", l.description, l."baseDebit", l."baseCredit",
       l."branchId", l."costCenterId", l."partnerId", e."balanceDate"
FROM "JournalLine" l
JOIN "JournalEntry" e ON e.id = l."journalEntryId"
JOIN "Account" a ON a.id = l."accountId"
WHERE l."organizationId" = current_setting('app.org_id', true)
  AND e.status::text IN ('posted', 'reversed');

CREATE OR REPLACE VIEW bi.journal_lines AS
SELECT l."organizationId", e."entryNumber", e."postingDate", e.status::text AS status, e."sourceType", e."sourceId",
       l."accountId", a.code AS "accountCode", a.name AS "accountName",
       COALESCE(a."reportSection"::text, cat."reportSection"::text) AS "reportSection",
       a."normalBalance"::text AS "normalBalance", l.description, l."baseDebit", l."baseCredit",
       l."baseDebit" - l."baseCredit" AS "baseNet", l."branchId", l."costCenterId", l."partnerId",
       cat.classification::text AS classification, cat.name AS "categoryName", br.name AS "branchName",
       CASE WHEN cat.classification::text IN ('revenue', 'expense') THEN l."baseCredit" - l."baseDebit" ELSE 0 END
           AS "plAmount",
       e."balanceDate"
FROM "JournalLine" l
JOIN "JournalEntry" e ON e.id = l."journalEntryId"
JOIN "Account" a ON a.id = l."accountId"
LEFT JOIN "AccountCategory" cat ON cat.id = a."categoryId"
LEFT JOIN "Branch" br ON br.id = l."branchId"
WHERE e.status::text IN ('posted', 'reversed');
