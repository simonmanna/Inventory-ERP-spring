-- Wave C (accounting readiness 2026-12-03): a tip taken by mistake or charged back is reversed by an explicit,
-- audited action (Dr Tips Payable / Cr the tender, or a drawer pay-out for a cash tip). The reversal is its own
-- PosTip row, so the shift's outstanding tips (tip - payout - reversal) can no longer be paid out.
ALTER TABLE "PosTip" DROP CONSTRAINT IF EXISTS "PosTip_kind_check";
ALTER TABLE "PosTip" ADD CONSTRAINT "PosTip_kind_check" CHECK (kind IN ('tip', 'payout', 'reversal'));
ALTER TABLE "PosTip" ADD COLUMN IF NOT EXISTS "reversalOfId" TEXT REFERENCES "PosTip" (id);
CREATE UNIQUE INDEX IF NOT EXISTS "PosTip_reversal_key" ON "PosTip" ("organizationId", "reversalOfId")
    WHERE "reversalOfId" IS NOT NULL;
