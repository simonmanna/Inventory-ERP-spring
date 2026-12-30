-- ADR-S115: full packs have the pack price. Additions only: no existing row is changed, the switch is off in every
-- company, and a program without this change runs on the new database as before.
--
-- The version is 887.12 on purpose, like those before it: 888 and up are reserved for work that is not merged yet.

-- On: as many pieces of a line as fill a pack have the pack's price, the rest the single one.
ALTER TABLE "PricingPolicy" ADD COLUMN "packPricing" BOOLEAN NOT NULL DEFAULT false;

-- The price of a pack of one variant. The product's own pack price is never used for a variant. The size of the pack and
-- whether it is sold stay with the product ("ProductUom").
CREATE TABLE "ProductVariantUomPrice" (
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "variantId"      TEXT           NOT NULL REFERENCES "ProductVariant" (id) ON DELETE CASCADE,
    "uomId"          TEXT           NOT NULL REFERENCES "UnitOfMeasure" (id),
    "salePrice"      NUMERIC(20, 6) NOT NULL CHECK ("salePrice" >= 0),
    "updatedAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY ("variantId", "uomId")
);
CREATE INDEX "ProductVariantUomPrice_org_idx" ON "ProductVariantUomPrice" ("organizationId");
ALTER TABLE "ProductVariantUomPrice" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "ProductVariantUomPrice"
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true));
