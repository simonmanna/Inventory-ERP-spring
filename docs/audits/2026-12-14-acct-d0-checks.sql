-- Accounting readiness Wave D, step D0 (2026-12-14): READ-ONLY data checks.
--
-- Run on a RESTORED COPY of live (never on the live database itself), as a role that can read every row:
--   psql -v org_code=DEMO -f docs/audits/2026-12-14-acct-d0-checks.sql <restored-copy>
-- Every statement is a SELECT (the temp views hold no data). Each result sizes one finding of the 2026-12-14
-- review; a repair, where one is needed, ships separately, is rehearsed on a copy first and needs the owner's OK.
-- Blocks are added step by step, each with the pull request that fixes its finding.
-- Ground rule (owner, 2026-11-20): DEMO is the organisation to test with; GQDEMO is out of scope.
--
-- The four d0_* views below are the queries of accounting/application/ApOpenItemsSql.java, copied as they stood at
-- step D1. When that class changes, regenerate them from it; do not edit them here.

\set ON_ERROR_STOP on
\pset pager off
\echo 'Organisation:' :'org_code'

CREATE TEMP VIEW d0_org AS SELECT id FROM "Organization" WHERE code = :'org_code';

-- ApOpenItemsSql.OPEN_BILLS: open posted vendor bills at their carrying rate.
CREATE TEMP VIEW d0_bills AS
  SELECT d.id, d."partnerId", pt.name AS "partnerName", d."dueDate", d."issueDate",
  nullif(upper(coalesce(c.code, nullif(trim(d."currencyId"), ''))), upper(org."currencyCode")) AS currency,
  d."amountResidual" AS residual, (CASE WHEN nullif(upper(coalesce(c.code, nullif(trim(d."currencyId"), ''))),
  upper(org."currencyCode")) IS NULL THEN 1 WHEN coalesce(d."exchangeRate", 1) <> 1 OR d."journalEntryId" IS
  NULL THEN coalesce(d."exchangeRate", 1) ELSE coalesce((SELECT r.rate FROM "JournalEntryFxRate" r JOIN
  "JournalEntry" je ON je.id = r."journalEntryId" WHERE r."journalEntryId" = d."journalEntryId" ORDER BY
  (upper(r."fromCode") = upper(coalesce(je."currencyId", ''))) DESC, r."createdAt" LIMIT 1), (SELECT
  sum(jl."baseDebit" + jl."baseCredit") / nullif(sum(jl.debit + jl.credit), 0) FROM "JournalLine" jl WHERE
  jl."journalEntryId" = d."journalEntryId"), 1) END) AS rate, round(d."amountResidual" * (CASE WHEN
  nullif(upper(coalesce(c.code, nullif(trim(d."currencyId"), ''))), upper(org."currencyCode")) IS NULL THEN 1
  WHEN coalesce(d."exchangeRate", 1) <> 1 OR d."journalEntryId" IS NULL THEN coalesce(d."exchangeRate", 1) ELSE
  coalesce((SELECT r.rate FROM "JournalEntryFxRate" r JOIN "JournalEntry" je ON je.id = r."journalEntryId" WHERE
  r."journalEntryId" = d."journalEntryId" ORDER BY (upper(r."fromCode") = upper(coalesce(je."currencyId", '')))
  DESC, r."createdAt" LIMIT 1), (SELECT sum(jl."baseDebit" + jl."baseCredit") / nullif(sum(jl.debit +
  jl.credit), 0) FROM "JournalLine" jl WHERE jl."journalEntryId" = d."journalEntryId"), 1) END), 2) AS base FROM
  "Document" d JOIN "Organization" org ON org.id = d."organizationId" LEFT JOIN "Partner" pt ON pt.id =
  d."partnerId" LEFT JOIN "Currency" c ON (c.id = d."currencyId" OR c.code = d."currencyId") WHERE
  d."organizationId" = (SELECT id FROM d0_org) AND d."documentType"::text = 'vendor_bill' AND d.status::text IN
  ('posted', 'paid') AND d."amountResidual" > 0;

-- ApOpenItemsSql.RECEIPT_VOUCHER_PAYABLES: receipts no supplier bill has taken over yet.
CREATE TEMP VIEW d0_receipts AS
  SELECT po.id AS po, po."orderNumber", po."partnerId", p.name AS "partnerName", v.at AS "dueDate", v.at AS
  "issueDate", nullif(upper(po."currencyCode"), upper(org."currencyCode")) AS currency, NULL::text AS
  "branchId", LEAST(po."totalAmount", v.amt) - v.billed - (GREATEST(COALESCE(pp.paid, 0),
  COALESCE(po."totalPaid", 0)) - COALESCE(ap.applied, 0)) AS "amountResidual", (CASE WHEN po."currencyCode" IS
  NULL OR org."currencyCode" IS NULL OR upper(po."currencyCode") = upper(org."currencyCode") THEN 1 ELSE
  coalesce(v.rate, CASE WHEN po."exchangeRate" > 0 THEN po."exchangeRate" ELSE 1 END) END) AS rate FROM (SELECT
  g."purchaseOrderId" AS po, MIN(g."receivedAt") AS at, SUM(l.quantity * l."unitCost" * (1 +
  COALESCE(pl."taxRate", 0) / 100)) AS amt, SUM(LEAST(l."billedQuantity", l.quantity) * l."unitCost" * (1 +
  COALESCE(pl."taxRate", 0) / 100)) AS billed, SUM(CASE WHEN g."exchangeRate" IS NOT NULL THEN l.quantity *
  l."unitCost" * g."exchangeRate" END) / nullif(SUM(CASE WHEN g."exchangeRate" IS NOT NULL THEN l.quantity *
  l."unitCost" END), 0) AS rate FROM "GoodsReceiptLine" l JOIN "GoodsReceiptNote" g ON g.id = l."goodsReceiptId"
  JOIN "Product" pr ON pr.id = l."productId" AND pr."organizationId" = g."organizationId" LEFT JOIN
  "PurchaseOrderLine" pl ON pl.id = l."purchaseOrderLineId" WHERE g."organizationId" = (SELECT id FROM d0_org)
  AND g.status::text = 'posted' AND g."deletedAt" IS NULL AND g."purchaseOrderId" IS NOT NULL AND
  pr."trackInventory" AND COALESCE(pr."productType"::text, '') <> 'service' GROUP BY g."purchaseOrderId") v JOIN
  "PurchaseOrder" po ON po.id = v.po JOIN "Organization" org ON org.id = po."organizationId" LEFT JOIN "Partner"
  p ON p.id = po."partnerId" LEFT JOIN (SELECT "purchaseOrderId", SUM(amount) AS paid FROM "PurchasePayment"
  WHERE "organizationId" = (SELECT id FROM d0_org) GROUP BY "purchaseOrderId") pp ON pp."purchaseOrderId" =
  po.id LEFT JOIN LATERAL (SELECT SUM(a.amount) AS applied FROM "PurchaseOrderBillApplication" a WHERE
  a."organizationId" = po."organizationId" AND a."purchaseOrderId" = po.id AND a."releasedAt" IS NULL) ap ON
  true WHERE po.status::text <> 'cancelled' AND LEAST(po."totalAmount", v.amt) - v.billed -
  (GREATEST(COALESCE(pp.paid, 0), COALESCE(po."totalPaid", 0)) - COALESCE(ap.applied, 0)) > 0.005;

-- ApOpenItemsSql.UNAPPLIED_SUPPLIER_PAYMENTS: supplier payments not applied to a bill.
CREATE TEMP VIEW d0_unapplied AS
  SELECT p."partnerId", nullif(upper(nullif(trim(p."currencyId"), '')), upper(org."currencyCode")) AS currency,
  sum(p."unallocatedAmount") AS open, sum(p."unallocatedAmount" * coalesce(p."exchangeRate", 1)) AS base FROM
  "Payment" p JOIN "Organization" org ON org.id = p."organizationId" WHERE p."organizationId" = (SELECT id FROM
  d0_org) AND p.direction::text = 'outbound' AND p.status::text <> 'cancelled' AND p."voidedAt" IS NULL AND
  p."refundOfId" IS NULL AND p."unallocatedAmount" > 0 AND (p."journalEntryId" IS NULL OR EXISTS (SELECT 1 FROM
  "JournalLine" jl JOIN "Account" ja ON ja.id = jl."accountId" JOIN "AccountCategory" jc ON jc.id =
  ja."categoryId" WHERE jl."journalEntryId" = p."journalEntryId" AND jc.key = 'payable' AND jl."partnerId" IS
  NOT DISTINCT FROM p."partnerId")) GROUP BY 1, 2;

-- ApOpenItemsSql.OPEN_EXPENSE_PAYABLES (new in D1): the unpaid part of suppliers' credit expenses.
CREATE TEMP VIEW d0_expenses AS
  SELECT x.id, x.number, x.title, x."partnerId", x."partnerName", x."dueDate", x."issueDate", x.currency,
  x."branchId", round(x.amount / x.rate, 6) AS total, round(x.open / x.rate, 6) AS residual, x.rate,
  round(x.open, 2) AS base FROM (SELECT e.id, e."expenseCode" AS number, e.title, e."supplierId" AS "partnerId",
  pt.name AS "partnerName", e."dueDate", e."expenseDate" AS "issueDate", (CASE WHEN coalesce(e."exchangeRate",
  0) > 0 THEN nullif(upper(nullif(trim(e."currencyCode"), '')), upper(org."currencyCode")) END) AS currency,
  e."branchId", e.amount, e.amount - e."amountPaid" AS open, (CASE WHEN (CASE WHEN coalesce(e."exchangeRate", 0)
  > 0 THEN nullif(upper(nullif(trim(e."currencyCode"), '')), upper(org."currencyCode")) END) IS NULL THEN 1 ELSE
  e."exchangeRate" END) AS rate FROM "Expense" e JOIN "Organization" org ON org.id = e."organizationId" LEFT
  JOIN "Partner" pt ON pt.id = e."supplierId" WHERE e."organizationId" = (SELECT id FROM d0_org) AND
  e."supplierId" IS NOT NULL AND e."deletedAt" IS NULL AND e.status::text NOT IN ('VOID', 'CANCELLED') AND
  EXISTS (SELECT 1 FROM "JournalEntry" je JOIN "JournalLine" jl ON jl."journalEntryId" = je.id JOIN "Account" ja
  ON ja.id = jl."accountId" JOIN "AccountCategory" jc ON jc.id = ja."categoryId" WHERE je."organizationId" =
  e."organizationId" AND je."sourceType" = 'expense_accrual' AND je."sourceId" = e.id AND je.status::text =
  'posted' AND jl.credit > 0 AND jc.key = 'payable' AND jl."partnerId" = e."supplierId")) x WHERE x.open > 0.005;

\echo '== D1 unpaid supplier expenses: the items the supplier sub-ledger gains (base currency)'
SELECT number, "partnerName" AS supplier, "issueDate"::date AS expense_date, "dueDate"::date AS due, currency,
       total, residual, rate, base
  FROM d0_expenses ORDER BY "partnerName", number;

\echo '== D1 supplier sub-ledger against the payable control accounts, per supplier'
\echo '   before_d1 = bills + receipts - unapplied payments; with_d1 adds unpaid expenses; difference = with_d1 - ledger.'
\echo '   Exit condition of D1: no row has a difference. A row that still differs is a separate finding: review it.'
WITH bills AS (SELECT "partnerId", sum(base) AS v FROM d0_bills GROUP BY 1),
     receipts AS (SELECT "partnerId", sum(round("amountResidual" * rate, 2)) AS v FROM d0_receipts GROUP BY 1),
     expenses AS (SELECT "partnerId", sum(base) AS v FROM d0_expenses GROUP BY 1),
     unapplied AS (SELECT "partnerId", sum(base) AS v FROM d0_unapplied GROUP BY 1),
     ledger AS (SELECT l."partnerId", sum(l."baseCredit" - l."baseDebit") AS v
                  FROM "JournalLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                  JOIN "Account" a ON a.id = l."accountId" JOIN "AccountCategory" c ON c.id = a."categoryId"
                 WHERE l."organizationId" = (SELECT id FROM d0_org) AND e.status::text IN ('posted', 'reversed')
                   AND c.key = 'payable' GROUP BY 1),
     ids AS (SELECT "partnerId" FROM bills UNION SELECT "partnerId" FROM receipts UNION SELECT "partnerId"
               FROM expenses UNION SELECT "partnerId" FROM unapplied UNION SELECT "partnerId" FROM ledger),
     m AS (SELECT ids."partnerId", coalesce(b.v, 0) + coalesce(r.v, 0) - coalesce(u.v, 0) AS before_d1,
                  coalesce(x.v, 0) AS expenses, coalesce(g.v, 0) AS ledger
             FROM ids LEFT JOIN bills b ON b."partnerId" IS NOT DISTINCT FROM ids."partnerId"
             LEFT JOIN receipts r ON r."partnerId" IS NOT DISTINCT FROM ids."partnerId"
             LEFT JOIN expenses x ON x."partnerId" IS NOT DISTINCT FROM ids."partnerId"
             LEFT JOIN unapplied u ON u."partnerId" IS NOT DISTINCT FROM ids."partnerId"
             LEFT JOIN ledger g ON g."partnerId" IS NOT DISTINCT FROM ids."partnerId")
SELECT coalesce(p.name, '(no partner)') AS supplier, round(m.before_d1, 2) AS before_d1, round(m.expenses, 2) AS expenses,
       round(m.before_d1 + m.expenses, 2) AS with_d1, round(m.ledger, 2) AS ledger,
       round(m.before_d1 + m.expenses - m.ledger, 2) AS difference
  FROM m LEFT JOIN "Partner" p ON p.id = m."partnerId"
 WHERE abs(m.ledger) > 0.005 OR abs(m.before_d1 + m.expenses) > 0.005
 ORDER BY abs(m.before_d1 + m.expenses - m.ledger) DESC, 1;

\echo '== D1 expenses that carry a supplier debt in the ledger but that the measure leaves out (expect no rows)'
\echo '   A row = a live accrual on a payable control account whose partner is not the supplier named on the expense.'
SELECT x."expenseCode", x.status::text AS status, x."supplierId" AS expense_supplier, l."partnerId" AS ledger_partner,
       l."baseCredit" AS accrued
  FROM "JournalEntry" e JOIN "JournalLine" l ON l."journalEntryId" = e.id
  JOIN "Account" a ON a.id = l."accountId" JOIN "AccountCategory" c ON c.id = a."categoryId"
  JOIN "Expense" x ON x.id = e."sourceId"
 WHERE e."organizationId" = (SELECT id FROM d0_org) AND e."sourceType" = 'expense_accrual'
   AND e.status::text = 'posted' AND l.credit > 0 AND c.key = 'payable'
   AND (l."partnerId" IS DISTINCT FROM x."supplierId" OR x."deletedAt" IS NOT NULL
        OR x.status::text IN ('VOID', 'CANCELLED'))
 ORDER BY x."expenseCode";

\echo '== D2 sub-ledger tie-outs I21-I26: register against its account (expect difference 0 on every row)'
\echo '   The measures of LedgerIntegrityService (customer_deposits, grni, employee_reimbursements, expense_advances,'
\echo '   payroll_net_pay, landed_cost). gl = credit - debit, FX revaluation left out; an asset is shown negative.'
WITH map AS (
  SELECT m.key, m."accountId" AS account,
         coalesce((SELECT sum(l."baseCredit" - l."baseDebit") FROM "JournalLine" l
                     JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                    WHERE l."organizationId" = m."organizationId" AND l."accountId" = m."accountId"
                      AND e.status::text IN ('posted', 'reversed') AND coalesce(e."sourceType", '') <> 'fx_revaluation'
                      AND NOT EXISTS (SELECT 1 FROM "JournalEntry" o WHERE o.id = e."reversalOfId"
                                         AND o."sourceType" = 'fx_revaluation')), 0) AS gl
    FROM "AccountMapping" m WHERE m."deletedAt" IS NULL AND m."organizationId" = (SELECT id FROM d0_org)),
sub AS (
  SELECT CASE WHEN coalesce(d.kind, '') = 'refundable' THEN 'customer_refundable_deposit' ELSE 'customer_deposit' END AS key,
         sum(round(d.amount * coalesce(d."exchangeRate", 1), 6)
             - round((d."appliedAmount" + d."refundedAmount") * coalesce(d."exchangeRate", 1), 6)) AS amount
    FROM "CustomerDeposit" d
   WHERE d."organizationId" = (SELECT id FROM d0_org) AND d.status::text <> 'void' GROUP BY 1
  UNION ALL
  SELECT 'grni_accrued', sum(greatest(l.quantity - coalesce(l."billedQuantity", 0), 0) * l."unitCost")
    FROM "GoodsReceiptLine" l JOIN "GoodsReceiptNote" g ON g.id = l."goodsReceiptId"
   WHERE l."organizationId" = (SELECT id FROM d0_org) AND g.status::text = 'posted'
     AND coalesce(g."purchaseOrderId", '') = ''
  UNION ALL
  SELECT 'employee_reimbursement_payable', sum(x.amount - x."amountPaid")
    FROM "Expense" x
   WHERE x."organizationId" = (SELECT id FROM d0_org) AND x."deletedAt" IS NULL AND x."paidBy"::text = 'EMPLOYEE'
     AND x.status::text NOT IN ('VOID', 'CANCELLED', 'REJECTED')
     AND EXISTS (SELECT 1 FROM "JournalEntry" e JOIN "JournalLine" l ON l."journalEntryId" = e.id
                  WHERE e."organizationId" = x."organizationId" AND e."sourceType" = 'expense_accrual'
                    AND e."sourceId" = x.id AND e.status::text = 'posted' AND l.credit > 0
                    AND l."accountId" = (SELECT account FROM map WHERE key = 'employee_reimbursement_payable'))
  UNION ALL
  SELECT 'expense_advance',
         -sum((a."disbursedAmount" - a."settledAmount" - a."refundedAmount")
              * CASE WHEN a."currencyCode" IS NOT NULL AND a."disbursedBase" IS NOT NULL AND a."disbursedAmount" <> 0
                     THEN a."disbursedBase" / a."disbursedAmount" ELSE 1 END)
    FROM "ExpenseAdvance" a
   WHERE a."organizationId" = (SELECT id FROM d0_org) AND a.status IN ('disbursed', 'settled')
  UNION ALL
  SELECT 'net_pay_payable', sum(x.amount)
    FROM (SELECT r."totalNet" AS amount FROM "HrPayrollRun" r
           WHERE r."organizationId" = (SELECT id FROM d0_org) AND r.status::text = 'APPROVED' AND r."deletedAt" IS NULL
          UNION ALL
          SELECT s."netAmount" FROM "HrSeparation" s
           WHERE s."organizationId" = (SELECT id FROM d0_org) AND s.status::text = 'APPROVED' AND s."netAmount" > 0) x
  UNION ALL
  SELECT 'landed_cost_clearing', sum(coalesce(c."baseAmount", c.amount) + c."taxAmount" * coalesce(c."exchangeRate", 1))
    FROM "LandedCostCharge" c JOIN "LandedCost" v ON v.id = c."landedCostId"
    LEFT JOIN "Document" d ON d.id = c."vendorBillId"
   WHERE v."organizationId" = (SELECT id FROM d0_org) AND v.status = 'posted' AND v."voucherType" IN ('voucher', 'credit')
     AND (c."creditAccountId" IS NULL OR c."creditAccountId" = (SELECT account FROM map WHERE key = 'landed_cost_clearing'))
     AND c.treatment IS NOT NULL
     AND (c."vendorBillId" IS NULL OR d.status::text = 'cancelled' OR c."billMode" = 'link')
  UNION ALL
  -- less the supplier bills entered by hand that debit clearing (the bill a charge links), at the rate they posted at
  SELECT 'landed_cost_clearing', -sum(dl.subtotal * (CASE WHEN nullif(upper(coalesce(cur.code, nullif(trim(d."currencyId"), ''))), upper(org."currencyCode")) IS NULL THEN 1
                WHEN coalesce(d."exchangeRate", 1) <> 1 OR d."journalEntryId" IS NULL THEN coalesce(d."exchangeRate", 1)
                ELSE coalesce((SELECT r.rate FROM "JournalEntryFxRate" r JOIN "JournalEntry" je ON je.id = r."journalEntryId"
                                WHERE r."journalEntryId" = d."journalEntryId"
                                ORDER BY (upper(r."fromCode") = upper(coalesce(je."currencyId", ''))) DESC, r."createdAt" LIMIT 1),
                              (SELECT sum(jl."baseDebit" + jl."baseCredit") / nullif(sum(jl.debit + jl.credit), 0)
                                 FROM "JournalLine" jl WHERE jl."journalEntryId" = d."journalEntryId"), 1) END))
    FROM "DocumentLine" dl JOIN "Document" d ON d.id = dl."documentId"
    JOIN "Organization" org ON org.id = d."organizationId" LEFT JOIN "Currency" cur ON cur.id = d."currencyId"
   WHERE d."organizationId" = (SELECT id FROM d0_org) AND d."documentType"::text = 'vendor_bill'
     AND d.status::text IN ('posted', 'paid')
     AND dl."accountId" = (SELECT account FROM map WHERE key = 'landed_cost_clearing')
     AND NOT EXISTS (SELECT 1 FROM "LandedCostCharge" g WHERE g."vendorBillId" = d.id AND g."billMode" = 'generate')
  UNION ALL
  SELECT 'landed_cost_accrual', sum(a."remainingAmount")
    FROM "LandedCostAccrual" a
   WHERE a."organizationId" = (SELECT id FROM d0_org) AND a.status IN ('posted', 'partially_cleared')),
keys(key) AS (VALUES ('customer_deposit'), ('customer_refundable_deposit'), ('grni_accrued'),
                     ('employee_reimbursement_payable'), ('expense_advance'), ('net_pay_payable'),
                     ('landed_cost_clearing'), ('landed_cost_accrual'))
SELECT k.key, a.code AS account, round(coalesce(s.amount, 0), 2) AS subledger, round(coalesce(m.gl, 0), 2) AS gl,
       round(coalesce(s.amount, 0) - coalesce(m.gl, 0), 2) AS difference,
       CASE WHEN m.account IS NULL THEN 'not mapped: the check is skipped' END AS note
  FROM keys k LEFT JOIN map m ON m.key = k.key LEFT JOIN "Account" a ON a.id = m.account
  LEFT JOIN (SELECT key, sum(amount) AS amount FROM sub GROUP BY 1) s ON s.key = k.key
 ORDER BY abs(coalesce(s.amount, 0) - coalesce(m.gl, 0)) DESC, k.key;

\echo '== D2 net pay payable: payroll runs and final settlements with a journal (none = the check is skipped)'
SELECT (SELECT count(*) FROM "HrPayrollRun" WHERE "organizationId" = (SELECT id FROM d0_org)
           AND "journalEntryId" IS NOT NULL) AS payroll_runs,
       (SELECT count(*) FROM "HrSeparation" WHERE "organizationId" = (SELECT id FROM d0_org)
           AND "journalEntryId" IS NOT NULL) AS final_settlements;

\echo '== D2 petty cash I27: a fund below zero, or an accepted count whose difference has no posted journal (expect no rows)'
SELECT f.name AS fund, a.code AS account, round(b.balance, 2) AS balance,
       (SELECT count(*) FROM "PettyCashCount" c LEFT JOIN "JournalEntry" e ON e.id = c."journalEntryId"
         WHERE c."fundId" = f.id AND c.status = 'posted' AND c.difference <> 0
           AND (e.id IS NULL OR e.status::text <> 'posted')) AS counts_not_booked
  FROM "PettyCashFund" f JOIN "Account" a ON a.id = f."accountId"
  CROSS JOIN LATERAL (SELECT coalesce(sum(l."baseDebit" - l."baseCredit"), 0) AS balance
                        FROM "JournalLine" l JOIN "JournalEntry" e ON e.id = l."journalEntryId"
                       WHERE l."organizationId" = f."organizationId" AND l."accountId" = f."accountId"
                         AND e.status::text IN ('posted', 'reversed')
                         AND coalesce(e."sourceType", '') <> 'fx_revaluation'
                         AND NOT EXISTS (SELECT 1 FROM "JournalEntry" o WHERE o.id = e."reversalOfId"
                                            AND o."sourceType" = 'fx_revaluation')) b
 WHERE f."organizationId" = (SELECT id FROM d0_org)
   AND (b.balance < -1 OR EXISTS (SELECT 1 FROM "PettyCashCount" c LEFT JOIN "JournalEntry" e ON e.id = c."journalEntryId"
                                   WHERE c."fundId" = f.id AND c.status = 'posted' AND c.difference <> 0
                                     AND (e.id IS NULL OR e.status::text <> 'posted')))
 ORDER BY f.name;

\echo '== D2 intercompany I28: posted invoices to a group company whose mirror failed (expect no rows)'
SELECT t."sourceDocumentNumber" AS invoice, t.amount, t.error, t.attempts, t."updatedAt"
  FROM "IntercompanyTransaction" t JOIN "Document" d ON d.id = t."sourceDocumentId"
 WHERE t."organizationId" = (SELECT id FROM d0_org) AND t.status = 'failed' AND d.status::text IN ('posted', 'paid')
 ORDER BY t."updatedAt";

\echo '== D4 retry safety: journals of store credit, loyalty, payroll, deposits and separations by source type, and how many carry no posting key'
SELECT e."sourceType", count(*) AS entries, count(*) FILTER (WHERE e."postingKey" IS NULL) AS without_key,
       count(*) FILTER (WHERE e.status::text = 'reversed') AS reversed
  FROM "JournalEntry" e
 WHERE e."organizationId" = (SELECT id FROM d0_org)
   AND (e."sourceType" ILIKE '%store_credit%' OR e."sourceType" ILIKE '%loyal%' OR e."sourceType" ILIKE '%payroll%'
        OR e."sourceType" ILIKE '%deposit%' OR e."sourceType" ILIKE '%separation%')
 GROUP BY 1 ORDER BY 1;

\echo '== D4 likely double posts: same source and amount, twice within 2 minutes, neither reversed (review each)'
SELECT a."sourceType", a."sourceId", a."entryNumber" AS first_entry, b."entryNumber" AS second_entry,
       a."postingDate"::date AS day, t.amount
  FROM "JournalEntry" a
  JOIN "JournalEntry" b ON b."organizationId" = a."organizationId" AND b."sourceType" = a."sourceType"
   AND b."sourceId" IS NOT DISTINCT FROM a."sourceId" AND b.id <> a.id
   AND (b."createdAt", b.id) > (a."createdAt", a.id)
   AND b."createdAt" - a."createdAt" < interval '2 minutes'
  CROSS JOIN LATERAL (SELECT sum(l."baseDebit") AS amount FROM "JournalLine" l WHERE l."journalEntryId" = a.id) t
 WHERE a."organizationId" = (SELECT id FROM d0_org) AND a.status::text = 'posted' AND b.status::text = 'posted'
   AND a."reversalOfId" IS NULL AND b."reversalOfId" IS NULL
   AND (a."sourceType" ILIKE '%store_credit%' OR a."sourceType" ILIKE '%loyal%' OR a."sourceType" ILIKE '%payroll%'
        OR a."sourceType" ILIKE '%deposit%' OR a."sourceType" ILIKE '%separation%')
   AND t.amount = (SELECT sum(l."baseDebit") FROM "JournalLine" l WHERE l."journalEntryId" = b.id)
 ORDER BY a."createdAt";

\echo '== Open ledger integrity findings (nightly run)'
SELECT f.*
  FROM "LedgerIntegrityFinding" f
 WHERE f."organizationId" = (SELECT id FROM d0_org) AND f."resolvedAt" IS NULL;

\echo '   (later Wave D steps add their own blocks here when they ship)'
