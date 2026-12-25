-- Performance and goals, PR 1 (ADR-S104, docs/spec/performance.md section 16): organisation teams, the confirmed
-- attendance rules, delegation of approvals and the line manager as approver. Nothing existing changes its meaning.

-- ORG-2, ORG-3: teams of any department. A team linked to a sales team is written by the Sales Teams screen only.
CREATE TABLE "HrTeam" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    code             TEXT         NOT NULL,
    name             TEXT         NOT NULL,
    description      TEXT,
    -- NULL: the team takes its leader's department
    "departmentId"   TEXT         REFERENCES "HrDepartment" (id) ON DELETE SET NULL,
    "leaderId"       TEXT         REFERENCES "HrEmployee" (id) ON DELETE SET NULL,
    "crmTeamId"      TEXT         REFERENCES "CrmTeam" (id) ON DELETE SET NULL,
    "isActive"       BOOLEAN      NOT NULL DEFAULT true,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT
);
CREATE UNIQUE INDEX "HrTeam_code_key" ON "HrTeam" ("organizationId", upper(code));
CREATE UNIQUE INDEX "HrTeam_crmTeamId_key" ON "HrTeam" ("crmTeamId") WHERE "crmTeamId" IS NOT NULL;
CREATE INDEX "HrTeam_departmentId_idx" ON "HrTeam" ("departmentId");
CREATE INDEX "HrTeam_leaderId_idx" ON "HrTeam" ("leaderId");

CREATE TABLE "HrTeamMember" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "teamId"         TEXT         NOT NULL REFERENCES "HrTeam" (id) ON DELETE CASCADE,
    "employeeId"     TEXT         NOT NULL REFERENCES "HrEmployee" (id) ON DELETE CASCADE,
    -- first and last day in the team, both included; NULL: since the beginning, still a member
    "startDate"      DATE,
    "endDate"        DATE,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT,
    CHECK ("startDate" IS NULL OR "endDate" IS NULL OR "endDate" >= "startDate")
);
CREATE UNIQUE INDEX "HrTeamMember_open_key" ON "HrTeamMember" ("teamId", "employeeId") WHERE "endDate" IS NULL;
CREATE INDEX "HrTeamMember_employeeId_idx" ON "HrTeamMember" ("employeeId");
CREATE INDEX "HrTeamMember_teamId_idx" ON "HrTeamMember" ("teamId");

-- ATT-13: the two answers the attendance figures depend on. No row: the defaults, not confirmed yet.
CREATE TABLE "HrAttendanceRule" (
    "organizationId"    TEXT         NOT NULL PRIMARY KEY REFERENCES "Organization" (id) ON DELETE CASCADE,
    "noRecordIsAbsence" BOOLEAN      NOT NULL,
    "shiftsUsed"        BOOLEAN      NOT NULL,
    "confirmedAt"       TIMESTAMP(3) NOT NULL,
    "confirmedById"     TEXT         NOT NULL
);

-- APR-8: who decides for whom, on which document types, first and last day included, at most 90 days.
CREATE TABLE "ApprovalDelegation" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "userId"         TEXT         NOT NULL REFERENCES "User" (id) ON DELETE CASCADE,
    "delegateId"     TEXT         NOT NULL REFERENCES "User" (id) ON DELETE CASCADE,
    "startDate"      DATE         NOT NULL,
    "endDate"        DATE         NOT NULL,
    "entityTypes"    TEXT[]       NOT NULL CHECK (cardinality("entityTypes") > 0),
    reason           TEXT         NOT NULL,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdById"    TEXT,
    "endedAt"        TIMESTAMP(3),
    "endedById"      TEXT,
    CHECK ("delegateId" <> "userId"),
    CHECK ("endDate" >= "startDate" AND "endDate" - "startDate" < 90)
);
CREATE INDEX "ApprovalDelegation_userId_idx" ON "ApprovalDelegation" ("organizationId", "userId");
CREATE INDEX "ApprovalDelegation_delegateId_idx" ON "ApprovalDelegation" ("organizationId", "delegateId");

-- The person a delegate decided for; NULL when somebody decided in their own right.
ALTER TABLE "ApprovalDecision" ADD COLUMN "onBehalfOfId" TEXT;

ALTER TABLE "ApprovalStep" DROP CONSTRAINT "ApprovalStep_approverScope_check";
ALTER TABLE "ApprovalStep" ADD CONSTRAINT "ApprovalStep_approverScope_check"
    CHECK ("approverScope" IN ('permission', 'department_manager', 'line_manager', 'user', 'role'));

-- ORG-4: the sales teams of today, once. A member or leader without an employee record is left out.
INSERT INTO "HrTeam" (id, "organizationId", code, name, "departmentId", "leaderId", "crmTeamId", "isActive")
SELECT gen_random_uuid()::text, t."organizationId",
       'ST-' || lpad((row_number() OVER (PARTITION BY t."organizationId" ORDER BY t."createdAt", t.id))::text, 3, '0'),
       t.name, d.id, l.id, t.id, t."isActive"
  FROM "CrmTeam" t
  LEFT JOIN "HrDepartment" d ON d.id = t."departmentId" AND d."organizationId" = t."organizationId"
  LEFT JOIN "HrEmployee" l ON l."userId" = t."leaderId" AND l."organizationId" = t."organizationId"
                          AND l."deletedAt" IS NULL;

INSERT INTO "HrTeamMember" (id, "organizationId", "teamId", "employeeId")
SELECT gen_random_uuid()::text, h."organizationId", h.id, e.id
  FROM "HrTeam" h
  JOIN "CrmTeam" t ON t.id = h."crmTeamId"
  JOIN "HrEmployee" e ON e."organizationId" = t."organizationId" AND e."deletedAt" IS NULL
                     AND (e."userId" = t."leaderId" OR e."userId" = ANY (t."memberIds"));

-- Sales figures know a salesperson by their login. The invoice and customer forms stored the employee's own id, so such
-- a sale was missing from the person's figures. Somebody without a login keeps the employee id.
UPDATE "Document" d SET "salespersonId" = e."userId"
  FROM "HrEmployee" e
 WHERE e.id = d."salespersonId" AND e."organizationId" = d."organizationId" AND e."userId" IS NOT NULL;
UPDATE "Partner" p SET "salespersonId" = e."userId"
  FROM "HrEmployee" e
 WHERE e.id = p."salespersonId" AND e."organizationId" = p."organizationId" AND e."userId" IS NOT NULL;

-- Standard tenant policy (V214, as in V862), like every table with an organizationId column.
DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['HrTeam', 'HrTeamMember', 'HrAttendanceRule', 'ApprovalDelegation'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
