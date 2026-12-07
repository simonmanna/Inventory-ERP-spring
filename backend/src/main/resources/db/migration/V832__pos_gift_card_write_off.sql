-- Gift-card manual write-off (accounting readiness 2026-12-03, gift-card breakage: owner's breakage policy still open,
-- so nothing is released automatically; a manager writes off a card's remaining balance by hand).
-- Writing off: Dr Gift Cards Outstanding (2195) / Cr Gift Card Breakage Income (4297, mapping gift_card_breakage); the
-- card's balance goes to 0 and its status to 'written_off'. Undoing it reverses the entry and puts the balance back.
-- Additive: widened CHECKs and three nullable columns. No existing row changes.
ALTER TABLE "PosGiftCard" DROP CONSTRAINT IF EXISTS "PosGiftCard_status_check";
ALTER TABLE "PosGiftCard" ADD CONSTRAINT "PosGiftCard_status_check"
    CHECK (status IN ('active', 'void', 'written_off'));

ALTER TABLE "PosGiftCardLedger" DROP CONSTRAINT IF EXISTS "PosGiftCardLedger_kind_check";
ALTER TABLE "PosGiftCardLedger" ADD CONSTRAINT "PosGiftCardLedger_kind_check"
    CHECK (kind IN ('issue', 'redeem', 'refund', 'write_off', 'write_off_reversal'));

-- the entry a write-off (or its undo) posted, the manager's reason, and the write-off an undo cancels
ALTER TABLE "PosGiftCardLedger" ADD COLUMN IF NOT EXISTS "journalEntryId" TEXT;
ALTER TABLE "PosGiftCardLedger" ADD COLUMN IF NOT EXISTS note TEXT;
ALTER TABLE "PosGiftCardLedger" ADD COLUMN IF NOT EXISTS "reversesId" TEXT REFERENCES "PosGiftCardLedger" (id);
-- a write-off is undone at most once
CREATE UNIQUE INDEX IF NOT EXISTS "PosGiftCardLedger_reverses_key" ON "PosGiftCardLedger" ("reversesId")
    WHERE "reversesId" IS NOT NULL;
