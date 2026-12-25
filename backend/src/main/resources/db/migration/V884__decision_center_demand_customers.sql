-- Decision Center DC-4 (ADR-S107, docs/spec/decision-center.md): demand per product and customer scores, computed by a
-- background job (kind 'scores'). New tables and one widened CHECK on a Decision Center table; no existing row changes.

ALTER TABLE "DcJob" DROP CONSTRAINT IF EXISTS "DcJob_kind_check";
ALTER TABLE "DcJob" ADD CONSTRAINT "DcJob_kind_check" CHECK (kind IN ('forecast', 'scores'));

-- DC-DEM-1..6: one row per product of one scoring job: stock, velocity over the last 90 days, cover, stock-out date,
-- reorder suggestion (from the replenishment rules when the product has any) and a status. "evidence" names the
-- figures and rules behind the row.
CREATE TABLE "DcItemDemand" (
    id                TEXT          NOT NULL PRIMARY KEY,
    "organizationId"  TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "jobId"           TEXT          NOT NULL REFERENCES "DcJob" (id) ON DELETE CASCADE,
    "asOf"            DATE          NOT NULL,
    "productId"       TEXT          NOT NULL,
    "productName"     TEXT,
    "onHand"          NUMERIC(20,6) NOT NULL,
    reserved          NUMERIC(20,6) NOT NULL DEFAULT 0,
    "stockValue"      NUMERIC(18,2),
    "unitsWindow"     NUMERIC(20,6) NOT NULL,
    "dailyVelocity"   NUMERIC(20,6) NOT NULL,
    "coverDays"       NUMERIC(10,1),
    "stockOutDate"    DATE,
    "leadTimeDays"    INTEGER       NOT NULL,
    "reorderPoint"    NUMERIC(20,6),
    "suggestedQty"    NUMERIC(20,6) NOT NULL DEFAULT 0,
    "hasRule"         BOOLEAN       NOT NULL DEFAULT false,
    "lastSaleMonth"   TEXT,
    "abcClass"        TEXT          CHECK ("abcClass" IN ('A', 'B', 'C')),
    status            TEXT          NOT NULL CHECK (status IN ('stockout_risk', 'reorder', 'dead', 'overstock',
                                                               'slow', 'ok')),
    evidence          JSONB         NOT NULL DEFAULT '{}'::jsonb,
    "formulaVersion"  TEXT          NOT NULL,
    UNIQUE ("jobId", "productId")
);
CREATE INDEX "DcItemDemand_org_job_idx" ON "DcItemDemand" ("organizationId", "jobId", status);

-- DC-CUS-1..7: one row per customer of one scoring job: payment behaviour and its late-payment risk points, credit
-- exposure and the 30-day projection, value, churn and RFM segment. "factors" holds every point and figure of the
-- scores, "evidence" the documents behind them.
CREATE TABLE "DcCustomerScore" (
    id                    TEXT          NOT NULL PRIMARY KEY,
    "organizationId"      TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "jobId"               TEXT          NOT NULL REFERENCES "DcJob" (id) ON DELETE CASCADE,
    "asOf"                DATE          NOT NULL,
    "partnerId"           TEXT          NOT NULL,
    "partnerName"         TEXT,
    "paidInvoices"        INTEGER       NOT NULL DEFAULT 0,
    "avgDaysLate"         NUMERIC(10,1),
    "riskScore"           INTEGER       CHECK ("riskScore" BETWEEN 0 AND 100),
    "riskBand"            TEXT          NOT NULL CHECK ("riskBand" IN ('low', 'medium', 'high', 'very_high',
                                                                       'insufficient')),
    "creditLimit"         NUMERIC(18,2),
    exposure              NUMERIC(18,2),
    "projectedExposure30" NUMERIC(18,2),
    "breach30"            BOOLEAN       NOT NULL DEFAULT false,
    "revenue12m"          NUMERIC(18,2) NOT NULL DEFAULT 0,
    "grossProfit12m"      NUMERIC(18,2) NOT NULL DEFAULT 0,
    "purchases12m"        INTEGER       NOT NULL DEFAULT 0,
    "lastPurchase"        DATE,
    "churnBand"           TEXT          NOT NULL CHECK ("churnBand" IN ('active', 'slipping', 'lapsed',
                                                                        'insufficient')),
    "value12m"            NUMERIC(18,2),
    segment               TEXT          NOT NULL,
    factors               JSONB         NOT NULL DEFAULT '{}'::jsonb,
    evidence              JSONB         NOT NULL DEFAULT '{}'::jsonb,
    "formulaVersion"      TEXT          NOT NULL,
    UNIQUE ("jobId", "partnerId")
);
CREATE INDEX "DcCustomerScore_org_job_idx" ON "DcCustomerScore" ("organizationId", "jobId", "riskBand");

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcItemDemand', 'DcCustomerScore'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
