-- Decision Center DC-0 (ADR-S107): company settings and the cost model shared by every simulator.

-- One row per company, written on first use. Defaults are proposals awaiting the owner's sign-off (spec §Sign-off).
CREATE TABLE "DcSetting" (
    "organizationId" TEXT          NOT NULL PRIMARY KEY REFERENCES "Organization" (id) ON DELETE CASCADE,
    -- DC-CASH-1: cash below this is a shortfall in projections and warnings (base currency)
    "minimumCash"    NUMERIC(20, 2) NOT NULL DEFAULT 0 CHECK ("minimumCash" >= 0),
    -- DC-EXP-1: yearly rate used to discount future cash flows (0.15 = 15 %)
    "discountRate"   NUMERIC(7, 4)  NOT NULL DEFAULT 0.15 CHECK ("discountRate" >= 0 AND "discountRate" < 1),
    -- DC-BASE-1: months of history a baseline holds
    "historyMonths"  SMALLINT       NOT NULL DEFAULT 24 CHECK ("historyMonths" BETWEEN 12 AND 60),
    -- DC-DQ-2: days without a posting before the data counts as stale
    "staleDays"      SMALLINT       NOT NULL DEFAULT 14 CHECK ("staleDays" BETWEEN 1 AND 365),
    -- DC-BASE-4: days an unpinned baseline is kept
    "retentionDays"  SMALLINT       NOT NULL DEFAULT 180 CHECK ("retentionDays" BETWEEN 7 AND 3650),
    "createdAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT
);

-- DC-COST-1: how an income-statement account behaves when volume or price changes. A row exists only where somebody
-- overrode the default derived from the account's report section (DC-COST-2).
CREATE TABLE "DcCostClass" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "accountId"      TEXT          NOT NULL REFERENCES "Account" (id) ON DELETE CASCADE,
    behaviour        TEXT          NOT NULL CHECK (behaviour IN ('variable_unit', 'variable_revenue', 'fixed',
                                                                 'step_fixed')),
    -- step_fixed: volume (in % of today's) up to which the cost stays the same, e.g. 120
    "stepCapacity"   NUMERIC(9, 2) CHECK ("stepCapacity" > 0),
    directness       TEXT          NOT NULL CHECK (directness IN ('direct', 'indirect')),
    note             TEXT,
    "updatedAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT,
    UNIQUE ("organizationId", "accountId"),
    CHECK ((behaviour = 'step_fixed') = ("stepCapacity" IS NOT NULL))
);

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcSetting', 'DcCostClass'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
