-- POS terminals readiness W3 (docs/spec/pos.md "Terminals readiness W3"): a recipe ingredient or a combo component may
-- be one variant of a product. Until now both named the product only, so a product kept per variant could not be
-- issued by a recipe or a combo (the stock engine refuses a variant product without its variant).
-- The per-line stock snapshot keeps the variant too, so a refund restocks the cell the sale issued from.

ALTER TABLE "MenuProduct" ADD COLUMN "variantId" TEXT;
ALTER TABLE "MenuProduct" ADD CONSTRAINT "MenuProduct_variantId_fkey"
    FOREIGN KEY ("variantId") REFERENCES "ProductVariant" (id) ON UPDATE CASCADE ON DELETE RESTRICT;
CREATE INDEX "MenuProduct_variantId_idx" ON "MenuProduct" ("variantId") WHERE "variantId" IS NOT NULL;

-- One row per product and variant: two variants of one product may sit in the same recipe.
DROP INDEX "MenuProduct_menuItemId_productId_key";
CREATE UNIQUE INDEX "MenuProduct_menuItemId_productId_variant_key"
    ON "MenuProduct" ("menuItemId", "productId", (coalesce("variantId", '')));

ALTER TABLE "ComboItem" ADD COLUMN "variantId" TEXT;
ALTER TABLE "ComboItem" ADD CONSTRAINT "ComboItem_variantId_fkey"
    FOREIGN KEY ("variantId") REFERENCES "ProductVariant" (id) ON UPDATE CASCADE ON DELETE RESTRICT;
CREATE INDEX "ComboItem_variantId_idx" ON "ComboItem" ("variantId") WHERE "variantId" IS NOT NULL;

DROP INDEX "ComboItem_comboId_productId_key";
CREATE UNIQUE INDEX "ComboItem_comboId_productId_variant_key"
    ON "ComboItem" ("comboId", "productId", (coalesce("variantId", '')));

ALTER TABLE "InvoiceItemRecipeIngredient" ADD COLUMN "variantId" TEXT;
ALTER TABLE "InvoiceItemRecipeIngredient" ADD CONSTRAINT "InvoiceItemRecipeIngredient_variantId_fkey"
    FOREIGN KEY ("variantId") REFERENCES "ProductVariant" (id) ON UPDATE CASCADE ON DELETE SET NULL;
