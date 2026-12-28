-- The rights of the document engine (document:*, the /documents routes) belong to whoever administers roles, and to the
-- roles they are given to under Roles & Permissions. Every start of the server used to add all of them to every built-in
-- role as well, also to staff roles like a cashier's; DmsRegistrySeeder no longer does. This takes back what the
-- built-in roles that do not administer roles were given.
--
-- A right somebody gave such a role on purpose cannot be told apart: the start gave them all, and gave them again after
-- they were taken away. Whoever needs one gets it again under Roles & Permissions, and from now on that choice stays.
-- Roles a company made itself hold what was chosen for them and are not changed.
--
-- The version is 887.9 on purpose, like those before it: 888 and up are reserved for work that is not merged yet.
UPDATE "Role" r
SET permissions = ARRAY(SELECT held.p FROM unnest(r.permissions) WITH ORDINALITY AS held (p, n)
                        WHERE held.p NOT LIKE 'document:%' ORDER BY held.n),
    "updatedAt" = CURRENT_TIMESTAMP
WHERE r."isSystem" AND NOT r.permissions @> ARRAY['role:update']
  AND EXISTS (SELECT 1 FROM unnest(r.permissions) AS p WHERE p LIKE 'document:%');
