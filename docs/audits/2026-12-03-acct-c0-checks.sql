-- Accounting readiness Wave C, step C0 (2026-12-03): READ-ONLY data checks.
--
-- Run on a RESTORED COPY of live (never on the live database itself), as a role that can read every row:
--   psql -v org_code=DEMO -f docs/audits/2026-12-03-acct-c0-checks.sql <restored-copy>
-- Every statement is a SELECT. Each result sizes one finding of the 2026-12-03 audit; a repair, where one is
-- needed, ships separately, is rehearsed on a copy first and needs the owner's OK.
-- Ground rule (owner, 2026-11-20): DEMO is the organisation to test with; GQDEMO is out of scope.

\set ON_ERROR_STOP on
\pset pager off
\echo 'Organisation:' :'org_code'

CREATE TEMP VIEW c0_org AS SELECT id FROM "Organization" WHERE code = :'org_code';

-- GL credit balance (credit − debit, base currency) of the account a mapping key points at.
CREATE TEMP VIEW c0_gl AS
SELECT m.key, m."accountId", a.code,
       coalesce((SELECT sum(l."baseCredit" - l."baseDebit") FROM "JournalLine" l JOIN "JournalEntry" e
                  ON e.id = l."journalEntryId" WHERE l."accountId" = m."accountId"
                  AND e.status::text IN ('posted', 'reversed')), 0) AS gl_credit
  FROM "AccountMapping" m JOIN "Account" a ON a.id = m."accountId"
 WHERE m."organizationId" = (SELECT id FROM c0_org) AND m."deletedAt" IS NULL;

\echo '== P1-1 delivery loss: lines whose booked loss has no posting, or whose last posting targets another value'
SELECT ll.id AS load_line, ll."lossValue",
       (SELECT e."postingKey" FROM "JournalEntry" e WHERE e."organizationId" = ll."organizationId"
          AND e."postingKey" LIKE 'delivery-loss:' || ll.id || ':%' AND e."reversalOfId" IS NULL
        ORDER BY e."createdAt" DESC LIMIT 1) AS last_key
  FROM "FleetLoadLine" ll
 WHERE ll."organizationId" = (SELECT id FROM c0_org) AND coalesce(ll."lossValue", 0) <> 0
   AND coalesce((SELECT regexp_replace(e."postingKey", '^.*:', '') FROM "JournalEntry" e
                  WHERE e."organizationId" = ll."organizationId"
                    AND e."postingKey" LIKE 'delivery-loss:' || ll.id || ':%' AND e."reversalOfId" IS NULL
                  ORDER BY e."createdAt" DESC LIMIT 1), '') <> trim(trailing '.' FROM trim(trailing '0' FROM
                  ll."lossValue"::text));

\echo '== P1-2 loyalty: point redemptions with no store credit issued within a minute (heuristic: review each)'
SELECT r.id, r."partnerId", r.delta, r."createdAt"
  FROM "LoyaltyLedger" r
 WHERE r."organizationId" = (SELECT id FROM c0_org) AND r.reason = 'redemption'
   AND NOT EXISTS (SELECT 1 FROM "StoreCreditLedger" s JOIN "StoreCredit" c ON c.id = s."storeCreditId"
                    WHERE c."partnerId" = r."partnerId" AND s.reason = 'loyalty_redemption'
                      AND s."createdAt" BETWEEN r."createdAt" - interval '1 minute' AND r."createdAt" + interval '1 minute');

\echo '== P1-3 gift cards / returns without a receipt: likely double posts (same amount, partner and shift within 2 minutes)'
SELECT 'gift_card' AS kind, a.id, b.id AS twin, a."initialAmount" AS amount, a."createdAt"
  FROM "PosGiftCard" a JOIN "PosGiftCard" b ON b."organizationId" = a."organizationId" AND b.id > a.id
   AND b."initialAmount" = a."initialAmount" AND b."cashSessionId" IS NOT DISTINCT FROM a."cashSessionId"
   AND b."partnerId" IS NOT DISTINCT FROM a."partnerId" AND abs(extract(epoch FROM b."createdAt" - a."createdAt")) < 120
 WHERE a."organizationId" = (SELECT id FROM c0_org)
UNION ALL
SELECT 'no_receipt_return', a.id, b.id, a.amount, a."createdAt"
  FROM "PosNoReceiptReturn" a JOIN "PosNoReceiptReturn" b ON b."organizationId" = a."organizationId" AND b.id > a.id
   AND b.amount = a.amount AND b."cashSessionId" IS NOT DISTINCT FROM a."cashSessionId"
   AND b.items::text = a.items::text AND abs(extract(epoch FROM b."createdAt" - a."createdAt")) < 120
 WHERE a."organizationId" = (SELECT id FROM c0_org);

\echo '== P1-4 bank import: statement lines filed under a BankAccount row id instead of its GL account (C2 V821 repairs)'
SELECT ba.name, ba."accountId" AS gl_account, count(*) AS lines, sum(l.amount) AS amount
  FROM "BankStatementLine" l JOIN "BankAccount" ba ON ba.id = l."bankAccountId"
 WHERE l."organizationId" = (SELECT id FROM c0_org)
 GROUP BY ba.name, ba."accountId";

\echo '== P1-5 sub-ledger tie-outs (GL credit vs sub-ledger; difference should be 0)'
SELECT 'tips (pos_tips_payable)' AS ledger, g.code, g.gl_credit,
       (SELECT coalesce(sum(CASE WHEN kind = 'tip' THEN amount ELSE -amount END), 0) FROM "PosTip"
         WHERE "organizationId" = (SELECT id FROM c0_org)) AS subledger
  FROM c0_gl g WHERE g.key = 'pos_tips_payable'
UNION ALL
SELECT 'gift cards (gift_card)', g.code, g.gl_credit,
       (SELECT coalesce(sum(balance), 0) FROM "PosGiftCard" WHERE "organizationId" = (SELECT id FROM c0_org))
  FROM c0_gl g WHERE g.key = 'gift_card'
UNION ALL
SELECT 'store credit (store_credit)', g.code, g.gl_credit,
       (SELECT coalesce(sum(balance), 0) FROM "StoreCredit" WHERE "organizationId" = (SELECT id FROM c0_org))
  FROM c0_gl g WHERE g.key = 'store_credit'
UNION ALL
SELECT 'rental deposits (rental_deposit, C7)', g.code, g.gl_credit,
       (SELECT coalesce(sum(d."totalCollected" - d."totalApplied" - d."totalRefunded" - d."totalForfeited"), 0)
          FROM "RentalDeposit" d WHERE d."organizationId" = (SELECT id FROM c0_org)
           AND NOT EXISTS (SELECT 1 FROM "RentalDepositMovement" m WHERE m."depositId" = d.id
                            AND m.type = 'collected' AND m."journalEntryId" IS NULL))
  FROM c0_gl g WHERE g.key = 'rental_deposit';
\echo '   (deferred revenue, unbilled revenue and bank statements: GET /reports/accounting/integrity on the copy)'

\echo '== Rental deposits held before C7 (sub-ledger only; their cash never reached the GL)'
SELECT count(*) AS deposits, coalesce(sum(d."totalCollected" - d."totalApplied" - d."totalRefunded"
       - d."totalForfeited"), 0) AS open_amount
  FROM "RentalDeposit" d
 WHERE d."organizationId" = (SELECT id FROM c0_org)
   AND EXISTS (SELECT 1 FROM "RentalDepositMovement" m WHERE m."depositId" = d.id AND m.type = 'collected'
                AND m."journalEntryId" IS NULL);

\echo '== I13 open posting-key conflicts'
SELECT "postingKey", "sourceType", "sourceId", "journalEntryId", "createdAt"
  FROM "PostingKeyConflict" WHERE "organizationId" = (SELECT id FROM c0_org) AND "resolvedAt" IS NULL
 ORDER BY "createdAt";

\echo '== Open ledger integrity findings (nightly run)'
SELECT "checkKey", failures, "firstSeenAt", "lastSeenAt"
  FROM "LedgerIntegrityFinding" WHERE "organizationId" = (SELECT id FROM c0_org) AND status = 'open';

\echo '== C4 sale dead letters held by a closed or locked period (supervisor can re-date them)'
SELECT "opType", status, count(*) AS ops, min("occurredAt") AS oldest
  FROM "SyncOpDeadLetter"
 WHERE "organizationId" = (SELECT id FROM c0_org) AND "resolvedAt" IS NULL
   AND "opType" IN ('sale.checkout', 'tab.settle', 'sale.refund', 'sale.void', 'payment.receive', 'expense.create',
                    'cash_session.movement')
 GROUP BY "opType", status;

\echo '== C4 deferral slices that failed to release'
SELECT r."scheduleId", r."periodEnd", r.amount, r."lastError", r."lastFailedAt"
  FROM "DeferralRelease" r
 WHERE r."organizationId" = (SELECT id FROM c0_org) AND r."journalEntryId" IS NULL AND r."periodEnd" < now()
 ORDER BY r."periodEnd";

\echo '== C1 accounts the system resolves by code (review the category of each: an adopted account of the wrong type'
\echo '   used to receive postings silently; C1 now refuses that)'
SELECT a.code, a.name, c.key AS category, string_agg(m.key, ', ') AS mapped_as
  FROM "Account" a LEFT JOIN "AccountCategory" c ON c.id = a."categoryId"
  LEFT JOIN "AccountMapping" m ON m."accountId" = a.id AND m."deletedAt" IS NULL
 WHERE a."organizationId" = (SELECT id FROM c0_org) AND a."deletedAt" IS NULL
   AND a.code IN ('2190', '2195', '1215', '4150', '5190', '6410', '2165', '5970', '5971', '2178', '4296', '2350', '2176')
 GROUP BY a.code, a.name, c.key ORDER BY a.code;
