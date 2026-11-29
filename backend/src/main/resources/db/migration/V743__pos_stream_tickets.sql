-- ADR-S097 (POS remediation W3): one-time, short-lived tickets that open a server-sent-event stream, so a browser
-- never puts its 15-minute access token in a URL (proxy logs, history). Additive only (C5): a new table, no existing
-- rows touched. The ticket itself is never stored, only its SHA-256.
CREATE TABLE "PosStreamTicket" (
    id               TEXT PRIMARY KEY,
    "organizationId" TEXT NOT NULL REFERENCES "Organization"(id) ON DELETE CASCADE,
    "tokenHash"      TEXT NOT NULL UNIQUE,
    "userId"         TEXT NOT NULL,
    email            TEXT,
    "posUserId"      TEXT,
    "expiresAt"      TIMESTAMP(3) NOT NULL,
    "usedAt"         TIMESTAMP(3),
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX "PosStreamTicket_expires_idx" ON "PosStreamTicket" ("expiresAt");

DO $$
DECLARE
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    EXECUTE 'ALTER TABLE public."PosStreamTicket" ENABLE ROW LEVEL SECURITY';
    EXECUTE 'DROP POLICY IF EXISTS tenant_isolation ON public."PosStreamTicket"';
    EXECUTE format('CREATE POLICY tenant_isolation ON public."PosStreamTicket" USING (%s) WITH CHECK (%s)', expr, expr);
END $$;
