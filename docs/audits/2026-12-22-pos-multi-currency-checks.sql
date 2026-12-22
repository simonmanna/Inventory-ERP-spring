-- POS multi-currency tills (ADR-S106), phase MC-3.5 (2026-12-22): READ-ONLY reconciliation checks.
--
-- Run as a role that can read every row, on a restored copy or on the database itself (every statement is a SELECT;
-- the temp view holds no data):
--   psql -v org_code=DEMO -f docs/audits/2026-12-22-pos-multi-currency-checks.sql <database>
-- Each block is one question of GET /pos/reports/currency-reconciliation
-- (accounting/application/TillCurrencyReconciliation.java). A block that returns no row found no difference; block 0
-- says how much there was to check. When that class changes, change the block with it.
-- Ground rule (owner, 2026-11-20): DEMO is the organisation to test with.

\set ON_ERROR_STOP on
\pset pager off
\echo 'Organisation:' :'org_code'

CREATE TEMP VIEW mc_org AS SELECT id, upper("currencyCode") AS base FROM "Organization" WHERE code = :'org_code';

\echo '0. What there is to check'
SELECT (SELECT count(*) FROM "PosTillCurrency" t WHERE t."organizationId" = (SELECT id FROM mc_org)) AS till_currencies,
       (SELECT count(*) FROM "CashRegisterCurrencyAccount" m WHERE m."organizationId" = (SELECT id FROM mc_org)) AS drawers,
       (SELECT count(*) FROM "CashSessionCurrency" c WHERE c."organizationId" = (SELECT id FROM mc_org)) AS shift_drawers,
       (SELECT count(*) FROM "CashCurrencyMovement" m WHERE m."organizationId" = (SELECT id FROM mc_org)) AS drawer_movements,
       (SELECT count(*) FROM "Payment" p WHERE p."organizationId" = (SELECT id FROM mc_org)
           AND p."tenderCurrencyId" IS NOT NULL) AS payments_with_a_tender_currency,
       (SELECT count(*) FROM "PosCashOutLine" o WHERE o."organizationId" = (SELECT id FROM mc_org)) AS cash_out_lines;

\echo '1a. Drawers: shift movements that differ from their journal entries (amount in the currency, or value)'
WITH d AS (
    SELECT m."accountId", m."currencyCode" FROM "CashRegisterCurrencyAccount" m
     WHERE m."organizationId" = (SELECT id FROM mc_org)
    UNION
    SELECT c."accountId", c."currencyCode" FROM "CashSessionCurrency" c
     WHERE c."organizationId" = (SELECT id FROM mc_org)
), recorded AS (
    SELECT m."accountId", m."currencyCode",
           sum(CASE WHEN m."movementType" IN ('sale', 'pay_in', 'adjustment') THEN m.amount ELSE -m.amount END) AS amount,
           sum(CASE WHEN m."movementType" IN ('sale', 'pay_in', 'adjustment') THEN m."baseAmount"
                    ELSE -m."baseAmount" END) AS value
      FROM "CashCurrencyMovement" m
     WHERE m."organizationId" = (SELECT id FROM mc_org)
     GROUP BY 1, 2
), posted AS (
    SELECT l."accountId", upper(l."currencyId") AS currency,
           sum(l.debit - l.credit) AS amount, sum(l."baseDebit" - l."baseCredit") AS value
      FROM "JournalLine" l
      JOIN "JournalEntry" e ON e.id = l."journalEntryId" AND e.status::text IN ('posted', 'reversed')
     WHERE l."organizationId" = (SELECT id FROM mc_org)
       AND EXISTS (SELECT 1 FROM "CashCurrencyMovement" m
                    WHERE m."journalEntryId" = e.id AND m."accountId" = l."accountId"
                      AND upper(m."currencyCode") = upper(l."currencyId"))
     GROUP BY 1, 2
)
SELECT a.code AS account, d."currencyCode" AS currency,
       coalesce(r.amount, 0) AS movements, coalesce(p.amount, 0) AS journal_entries,
       coalesce(r.value, 0) AS movements_value, coalesce(p.value, 0) AS journal_entries_value
  FROM d
  JOIN "Account" a ON a.id = d."accountId"
  LEFT JOIN recorded r ON r."accountId" = d."accountId" AND r."currencyCode" = d."currencyCode"
  LEFT JOIN posted p ON p."accountId" = d."accountId" AND p.currency = upper(d."currencyCode")
 WHERE abs(coalesce(r.amount, 0) - coalesce(p.amount, 0)) > 0.01
    OR abs(coalesce(r.value, 0) - coalesce(p.value, 0)) > 0.01
 ORDER BY 1, 2;

\echo '1b. Drawers that hold less than nothing in their currency'
SELECT a.code AS account, d."currencyCode" AS currency, b.amount
  FROM (SELECT m."accountId", m."currencyCode" FROM "CashRegisterCurrencyAccount" m
         WHERE m."organizationId" = (SELECT id FROM mc_org)
        UNION
        SELECT c."accountId", c."currencyCode" FROM "CashSessionCurrency" c
         WHERE c."organizationId" = (SELECT id FROM mc_org)) d
  JOIN "Account" a ON a.id = d."accountId"
  CROSS JOIN LATERAL (
       SELECT coalesce(sum(l.debit - l.credit), 0) AS amount
         FROM "JournalLine" l
         JOIN "JournalEntry" e ON e.id = l."journalEntryId" AND e.status::text IN ('posted', 'reversed')
        WHERE l."accountId" = d."accountId" AND upper(l."currencyId") = upper(d."currencyCode")) b
 WHERE b.amount < -0.01
 ORDER BY 1, 2;

\echo '2a. Open shifts whose drawer does not hold what its float and movements say'
SELECT c."cashSessionId", r.code AS register, c."currencyCode" AS currency,
       c."openingFloat" + coalesce(mv.amount, 0) AS expected, gl.amount AS ledger
  FROM "CashSessionCurrency" c
  JOIN "CashSession" s ON s.id = c."cashSessionId" AND s.status = 'open'
  JOIN "CashRegister" r ON r.id = s."cashRegisterId"
  LEFT JOIN LATERAL (
       SELECT sum(CASE WHEN m."movementType" IN ('sale', 'pay_in', 'adjustment') THEN m.amount ELSE -m.amount END) AS amount
         FROM "CashCurrencyMovement" m
        WHERE m."cashSessionId" = c."cashSessionId" AND m."currencyCode" = c."currencyCode") mv ON true
  CROSS JOIN LATERAL (
       SELECT coalesce(sum(l.debit - l.credit), 0) AS amount
         FROM "JournalLine" l
         JOIN "JournalEntry" e ON e.id = l."journalEntryId" AND e.status::text IN ('posted', 'reversed')
        WHERE l."accountId" = c."accountId" AND upper(l."currencyId") = upper(c."currencyCode")) gl
 WHERE c."organizationId" = (SELECT id FROM mc_org)
   AND abs(c."openingFloat" + coalesce(mv.amount, 0) - gl.amount) > 0.01
 ORDER BY 2, 3;

\echo '2b. Counted shifts: the count, the difference and what was posted for it do not agree'
SELECT c."cashSessionId", r.code AS register, c."currencyCode" AS currency,
       c."openingFloat" + coalesce(mv.amount, 0) AS expected_now, c."closingExpected", c."closingCounted",
       c."closingDifference", coalesce(v.amount, 0) AS posted,
       c."closingDifferenceBase", coalesce(v.value, 0) AS posted_value
  FROM "CashSessionCurrency" c
  JOIN "CashSession" s ON s.id = c."cashSessionId"
  JOIN "CashRegister" r ON r.id = s."cashRegisterId"
  LEFT JOIN LATERAL (
       SELECT sum(CASE WHEN m."movementType" IN ('sale', 'pay_in', 'adjustment') THEN m.amount ELSE -m.amount END) AS amount
         FROM "CashCurrencyMovement" m
        WHERE m."cashSessionId" = c."cashSessionId" AND m."currencyCode" = c."currencyCode") mv ON true
  LEFT JOIN LATERAL (
       SELECT sum(l.debit - l.credit) AS amount, sum(l."baseDebit" - l."baseCredit") AS value
         FROM "JournalLine" l
        WHERE l."journalEntryId" = c."varianceJournalEntryId" AND l."accountId" = c."accountId") v ON true
 WHERE c."organizationId" = (SELECT id FROM mc_org) AND c."closingCounted" IS NOT NULL
   AND (abs(c."closingExpected" - (c."openingFloat" + coalesce(mv.amount, 0))) > 0.01
        OR abs(c."closingDifference" - (c."closingCounted" - c."closingExpected")) > 0.01
        OR abs(coalesce(v.amount, 0) - c."closingDifference") > 0.01
        OR abs(coalesce(v.value, 0) - c."closingDifferenceBase") > 0.01)
 ORDER BY 2, 3;

\echo '2c. Counted shifts whose own journals did not move the drawer by the count less the float (integrity check I29)'
WITH c AS (
    SELECT c.id, c."cashSessionId", c."currencyCode", c."accountId", c."openingFloat", c."closingCounted",
           c."varianceJournalEntryId"
      FROM "CashSessionCurrency" c
     WHERE c."organizationId" = (SELECT id FROM mc_org) AND c."closingCounted" IS NOT NULL
), own AS (
    SELECT c.id AS cid, m."journalEntryId" AS entry
      FROM c
      JOIN "CashCurrencyMovement" m ON m."cashSessionId" = c."cashSessionId"
       AND m."currencyCode" = c."currencyCode" AND m."journalEntryId" IS NOT NULL
    UNION
    SELECT c.id, c."varianceJournalEntryId" FROM c WHERE c."varianceJournalEntryId" IS NOT NULL
), gl AS (
    SELECT o.cid, sum(l.debit - l.credit) AS amount
      FROM own o
      JOIN c ON c.id = o.cid
      JOIN "JournalEntry" e ON e.id = o.entry AND e.status::text IN ('posted', 'reversed')
      JOIN "JournalLine" l ON l."journalEntryId" = e.id AND l."accountId" = c."accountId"
       AND upper(l."currencyId") = upper(c."currencyCode")
     GROUP BY o.cid
)
SELECT c."cashSessionId", c."currencyCode" AS currency, c."closingCounted" - c."openingFloat" AS counted_less_float,
       coalesce(gl.amount, 0) AS own_journals
  FROM c
  LEFT JOIN gl ON gl.cid = c.id
 WHERE abs(coalesce(gl.amount, 0) - (c."closingCounted" - c."openingFloat")) > 0.01
 ORDER BY 1, 2;

\echo '3a. Cash tenders in another currency without a drawer movement of their amount'
SELECT p."paymentNumber", p."tenderCurrencyId" AS currency, p."tenderAmount",
       (SELECT coalesce(sum(m.amount), 0) FROM "CashCurrencyMovement" m
         WHERE m."paymentId" = p.id AND m."movementType" = 'sale' AND m."currencyCode" = p."tenderCurrencyId") AS moved
  FROM "Payment" p
 WHERE p."organizationId" = (SELECT id FROM mc_org) AND p.direction = 'inbound' AND p."paymentMethod" = 'cash'
   AND p."cashSessionId" IS NOT NULL AND p."tenderCurrencyId" IS NOT NULL
   AND upper(p."tenderCurrencyId") <> (SELECT base FROM mc_org)
   AND (SELECT coalesce(sum(m.amount), 0) FROM "CashCurrencyMovement" m
         WHERE m."paymentId" = p.id AND m."movementType" = 'sale' AND m."currencyCode" = p."tenderCurrencyId")
       <> p."tenderAmount"
 ORDER BY 1;

\echo '3b. Change or refund given in another currency without a drawer movement of its amount'
SELECT p."paymentNumber", o.kind, o."currencyCode" AS currency, sum(o.amount) AS given,
       (SELECT coalesce(sum(m.amount), 0) FROM "CashCurrencyMovement" m
         WHERE m."paymentId" = p.id AND m."movementType" = o.kind AND m."currencyCode" = o."currencyCode") AS moved
  FROM "PosCashOutLine" o
  JOIN "Payment" p ON p.id = o."paymentId"
 WHERE o."organizationId" = (SELECT id FROM mc_org) AND p."paymentMethod" = 'cash' AND p."cashSessionId" IS NOT NULL
   AND upper(o."currencyCode") <> (SELECT base FROM mc_org)
 GROUP BY p.id, p."paymentNumber", o.kind, o."currencyCode"
HAVING sum(o.amount) <> (SELECT coalesce(sum(m.amount), 0) FROM "CashCurrencyMovement" m
                          WHERE m."paymentId" = p.id AND m."movementType" = o.kind
                            AND m."currencyCode" = o."currencyCode")
 ORDER BY 1;

\echo '4a. Refunds in a tender''s currency that differ from what the original records, or exceed what it received'
SELECT p."paymentNumber", p."tenderCurrencyId" AS currency, p."tenderAmount" AS received,
       coalesce(p."tenderRefundedAmount", 0) AS recorded_refunded, coalesce(r.amount, 0) AS refunds_paid_out
  FROM "Payment" p
  LEFT JOIN LATERAL (
       SELECT sum(x."tenderAmount") AS amount
         FROM "Payment" x
        WHERE x."refundOfId" = p.id AND x.direction = 'outbound'
          AND x."tenderCurrencyId" = p."tenderCurrencyId") r ON true
 WHERE p."organizationId" = (SELECT id FROM mc_org) AND p.direction = 'inbound' AND p."tenderCurrencyId" IS NOT NULL
   AND (coalesce(p."tenderRefundedAmount", 0) <> coalesce(r.amount, 0)
        OR coalesce(p."tenderRefundedAmount", 0) > p."tenderAmount")
 ORDER BY 1;

\echo '4b. Till refunds that do not name their original payment or have no journal entry'
SELECT x."paymentNumber", x."tenderCurrencyId" AS currency, x."refundOfId", x."journalEntryId"
  FROM "Payment" x
 WHERE x."organizationId" = (SELECT id FROM mc_org) AND x.direction = 'outbound'
   AND EXISTS (SELECT 1 FROM "PosCashOutLine" o WHERE o."paymentId" = x.id AND o.kind = 'refund')
   AND (x."refundOfId" IS NULL OR x."journalEntryId" IS NULL)
 ORDER BY 1;

\echo '5. Exchange differences of till payments: expected, recorded on the payments, posted (one row, shown always)'
SELECT e.expected, r.recorded, g.posted,
       abs(e.expected - r.recorded) <= 0.01 AND abs(e.expected - g.posted) <= 0.01 AS ok
  FROM (SELECT coalesce(sum(o."baseAmount" - o."carryingAmount"), 0) AS expected
          FROM "PosCashOutLine" o
         WHERE o."organizationId" = (SELECT id FROM mc_org) AND o."carryingAmount" IS NOT NULL) e,
       (SELECT coalesce(sum(p."fxAmount"), 0) AS recorded
          FROM "Payment" p
         WHERE p."organizationId" = (SELECT id FROM mc_org)
           AND EXISTS (SELECT 1 FROM "PosCashOutLine" o WHERE o."paymentId" = p.id)) r,
       (SELECT coalesce(sum(l."baseCredit" - l."baseDebit"), 0) AS posted
          FROM "JournalLine" l
          JOIN "JournalEntry" je ON je.id = l."journalEntryId" AND je.status::text IN ('posted', 'reversed')
         WHERE l."organizationId" = (SELECT id FROM mc_org)
           AND l."accountId" IN (SELECT m."accountId" FROM "AccountMapping" m
                                  WHERE m."organizationId" = (SELECT id FROM mc_org)
                                    AND m.key IN ('fx_gain', 'fx_loss') AND m."deletedAt" IS NULL)
           AND je.id IN (SELECT p."journalEntryId" FROM "Payment" p
                          WHERE p."organizationId" = (SELECT id FROM mc_org)
                            AND EXISTS (SELECT 1 FROM "PosCashOutLine" o WHERE o."paymentId" = p.id))) g;
