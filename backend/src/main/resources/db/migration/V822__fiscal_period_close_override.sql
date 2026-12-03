-- Wave C (C3, accounting readiness 2026-12-03; owner decision: a clean integrity check blocks the close, with an
-- audited override). An open LedgerIntegrityFinding (an unbalanced entry, a broken period, or a sub-ledger that no
-- longer ties to its GL account) now holds POST /fiscal-periods/{id}/close. fiscal_period:close_override lets a
-- holder close anyway with a written reason, recorded in the audit log.
--
-- Granted to Administrator (who holds every permission) and to every role that can reopen a period
-- (fiscal_period:reopen), the existing senior period-control permission.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, split_part(k, ':', 1), split_part(k, ':', 2), CURRENT_TIMESTAMP
FROM unnest(ARRAY['fiscal_period:close_override']) AS k
ON CONFLICT (key) DO NOTHING;

UPDATE "Role"
SET permissions = coalesce(permissions, ARRAY[]::text[]) || ARRAY['fiscal_period:close_override'],
    "updatedAt" = CURRENT_TIMESTAMP
WHERE "deletedAt" IS NULL
  AND (name = 'Administrator' OR coalesce(permissions, ARRAY[]::text[]) @> ARRAY['fiscal_period:reopen'])
  AND NOT (coalesce(permissions, ARRAY[]::text[]) @> ARRAY['fiscal_period:close_override']);
