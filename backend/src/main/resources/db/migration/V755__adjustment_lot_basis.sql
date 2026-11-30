-- IIP R1 (P3-4): an adjustment line naming a lot of a lot-tracked product is counted against that lot's quantity
-- (IIP J3, S6). Lines drafted before that stored the whole quant's quantity as "qtySystem"; they keep false here and
-- are refused at approval (draft again). New lines record their basis.
ALTER TABLE "StockAdjustmentItem" ADD COLUMN "lotBasis" boolean NOT NULL DEFAULT false;
