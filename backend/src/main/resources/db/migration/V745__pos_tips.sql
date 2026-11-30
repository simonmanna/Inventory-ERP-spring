-- ADR-S100 (POS restaurant W8b): tips. A tip is not revenue: Dr the tender account / Cr "Tips payable" (2190), kept
-- out of invoices and sales totals; tips are paid out to staff from the shift's drawer cash (pay_out, Dr Tips payable /
-- Cr drawer). One row per tip collected (kind = 'tip') and per pay-out (kind = 'payout'). Additive only.
CREATE TABLE "PosTip" (
    id                 TEXT          PRIMARY KEY,
    "organizationId"   TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "cashSessionId"    TEXT          NOT NULL REFERENCES "CashSession" (id),
    "branchId"         TEXT,
    kind               TEXT          NOT NULL CHECK (kind IN ('tip', 'payout')),
    "invoiceId"        TEXT          REFERENCES "Invoice" (id),
    "paymentMethod"    TEXT,
    "accountId"        TEXT,
    amount             NUMERIC(20, 6) NOT NULL CHECK (amount > 0),
    "staffUserId"      TEXT,
    reason             TEXT,
    "cashMovementId"   TEXT,
    "journalEntryId"   TEXT,
    "createdBy"        TEXT,
    "createdAt"        TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX "PosTip_session_idx" ON "PosTip" ("organizationId", "cashSessionId", kind);
-- One tip per bill: a replayed or retried payment can never record a second one.
CREATE UNIQUE INDEX "PosTip_invoice_key" ON "PosTip" ("organizationId", "invoiceId") WHERE kind = 'tip';

DO $$
DECLARE
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    EXECUTE 'ALTER TABLE public."PosTip" ENABLE ROW LEVEL SECURITY';
    EXECUTE 'DROP POLICY IF EXISTS tenant_isolation ON public."PosTip"';
    EXECUTE format('CREATE POLICY tenant_isolation ON public."PosTip" USING (%s) WITH CHECK (%s)', expr, expr);
END $$;
