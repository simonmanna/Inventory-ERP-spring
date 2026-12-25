-- Decision Center DC-7 (ADR-S107, docs/spec/decision-center.md): the AI Business Advisor. Off unless a company switches
-- it on with an acknowledgement; the deterministic answer card works without it. New tables only.

-- DC-ADV-5/6: one row per company. The key is encrypted together with the company id (refused anywhere else);
-- "categories" is the allowlist of data that may leave the server; "retentionNote" records the provider's retention
-- and privacy terms the person switching it on confirmed.
CREATE TABLE "DcAdvisorSetting" (
    "organizationId" TEXT         NOT NULL PRIMARY KEY REFERENCES "Organization" (id) ON DELETE CASCADE,
    enabled          BOOLEAN      NOT NULL DEFAULT false,
    provider         TEXT         NOT NULL DEFAULT 'anthropic' CHECK (provider IN ('anthropic', 'openai_compatible')),
    "baseUrl"        TEXT,
    model            TEXT,
    "keyCiphertext"  TEXT,
    "keyIv"          TEXT,
    "keyTag"         TEXT,
    categories       TEXT[]       NOT NULL DEFAULT ARRAY['aggregates']::TEXT[]
                                  CHECK (categories <@ ARRAY['aggregates', 'products', 'customers']::TEXT[]),
    "retentionNote"  TEXT,
    "acknowledgedAt" TIMESTAMP(3),
    "acknowledgedBy" TEXT,
    "dailyLimit"     INTEGER      NOT NULL DEFAULT 50 CHECK ("dailyLimit" BETWEEN 1 AND 1000),
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT,
    CHECK (NOT enabled OR ("keyCiphertext" IS NOT NULL AND "acknowledgedAt" IS NOT NULL AND "retentionNote" IS NOT NULL))
);

-- DC-ADV-7: every question, answered by the tools alone or with a narrative.
CREATE TABLE "DcAdvisorLog" (
    id                TEXT         NOT NULL PRIMARY KEY,
    "organizationId"  TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "userId"          TEXT,
    question          TEXT         NOT NULL CHECK (length(question) BETWEEN 1 AND 500),
    intent            TEXT         NOT NULL,
    status            TEXT         NOT NULL CHECK (status IN ('deterministic', 'ok', 'rejected', 'refused', 'error',
                                                              'limit')),
    reason            TEXT,
    "cardHash"        TEXT         NOT NULL CHECK (length("cardHash") = 64),
    "inputTokens"     INTEGER,
    "outputTokens"    INTEGER,
    "durationMs"      INTEGER      NOT NULL CHECK ("durationMs" >= 0),
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "DcAdvisorLog_org_created_idx" ON "DcAdvisorLog" ("organizationId", "createdAt" DESC);

-- DC-ADV-6: what left the server, per call: categories, the SHA-256 and size of the exact payload, where it went.
CREATE TABLE "DcOutboundDataLog" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "logId"          TEXT         NOT NULL REFERENCES "DcAdvisorLog" (id) ON DELETE CASCADE,
    provider         TEXT         NOT NULL,
    host             TEXT         NOT NULL,
    model            TEXT,
    categories       TEXT[]       NOT NULL,
    "payloadSha256"  TEXT         NOT NULL CHECK (length("payloadSha256") = 64),
    bytes            INTEGER      NOT NULL CHECK (bytes >= 0),
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "DcOutboundDataLog_org_created_idx" ON "DcOutboundDataLog" ("organizationId", "createdAt" DESC);

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcAdvisorSetting', 'DcAdvisorLog', 'DcOutboundDataLog'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
