-- ADR-S106 (POS multi-currency tender), MC-1: till set-up.
--
-- PosTillCurrency              the currencies a company's tills accept, besides its own
-- CashRegisterCurrencyAccount  a register's drawer account for one of those currencies (a cash account held in it)
-- CurrencyDenomination         the notes and coins of a currency that a company counts (its own currency included)
--
-- New tables only. Currencies are named by their code, as on Account, Payment and CurrencyRate.

CREATE TABLE "PosTillCurrency" (
    id               TEXT         PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "currencyCode"   TEXT         NOT NULL REFERENCES "Currency" (code),
    "isActive"       BOOLEAN      NOT NULL DEFAULT true,
    "sortOrder"      INTEGER      NOT NULL DEFAULT 0,
    -- single: one rate for taking payment and for giving it out; buy_sell: a rate for each direction
    "rateMode"       TEXT         NOT NULL DEFAULT 'buy_sell' CHECK ("rateMode" IN ('single', 'buy_sell')),
    "allowChange"    BOOLEAN      NOT NULL DEFAULT true,
    "createdBy"      TEXT,
    "updatedBy"      TEXT,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX "PosTillCurrency_org_currency_key" ON "PosTillCurrency" ("organizationId", "currencyCode");

CREATE TABLE "CashRegisterCurrencyAccount" (
    id               TEXT         PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "cashRegisterId" TEXT         NOT NULL REFERENCES "CashRegister" (id) ON DELETE CASCADE,
    "currencyCode"   TEXT         NOT NULL REFERENCES "Currency" (code),
    "accountId"      TEXT         NOT NULL REFERENCES "Account" (id),
    "createdBy"      TEXT,
    "updatedBy"      TEXT,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX "CashRegisterCurrencyAccount_register_currency_key"
    ON "CashRegisterCurrencyAccount" ("organizationId", "cashRegisterId", "currencyCode");
CREATE INDEX "CashRegisterCurrencyAccount_account_idx" ON "CashRegisterCurrencyAccount" ("accountId");

CREATE TABLE "CurrencyDenomination" (
    id               TEXT           PRIMARY KEY,
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "currencyCode"   TEXT           NOT NULL REFERENCES "Currency" (code),
    "faceValue"      NUMERIC(20, 6) NOT NULL CHECK ("faceValue" > 0),
    -- a label only; NULL when nobody has said which it is
    kind             TEXT           CHECK (kind IN ('note', 'coin')),
    "isActive"       BOOLEAN        NOT NULL DEFAULT true,
    "createdBy"      TEXT,
    "updatedBy"      TEXT,
    "createdAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX "CurrencyDenomination_org_currency_face_key"
    ON "CurrencyDenomination" ("organizationId", "currencyCode", "faceValue");

DO $$
DECLARE
    t    text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['PosTillCurrency', 'CashRegisterCurrencyAccount', 'CurrencyDenomination'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
