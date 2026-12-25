-- Site measurements (ADR-S111, post-parity): a job measured on site, its frozen versions, and the quotations made from
-- them. Nothing here posts to the ledger or moves stock.
--
-- The version is 887.2 on purpose: V888-V889 (Decision Center) and V890-V899 (ADR-S108) are reserved and not written, and
-- Flyway applies versions in order, so a higher number would lock them out of every database this one reaches first.

-- ---------------------------------------------------------------- the job

CREATE TABLE "SalesMeasurementSheet" (
    -- Chosen by the client, so a request sent twice finds the first one.
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    number           TEXT         NOT NULL,
    -- "Quoted" is not a status: it is read from the quotations. The two never change each other.
    status           TEXT         NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'submitted', 'cancelled')),
    "partnerId"      TEXT         REFERENCES "Partner" (id),
    -- A customer who is not in the books yet; kept as the name given on site after the customer is linked.
    "prospectName"   TEXT,
    "prospectPhone"  TEXT,
    "siteId"         TEXT,
    "siteText"       TEXT,
    "dealId"         TEXT,
    "branchId"       TEXT,
    stone            TEXT,
    instructions     TEXT,
    notes            TEXT,
    "plannedDate"    DATE,
    -- Three people, kept apart: who made the job, who measures it, who quotes it.
    "createdById"    TEXT         NOT NULL,
    "technicianId"   TEXT,
    "salespersonId"  TEXT,
    "cancelReason"   TEXT,
    "cancelledAt"    TIMESTAMP(3),
    "cancelledById"  TEXT,
    -- SHA-256 of the request that made it: the same id with other content is refused.
    "requestHash"    TEXT         NOT NULL,
    -- Grows with every change; a save based on an older one is refused.
    revision         INTEGER      NOT NULL DEFAULT 1,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ("partnerId" IS NOT NULL OR "prospectName" IS NOT NULL)
);
CREATE UNIQUE INDEX "SalesMeasurementSheet_org_number_key" ON "SalesMeasurementSheet" ("organizationId", number);
CREATE INDEX "SalesMeasurementSheet_org_created_idx" ON "SalesMeasurementSheet" ("organizationId", "createdAt" DESC);
CREATE INDEX "SalesMeasurementSheet_technician_idx" ON "SalesMeasurementSheet" ("organizationId", "technicianId");
CREATE INDEX "SalesMeasurementSheet_partner_idx" ON "SalesMeasurementSheet" ("partnerId") WHERE "partnerId" IS NOT NULL;

-- ---------------------------------------------------------------- versions

CREATE TABLE "SalesMeasurementVersion" (
    id                 TEXT         NOT NULL PRIMARY KEY,
    "organizationId"   TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "sheetId"          TEXT         NOT NULL REFERENCES "SalesMeasurementSheet" (id) ON DELETE CASCADE,
    "versionNo"        INTEGER      NOT NULL CHECK ("versionNo" > 0),
    status             TEXT         NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'submitted')),
    unit               TEXT         NOT NULL DEFAULT 'm' CHECK (unit IN ('m', 'cm', 'mm')),
    -- The message the rows were read from, as it was sent.
    "originalText"     TEXT,
    "correctionReason" TEXT,
    -- SHA-256 of unit, groups and rows at the moment of submitting.
    "contentHash"      TEXT,
    "submittedAt"      TIMESTAMP(3),
    "submittedById"    TEXT,
    "createdById"      TEXT         NOT NULL,
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE ("sheetId", "versionNo"),
    CHECK (("versionNo" = 1) = ("correctionReason" IS NULL)),
    CHECK ((status = 'submitted') = ("submittedAt" IS NOT NULL AND "contentHash" IS NOT NULL))
);
CREATE UNIQUE INDEX "SalesMeasurementVersion_one_draft" ON "SalesMeasurementVersion" ("sheetId") WHERE status = 'draft';

CREATE TABLE "SalesMeasurementGroup" (
    id               TEXT    NOT NULL PRIMARY KEY,
    "organizationId" TEXT    NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "versionId"      TEXT    NOT NULL REFERENCES "SalesMeasurementVersion" (id) ON DELETE CASCADE,
    "sortOrder"      INTEGER NOT NULL,
    name             TEXT    NOT NULL
);
CREATE INDEX "SalesMeasurementGroup_version_idx" ON "SalesMeasurementGroup" ("versionId", "sortOrder");

CREATE TABLE "SalesMeasurementRow" (
    id                  TEXT           NOT NULL PRIMARY KEY,
    "organizationId"    TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "versionId"         TEXT           NOT NULL REFERENCES "SalesMeasurementVersion" (id) ON DELETE CASCADE,
    "groupId"           TEXT           NOT NULL REFERENCES "SalesMeasurementGroup" (id) ON DELETE CASCADE,
    "sortOrder"         INTEGER        NOT NULL,
    -- The two sides in the order they were written, in the unit of the version. Never swapped.
    "sideA"             NUMERIC(12, 4) NOT NULL CHECK ("sideA" > 0),
    "sideB"             NUMERIC(12, 4) NOT NULL CHECK ("sideB" > 0),
    pieces              INTEGER        NOT NULL CHECK (pieces > 0),
    -- inferred: nobody wrote a number and 1 was assumed; it has to be confirmed before the sheet is sent.
    "piecesSource"      TEXT           NOT NULL CHECK ("piecesSource" IN ('stated', 'inferred', 'confirmed')),
    "confirmedAt"       TIMESTAMP(3),
    "confirmedById"     TEXT,
    -- The side billed when the group is billed per metre. Empty: the second side is longer and nobody has chosen.
    "runSide"           TEXT CHECK ("runSide" IN ('a', 'b')),
    label               TEXT,
    "originalText"      TEXT,
    warnings            TEXT[]         NOT NULL DEFAULT '{}',
    "acknowledgedAt"    TIMESTAMP(3),
    "acknowledgedById"  TEXT,
    -- The step a skirting row was made from (the id of a row of the same version).
    "sourceRowId"       TEXT,
    "measuredById"      TEXT           NOT NULL,
    CHECK (("piecesSource" = 'confirmed') = ("confirmedAt" IS NOT NULL))
);
CREATE INDEX "SalesMeasurementRow_group_idx" ON "SalesMeasurementRow" ("groupId", "sortOrder");
CREATE INDEX "SalesMeasurementRow_version_idx" ON "SalesMeasurementRow" ("versionId");

CREATE TABLE "SalesMeasurementPhoto" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "sheetId"        TEXT         NOT NULL REFERENCES "SalesMeasurementSheet" (id) ON DELETE CASCADE,
    -- The version it was added to; it can be taken away only while that version is a draft.
    "versionId"      TEXT         NOT NULL REFERENCES "SalesMeasurementVersion" (id) ON DELETE CASCADE,
    "fileId"         TEXT         NOT NULL,
    sha256           TEXT         NOT NULL,
    caption          TEXT,
    "createdById"    TEXT         NOT NULL,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "SalesMeasurementPhoto_sheet_idx" ON "SalesMeasurementPhoto" ("sheetId", "createdAt");

-- A submitted version never changes: a correction is a new version.

CREATE FUNCTION sales_measurement_version_frozen() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status = 'submitted' THEN
        RAISE EXCEPTION 'Measurement version % is submitted and cannot be changed', OLD.id USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END $$;
CREATE TRIGGER sales_measurement_version_frozen BEFORE UPDATE OR DELETE ON "SalesMeasurementVersion"
    FOR EACH ROW EXECUTE FUNCTION sales_measurement_version_frozen();

CREATE FUNCTION sales_measurement_content_frozen() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (TG_OP <> 'INSERT' AND EXISTS (SELECT 1 FROM "SalesMeasurementVersion" WHERE id = OLD."versionId" AND status = 'submitted'))
        OR (TG_OP <> 'DELETE' AND EXISTS (SELECT 1 FROM "SalesMeasurementVersion" WHERE id = NEW."versionId"
            AND status = 'submitted')) THEN
        RAISE EXCEPTION 'The measurement version is submitted and cannot be changed' USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END $$;
CREATE TRIGGER sales_measurement_group_frozen BEFORE INSERT OR UPDATE OR DELETE ON "SalesMeasurementGroup"
    FOR EACH ROW EXECUTE FUNCTION sales_measurement_content_frozen();
CREATE TRIGGER sales_measurement_row_frozen BEFORE INSERT OR UPDATE OR DELETE ON "SalesMeasurementRow"
    FOR EACH ROW EXECUTE FUNCTION sales_measurement_content_frozen();

-- ---------------------------------------------------------------- the quotations made from a version

-- One row per quotation that carries measurements. Taking the link away removes the row; the quotation is not touched.
CREATE TABLE "SalesQuotationMeasurement" (
    "quotationId"     TEXT         NOT NULL PRIMARY KEY REFERENCES "SalesQuotation" (id) ON DELETE CASCADE,
    "organizationId"  TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "sheetId"         TEXT         NOT NULL REFERENCES "SalesMeasurementSheet" (id),
    "versionId"       TEXT         NOT NULL REFERENCES "SalesMeasurementVersion" (id),
    -- What sets this offer apart from the others for the same job ("Royal Red").
    "alternativeName" TEXT,
    -- Print the list of sizes after the quotation.
    "printSizes"      BOOLEAN      NOT NULL DEFAULT true,
    -- Per group: the quotation line, m or m2, the measured quantity and the side billed of each row.
    billing           JSONB        NOT NULL,
    "createdById"     TEXT,
    "createdAt"       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "SalesQuotationMeasurement_sheet_idx" ON "SalesQuotationMeasurement" ("sheetId");

-- Days the field app works without reaching the server before it locks (it never deletes unsent work).
ALTER TABLE "SalesSettings" ADD COLUMN "measurementOfflineDays" INTEGER NOT NULL DEFAULT 14
    CHECK ("measurementOfflineDays" BETWEEN 1 AND 60);

-- ---------------------------------------------------------------- row-level security (V214 / V605 expression)

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['SalesMeasurementSheet', 'SalesMeasurementVersion', 'SalesMeasurementGroup',
        'SalesMeasurementRow', 'SalesMeasurementPhoto', 'SalesQuotationMeasurement']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (coalesce(current_setting(''app.org_id'', true), '''') = '''''
            ' OR "organizationId" = current_setting(''app.org_id'', true)) WITH CHECK (coalesce(current_setting('
            '''app.org_id'', true), '''') = '''' OR "organizationId" = current_setting(''app.org_id'', true))', t);
    END LOOP;
END $$;

-- ---------------------------------------------------------------- rights

INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, regexp_replace(k, ':[^:]*$', ''), substring(k from '[^:]*$'), CURRENT_TIMESTAMP
FROM unnest(ARRAY['sales:measurement:read', 'sales:measurement:write', 'sales:measurement:assign',
    'sales:measurement:quote']) AS k
ON CONFLICT (key) DO NOTHING;

-- The templates are recognised by their name and by a permission they started with (as in V879).
WITH grants (name, marker, permissions) AS (VALUES
    ('Salesperson', 'sales:quotation:write', ARRAY['sales:measurement:read', 'sales:measurement:write',
                                                   'sales:measurement:assign', 'sales:measurement:quote']),
    ('Sales Manager', 'sales:order:approve', ARRAY['sales:measurement:read', 'sales:measurement:write',
                                                   'sales:measurement:assign', 'sales:measurement:quote'])
)
UPDATE "Role" r
SET permissions = r.permissions || ARRAY(SELECT p FROM unnest(g.permissions) AS p WHERE NOT p = ANY (r.permissions)),
    "updatedAt" = CURRENT_TIMESTAMP
FROM grants g
WHERE r."deletedAt" IS NULL AND r.name = g.name AND g.marker = ANY (r.permissions)
  AND NOT r.permissions @> g.permissions;

UPDATE "Role" r
SET permissions = ARRAY(SELECT DISTINCT unnest(coalesce(r.permissions, ARRAY[]::text[])
                       || ARRAY['sales:measurement:read', 'sales:measurement:write', 'sales:measurement:assign',
                                'sales:measurement:quote'])),
    "updatedAt" = CURRENT_TIMESTAMP
WHERE r.name = 'Administrator' AND r."deletedAt" IS NULL;

-- The field template for the organizations there are; new ones get it from RoleTemplates.FIELD. Keep the two in step.
WITH templates (name, description, permissions) AS (VALUES
    ('Field Operator', 'Field template: measures on site and sends the measurements to sales; sees no prices',
     ARRAY['sales:measurement:read', 'sales:measurement:write'])
)
INSERT INTO "Role" (id, "organizationId", name, description, "isSystem", permissions, "updatedAt")
SELECT gen_random_uuid()::text, o.id, t.name, t.description, false, t.permissions, CURRENT_TIMESTAMP
  FROM "Organization" o CROSS JOIN templates t
ON CONFLICT ("organizationId", name) DO NOTHING;
