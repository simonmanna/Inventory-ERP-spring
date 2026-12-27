-- Site measurements (ADR-S111, points 23-25): the stone from the product list, its thickness, and the right to choose a
-- customer on site. New nullable columns and one permission; no sheet is changed.
--
-- 887.7 for the reason given in V887_2: V888-V899 are reserved and Flyway applies versions in order.

ALTER TABLE "SalesMeasurementSheet"
    -- The product behind "stone", when it was chosen from the list. A hint for the quotation, never a line of its own.
    ADD COLUMN "stoneProductId" TEXT REFERENCES "Product" (id) ON DELETE SET NULL,
    -- Millimetres, or 'unsure': the person on site was asked and did not know. Empty: nobody was asked.
    ADD COLUMN thickness        TEXT CHECK (thickness IN ('20', '30', 'unsure'));

INSERT INTO "Permission" (id, key, resource, action, "createdAt")
VALUES (gen_random_uuid()::text, 'sales:measurement:customers', 'sales:measurement', 'customers', CURRENT_TIMESTAMP)
ON CONFLICT (key) DO NOTHING;

-- The sales templates, whose people read the customers already (recognised as in V887_2). Field Operator does not get it: an
-- administrator decides whose phones hold the list.
WITH grants (name, marker, permissions) AS (VALUES
    ('Salesperson', 'sales:measurement:quote', ARRAY['sales:measurement:customers']),
    ('Sales Manager', 'sales:measurement:quote', ARRAY['sales:measurement:customers'])
)
UPDATE "Role" r
SET permissions = r.permissions || g.permissions, "updatedAt" = CURRENT_TIMESTAMP
FROM grants g
WHERE r."deletedAt" IS NULL AND r.name = g.name AND r.permissions @> ARRAY[g.marker, 'partner:read']
  AND NOT r.permissions @> g.permissions;

UPDATE "Role" r
SET permissions = r.permissions || ARRAY['sales:measurement:customers'], "updatedAt" = CURRENT_TIMESTAMP
WHERE r.name = 'Administrator' AND r."deletedAt" IS NULL AND NOT 'sales:measurement:customers' = ANY (r.permissions);
