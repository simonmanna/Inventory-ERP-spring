-- ADR-S096: POS print-job outbox. Additive only: two new tables; no existing row is read or rewritten.
-- With no PosPrinter rows the KOT path behaves as before (legacy pos.printerHost, or console).

CREATE TABLE "PosPrinter" (
    id                 TEXT         NOT NULL PRIMARY KEY,
    "organizationId"   TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "branchId"         TEXT         REFERENCES "Branch" (id) ON DELETE SET NULL,
    name               TEXT         NOT NULL,
    kind               TEXT         NOT NULL DEFAULT 'kitchen' CHECK (kind IN ('kitchen', 'bar', 'receipt')),
    -- server: host[:port] (ESC/POS over TCP); relay: whatever the relay understands (host:port, device name)
    connection         TEXT,
    "deliveryMode"     TEXT         NOT NULL DEFAULT 'server' CHECK ("deliveryMode" IN ('server', 'relay', 'browser')),
    -- relay: the one device allowed to pull this printer's jobs; NULL = any active device of the printer's branch
    "relayDeviceId"    TEXT         REFERENCES "PosDevice" (id) ON DELETE SET NULL,
    enabled            BOOLEAN      NOT NULL DEFAULT true,
    "lastSeenAt"       TIMESTAMP(3),
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deletedAt"        TIMESTAMP(3),
    CONSTRAINT "PosPrinter_server_needs_connection" CHECK ("deliveryMode" <> 'server' OR connection IS NOT NULL)
);
CREATE INDEX "PosPrinter_org_idx" ON "PosPrinter" ("organizationId") WHERE "deletedAt" IS NULL;
CREATE UNIQUE INDEX "PosPrinter_org_name_key" ON "PosPrinter" ("organizationId", lower(name)) WHERE "deletedAt" IS NULL;

CREATE TABLE "PosPrintJob" (
    id                 TEXT         NOT NULL PRIMARY KEY,
    "organizationId"   TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "branchId"         TEXT,
    "orderId"          TEXT,
    "stationCode"      TEXT,
    -- NULL = the legacy organisation printer (pos.printerHost / pos.printerWindowsName) or nothing at all
    "printerId"        TEXT         REFERENCES "PosPrinter" (id) ON DELETE SET NULL,
    "deliveryMode"     TEXT         NOT NULL CHECK ("deliveryMode" IN ('server', 'relay', 'browser', 'none')),
    kind               TEXT         NOT NULL CHECK (kind IN ('kot', 'kot_cancel')),
    "kotNumber"        INTEGER,
    payload            TEXT         NOT NULL,
    status             TEXT         NOT NULL CHECK (status IN
                           ('queued', 'printing', 'printed', 'failed', 'uncertain', 'superseded', 'unrouted')),
    attempts           INTEGER      NOT NULL DEFAULT 0,
    "maxAttempts"      INTEGER      NOT NULL DEFAULT 5,
    "nextRetryAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "leaseOwner"       TEXT,
    "leaseExpiresAt"   TIMESTAMP(3),
    "lastError"        TEXT,
    "copyOf"           TEXT         REFERENCES "PosPrintJob" (id) ON DELETE SET NULL,
    "copyNumber"       INTEGER      NOT NULL DEFAULT 0,
    "createdById"      TEXT,
    "resolvedById"     TEXT,
    "printedAt"        TIMESTAMP(3),
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "PosPrintJob_order_idx" ON "PosPrintJob" ("organizationId", "orderId");
CREATE INDEX "PosPrintJob_due_idx" ON "PosPrintJob" ("deliveryMode", "nextRetryAt") WHERE status = 'queued';
CREATE INDEX "PosPrintJob_lease_idx" ON "PosPrintJob" ("leaseExpiresAt") WHERE status = 'printing';
CREATE INDEX "PosPrintJob_attention_idx" ON "PosPrintJob" ("organizationId", status)
    WHERE status IN ('failed', 'uncertain', 'queued');

DO $$
DECLARE
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['PosPrinter', 'PosPrintJob'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
