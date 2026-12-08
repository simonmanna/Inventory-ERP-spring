-- ADR-S103: back-fill the fixed-asset ledger from what the books already hold. Nothing in the register is repaired:
-- where an asset's register value (Asset."currentValue") differs from its ledger book value, the reconciliation report
-- lists it and the asset's next movement writes the ledger value. Every row written here says so in its notes.
--
-- Sources, in this order:
--   1. CIP capitalisations (ProjectCapitalisationAsset + its ProjectCapitalisation journal entry);
--   2. fixed-asset journal entries (asset_acquisition, asset_revaluation, asset_disposal, asset_impairment): one row per
--      entry with the deltas of its lines, classified by account;
--   3. posted depreciation rows (AssetDepreciation, including the month-end journal of the demo seeds);
--   4. an 'opening' row (no journal entry) for an asset with live movements but no capitalisation: its cost was put on
--      the books some other way (opening journal, supplier bill on the fixed asset account) or never was; either way
--      the reconciliation then shows the general ledger against the register's own cost;
--   5. a 'reversal' row for every back-filled row whose journal entry was reversed.
-- Unposted depreciation rows stay drafts: they never moved the general ledger.

CREATE FUNCTION public.fa_v841_local_date(ts TIMESTAMP, org TEXT) RETURNS DATE
    LANGUAGE plpgsql STABLE
    AS $$
DECLARE tz TEXT;
BEGIN
  IF ts IS NULL THEN RETURN NULL; END IF;
  SELECT nullif(timezone, '') INTO tz FROM "Organization" WHERE id = org;
  IF tz IS NULL THEN RETURN ts::date; END IF;
  BEGIN
    RETURN ((ts AT TIME ZONE 'UTC') AT TIME ZONE tz)::date;
  EXCEPTION WHEN others THEN
    RETURN ts::date;
  END;
END $$;

CREATE TEMP TABLE fa_v841_map ON COMMIT DROP AS
SELECT o.id AS org,
       (SELECT x."accountId" FROM "AccountMapping" x WHERE x."organizationId" = o.id AND x.key = 'fixed_asset_valuation'
         AND x."deletedAt" IS NULL LIMIT 1) AS cost,
       (SELECT x."accountId" FROM "AccountMapping" x WHERE x."organizationId" = o.id
         AND x.key = 'accumulated_depreciation' AND x."deletedAt" IS NULL LIMIT 1) AS accumulated,
       (SELECT x."accountId" FROM "AccountMapping" x WHERE x."organizationId" = o.id
         AND x.key = 'accumulated_impairment' AND x."deletedAt" IS NULL LIMIT 1) AS impairment,
       (SELECT x."accountId" FROM "AccountMapping" x WHERE x."organizationId" = o.id
         AND x.key = 'asset_revaluation_surplus' AND x."deletedAt" IS NULL LIMIT 1) AS surplus,
       (SELECT x."accountId" FROM "AccountMapping" x WHERE x."organizationId" = o.id AND x.key = 'asset_gain_loss'
         AND x."deletedAt" IS NULL LIMIT 1) AS gain_loss,
       (SELECT x."accountId" FROM "AccountMapping" x WHERE x."organizationId" = o.id
         AND x.key = 'asset_impairment_loss' AND x."deletedAt" IS NULL LIMIT 1) AS impairment_loss
FROM "Organization" o;

-- ---------------------------------------------------------------------------------------- 1. CIP capitalisations

INSERT INTO "AssetBookEntry" (id, "organizationId", "assetId", kind, "entryDate", gross, "costAccountId",
    "sourceType", "sourceId", "journalEntryId", "reversedAt", notes, "createdBy", "createdAt")
SELECT gen_random_uuid()::text, ca."organizationId", ca."assetId", 'capitalisation', pc."capitalisationDate",
       round(ca.amount, 2),
       coalesce((SELECT l."accountId" FROM "JournalLine" l WHERE l."journalEntryId" = pc."journalEntryId"
                 AND l."baseDebit" > 0 AND l.dimensions ->> 'assetId' = ca."assetId" LIMIT 1), m.cost),
       'project_capitalisation', pc.id, pc."journalEntryId",
       CASE WHEN pc.status = 'reversed' THEN coalesce(pc."reversedAt", now()) END,
       'Back-filled from CIP capitalisation ' || pc.number || ' (V841)', pc."createdBy", pc."createdAt"
FROM "ProjectCapitalisationAsset" ca
JOIN "ProjectCapitalisation" pc ON pc.id = ca."capitalisationId"
JOIN "Asset" a ON a.id = ca."assetId"
JOIN fa_v841_map m ON m.org = ca."organizationId"
WHERE pc."journalEntryId" IS NOT NULL;

-- ---------------------------------------------------------------------------------------- 2. fixed-asset journals

CREATE TEMP TABLE fa_v841_lines ON COMMIT DROP AS
SELECT e.id AS je, e."organizationId" AS org, e."sourceType" AS src, e."sourceId" AS asset, e."postingKey" AS pkey,
       e."postingDate" AS pdate, e."createdAt" AS created, e."createdBy" AS created_by, l."accountId" AS acc,
       l."baseDebit" - l."baseCredit" AS dr,
       (SELECT r."createdAt" FROM "JournalEntry" r WHERE r."reversalOfId" = e.id LIMIT 1) AS reversed,
       CASE
         WHEN l."accountId" = m.impairment OR ac.code = 'ACCUM-IMPAIRMENT' THEN 'imp'
         WHEN l."accountId" = m.accumulated OR c.key IN ('contra_asset', 'accumulated_depreciation') THEN 'dep'
         WHEN l."accountId" = m.surplus THEN 'sur'
         WHEN l."accountId" = m.gain_loss OR l."accountId" = m.impairment_loss OR ac.code = 'IMPAIRMENT-LOSS' THEN 'pl'
         WHEN l."accountId" = m.cost OR c.key = 'non_current_asset' THEN 'cost'
         ELSE 'other'
       END AS cls
FROM "JournalEntry" e
JOIN "JournalLine" l ON l."journalEntryId" = e.id
JOIN "Account" ac ON ac.id = l."accountId"
LEFT JOIN "AccountCategory" c ON c.id = ac."categoryId"
JOIN fa_v841_map m ON m.org = e."organizationId"
JOIN "Asset" a ON a.id = e."sourceId"
WHERE e."sourceType" IN ('asset_acquisition', 'asset_revaluation', 'asset_disposal', 'asset_impairment')
  AND e."reversalOfId" IS NULL
  AND e.status::text IN ('posted', 'reversed');

INSERT INTO "AssetBookEntry" (id, "organizationId", "assetId", kind, "entryDate", gross, depreciation, impairment,
    surplus, "lossInProfit", "costAccountId", "depreciationAccountId", "impairmentAccountId", "sourceType", "sourceId",
    "journalEntryId", "reversedAt", notes, "createdBy", "createdAt")
SELECT gen_random_uuid()::text, f.org, f.asset,
       CASE f.src
         WHEN 'asset_acquisition' THEN
           CASE WHEN min(f.reversed) IS NULL AND EXISTS (SELECT 1 FROM "AssetBookEntry" b WHERE b."assetId" = f.asset
                    AND b.kind = 'capitalisation' AND b."reversedAt" IS NULL)
                THEN 'cost_adjustment' ELSE 'capitalisation' END
         WHEN 'asset_revaluation' THEN 'revaluation'
         WHEN 'asset_disposal' THEN 'disposal'
         ELSE CASE WHEN coalesce(sum(-f.dr) FILTER (WHERE f.cls = 'imp'), 0) >= 0 THEN 'impairment'
                   ELSE 'impairment_reversal' END
       END,
       public.fa_v841_local_date(min(f.pdate), f.org),
       round(coalesce(sum(f.dr) FILTER (WHERE f.cls = 'cost'), 0), 2),
       round(coalesce(sum(-f.dr) FILTER (WHERE f.cls = 'dep'), 0), 2),
       round(coalesce(sum(-f.dr) FILTER (WHERE f.cls = 'imp'), 0), 2),
       CASE WHEN f.src = 'asset_disposal' THEN 0
            ELSE round(coalesce(sum(-f.dr) FILTER (WHERE f.cls = 'sur'), 0), 2) END,
       CASE WHEN f.src IN ('asset_revaluation', 'asset_impairment')
            THEN round(coalesce(sum(f.dr) FILTER (WHERE f.cls = 'pl'), 0), 2) ELSE 0 END,
       (array_agg(f.acc ORDER BY abs(f.dr) DESC) FILTER (WHERE f.cls = 'cost'))[1],
       (array_agg(f.acc ORDER BY abs(f.dr) DESC) FILTER (WHERE f.cls = 'dep'))[1],
       (array_agg(f.acc ORDER BY abs(f.dr) DESC) FILTER (WHERE f.cls = 'imp'))[1],
       f.src,
       CASE WHEN f.src = 'asset_acquisition' THEN f.asset ELSE nullif(substring(f.pkey FROM ':(.*)$'), '') END,
       f.je, min(f.reversed), 'Back-filled from the general ledger (V841)', min(f.created_by), min(f.created)
FROM fa_v841_lines f
GROUP BY f.je, f.org, f.asset, f.src, f.pkey
HAVING coalesce(sum(f.dr) FILTER (WHERE f.cls = 'cost'), 0) <> 0
    OR coalesce(sum(f.dr) FILTER (WHERE f.cls = 'dep'), 0) <> 0
    OR coalesce(sum(f.dr) FILTER (WHERE f.cls = 'imp'), 0) <> 0
    OR coalesce(sum(f.dr) FILTER (WHERE f.cls = 'sur'), 0) <> 0;

-- ---------------------------------------------------------------------------------------- 3. posted depreciation

INSERT INTO "AssetBookEntry" (id, "organizationId", "assetId", kind, "entryDate", period, depreciation, months, units,
    "depreciationAccountId", "sourceType", "sourceId", "journalEntryId", "reversedAt", notes, "createdBy",
    "createdAt")
SELECT gen_random_uuid()::text, d."organizationId", d."assetId", 'depreciation',
       coalesce(public.fa_v841_local_date(e."postingDate", d."organizationId"),
                CASE WHEN d.period ~ '^\d{4}-\d{2}' THEN to_date(left(d.period, 7) || '-01', 'YYYY-MM-DD') END,
                d."createdAt"::date),
       CASE WHEN d.period ~ '^\d{4}-\d{2}' THEN d.period END,
       round(d."depreciationAmount", 2), 1, coalesce(u.units, 0),
       coalesce((SELECT l."accountId" FROM "JournalLine" l WHERE l."journalEntryId" = d."journalEntryId"
                 AND l."baseCredit" > 0 ORDER BY l."baseCredit" DESC LIMIT 1), m.accumulated),
       'asset_depreciation', d.id, d."journalEntryId",
       (SELECT r."createdAt" FROM "JournalEntry" r WHERE r."reversalOfId" = d."journalEntryId"
         AND e."sourceType" = 'asset_depreciation' LIMIT 1),
       'Back-filled from posted depreciation (V841)', d."createdBy", coalesce(d."postedAt", d."createdAt")
FROM "AssetDepreciation" d
JOIN "Asset" a ON a.id = d."assetId"
JOIN fa_v841_map m ON m.org = d."organizationId"
LEFT JOIN "JournalEntry" e ON e.id = d."journalEntryId"
LEFT JOIN "AssetUsage" u ON u."organizationId" = d."organizationId" AND u."assetId" = d."assetId"
    AND u.period = left(d.period, 7)
WHERE d."isPosted" AND d."depreciationAmount" <> 0;

-- ---------------------------------------------------------------------------------------- 4. opening rows

INSERT INTO "AssetBookEntry" (id, "organizationId", "assetId", kind, "entryDate", gross, "costAccountId",
    "sourceType", "sourceId", notes, "createdAt")
SELECT gen_random_uuid()::text, a."organizationId", a.id, 'opening',
       coalesce(a."inServiceDate", a."purchaseDate"::date,
                (SELECT min(b."entryDate") FROM "AssetBookEntry" b WHERE b."assetId" = a.id), a."createdAt"::date),
       round(CASE WHEN a."capitalizedCost" > 0 THEN a."capitalizedCost" ELSE coalesce(a."purchaseCost", 0) END, 2),
       m.cost, 'asset_backfill', a.id,
       'Back-filled (V841): the asset has postings but no capitalisation entry; its cost is taken as on the books',
       now()
FROM "Asset" a
JOIN fa_v841_map m ON m.org = a."organizationId"
WHERE EXISTS (SELECT 1 FROM "AssetBookEntry" b WHERE b."assetId" = a.id AND b."reversedAt" IS NULL
                AND b.kind IN ('depreciation', 'revaluation', 'impairment', 'impairment_reversal', 'disposal'))
  AND NOT EXISTS (SELECT 1 FROM "AssetBookEntry" b WHERE b."assetId" = a.id AND b."reversedAt" IS NULL
                    AND b.kind IN ('capitalisation', 'opening'));

-- ---------------------------------------------------------------------------------------- 5. reversals

INSERT INTO "AssetBookEntry" (id, "organizationId", "assetId", kind, "entryDate", period, gross, depreciation,
    impairment, surplus, "lossInProfit", months, units, "costAccountId", "depreciationAccountId",
    "impairmentAccountId", "sourceType", "sourceId", "journalEntryId", "reversalOfId", notes, "createdAt")
SELECT gen_random_uuid()::text, b."organizationId", b."assetId", 'reversal',
       coalesce(public.fa_v841_local_date(r."postingDate", b."organizationId"), b."reversedAt"::date),
       b.period, -b.gross, -b.depreciation, -b.impairment, -b.surplus, -b."lossInProfit", -b.months, -b.units,
       b."costAccountId", b."depreciationAccountId", b."impairmentAccountId", b."sourceType", b."sourceId", r.id, b.id,
       'Back-filled reversal (V841)', b."reversedAt"
FROM "AssetBookEntry" b
LEFT JOIN "ProjectCapitalisation" pc ON b."sourceType" = 'project_capitalisation' AND pc.id = b."sourceId"
LEFT JOIN LATERAL (
    SELECT x.id, x."postingDate" FROM "JournalEntry" x
    WHERE (pc.id IS NOT NULL AND x.id = pc."reversalEntryId")
       OR (pc.id IS NULL AND x."reversalOfId" = b."journalEntryId")
    LIMIT 1) r ON true
WHERE b."reversedAt" IS NOT NULL AND b.kind <> 'reversal';

-- ---------------------------------------------------------------------------------------- register flags

UPDATE "Asset" a SET capitalised = true
WHERE EXISTS (SELECT 1 FROM "AssetBookEntry" b WHERE b."assetId" = a.id AND b."reversedAt" IS NULL
                AND b.kind IN ('capitalisation', 'opening'));

-- Depreciation starts in the in-service month (owner decision D2): give every capitalised asset one.
UPDATE "Asset" a SET "inServiceDate" = coalesce(
        (SELECT q."acquisitionDate"::date FROM "AssetAcquisition" q WHERE q."assetId" = a.id LIMIT 1),
        a."purchaseDate"::date,
        (SELECT min(b."entryDate") FROM "AssetBookEntry" b WHERE b."assetId" = a.id),
        a."createdAt"::date)
WHERE a.capitalised AND a."inServiceDate" IS NULL;

-- The acquisition's own journal entry, for the asset page.
UPDATE "AssetAcquisition" q SET "journalEntryId" = (SELECT e.id FROM "JournalEntry" e
        WHERE e."organizationId" = q."organizationId" AND e."sourceType" = 'asset_acquisition'
          AND e."sourceId" = q."assetId" AND e.status = 'posted' AND e."reversalOfId" IS NULL
        ORDER BY e."createdAt" DESC LIMIT 1)
WHERE q."journalEntryId" IS NULL;

UPDATE "AssetDisposal" x SET "journalEntryId" = (SELECT e.id FROM "JournalEntry" e
        WHERE e."organizationId" = x."organizationId" AND e."sourceType" = 'asset_disposal'
          AND e."postingKey" = 'asset_disposal:' || x.id LIMIT 1)
WHERE x."journalEntryId" IS NULL;

UPDATE "AssetRevaluation" v SET "journalEntryId" = (SELECT e.id FROM "JournalEntry" e
        WHERE e."organizationId" = v."organizationId" AND e."sourceType" = 'asset_revaluation'
          AND e."postingKey" = 'asset_revaluation:' || v.id LIMIT 1)
WHERE v."journalEntryId" IS NULL;

DROP FUNCTION public.fa_v841_local_date(TIMESTAMP, TEXT);
