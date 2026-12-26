-- The finance role templates write what they could not fill in: the form of a journal entry starts with the journal, and
-- the lines of an invoice or a supplier's bill with the product, but the templates could read neither list. A bookkeeper
-- could not write a journal entry, and a bill for goods without its products is not matched to the goods received.
-- New companies get the same from RoleTemplates.FINANCE; keep the two in step.
-- The templates are recognised by their name and by a permission they started with (as in V879), so a role a company
-- made itself under the same name, or emptied, gets nothing.
WITH grants (name, marker, permissions) AS (VALUES
    ('Bookkeeper', 'journal_entry:create', ARRAY['journal:read', 'product:read']),
    ('Accountant', 'journal_entry:post', ARRAY['journal:read']),
    ('Finance Manager', 'fiscal_period:close', ARRAY['journal:read'])
)
UPDATE "Role" r
SET permissions = r.permissions || ARRAY(SELECT p FROM unnest(g.permissions) AS p WHERE NOT p = ANY (r.permissions)),
    "updatedAt" = CURRENT_TIMESTAMP
FROM grants g
WHERE r."deletedAt" IS NULL AND r.name = g.name AND g.marker = ANY (r.permissions)
  AND NOT r.permissions @> g.permissions;
