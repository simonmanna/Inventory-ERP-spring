-- ADR-S111 step 2: phones of field operators. A phone signs in as a person and is known by an id and a secret it made
-- itself (only the hash is kept). Blocking it refuses its sessions at once. Work a blocked phone still holds is either
-- recovered into a list for review or wiped. No existing row changes except the Administrator roles.

CREATE TABLE "FieldDevice" (
    id                TEXT         NOT NULL PRIMARY KEY,
    "organizationId"  TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "userId"          TEXT         NOT NULL,
    label             TEXT         NOT NULL,
    "appVersion"      TEXT,
    "secretHash"      TEXT         NOT NULL,
    "unsentJobs"      INTEGER      NOT NULL DEFAULT 0 CHECK ("unsentJobs" >= 0),
    "lastSeenAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "revokedAt"       TIMESTAMP(3),
    "revokedById"     TEXT,
    "revokeReason"    TEXT,
    -- When the phone itself heard that it is blocked, and what it said it still holds then
    "blockSeenAt"     TIMESTAMP(3),
    decision          TEXT CHECK (decision IN ('recover', 'wipe')),
    "decidedAt"       TIMESTAMP(3),
    "decidedById"     TEXT,
    "recoveredAt"     TIMESTAMP(3),
    "wipedAt"         TIMESTAMP(3),
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (decision IS NULL OR "revokedAt" IS NOT NULL)
);
CREATE INDEX "FieldDevice_org_user_idx" ON "FieldDevice" ("organizationId", "userId");

-- The session of a phone; null for every other sign-in
ALTER TABLE "RefreshToken" ADD COLUMN "fieldDeviceId" TEXT REFERENCES "FieldDevice" (id) ON DELETE CASCADE;
CREATE INDEX "RefreshToken_fieldDevice_idx" ON "RefreshToken" ("fieldDeviceId") WHERE "fieldDeviceId" IS NOT NULL;

-- Quarantine: what a blocked phone handed in. Nothing here is a measurement sheet until a person accepts it.
CREATE TABLE "FieldRecoveredJob" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "deviceId"       TEXT         NOT NULL REFERENCES "FieldDevice" (id) ON DELETE CASCADE,
    "jobId"          TEXT         NOT NULL,
    "sheetNumber"    TEXT,
    content          JSONB        NOT NULL,
    status           TEXT         NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'accepted', 'dismissed')),
    "sheetId"        TEXT REFERENCES "SalesMeasurementSheet" (id),
    "decidedAt"      TIMESTAMP(3),
    "decidedById"    TEXT,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE ("deviceId", "jobId")
);
CREATE INDEX "FieldRecoveredJob_org_status_idx" ON "FieldRecoveredJob" ("organizationId", status);

CREATE TABLE "FieldRecoveredPhoto" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "recoveredId"    TEXT         NOT NULL REFERENCES "FieldRecoveredJob" (id) ON DELETE CASCADE,
    "fileId"         TEXT         NOT NULL,
    sha256           TEXT         NOT NULL,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE ("recoveredId", sha256)
);

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['FieldDevice', 'FieldRecoveredJob', 'FieldRecoveredPhoto']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (coalesce(current_setting(''app.org_id'', true), '''') = '''''
            ' OR "organizationId" = current_setting(''app.org_id'', true)) WITH CHECK (coalesce(current_setting('
            '''app.org_id'', true), '''') = '''' OR "organizationId" = current_setting(''app.org_id'', true))', t);
    END LOOP;
END $$;

INSERT INTO "Permission" (id, key, resource, action, "createdAt")
VALUES (gen_random_uuid()::text, 'sales:field_device:manage', 'sales:field_device', 'manage', CURRENT_TIMESTAMP)
ON CONFLICT (key) DO NOTHING;

UPDATE "Role" r
SET permissions = r.permissions || ARRAY['sales:field_device:manage'], "updatedAt" = CURRENT_TIMESTAMP
WHERE r.name = 'Administrator' AND r."deletedAt" IS NULL AND NOT 'sales:field_device:manage' = ANY (r.permissions);
