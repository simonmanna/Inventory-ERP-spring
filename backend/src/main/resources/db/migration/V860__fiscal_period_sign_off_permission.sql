-- Accounting Wave D (D6, readiness review 2026-12-14): signing a step of the period-close checklist off
-- (PUT /fiscal-periods/{id}/close-checklist/{key}) gets its own permission, fiscal_period:sign_off (deviation: Nest
-- gates it with fiscal_period:update, which also edits the periods and the posting controls).
-- Every role that could sign before keeps it: the permission goes to the holders of fiscal_period:update
-- (Administrator holds every permission). Take it away from a role, or give it to another one, to separate preparing
-- the close from signing its steps.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
VALUES (gen_random_uuid()::text, 'fiscal_period:sign_off', 'fiscal_period', 'sign_off', CURRENT_TIMESTAMP)
ON CONFLICT (key) DO NOTHING;

UPDATE "Role" r
SET permissions = coalesce(r.permissions, ARRAY[]::text[]) || ARRAY['fiscal_period:sign_off'],
    "updatedAt" = CURRENT_TIMESTAMP
WHERE r."deletedAt" IS NULL
  AND (r.name = 'Administrator' OR coalesce(r.permissions, ARRAY[]::text[]) @> ARRAY['fiscal_period:update'])
  AND NOT (coalesce(r.permissions, ARRAY[]::text[]) @> ARRAY['fiscal_period:sign_off']);
