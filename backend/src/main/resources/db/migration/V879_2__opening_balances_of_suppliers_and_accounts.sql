-- ADR-S108 (opening balances and financial migration, step 6a): old balances of suppliers, bank, cash, taxes and other
-- accounts. V878 knows these areas already. What was missing: on which side of its account a line stands, and the
-- payment that an advance to a supplier becomes.
--
-- Two new columns, empty on every row there is. The trigger of V878 protects them on posted lines like all others.

ALTER TABLE "OpeningBalanceLine"
    -- debit: the company has it (money in the bank, a loan it gave); credit: the company owes it. Only on an account
    ADD COLUMN side TEXT,
    ADD COLUMN "paymentId" TEXT REFERENCES "Payment" (id);

ALTER TABLE "OpeningBalanceLine"
    ADD CONSTRAINT "OpeningBalanceLine_account_check" CHECK (CASE WHEN area IN ('bank', 'cash', 'tax', 'account')
        THEN "accountId" IS NOT NULL AND "partnerId" IS NULL AND side IS NOT NULL AND side IN ('debit', 'credit')
        ELSE side IS NULL END);

CREATE UNIQUE INDEX "OpeningBalanceLine_payment_key" ON "OpeningBalanceLine" ("paymentId")
    WHERE "paymentId" IS NOT NULL;
CREATE INDEX "OpeningBalanceLine_org_account_idx" ON "OpeningBalanceLine" ("organizationId", "accountId")
    WHERE "accountId" IS NOT NULL;

-- An advance to a supplier becomes an open payment that the company did not make here: it is no money paid.
CREATE OR REPLACE VIEW bi.payments AS
SELECT y."organizationId", y."paymentNumber", y.direction::text AS direction, y."paymentDate", y."paymentMethod",
       y."partnerId", c.name AS "partnerName", y."branchId", b.name AS "branchName", y.amount, y."allocatedAmount",
       y."unallocatedAmount", y."exchangeRate", y.status::text AS status
FROM "Payment" y
LEFT JOIN "Partner" c ON c.id = y."partnerId"
LEFT JOIN "Branch" b ON b.id = y."branchId"
WHERE y."voidedAt" IS NULL
  AND y.status::text NOT IN ('draft', 'cancelled', 'rejected')
  AND y."paymentMethod" IS DISTINCT FROM 'opening_balance';
