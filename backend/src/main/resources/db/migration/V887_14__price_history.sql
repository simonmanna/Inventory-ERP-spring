-- ADR-S115, step 4: every change of a selling price is written down with the person, the unit, the variant and the
-- currency, whatever changed it: a page, an import, the sync or a job. Nothing is written when the price stays the same.
--
-- Additions only: no existing row is changed, and the version before it runs on the new database.
--
-- The version is 887.14 on purpose, like those before it: 888 and up are reserved for work that is not merged yet.

ALTER TABLE "SalesPriceHistory"
    ADD COLUMN "variantId" TEXT,
    ADD COLUMN "uomId"     TEXT,
    ADD COLUMN currency    TEXT,
    -- Null: not known (a job, or a change made in the database itself).
    ADD COLUMN "userId"    TEXT;

-- Products are also written without a company set (seeds, jobs). The old policy would refuse the history row and with it
-- the change of the product, so it becomes the usual one.
DROP POLICY tenant_isolation ON "SalesPriceHistory";
CREATE POLICY tenant_isolation ON "SalesPriceHistory"
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true));

CREATE FUNCTION price_history_add(org TEXT, kind TEXT, op TEXT, list TEXT, item TEXT, product TEXT, variant TEXT, uom TEXT,
    cur TEXT, old_value JSONB, new_value JSONB) RETURNS void LANGUAGE sql AS $$
    INSERT INTO "SalesPriceHistory" ("organizationId", system, action, "listId", "itemId", "productId", "variantId", "uomId",
                                     currency, "userId", "oldValue", "newValue")
    VALUES (org, kind, lower(op), list, item, product, variant, uom,
            coalesce(cur, (SELECT o."currencyCode" FROM "Organization" o WHERE o.id = org)),
            nullif(current_setting('app.user_id', true), ''), old_value, new_value);
$$;

-- The price of the product itself, per stock unit.
CREATE FUNCTION price_history_product() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE was NUMERIC; now_is NUMERIC := NEW."salesPrice";
BEGIN
    IF TG_OP = 'UPDATE' THEN was := OLD."salesPrice"; END IF;
    IF was IS DISTINCT FROM now_is THEN
        PERFORM price_history_add(NEW."organizationId", 'product', TG_OP, NULL, NULL, NEW.id, NULL, NEW."uomId", NULL,
            CASE WHEN was IS NULL THEN NULL ELSE jsonb_build_object('price', was) END,
            CASE WHEN now_is IS NULL THEN NULL ELSE jsonb_build_object('price', now_is) END);
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER price_history_product AFTER INSERT OR UPDATE OF "salesPrice" ON "Product"
    FOR EACH ROW EXECUTE FUNCTION price_history_product();

-- The price of one variant: its own, or a surcharge on the product's price.
CREATE FUNCTION price_history_variant() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE was JSONB; now_is JSONB;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        was := nullif(jsonb_strip_nulls(jsonb_build_object('price', OLD."salesPrice", 'extra', nullif(OLD."priceExtra", 0))), '{}');
    END IF;
    now_is := nullif(jsonb_strip_nulls(jsonb_build_object('price', NEW."salesPrice", 'extra', nullif(NEW."priceExtra", 0))), '{}');
    IF was IS DISTINCT FROM now_is THEN
        PERFORM price_history_add(NEW."organizationId", 'variant', TG_OP, NULL, NULL, NEW."productId", NEW.id,
            (SELECT p."uomId" FROM "Product" p WHERE p.id = NEW."productId"), NULL, was, now_is);
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER price_history_variant AFTER INSERT OR UPDATE OF "salesPrice", "priceExtra" ON "ProductVariant"
    FOR EACH ROW EXECUTE FUNCTION price_history_variant();

-- The price of a pack.
CREATE FUNCTION price_history_pack() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r RECORD; was NUMERIC; now_is NUMERIC;
BEGIN
    IF TG_OP = 'DELETE' THEN r := OLD; ELSE r := NEW; now_is := NEW."salePrice"; END IF;
    IF TG_OP <> 'INSERT' THEN was := OLD."salePrice"; END IF;
    IF was IS DISTINCT FROM now_is THEN
        PERFORM price_history_add(r."organizationId", 'pack', TG_OP, NULL, NULL, r."productId", NULL, r."uomId", NULL,
            CASE WHEN was IS NULL THEN NULL ELSE jsonb_build_object('price', was) END,
            CASE WHEN now_is IS NULL THEN NULL ELSE jsonb_build_object('price', now_is) END);
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER price_history_pack AFTER INSERT OR DELETE OR UPDATE OF "salePrice" ON "ProductUom"
    FOR EACH ROW EXECUTE FUNCTION price_history_pack();

-- The price of a pack of one variant.
CREATE FUNCTION price_history_variant_pack() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r RECORD; was NUMERIC; now_is NUMERIC;
BEGIN
    IF TG_OP = 'DELETE' THEN r := OLD; ELSE r := NEW; now_is := NEW."salePrice"; END IF;
    IF TG_OP <> 'INSERT' THEN was := OLD."salePrice"; END IF;
    IF was IS DISTINCT FROM now_is THEN
        PERFORM price_history_add(r."organizationId", 'variant_pack', TG_OP, NULL, NULL,
            (SELECT v."productId" FROM "ProductVariant" v WHERE v.id = r."variantId"), r."variantId", r."uomId", NULL,
            CASE WHEN was IS NULL THEN NULL ELSE jsonb_build_object('price', was) END,
            CASE WHEN now_is IS NULL THEN NULL ELSE jsonb_build_object('price', now_is) END);
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER price_history_variant_pack AFTER INSERT OR DELETE OR UPDATE OF "salePrice" ON "ProductVariantUomPrice"
    FOR EACH ROW EXECUTE FUNCTION price_history_variant_pack();

-- A rule of a pricelist: its price, and for whom and when it holds. A new note or order of the rule is no new price.
CREATE FUNCTION price_rule_terms(i "PricelistItem") RETURNS JSONB LANGUAGE sql STABLE AS $$
    SELECT jsonb_strip_nulls(jsonb_build_object('compute', i.compute, 'value', i.value, 'minQuantity', i."minQuantity",
        'productCategoryId', i."productCategoryId", 'partnerId', i."partnerId", 'partnerCategoryId', i."partnerCategoryId",
        'siteZone', i."siteZone", 'branchId', i."branchId", 'validFrom', i."validFrom", 'validTo', i."validTo"));
$$;

CREATE OR REPLACE FUNCTION sales_pricelist_item_history() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r RECORD; was JSONB; now_is JSONB;
BEGIN
    IF TG_OP = 'DELETE' THEN r := OLD; ELSE r := NEW; now_is := price_rule_terms(NEW); END IF;
    IF TG_OP <> 'INSERT' THEN was := price_rule_terms(OLD); END IF;
    IF TG_OP = 'UPDATE' AND was = now_is AND (OLD."productId", OLD."variantId", OLD."uomId", OLD."pricelistId")
            IS NOT DISTINCT FROM (NEW."productId", NEW."variantId", NEW."uomId", NEW."pricelistId") THEN
        RETURN NULL;
    END IF;
    PERFORM price_history_add(r."organizationId", 'pricelist', TG_OP, r."pricelistId", r.id, r."productId", r."variantId",
        coalesce(r."uomId", (SELECT p."uomId" FROM "Product" p WHERE p.id = r."productId")),
        (SELECT l."currencyCode" FROM "Pricelist" l WHERE l.id = r."pricelistId"), was, now_is);
    RETURN NULL;
END $$;
