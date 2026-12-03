-- V810: cart lines removed or reduced at a till before they were sent to the kitchen (AI-0, ADR-S102; docs/spec/pos.md
-- "Cart line removals"). An Android till keeps its cart on the device until checkout, so removing a line there left no
-- record anywhere: the classic "ring it up, take the cash, delete the line". Each removed or reduced line is now one
-- append-only row; loss prevention projects it as a `sale.line_removed` ledger event. A removal alone is not suspicious
-- and opens no case; rules that read it (AI-1) judge it in context.
-- New table only; no existing row changes. V746–V759 are left to parallel work.
CREATE TABLE "PosCartLineRemoval" (
    id                 TEXT          NOT NULL PRIMARY KEY,
    "organizationId"   TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "branchId"         TEXT,
    -- The shift open on the till at the time, when there was one.
    "cashSessionId"    TEXT          REFERENCES "CashSession" (id),
    -- The till. Sent to loss prevention as payload.tillId.
    "cashRegisterId"   TEXT          NOT NULL REFERENCES "CashRegister" (id),
    "userId"           TEXT          NOT NULL,
    -- The sync device that pushed it (null when recorded online), and the device op: one op may carry several lines
    -- (clearing a cart), so a resend of the op is recognised per line.
    "deviceId"         TEXT,
    "clientOpId"       TEXT,
    "lineNo"           INTEGER       NOT NULL CHECK ("lineNo" >= 1),
    -- The device's own reference of the cart, so lines removed from one cart can be read together.
    "cartRef"          TEXT          CHECK ("cartRef" IS NULL OR length("cartRef") <= 100),
    "productId"        TEXT,
    "menuItemId"       TEXT,
    description        TEXT          CHECK (description IS NULL OR length(description) <= 200),
    action             TEXT          NOT NULL CHECK (action IN ('removed', 'reduced', 'cleared')),
    -- Where the line was when it was removed. Lines already sent to the kitchen are voided through kitchen.void.
    stage              TEXT          NOT NULL DEFAULT 'before_send' CHECK (stage IN ('before_send')),
    -- Whether a bill had been printed for the cart before the removal (AI-1 rules read it).
    "billPrinted"      BOOLEAN       NOT NULL DEFAULT false,
    "previousQuantity" NUMERIC(20, 6) NOT NULL CHECK ("previousQuantity" > 0),
    "newQuantity"      NUMERIC(20, 6) NOT NULL CHECK ("newQuantity" >= 0),
    "unitPrice"        NUMERIC(20, 6) CHECK ("unitPrice" IS NULL OR "unitPrice" >= 0),
    -- (previous − new) × unit price, when the price is known.
    amount             NUMERIC(20, 6),
    "occurredAt"       TIMESTAMP(3)  NOT NULL,
    "createdAt"        TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT "PosCartLineRemoval_decrease_check" CHECK ("newQuantity" < "previousQuantity"),
    CONSTRAINT "PosCartLineRemoval_reduced_check" CHECK ((action = 'reduced') = ("newQuantity" > 0))
);
-- A resent device op never records a line twice.
CREATE UNIQUE INDEX "PosCartLineRemoval_op_line_key" ON "PosCartLineRemoval" ("organizationId", "clientOpId", "lineNo")
    WHERE "clientOpId" IS NOT NULL;
-- The loss-prevention projection reads by creation time; the shift screen by session.
CREATE INDEX "PosCartLineRemoval_org_created_idx" ON "PosCartLineRemoval" ("organizationId", "createdAt", id);
CREATE INDEX "PosCartLineRemoval_session_idx" ON "PosCartLineRemoval" ("cashSessionId", "occurredAt")
    WHERE "cashSessionId" IS NOT NULL;

CREATE OR REPLACE FUNCTION pos_cart_line_removal_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'PosCartLineRemoval rows are append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER "PosCartLineRemoval_append_only" BEFORE UPDATE ON "PosCartLineRemoval"
    FOR EACH ROW EXECUTE FUNCTION pos_cart_line_removal_append_only();

-- Tenant isolation (V214 pattern): no tenant set (migrations, schedulers) sees every row; a tenant sees its own.
ALTER TABLE "PosCartLineRemoval" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "PosCartLineRemoval"
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));
