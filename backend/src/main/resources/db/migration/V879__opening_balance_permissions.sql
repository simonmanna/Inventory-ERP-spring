-- ADR-S108: who enters, who approves and who closes the move from the old books.
--   opening_balance:create   enter an old balance (it is not posted yet)
--   opening_balance:approve  approve and post it, decide the VAT status of an advance
--   opening_balance:close    the cut-off date
-- None of them does anything until a company sets a cut-off date. The two that exist go to nobody new, because they open
-- the page a company without a cut-off date uses: "opening_balance:read" and "opening_balance:post" (posts directly).
-- New companies get the same from RoleTemplates; keep the two in step.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, split_part(k, ':', 1), split_part(k, ':', 2), CURRENT_TIMESTAMP
FROM unnest(ARRAY['opening_balance:create', 'opening_balance:approve', 'opening_balance:close']) AS k
ON CONFLICT (key) DO NOTHING;

-- The templates are recognised by their name and by a permission they started with, so a role a company made itself
-- under the same name, or emptied, gets nothing.
WITH grants (name, marker, permissions) AS (VALUES
    ('Bookkeeper', 'journal_entry:create', ARRAY['opening_balance:create']),
    ('Sales Manager', 'sales:order:approve', ARRAY['opening_balance:create']),
    ('Accountant', 'journal_entry:post', ARRAY['opening_balance:create', 'opening_balance:approve']),
    ('Finance Manager', 'fiscal_period:close', ARRAY['opening_balance:create', 'opening_balance:approve',
                                                     'opening_balance:close'])
)
UPDATE "Role" r
SET permissions = r.permissions || ARRAY(SELECT p FROM unnest(g.permissions) AS p WHERE NOT p = ANY (r.permissions)),
    "updatedAt" = CURRENT_TIMESTAMP
FROM grants g
WHERE r."deletedAt" IS NULL AND r.name = g.name AND g.marker = ANY (r.permissions)
  AND NOT r.permissions @> g.permissions;

UPDATE "Role" r
SET permissions = ARRAY(SELECT DISTINCT unnest(coalesce(r.permissions, ARRAY[]::text[])
                       || ARRAY['opening_balance:create', 'opening_balance:approve', 'opening_balance:close'])),
    "updatedAt" = CURRENT_TIMESTAMP
WHERE r.name = 'Administrator' AND r."deletedAt" IS NULL;
