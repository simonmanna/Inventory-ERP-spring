-- Decision Center DC-0 (ADR-S107, docs/spec/decision-center.md): frozen business baselines and the module's audit trail.
-- New tables and permissions only. The module reads the ledger and open items; it never writes a journal, stock or
-- payment row (DecisionIsolationTest, DecisionCenterIT).

-- DC-RULE-3: a baseline is the frozen input of every later calculation. "state" is the typed BusinessState of
-- "schemaVersion" as JSON; "stateHash" is the SHA-256 of its canonical text, so a run can be verified later.
CREATE TABLE "DcBaselineSnapshot" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "asOf"           DATE         NOT NULL,
    "fromMonth"      DATE         NOT NULL,
    "toMonth"        DATE         NOT NULL,
    "schemaVersion"  INTEGER      NOT NULL CHECK ("schemaVersion" > 0),
    "engineVersion"  TEXT         NOT NULL,
    -- the branch data scope the baseline was built under; empty = the whole company
    "branchIds"      TEXT[]       NOT NULL DEFAULT '{}',
    state            JSONB        NOT NULL,
    "stateHash"      TEXT         NOT NULL CHECK (length("stateHash") = 64),
    "sizeBytes"      INTEGER      NOT NULL CHECK ("sizeBytes" >= 0),
    "qualityGrade"   TEXT         NOT NULL CHECK ("qualityGrade" IN ('A', 'B', 'C', 'D')),
    quality          JSONB        NOT NULL,
    purpose          TEXT         NOT NULL DEFAULT 'manual' CHECK (purpose IN ('manual', 'scenario', 'forecast',
                                                                               'decision')),
    -- kept past the retention period while a final scenario or a decision refers to it
    pinned           BOOLEAN      NOT NULL DEFAULT false,
    note             TEXT,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT
);
CREATE INDEX "DcBaselineSnapshot_org_createdAt_idx" ON "DcBaselineSnapshot" ("organizationId", "createdAt" DESC);

-- DC-RULE-7: who created, changed, approved, adopted or archived what. Append-only.
CREATE TABLE "DcAuditEvent" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "entityType"     TEXT         NOT NULL,
    "entityId"       TEXT         NOT NULL,
    action           TEXT         NOT NULL,
    detail           JSONB,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT
);
CREATE INDEX "DcAuditEvent_entity_idx" ON "DcAuditEvent" ("organizationId", "entityType", "entityId");

-- Standard tenant policy (V214, as in V866).
DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcBaselineSnapshot', 'DcAuditEvent'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;

-- DC-SEC-1: administrators only at first; nobody else sees the module until a role is given access.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, split_part(k, ':', 1), split_part(k, ':', 2), CURRENT_TIMESTAMP
  FROM unnest(ARRAY['decision:view', 'decision:finance', 'decision:customers', 'decision:simulate',
                    'decision:approve', 'decision:advisor', 'decision:configure']) AS k
ON CONFLICT (key) DO NOTHING;
UPDATE "Role"
   SET permissions = ARRAY(SELECT DISTINCT unnest(permissions || ARRAY['decision:view', 'decision:finance',
           'decision:customers', 'decision:simulate', 'decision:approve', 'decision:advisor', 'decision:configure'])),
       "updatedAt" = CURRENT_TIMESTAMP
 WHERE "deletedAt" IS NULL AND name = 'Administrator';
