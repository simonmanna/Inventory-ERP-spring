-- Products: the till asks which unit is sold (one piece, a packet, a carton) when the product is tapped.
-- Off for every product there is, so no till changes until somebody ticks it on a product.
ALTER TABLE "Product"
    ADD COLUMN "askUnitAtTill" BOOLEAN NOT NULL DEFAULT FALSE;
