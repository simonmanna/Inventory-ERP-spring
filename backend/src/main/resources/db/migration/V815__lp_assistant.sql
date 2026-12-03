-- V815: AI-6 (ADR-S102). The read-only AI assistant: a per-organization setting (off by default, the provider key
-- encrypted with the kernel EncryptionService) and an append-only log of every prompt and response. Additive.

CREATE TABLE "LpAssistantSetting" (
    "organizationId" TEXT         NOT NULL PRIMARY KEY REFERENCES "Organization" (id) ON DELETE CASCADE,
    enabled          BOOLEAN      NOT NULL DEFAULT false,
    provider         TEXT         NOT NULL DEFAULT 'anthropic' CHECK (provider IN ('anthropic', 'openai_compatible')),
    -- Only for openai_compatible; https only (checked by the service).
    "baseUrl"        TEXT,
    model            TEXT,
    "keyCiphertext"  TEXT,
    "keyIv"          TEXT,
    "keyTag"         TEXT,
    "updatedBy"      TEXT,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE "LpAssistantSetting" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "LpAssistantSetting"
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));

CREATE TABLE "LpAssistantLog" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "userId"         TEXT,
    kind             TEXT         NOT NULL CHECK (kind IN ('case_narrative', 'daily_summary')),
    -- The case id, or the business date (and branch) of a summary.
    "subjectRef"     TEXT         NOT NULL,
    provider         TEXT         NOT NULL,
    model            TEXT         NOT NULL,
    prompt           TEXT         NOT NULL,
    response         TEXT,
    "citedIds"       TEXT[]       NOT NULL DEFAULT '{}',
    -- ok: shown; rejected: failed the output checks (not shown); refused: the provider declined; error: no answer.
    status           TEXT         NOT NULL CHECK (status IN ('ok', 'rejected', 'refused', 'error')),
    reason           TEXT,
    "inputTokens"    INTEGER,
    "outputTokens"   INTEGER,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "LpAssistantLog_org_idx" ON "LpAssistantLog" ("organizationId", "createdAt" DESC);

CREATE TRIGGER "LpAssistantLog_append_only" BEFORE UPDATE ON "LpAssistantLog"
    FOR EACH ROW EXECUTE FUNCTION lp_append_only();

ALTER TABLE "LpAssistantLog" ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON "LpAssistantLog"
    USING (coalesce(current_setting('app.org_id', true), '') = ''
        OR "organizationId" = current_setting('app.org_id', true));
