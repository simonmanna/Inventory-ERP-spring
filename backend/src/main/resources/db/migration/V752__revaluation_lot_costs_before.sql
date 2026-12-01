-- IIP C-6: a revaluation line keeps the unit cost each lot (and the quant's running average) had before it was posted,
-- so a reversal restores the lots one by one instead of flattening them to the pool's average.
ALTER TABLE "InventoryRevaluationLine" ADD COLUMN IF NOT EXISTS "costsBefore" JSONB;
