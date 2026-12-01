-- V768 (R-series, docs/spec/pos-retail.md): buy-X-get-Y promotions, gift cards and no-receipt returns.
-- Additive: one widened CHECK, two nullable columns, three new tables. No existing row changes.

-- ---------------------------------------------------------------- promotions: buy X get Y (same product)
ALTER TABLE "SalesPromotion" ADD COLUMN IF NOT EXISTS "buyQuantity" NUMERIC(20, 6);
ALTER TABLE "SalesPromotion" ADD COLUMN IF NOT EXISTS "freeQuantity" NUMERIC(20, 6);
ALTER TABLE "SalesPromotion" DROP CONSTRAINT IF EXISTS "SalesPromotion_kind_check";
ALTER TABLE "SalesPromotion" ADD CONSTRAINT "SalesPromotion_kind_check"
    CHECK (kind IN ('percent', 'fixed_price', 'amount_off', 'buy_x_get_y'));
ALTER TABLE "SalesPromotion" ADD CONSTRAINT "SalesPromotion_bogo_check"
    CHECK (kind <> 'buy_x_get_y' OR ("buyQuantity" > 0 AND "freeQuantity" > 0));

-- ---------------------------------------------------------------- gift cards
-- A gift card is prepaid money owed to its holder: selling it credits the "Gift Cards Outstanding" liability, a
-- gift_card tender debits it. The balance is the card's; the ledger explains every change.
CREATE TABLE "PosGiftCard" (
    id               TEXT           NOT NULL PRIMARY KEY,
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    code             TEXT           NOT NULL CHECK (length(code) BETWEEN 4 AND 40),
    "initialAmount"  NUMERIC(20, 6) NOT NULL CHECK ("initialAmount" > 0),
    balance          NUMERIC(20, 6) NOT NULL CHECK (balance >= 0),
    status           TEXT           NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'void')),
    "partnerId"      TEXT,
    "expiresAt"      DATE,
    "cashSessionId"  TEXT,
    "issuedById"     TEXT,
    "journalEntryId" TEXT,
    note             TEXT,
    "createdAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX "PosGiftCard_code_key" ON "PosGiftCard" ("organizationId", upper(code));

CREATE TABLE "PosGiftCardLedger" (
    id               TEXT           NOT NULL PRIMARY KEY,
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "giftCardId"     TEXT           NOT NULL REFERENCES "PosGiftCard" (id) ON DELETE CASCADE,
    kind             TEXT           NOT NULL CHECK (kind IN ('issue', 'redeem', 'refund')),
    delta            NUMERIC(20, 6) NOT NULL,
    "balanceAfter"   NUMERIC(20, 6) NOT NULL CHECK ("balanceAfter" >= 0),
    "paymentId"      TEXT,
    "createdById"    TEXT,
    "createdAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "PosGiftCardLedger_card_idx" ON "PosGiftCardLedger" ("giftCardId");

-- ---------------------------------------------------------------- no-receipt returns
-- Goods brought back without a receipt: priced at today's catalog price (or less), refunded in cash from the till
-- or as store credit, always manager-approved. The journal reverses revenue and output VAT.
CREATE TABLE "PosNoReceiptReturn" (
    id                 TEXT           NOT NULL PRIMARY KEY,
    "organizationId"   TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    number             TEXT           NOT NULL,
    "cashSessionId"    TEXT           NOT NULL,
    "partnerId"        TEXT,
    reason             TEXT           NOT NULL,
    "refundTo"         TEXT           NOT NULL CHECK ("refundTo" IN ('cash', 'store_credit')),
    "stockDisposition" TEXT           NOT NULL CHECK ("stockDisposition" IN ('restock', 'no_return')),
    subtotal           NUMERIC(20, 6) NOT NULL,
    "taxAmount"        NUMERIC(20, 6) NOT NULL,
    amount             NUMERIC(20, 6) NOT NULL CHECK (amount > 0),
    items              JSONB          NOT NULL,
    "journalEntryId"   TEXT,
    "cashMovementId"   TEXT,
    "approvedById"     TEXT           NOT NULL,
    "createdById"      TEXT,
    "createdAt"        TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX "PosNoReceiptReturn_number_key" ON "PosNoReceiptReturn" ("organizationId", number);

DO $$
DECLARE
    t    TEXT;
    expr TEXT := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['PosGiftCard', 'PosGiftCardLedger', 'PosNoReceiptReturn'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
