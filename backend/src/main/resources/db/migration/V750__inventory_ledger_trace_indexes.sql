-- V750 (IIP J5, D8): stock ledger indexes for lot / serial trace reads, and one redundant index dropped.
--
-- (a) No index covered InventoryLedger."batchId" or "serialId". Lot recall / traceability (QualityTraceabilityService
--     joins the ledger to InventoryBatch on "batchId" within an organisation), the FEFO / lot replay reads of
--     StockService, landed-cost lot layers and serial history scanned every ledger row of the organisation. Both
--     columns are null on most rows, so the indexes are partial.
-- (b) InventoryLedger_organizationId_referenceType_referenceId_idx (V1) = ("organizationId", "referenceType",
--     "referenceId") is an exact leading prefix of InventoryLedger_reference_seq_idx (V654) = ("organizationId",
--     "referenceType", "referenceId", seq). Both are plain (non-unique) btree indexes with no constraint behind them, so
--     every lookup the shorter one served is served by the longer one; every ledger write maintained both.
--     Kept on purpose (not prefixes of another index of the same leading columns): InventoryLedger_locationId_idx and
--     InventoryLedger_productId_idx (single-column, the FK lookups), the partial consumption / component indexes,
--     the effective-time expression index and the unique late-count-correction index. V470 already dropped the
--     other two redundant ones (pool_idx, organizationId_idx).
--
-- Plain CREATE INDEX inside the Flyway transaction (as V120 / V700): it blocks ledger writes while it builds. On a
-- large copy, build them beforehand with CREATE INDEX CONCURRENTLY under the same names (IF NOT EXISTS then skips).

CREATE INDEX IF NOT EXISTS "InventoryLedger_organizationId_batchId_idx" ON "InventoryLedger" ("organizationId", "batchId")
    WHERE "batchId" IS NOT NULL;
CREATE INDEX IF NOT EXISTS "InventoryLedger_serialId_idx" ON "InventoryLedger" ("serialId")
    WHERE "serialId" IS NOT NULL;

DROP INDEX IF EXISTS "InventoryLedger_organizationId_referenceType_referenceId_idx";
