-- ADR-S113: price lists chosen at the till. Additions only: no existing row is changed, and a program without this
-- change runs on the new database as before.
--
-- The version is 887.10 on purpose, like those before it: 888 and up are reserved for work that is not merged yet.

-- Which lists a cashier may choose at a till. Off for every list until somebody ticks it.
ALTER TABLE "Pricelist" ADD COLUMN "tillSelectable" BOOLEAN NOT NULL DEFAULT false;

-- The list chosen by hand for this sale; NULL = automatic (the customer's list, else the default one).
ALTER TABLE "Order" ADD COLUMN "pricelistId" TEXT;
-- The list in force when the till sale was billed; NULL = none, or billed before this change.
ALTER TABLE "Invoice" ADD COLUMN "pricelistId" TEXT;
CREATE INDEX "Invoice_org_pricelist_idx" ON "Invoice" ("organizationId", "pricelistId", "businessDate")
    WHERE "pricelistId" IS NOT NULL;

-- Who approved what on a sale with a chosen list. A row is written once and never changed: a sale that changes needs a
-- new approval, and the old row stays as what was approved then. "fingerprint" is what the manager saw (list, customer,
-- lines, prices, discounts).
--   server_checked: the server compared the PIN itself, or the manager was signed in.
--   till_reported:  a till without a connection says so. The till is known, the PIN is not proven.
CREATE TABLE "PosSaleApproval" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "orderId"        TEXT         NOT NULL,
    "pricelistId"    TEXT,
    "partnerId"      TEXT,
    kinds            TEXT[]       NOT NULL CHECK (cardinality(kinds) > 0),
    "approvedById"   TEXT,
    "cashierId"      TEXT,
    reason           TEXT,
    fingerprint      TEXT,
    source           TEXT         NOT NULL CHECK (source IN ('server_checked', 'till_reported')),
    -- Whether the named manager held the rights when the server learned of the approval
    "rightsHeld"     BOOLEAN      NOT NULL,
    "deviceId"       TEXT,
    "opId"           TEXT,
    -- The approval of the saved sale this one took the place of: it was used up by it
    "carriedFromId"  TEXT,
    "approvedAt"     TIMESTAMP(3) NOT NULL,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- An approval the server checked names its manager and what was approved; one from a till names the till.
    CHECK (source <> 'server_checked' OR ("approvedById" IS NOT NULL AND fingerprint IS NOT NULL AND "rightsHeld")),
    CHECK (source <> 'till_reported' OR "deviceId" IS NOT NULL)
);
CREATE INDEX "PosSaleApproval_org_order_idx" ON "PosSaleApproval" ("organizationId", "orderId", "createdAt");
-- A sale sent twice by a till leaves one row.
CREATE UNIQUE INDEX "PosSaleApproval_org_op_key" ON "PosSaleApproval" ("organizationId", "opId") WHERE "opId" IS NOT NULL;
-- One approval pays for one sale, however many payments ask for it at once.
CREATE UNIQUE INDEX "PosSaleApproval_org_carried_key" ON "PosSaleApproval" ("organizationId", "carriedFromId")
    WHERE "carriedFromId" IS NOT NULL;

ALTER TABLE "PosSaleApproval" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "PosSaleApproval"
    USING (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true))
    WITH CHECK (coalesce(current_setting('app.org_id', true), '') = '' OR "organizationId" = current_setting('app.org_id', true));
CREATE TRIGGER "PosSaleApproval_append_only" BEFORE UPDATE OR DELETE ON "PosSaleApproval"
    FOR EACH ROW EXECUTE FUNCTION guard_finance_append_only();

-- Offline sales review: a sale made without a connection on a list that needed an approval which is missing or whose
-- manager does not hold the right.
ALTER TABLE "SyncReviewItem" DROP CONSTRAINT "SyncReviewItem_kind_check";
ALTER TABLE "SyncReviewItem" ADD CONSTRAINT "SyncReviewItem_kind_check"
    CHECK (kind IN ('price_variance', 'confirm_refused', 'offline_cap', 'payment_allocation', 'till_approval'));
