-- Sales Order settings (owner decision 2026-12-07): the deviations of the order screens become settings, and a
-- maximum discount per role (D1). docs/spec/sales.md "Sales Order settings".

ALTER TABLE "SalesSettings"
    -- how the order's Delivery % counts: mean of line percentages, or weighted by the lines' net value
    ADD COLUMN "orderDeliveryProgressBasis" TEXT NOT NULL DEFAULT 'lines'
        CHECK ("orderDeliveryProgressBasis" IN ('lines', 'value')),
    -- the fleet "Create delivery order" button on the order's Deliveries tab
    ADD COLUMN "orderFleetDeliveryButton" BOOLEAN NOT NULL DEFAULT false,
    -- an explicit "No tax (exempt)" choice on order lines (the organization's EXEMPT 0 % tax)
    ADD COLUMN "orderLineNoTaxOption" BOOLEAN NOT NULL DEFAULT false,
    -- ask before leaving an order with unsaved changes
    ADD COLUMN "orderUnsavedGuard" BOOLEAN NOT NULL DEFAULT true;

-- D1: the discount above which an order needs approval, per role. It replaces the company-wide
-- orderMaxDiscountPercent for a user holding the role; with several roles the highest limit counts.
CREATE TABLE "SalesRoleDiscountLimit" (
    "organizationId"     TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "roleId"             TEXT          NOT NULL REFERENCES "Role" (id) ON DELETE CASCADE,
    "maxDiscountPercent" NUMERIC(9, 4) NOT NULL CHECK ("maxDiscountPercent" BETWEEN 0 AND 100),
    "updatedAt"          TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedById"        TEXT,
    PRIMARY KEY ("organizationId", "roleId")
);

DO $$
DECLARE
    expr TEXT := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    EXECUTE 'ALTER TABLE public."SalesRoleDiscountLimit" ENABLE ROW LEVEL SECURITY';
    EXECUTE format('CREATE POLICY tenant_isolation ON public."SalesRoleDiscountLimit" USING (%s) WITH CHECK (%s)', expr,
                   expr);
END $$;

-- The discount limit of the person who last saved the order (their roles' highest limit); NULL = the company-wide
-- limit, which keeps every existing order as it was.
ALTER TABLE "SalesOrder"
    ADD COLUMN "discountLimitPercent" NUMERIC(9, 4) CHECK ("discountLimitPercent" BETWEEN 0 AND 100);
