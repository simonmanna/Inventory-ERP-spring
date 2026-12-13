-- V852 direct sales in the reporting views (docs/spec/sales-direct.md). V739 wrote the sale type itself as the channel,
-- so a direct sale would read 'direct' there: the channel of invoices without a source ("Direct invoice"). The report
-- center (SalesReportFacts.kindChannel) calls it 'direct_sale'; the views follow, as SalesCentralReportingIT requires.
-- Same columns as V739, so CREATE OR REPLACE keeps grants and dependent views.

CREATE OR REPLACE VIEW reporting.sales_register AS
SELECT d."organizationId", 'document' AS source, d.id AS "documentId", d."documentNumber",
       d."documentType"::text AS "documentType", d.status::text AS status, d."issueDate"::date AS "issueDate",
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
UNION ALL
SELECT v."organizationId", 'pos', v.id, v."invoiceNumber", 'pos_invoice', v.status::text, v."issueDate"::date,
       v."branchId", b.name, v."partnerId", c.name, 'pos', NULL, i."lineNumber", i."productId", p.code, p.name,
       i.description, i.quantity, COALESCE(i."uomFactor", 1), i."unitPrice", i."discountPercent", i.subtotal,
       COALESCE(i."taxAmount", 0), i.total, i.subtotal, COALESCE(i."taxAmount", 0), fx.rate,
       i.subtotal * fx.rate, COALESCE(i."taxAmount", 0) * fx.rate
FROM "Invoice" v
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
SELECT r."organizationId", 'pos', r.id, v."invoiceNumber", 'pos_refund', 'posted', r."createdAt"::date, v."branchId",
       b.name, v."partnerId", c.name, 'pos', NULL, i."lineNumber", i."productId", p.code, p.name, i.description, rq.qty,
       COALESCE(i."uomFactor", 1), i."unitPrice", i."discountPercent", rq.sub, rq.tax, rq.sub + rq.tax, -rq.sub,
       -rq.tax, fx.rate, -rq.sub * fx.rate, -rq.tax * fx.rate
FROM "PosRefund" r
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
  AND d.status::text NOT IN ('draft', 'cancelled', 'rejected');
