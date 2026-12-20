-- Performance and goals, PR 2 (ADR-S104, docs/spec/performance.md sections 4 to 6, 9, 13 and 16): settings, rating
-- bands, the KPI library, scorecards with their goals, every version of a target, typed-in figures and the calculated
-- figures per day. New tables and permissions only. A goal keeps the names of the branch, category, cost centre, project,
-- department or budget it is limited to, and no foreign key to them: a scorecard never stands in the way of another
-- module's records.

-- One row per company, written when the module is used for the first time (PerfSetup).
CREATE TABLE "PerfSettings" (
    "organizationId"         TEXT         NOT NULL PRIMARY KEY REFERENCES "Organization" (id) ON DELETE CASCADE,
    -- PER-2, ISO: 1 = Monday
    "firstWeekday"           SMALLINT     NOT NULL DEFAULT 1 CHECK ("firstWeekday" BETWEEN 1 AND 7),
    -- CAL-3: what one goal counts for at most in the overall result, in percent
    "achievementCap"         NUMERIC(6, 1) NOT NULL DEFAULT 120 CHECK ("achievementCap" BETWEEN 100 AND 1000),
    -- EVA-4: below this a goal needs an action or a note
    "actionBelow"            NUMERIC(6, 1) NOT NULL DEFAULT 80 CHECK ("actionBelow" BETWEEN 0 AND 100),
    -- OPS-4: days without a new typed-in figure, and days until a missing evaluation is reported again
    "entryReminderDays"      SMALLINT     NOT NULL DEFAULT 7 CHECK ("entryReminderDays" BETWEEN 1 AND 90),
    "evaluationReminderDays" SMALLINT     NOT NULL DEFAULT 7 CHECK ("evaluationReminderDays" BETWEEN 1 AND 90),
    -- TRD-5 and TRD-6
    "trendPeriods"           SMALLINT     NOT NULL DEFAULT 3 CHECK ("trendPeriods" BETWEEN 2 AND 12),
    "trendPoints"            NUMERIC(5, 1) NOT NULL DEFAULT 5 CHECK ("trendPoints" > 0),
    -- ORG-7: who answers for the company scorecard; never guessed
    "generalManagerId"       TEXT         REFERENCES "HrEmployee" (id) ON DELETE SET NULL,
    "createdAt"              TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"              TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"              TEXT
);

-- CAL-8: a band starts at its lower limit; the lowest one starts at 0.
CREATE TABLE "PerfRatingBand" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    name             TEXT          NOT NULL,
    "lowerLimit"     NUMERIC(6, 1) NOT NULL CHECK ("lowerLimit" >= 0),
    score            SMALLINT      NOT NULL CHECK (score BETWEEN 1 AND 5),
    UNIQUE ("organizationId", "lowerLimit"),
    UNIQUE ("organizationId", score)
);

-- KPI-1: what can be measured. "sourceKey" names the automatic figure of a module; NULL is typed in.
CREATE TABLE "PerfKpi" (
    id                TEXT          NOT NULL PRIMARY KEY,
    "organizationId"  TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    code              TEXT          NOT NULL,
    name              TEXT          NOT NULL,
    description       TEXT,
    area              TEXT          NOT NULL,
    "sourceKey"       TEXT,
    method            TEXT          NOT NULL CHECK (method IN ('sum', 'count', 'average', 'ratio', 'difference', 'closing')),
    unit              TEXT          NOT NULL CHECK (unit IN ('money', 'number', 'percent', 'days', 'times', 'other')),
    "unitLabel"       TEXT,
    "lowerIsBetter"   BOOLEAN       NOT NULL DEFAULT false,
    "minPeriod"       TEXT          NOT NULL DEFAULT 'week' CHECK ("minPeriod" IN ('week', 'month', 'quarter', 'year')),
    "defaultTarget"   NUMERIC(20, 6),
    "defaultWeight"   NUMERIC(5, 2) CHECK ("defaultWeight" > 0 AND "defaultWeight" <= 100),
    "ownerId"         TEXT          REFERENCES "HrEmployee" (id) ON DELETE SET NULL,
    "aheadLimit"      NUMERIC(6, 1) NOT NULL DEFAULT 110,
    "onTrackLimit"    NUMERIC(6, 1) NOT NULL DEFAULT 90,
    "atRiskLimit"     NUMERIC(6, 1) NOT NULL DEFAULT 70,
    "isActive"        BOOLEAN       NOT NULL DEFAULT true,
    "createdAt"       TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"       TEXT,
    "updatedAt"       TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"       TEXT,
    CHECK ("aheadLimit" > "onTrackLimit" AND "onTrackLimit" > "atRiskLimit" AND "atRiskLimit" > 0),
    CHECK (unit <> 'other' OR "unitLabel" IS NOT NULL)
);
CREATE UNIQUE INDEX "PerfKpi_code_key" ON "PerfKpi" ("organizationId", upper(code));
CREATE UNIQUE INDEX "PerfKpi_sourceKey_key" ON "PerfKpi" ("organizationId", "sourceKey") WHERE "sourceKey" IS NOT NULL;

-- The targets and results of one owner for one period.
CREATE TABLE "PerfScorecard" (
    id                  TEXT          NOT NULL PRIMARY KEY,
    "organizationId"    TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    level               TEXT          NOT NULL CHECK (level IN ('company', 'department', 'team', 'employee')),
    "departmentId"      TEXT          REFERENCES "HrDepartment" (id),
    "teamId"            TEXT          REFERENCES "HrTeam" (id),
    "employeeId"        TEXT          REFERENCES "HrEmployee" (id),
    "ownerId"           TEXT          NOT NULL GENERATED ALWAYS AS
                                      (COALESCE("departmentId", "teamId", "employeeId", 'company')) STORED,
    "periodType"        TEXT          NOT NULL CHECK ("periodType" IN ('week', 'month', 'quarter', 'year')),
    "startDate"         DATE          NOT NULL,
    "endDate"           DATE          NOT NULL,
    status              TEXT          NOT NULL DEFAULT 'draft' CHECK (status IN
                                      ('draft', 'submitted', 'active', 'review', 'evaluated', 'closed', 'cancelled')),
    -- ORG-7, read again whenever something is submitted
    "responsibleId"     TEXT          REFERENCES "HrEmployee" (id),
    -- KPI-13
    expectations        TEXT,
    -- LIF-9: every change of the scorecard raises it
    version             INTEGER       NOT NULL DEFAULT 1,
    -- the version of "PerfGoalTarget" in force; 0 before the first approval
    "targetVersion"     INTEGER       NOT NULL DEFAULT 0,
    -- the approval that is waiting, and the target version it asks for when it is about targets
    "requestId"         TEXT,
    "requestKind"       TEXT          CHECK ("requestKind" IN ('targets', 'target_change', 'evaluation')),
    "proposedVersion"   INTEGER,
    -- APR-4: who changed the targets since the last approval
    "editorIds"         TEXT[]        NOT NULL DEFAULT '{}',
    "submittedAt"       TIMESTAMP(3),
    "submittedById"     TEXT,
    "approvedAt"        TIMESTAMP(3),
    -- PER-7: the targets were approved after the last day
    "setAfterPeriod"    BOOLEAN       NOT NULL DEFAULT false,
    -- CAL-4, CAL-5, CAL-8: the last calculated result
    overall             NUMERIC(8, 1),
    basis               NUMERIC(5, 1),
    rating              TEXT,
    "ratingScore"       SMALLINT,
    "figuresTo"         DATE,
    "figuresAt"         TIMESTAMP(3),
    "cancelledAt"       TIMESTAMP(3),
    "cancelledById"     TEXT,
    "cancelReason"      TEXT,
    "createdAt"         TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"         TEXT,
    "updatedAt"         TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"         TEXT,
    CHECK ("endDate" > "startDate"),
    CHECK (("departmentId" IS NOT NULL) = (level = 'department') AND ("teamId" IS NOT NULL) = (level = 'team')
           AND ("employeeId" IS NOT NULL) = (level = 'employee')),
    CHECK (("requestId" IS NULL) = ("requestKind" IS NULL))
);
-- PER-5: one scorecard per owner, period type and start; cancelled ones do not count
CREATE UNIQUE INDEX "PerfScorecard_owner_period_key"
    ON "PerfScorecard" ("organizationId", level, "ownerId", "periodType", "startDate") WHERE status <> 'cancelled';
CREATE INDEX "PerfScorecard_period_idx" ON "PerfScorecard" ("organizationId", "periodType", "startDate");
CREATE INDEX "PerfScorecard_open_idx" ON "PerfScorecard" ("organizationId", status)
    WHERE status IN ('submitted', 'active', 'review', 'evaluated');
CREATE INDEX "PerfScorecard_teamId_idx" ON "PerfScorecard" ("teamId") WHERE "teamId" IS NOT NULL;
CREATE INDEX "PerfScorecard_employeeId_idx" ON "PerfScorecard" ("employeeId") WHERE "employeeId" IS NOT NULL;

-- One KPI on a scorecard, with a copy of its definition (KPI-7) and its last figure.
CREATE TABLE "PerfGoal" (
    id                TEXT          NOT NULL PRIMARY KEY,
    "organizationId"  TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "scorecardId"     TEXT          NOT NULL REFERENCES "PerfScorecard" (id) ON DELETE CASCADE,
    "kpiId"           TEXT          NOT NULL REFERENCES "PerfKpi" (id),
    -- active: part of the scorecard; proposed: in a target change that waits; removed or rejected: kept for the history
    state             TEXT          NOT NULL DEFAULT 'active' CHECK (state IN ('active', 'proposed', 'removed', 'rejected')),
    "sortOrder"       INTEGER       NOT NULL DEFAULT 0,
    name              TEXT          NOT NULL,
    "sourceKey"       TEXT,
    method            TEXT          NOT NULL,
    unit              TEXT          NOT NULL,
    "unitLabel"       TEXT,
    "lowerIsBetter"   BOOLEAN       NOT NULL,
    "aheadLimit"      NUMERIC(6, 1) NOT NULL,
    "onTrackLimit"    NUMERIC(6, 1) NOT NULL,
    "atRiskLimit"     NUMERIC(6, 1) NOT NULL,
    "kpiOwnerId"      TEXT          REFERENCES "HrEmployee" (id) ON DELETE SET NULL,
    -- KPI-8: the owner's own people, or the whole company with filters
    scope             TEXT          NOT NULL CHECK (scope IN ('people', 'company')),
    filters           JSONB         NOT NULL DEFAULT '{}',
    "filterNames"     JSONB         NOT NULL DEFAULT '{}',
    expectation       TEXT,
    target            NUMERIC(20, 6),
    weight            NUMERIC(5, 2) CHECK (weight > 0 AND weight <= 100),
    -- LIF-10: the goal of the level above this one was handed down from
    "parentGoalId"    TEXT          REFERENCES "PerfGoal" (id) ON DELETE SET NULL,
    part              NUMERIC(20, 6),
    whole             NUMERIC(20, 6),
    actual            NUMERIC(26, 10),
    achievement       NUMERIC(26, 10),
    progress          TEXT,
    detail            JSONB,
    "figuresTo"       DATE,
    "figuresAt"       TIMESTAMP(3),
    -- SRC-4: since when the source has not answered; the last figure stays
    "failedAt"        TIMESTAMP(3),
    "createdAt"       TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"       TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "PerfGoal_scorecardId_idx" ON "PerfGoal" ("scorecardId", "sortOrder");
CREATE INDEX "PerfGoal_kpiId_idx" ON "PerfGoal" ("kpiId");
CREATE INDEX "PerfGoal_parentGoalId_idx" ON "PerfGoal" ("parentGoalId") WHERE "parentGoalId" IS NOT NULL;
-- KPI-9: the same KPI twice only with different filters
CREATE UNIQUE INDEX "PerfGoal_kpi_key" ON "PerfGoal" ("scorecardId", "kpiId", scope, filters) WHERE state = 'active';

-- LIF-3: every version of the targets, with the reason and the approval it went through.
CREATE TABLE "PerfGoalTarget" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "scorecardId"    TEXT          NOT NULL REFERENCES "PerfScorecard" (id) ON DELETE CASCADE,
    "goalId"         TEXT          NOT NULL REFERENCES "PerfGoal" (id) ON DELETE CASCADE,
    version          INTEGER       NOT NULL,
    -- NULL: the goal is taken off in this version
    target           NUMERIC(20, 6),
    weight           NUMERIC(5, 2),
    state            TEXT          NOT NULL CHECK (state IN ('proposed', 'in_force', 'replaced', 'rejected', 'withdrawn')),
    reason           TEXT,
    "requestId"      TEXT,
    "proposedAt"     TIMESTAMP(3)  NOT NULL,
    "proposedById"   TEXT,
    "decidedAt"      TIMESTAMP(3),
    UNIQUE ("goalId", version)
);
CREATE INDEX "PerfGoalTarget_scorecardId_idx" ON "PerfGoalTarget" ("scorecardId", version);

-- KPI-5: what somebody typed in. For a closing balance the latest entry counts, otherwise they add up.
CREATE TABLE "PerfEntry" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "goalId"         TEXT          NOT NULL REFERENCES "PerfGoal" (id) ON DELETE CASCADE,
    date             DATE          NOT NULL,
    part             NUMERIC(20, 6) NOT NULL,
    whole            NUMERIC(20, 6),
    note             TEXT,
    "createdAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT,
    "updatedAt"      TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT
);
CREATE INDEX "PerfEntry_goalId_idx" ON "PerfEntry" ("goalId", date);

-- OPS-1: one calculated figure per goal and day, as its two raw parts.
CREATE TABLE "PerfGoalValue" (
    "goalId"         TEXT          NOT NULL REFERENCES "PerfGoal" (id) ON DELETE CASCADE,
    date             DATE          NOT NULL,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    part             NUMERIC(20, 6),
    whole            NUMERIC(20, 6),
    actual           NUMERIC(26, 10),
    achievement      NUMERIC(26, 10),
    "calculatedAt"   TIMESTAMP(3)  NOT NULL,
    PRIMARY KEY ("goalId", date)
);

-- TRD-1 and TRD-2: the figures shown beside a goal, with where they come from.
CREATE TABLE "PerfGoalComparison" (
    "goalId"         TEXT          NOT NULL REFERENCES "PerfGoal" (id) ON DELETE CASCADE,
    kind             TEXT          NOT NULL CHECK (kind IN ('previous', 'last_year', 'average')),
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    actual           NUMERIC(26, 10),
    origin           TEXT          CHECK (origin IN ('closed', 'calculated', 'mixed')),
    "calculatedAt"   TIMESTAMP(3)  NOT NULL,
    PRIMARY KEY ("goalId", kind)
);

-- Standard tenant policy (V214, as in V862), like every table with an organizationId column.
DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['PerfSettings', 'PerfRatingBand', 'PerfKpi', 'PerfScorecard', 'PerfGoal', 'PerfGoalTarget',
                             'PerfEntry', 'PerfGoalValue', 'PerfGoalComparison'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;

-- SEC-1. Administrators only at first (ADR-S104 §11): nobody else sees the module until a role is given access.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, split_part(k, ':', 1), split_part(k, ':', 2), CURRENT_TIMESTAMP
  FROM unnest(ARRAY['performance:self', 'performance:read', 'performance:manage', 'performance:manage_all',
                    'performance:approve', 'performance:configure']) AS k
ON CONFLICT (key) DO NOTHING;
UPDATE "Role"
   SET permissions = ARRAY(SELECT DISTINCT unnest(permissions || ARRAY['performance:self', 'performance:read',
           'performance:manage', 'performance:manage_all', 'performance:approve', 'performance:configure'])),
       "updatedAt" = CURRENT_TIMESTAMP
 WHERE "deletedAt" IS NULL AND name = 'Administrator';
