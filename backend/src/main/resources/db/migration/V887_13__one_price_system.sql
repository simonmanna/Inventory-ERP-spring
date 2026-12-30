-- ADR-S115, step 3: one place for every selling price. The named price lists (V63) and the CRM price rules (V17) go; the
-- default list of a company that only repeated the pack prices of its products is emptied, and full packs are switched on
-- there instead.
--
-- All or nothing. It stops, names the company and the row, and changes nothing when
--   - one of the four old tables holds a row,
--   - a company's default list holds a rule that is not a copy of a pack price, or
--   - a list holds the same rule twice.
-- Way back: the backup from before it together with the program that belongs to it.

-- A role that does not see every company would find the old tables empty although they are not.
DO $$
BEGIN
    IF row_security_active('"PriceList"'::regclass) OR row_security_active('"PricelistItem"'::regclass) THEN
        RAISE EXCEPTION 'V887.13 must run as the owner of the tables: row level security hides rows from %', current_user;
    END IF;
END $$;

-- ---------------------------------------------------------------- 1. nothing may be lost

DO $$
DECLARE r RECORD;
BEGIN
    SELECT x.what, o.code, x.name INTO r
      FROM (SELECT 'price list' AS what, "organizationId", name FROM "PriceList"
            UNION ALL SELECT 'price list line', "organizationId", id FROM "PriceListItem"
            UNION ALL SELECT 'price list customer', "organizationId", id FROM "PriceListAssignment"
            UNION ALL SELECT 'CRM price rule', "organizationId", name FROM "CrmPriceRule") x
      JOIN "Organization" o ON o.id = x."organizationId"
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'V887.13 stopped: company % still has the % "%". Enter it under Sales > Pricelists and delete it first.',
            r.code, r.what, r.name;
    END IF;
END $$;

-- ---------------------------------------------------------------- 2. default lists that repeat the pack prices

-- Every rule on the default list of a whole company, deleted lists apart: they price nothing.
CREATE TEMPORARY TABLE pack_rule ON COMMIT DROP AS
SELECT i.id, i."organizationId", i."productId", i."variantId", i."minQuantity" AS size, i.value,
       l.name AS list, p.code AS product,
       i.scope = 'product' AND i.compute = 'fixed' AND i."uomId" IS NULL AND i."partnerId" IS NULL
           AND i."partnerCategoryId" IS NULL AND i."branchId" IS NULL AND i."siteZone" IS NULL AND i."validFrom" IS NULL
           AND i."validTo" IS NULL AND l."isActive" AND l."validFrom" IS NULL AND l."validTo" IS NULL AS plain,
       u."uomId", u."salePrice"
  FROM "PricelistItem" i
  JOIN "Pricelist" l ON l.id = i."pricelistId" AND l."isDefault" AND l."branchId" IS NULL AND l."deletedAt" IS NULL
  LEFT JOIN "Product" p ON p.id = i."productId"
  LEFT JOIN LATERAL (
        SELECT u."uomId", u."salePrice" FROM "ProductUom" u
         WHERE u."productId" = i."productId" AND u."organizationId" = i."organizationId" AND u."isActive" AND u."isSales"
           AND u.factor > 1 AND u.factor = i."minQuantity"
         ORDER BY (abs(i.value * u.factor - u."salePrice") < 0.005) DESC NULLS LAST, u."uomId" LIMIT 1) u ON true;

DO $$
DECLARE r RECORD;
BEGIN
    -- A rule for a variant may differ from the product's pack: it becomes the pack price of that variant.
    SELECT o.code, k.list, coalesce(k.product, 'all products') AS product, k.size INTO r
      FROM pack_rule k JOIN "Organization" o ON o.id = k."organizationId"
     WHERE NOT k.plain OR k."uomId" IS NULL
        OR (k."variantId" IS NULL AND (k."salePrice" IS NULL OR abs(k.value * k.size - k."salePrice") >= 0.005))
     ORDER BY o.code, k.product, k.size LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'V887.13 stopped: company %, list "%", rule for % from % is not the pack price of the product. Move it to another pricelist, or make both prices the same.',
            r.code, r.list, r.product, trim_scale(r.size);
    END IF;
    SELECT o.code, k.product, k.size INTO r
      FROM pack_rule k JOIN "ProductVariantUomPrice" v ON v."variantId" = k."variantId" AND v."uomId" = k."uomId"
      JOIN "Organization" o ON o.id = k."organizationId"
     WHERE abs(k.value * k.size - v."salePrice") >= 0.005 LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'V887.13 stopped: company %, product %: a variant has two different prices for a pack of %.',
            r.code, r.product, trim_scale(r.size);
    END IF;
END $$;

-- The product's pack price is never used for a variant, so what a variant had by a rule is written down for the variant:
-- its own rule first, then the one of the product.
INSERT INTO "ProductVariantUomPrice" ("organizationId", "variantId", "uomId", "salePrice")
SELECT DISTINCT ON (v.id, k."uomId") k."organizationId", v.id, k."uomId", round(k.value * k.size, 2)
  FROM pack_rule k
  JOIN "ProductVariant" v ON v."productId" = k."productId" AND v."organizationId" = k."organizationId"
       AND v."deletedAt" IS NULL AND (k."variantId" IS NULL OR k."variantId" = v.id)
 ORDER BY v.id, k."uomId", (k."variantId" IS NOT NULL) DESC, k.id
ON CONFLICT ("variantId", "uomId") DO NOTHING;

INSERT INTO "PricingPolicy" ("organizationId", "packPricing")
SELECT DISTINCT "organizationId", true FROM pack_rule
ON CONFLICT ("organizationId") DO UPDATE SET "packPricing" = true, "updatedAt" = now();

DELETE FROM "PricelistItem" i USING pack_rule k WHERE i.id = k.id;

-- ---------------------------------------------------------------- 3. the same rule only once

DO $$
DECLARE r RECORD;
BEGIN
    SELECT o.code, l.name AS list, coalesce(p.code, 'no single product') AS product INTO r
      FROM "PricelistItem" i JOIN "Pricelist" l ON l.id = i."pricelistId" JOIN "Organization" o ON o.id = i."organizationId"
      LEFT JOIN "Product" p ON p.id = i."productId"
     GROUP BY o.code, l.name, p.code, i."pricelistId", i.scope, i."productId", i."productCategoryId", i."variantId", i."uomId",
              i."minQuantity", i."partnerId", i."partnerCategoryId", i."branchId", i."siteZone", i."validFrom", i."validTo"
    HAVING count(*) > 1 LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'V887.13 stopped: company %, list "%" holds the same rule twice (%). Delete one of them first.',
            r.code, r.list, r.product;
    END IF;
END $$;

CREATE UNIQUE INDEX "PricelistItem_same_rule_key" ON "PricelistItem" ("pricelistId", scope, "productId",
    "productCategoryId", "variantId", "uomId", "minQuantity", "partnerId", "partnerCategoryId", "branchId", "siteZone",
    "validFrom", "validTo") NULLS NOT DISTINCT;

-- ---------------------------------------------------------------- 4. the two old systems

DROP TRIGGER sales_price_list_item_history ON "PriceListItem";
DROP FUNCTION sales_price_list_item_history();
DROP TABLE "PriceListAssignment";
DROP TABLE "PriceListItem";
DROP TABLE "PriceList";
DROP TABLE "CrmPriceRule";

UPDATE "PricingPolicy"
   SET precedence = array_remove(array_remove(precedence, 'crm_rule'), 'price_list'), "updatedAt" = now()
 WHERE precedence && ARRAY['crm_rule', 'price_list'];

-- A sales order or quotation line may say that its price is one with full packs. 'rule' and 'price_list' stay for old lines.
ALTER TABLE "SalesQuotationLine" DROP CONSTRAINT "SalesQuotationLine_priceSource_check";
ALTER TABLE "SalesQuotationLine" ADD CONSTRAINT "SalesQuotationLine_priceSource_check"
    CHECK ("priceSource" IN ('list', 'pack_price', 'rule', 'customer', 'manual', 'pricelist', 'price_list', 'agreement',
        'promotion'));
ALTER TABLE "SalesOrderLine" DROP CONSTRAINT "SalesOrderLine_priceSource_check";
ALTER TABLE "SalesOrderLine" ADD CONSTRAINT "SalesOrderLine_priceSource_check"
    CHECK ("priceSource" IN ('list', 'pack_price', 'rule', 'customer', 'manual', 'pricelist', 'price_list', 'agreement',
        'quotation', 'promotion'));

-- ---------------------------------------------------------------- 5. rights

-- Reading CRM price rules becomes reading prices in Sales: both show the cost behind a price. The rights to manage the two
-- old systems go without a replacement: nobody gets a wider right by a migration.
UPDATE "Role"
   SET permissions = ARRAY(SELECT DISTINCT CASE k WHEN 'crm:pricing:read' THEN 'sales:pricing:read' ELSE k END
                             FROM unnest(permissions) k WHERE k NOT IN ('crm:pricing:manage', 'price_list:manage')),
       "updatedAt" = CURRENT_TIMESTAMP
 WHERE permissions && ARRAY['crm:pricing:read', 'crm:pricing:manage', 'price_list:manage'];
UPDATE "ApiClient"
   SET scopes = ARRAY(SELECT DISTINCT CASE k WHEN 'crm:pricing:read' THEN 'sales:pricing:read' ELSE k END
                        FROM unnest(scopes) k WHERE k NOT IN ('crm:pricing:manage', 'price_list:manage'))
 WHERE scopes && ARRAY['crm:pricing:read', 'crm:pricing:manage', 'price_list:manage'];
DELETE FROM "Permission" WHERE key IN ('crm:pricing:read', 'crm:pricing:manage', 'price_list:manage');
