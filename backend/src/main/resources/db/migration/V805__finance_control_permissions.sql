-- Wave C (C5, accounting readiness 2026-12-03): period-end and bank sign-off permissions split from the ordinary update
-- permissions (deviation: Nest gated them all with fiscal_period:update / bank_account:update).
--   fiscal_period:close         POST /fiscal-periods/{id}/close
--   fiscal_period:lock          POST /fiscal-periods/{id}/lock (cannot be undone)
--   fiscal_year:close           POST /fiscal-years/{id}/close
--   bank_reconciliation:approve POST /bank-reconciliation/statement (locks the reconciled statement)
-- Every role that could do these before keeps them: the period permissions go to holders of fiscal_period:update and
-- bank_reconciliation:approve to holders of bank_account:update (Administrator holds every permission). Take them
-- away from a role to separate the duties.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, split_part(k, ':', 1), split_part(k, ':', 2), CURRENT_TIMESTAMP
FROM unnest(ARRAY['fiscal_period:close', 'fiscal_period:lock', 'fiscal_year:close', 'bank_reconciliation:approve']) AS k
ON CONFLICT (key) DO NOTHING;

UPDATE "Role" r
SET permissions = (SELECT array_agg(DISTINCT p) FROM unnest(coalesce(r.permissions, ARRAY[]::text[])
                       || ARRAY['fiscal_period:close', 'fiscal_period:lock', 'fiscal_year:close']) AS p),
    "updatedAt" = CURRENT_TIMESTAMP
WHERE r."deletedAt" IS NULL
  AND (r.name = 'Administrator' OR coalesce(r.permissions, ARRAY[]::text[]) @> ARRAY['fiscal_period:update'])
  AND NOT (coalesce(r.permissions, ARRAY[]::text[]) @> ARRAY['fiscal_period:close', 'fiscal_period:lock',
                                                            'fiscal_year:close']);

UPDATE "Role" r
SET permissions = coalesce(r.permissions, ARRAY[]::text[]) || ARRAY['bank_reconciliation:approve'],
    "updatedAt" = CURRENT_TIMESTAMP
WHERE r."deletedAt" IS NULL
  AND (r.name = 'Administrator' OR coalesce(r.permissions, ARRAY[]::text[]) @> ARRAY['bank_account:update'])
  AND NOT (coalesce(r.permissions, ARRAY[]::text[]) @> ARRAY['bank_reconciliation:approve']);
