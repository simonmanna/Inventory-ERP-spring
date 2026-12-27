-- ADR-S106 section 21: a purchase paid with cash of another currency, out of the register's drawer of that currency.
--
-- "PurchasePayment".amount stays what the payment settles, in the order's currency, so every reader of it keeps its
-- meaning. Next to it: what was handed over, what came back in the company's own cash, and the rate the two sides agreed
-- on (company currency per 1 unit; what was settled plus what came back, for what was handed over). Empty on the rows
-- there are and on every payment in the company's currency: no row is changed.
--
-- The version is 887.8 on purpose, like those before it: 888 and up are reserved for work that is not merged yet.

ALTER TABLE "PurchasePayment"
    ADD COLUMN "tenderCurrencyId" TEXT REFERENCES "Currency" (code),
    ADD COLUMN "tenderAmount"     NUMERIC(20, 6),
    ADD COLUMN "tenderRate"       NUMERIC(18, 8),
    ADD COLUMN "changeAmount"     NUMERIC(20, 6);

ALTER TABLE "PurchasePayment" ADD CONSTRAINT "PurchasePayment_tender_check" CHECK (
    ("tenderCurrencyId" IS NULL AND "tenderAmount" IS NULL AND "tenderRate" IS NULL AND "changeAmount" IS NULL)
    OR ("tenderCurrencyId" IS NOT NULL AND method = 'cash' AND "tenderAmount" > 0 AND "tenderRate" > 0
        AND "changeAmount" >= 0));
