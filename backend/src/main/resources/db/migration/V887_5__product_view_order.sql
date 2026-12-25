-- Products: the place of a product in lists and pickers (quotation, order, invoice, stock screens and count sheets).
-- Lowest first; empty comes after the numbered products, by name. Nothing is numbered to begin with, so every list
-- keeps its order by name until the company numbers its products.
ALTER TABLE "Product"
    ADD COLUMN "viewOrder" INTEGER CHECK ("viewOrder" BETWEEN 0 AND 999999);
