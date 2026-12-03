-- Wave C (C4, accounting readiness 2026-12-03; owner decision: strict defaults for new organisations and DEMO).
-- New organisations get both from the bootstrap (OrganizationsService). Existing ones other than DEMO keep their
-- settings: an organisation turns them on from the fiscal period controls and the accounting settings.
--   - requireFiscalPeriod: posting on a day no fiscal period covers is refused (it was allowed).
--   - accounting.postingKeyReuse = refuse: a posting key replayed with different lines is refused with 409 instead of
--     returning the first entry and dropping the second posting.
UPDATE "Organization"
SET "requireFiscalPeriod" = true,
    "updatedAt" = CURRENT_TIMESTAMP
WHERE code = 'DEMO'
  AND NOT "requireFiscalPeriod";

INSERT INTO "Setting" (id, "organizationId", scope, "scopeType", "scopeId", key, value, "createdAt", "updatedAt")
SELECT gen_random_uuid()::text, o.id, 'organization', 'organization', '', 'accounting.postingKeyReuse',
       to_jsonb('refuse'::text), now(), now()
  FROM "Organization" o
 WHERE o.code = 'DEMO'
ON CONFLICT ("organizationId", "scopeType", "scopeId", key) DO UPDATE SET value = EXCLUDED.value, "updatedAt" = now();
