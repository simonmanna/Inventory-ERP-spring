-- V740: period-end accrual of sales delivered but not invoiced (ADR-S094 C7b, AD-3 = period-end accrual).
--
-- SalesUnbilledAccrual      one accrual per organization and period end while it is posted. "journalEntryId" is the
--                           accrual (Dr unbilled_receivable / Cr revenue, no VAT, source sales_unbilled_accrual) dated
--                           the period end; "reversalEntryId" its mirror (source sales_unbilled_accrual_reversal) dated
--                           "reverseOn". Both are posted together. Cancelling reverses both entries and keeps the row.
-- SalesUnbilledAccrualLine  the sale lines it accrued, with their figures as of the end of the period-end day: net
--                           dispatched, returned, written off and net invoiced quantities; quantity = what was accrued.
--
-- The R5f bridge of the Ledger Reconciliation (SalesLedgerReconciliationReports) classifies both journal sources.

CREATE TABLE "SalesUnbilledAccrual" (
    id                TEXT PRIMARY KEY,
    "organizationId"  TEXT NOT NULL,
    number            TEXT NOT NULL,
    "periodEnd"       DATE NOT NULL,
    "reverseOn"       DATE NOT NULL,
    status            TEXT NOT NULL DEFAULT 'posted' CHECK (status IN ('posted', 'cancelled')),
    "currencyCode"    TEXT,
    amount            NUMERIC(20, 6) NOT NULL CHECK (amount > 0),
    "lineCount"       INTEGER NOT NULL CHECK ("lineCount" > 0),
    "journalEntryId"  TEXT REFERENCES "JournalEntry"(id),
    "reversalEntryId" TEXT REFERENCES "JournalEntry"(id),
    notes             TEXT,
    "createdById"     TEXT,
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "cancelledAt"     TIMESTAMP(3),
    "cancelledById"   TEXT,
    "cancelReason"    TEXT,
    CONSTRAINT "SalesUnbilledAccrual_reverse_after" CHECK ("reverseOn" > "periodEnd"),
    CONSTRAINT "SalesUnbilledAccrual_cancelled" CHECK ((status = 'cancelled') = ("cancelledAt" IS NOT NULL))
);
CREATE UNIQUE INDEX "SalesUnbilledAccrual_posted_key" ON "SalesUnbilledAccrual" ("organizationId", "periodEnd")
    WHERE status = 'posted';
CREATE UNIQUE INDEX "SalesUnbilledAccrual_number_key" ON "SalesUnbilledAccrual" ("organizationId", number);

CREATE TABLE "SalesUnbilledAccrualLine" (
    id                 TEXT PRIMARY KEY,
    "organizationId"   TEXT NOT NULL,
    "accrualId"        TEXT NOT NULL REFERENCES "SalesUnbilledAccrual"(id),
    "orderId"          TEXT NOT NULL REFERENCES "SalesOrder"(id),
    "orderLineId"      TEXT NOT NULL REFERENCES "SalesOrderLine"(id),
    "partnerId"        TEXT,
    "productId"        TEXT,
    "branchId"         TEXT,
    "revenueAccountId" TEXT NOT NULL REFERENCES "Account"(id),
    "qtyDispatched"    NUMERIC(20, 6) NOT NULL,
    "qtyReturned"      NUMERIC(20, 6) NOT NULL,
    "qtyWrittenOff"    NUMERIC(20, 6) NOT NULL,
    "qtyInvoiced"      NUMERIC(20, 6) NOT NULL,
    quantity           NUMERIC(20, 6) NOT NULL CHECK (quantity > 0),
    "currencyCode"     TEXT,
    "exchangeRate"     NUMERIC(28, 12) NOT NULL CHECK ("exchangeRate" > 0),
    "unitAmount"       NUMERIC(28, 12) NOT NULL CHECK ("unitAmount" > 0),
    amount             NUMERIC(20, 6) NOT NULL CHECK (amount > 0),
    CONSTRAINT "SalesUnbilledAccrualLine_key" UNIQUE ("accrualId", "orderLineId")
);
CREATE INDEX "SalesUnbilledAccrualLine_order_idx" ON "SalesUnbilledAccrualLine" ("organizationId", "orderId");

DO $$
DECLARE
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['SalesUnbilledAccrual', 'SalesUnbilledAccrualLine'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
