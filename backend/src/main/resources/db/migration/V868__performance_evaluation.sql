-- Performance and goals, PR 4 (ADR-S104, docs/spec/performance.md sections 9, 11, 14 and 15): evaluations with their
-- fixed results, reasons, corrective actions, targets that are handed down or copied from a sales target or a budget, and
-- the goal score of an HR appraisal from closed scorecards. New tables, and new columns that are empty or off.

-- EVA-3: why a target was missed. The default list is written by PerfSetup.
CREATE TABLE "PerfReason" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    name             TEXT         NOT NULL,
    "sortOrder"      INTEGER      NOT NULL DEFAULT 0,
    "isActive"       BOOLEAN      NOT NULL DEFAULT true,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX "PerfReason_name_key" ON "PerfReason" ("organizationId", lower(name));

-- One evaluation of a scorecard; reopening a closed scorecard starts the next revision and keeps this one (LIF-6).
CREATE TABLE "PerfEvaluation" (
    id                 TEXT         NOT NULL PRIMARY KEY,
    "organizationId"   TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "scorecardId"      TEXT         NOT NULL REFERENCES "PerfScorecard" (id) ON DELETE CASCADE,
    revision           INTEGER      NOT NULL,
    -- open: being written; submitted: waits for the approver; approved: final; reopened: replaced by the next revision
    state              TEXT         NOT NULL DEFAULT 'open' CHECK (state IN ('open', 'submitted', 'approved', 'reopened')),
    summary            TEXT,
    -- EVA-6: what the responsible person says about it
    "ownerComment"     TEXT,
    "ownerCommentAt"   TIMESTAMP(3),
    "ownerCommentById" TEXT,
    -- APR-4: who wrote it, none of them decides
    "editorIds"        TEXT[]       NOT NULL DEFAULT '{}',
    -- LIF-4: fixed when it is submitted
    overall            NUMERIC(8, 1),
    basis              NUMERIC(5, 1),
    rating             TEXT,
    "ratingScore"      SMALLINT,
    "figuresTo"        DATE,
    "figuresAt"        TIMESTAMP(3),
    "requestId"        TEXT,
    "submittedAt"      TIMESTAMP(3),
    "submittedById"    TEXT,
    "approvedAt"       TIMESTAMP(3),
    "approvedById"     TEXT,
    "reopenedAt"       TIMESTAMP(3),
    "reopenedById"     TEXT,
    "reopenReason"     TEXT,
    -- LIF-5: when the sources were last asked what they say now
    "checkedAt"        TIMESTAMP(3),
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"        TEXT,
    UNIQUE ("scorecardId", revision)
);
CREATE UNIQUE INDEX "PerfEvaluation_current_key" ON "PerfEvaluation" ("scorecardId") WHERE state <> 'reopened';
CREATE INDEX "PerfEvaluation_approved_idx" ON "PerfEvaluation" ("organizationId", "approvedAt") WHERE state = 'approved';

-- One goal of an evaluation: what the manager says about it, and the figures that were fixed.
CREATE TABLE "PerfGoalResult" (
    "evaluationId"   TEXT           NOT NULL REFERENCES "PerfEvaluation" (id) ON DELETE CASCADE,
    "goalId"         TEXT           NOT NULL REFERENCES "PerfGoal" (id) ON DELETE CASCADE,
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "reasonId"       TEXT           REFERENCES "PerfReason" (id),
    explanation      TEXT,
    -- EVA-4: why a goal far below its target needs no action
    "noActionNote"   TEXT,
    target           NUMERIC(20, 6),
    weight           NUMERIC(5, 2),
    part             NUMERIC(20, 6),
    whole            NUMERIC(20, 6),
    actual           NUMERIC(26, 10),
    achievement      NUMERIC(26, 10),
    detail           JSONB,
    -- whose results were counted, [{id, name}]; NULL when the whole company was measured
    members          JSONB,
    -- KPI-5: the names of those who typed the figures in
    "typedBy"        TEXT[],
    -- LIF-5: the same question asked again after closing
    "nowPart"        NUMERIC(20, 6),
    "nowWhole"       NUMERIC(20, 6),
    "nowActual"      NUMERIC(26, 10),
    "nowAt"          TIMESTAMP(3),
    PRIMARY KEY ("evaluationId", "goalId")
);
CREATE INDEX "PerfGoalResult_goalId_idx" ON "PerfGoalResult" ("goalId");
CREATE INDEX "PerfGoalResult_reasonId_idx" ON "PerfGoalResult" ("reasonId") WHERE "reasonId" IS NOT NULL;

-- EVA-5. An action outlives the evaluation and is shown on the owner's next scorecards until it is finished.
CREATE TABLE "PerfAction" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "scorecardId"    TEXT         NOT NULL REFERENCES "PerfScorecard" (id) ON DELETE CASCADE,
    "goalId"         TEXT         NOT NULL REFERENCES "PerfGoal" (id) ON DELETE CASCADE,
    title            TEXT         NOT NULL,
    "ownerId"        TEXT         NOT NULL REFERENCES "HrEmployee" (id),
    "dueDate"        DATE         NOT NULL,
    status           TEXT         NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'done', 'cancelled')),
    -- what came out of it, or why it was cancelled
    note             TEXT,
    "finishedAt"     TIMESTAMP(3),
    "finishedById"   TEXT,
    -- OPS-4: the due date a reminder was sent for; another date starts again
    "dueToldFor"     DATE,
    "overdueToldFor" DATE,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedBy"      TEXT,
    CHECK (status = 'open' OR note IS NOT NULL)
);
CREATE INDEX "PerfAction_scorecardId_idx" ON "PerfAction" ("scorecardId");
CREATE INDEX "PerfAction_goalId_idx" ON "PerfAction" ("goalId");
CREATE INDEX "PerfAction_ownerId_idx" ON "PerfAction" ("ownerId", "dueDate");
CREATE INDEX "PerfAction_open_idx" ON "PerfAction" ("organizationId", "dueDate") WHERE status = 'open';

ALTER TABLE "PerfGoal"
    -- LIF-10: a typed-in goal whose figure is the sum of the goals handed down from it
    ADD COLUMN "rollUp" BOOLEAN NOT NULL DEFAULT false,
    -- LIF-11: {kind, id, name, amount} of the sales target or budget the target was copied from
    ADD COLUMN "targetSource" JSONB,
    -- OPS-4: the last day somebody was reminded to type in a figure
    ADD COLUMN "entryRemindedOn" DATE;

ALTER TABLE "PerfGoalTarget" ADD COLUMN "targetSource" JSONB;

-- KPI-5: the file beside a typed-in figure, in the file store of the company.
ALTER TABLE "PerfEntry" ADD COLUMN "fileId" TEXT REFERENCES "File" (id);

ALTER TABLE "PerfScorecard"
    -- LIF-8: the last working day of somebody who left during the period; figures stop there
    ADD COLUMN "lastDay" DATE,
    -- since when its evaluation can be written; a missing one is reported once per review (OPS-4)
    ADD COLUMN "reviewAt" TIMESTAMP(3),
    ADD COLUMN "lateToldAt" TIMESTAMP(3);

-- HRA-1: existing cycles stay on the manager.
ALTER TABLE "HrReviewCycle"
    ADD COLUMN "goalScoreSource" TEXT NOT NULL DEFAULT 'manager' CHECK ("goalScoreSource" IN ('manager', 'performance')),
    ADD COLUMN "goalPeriodType"  TEXT CHECK ("goalPeriodType" IN ('week', 'month', 'quarter', 'year')),
    ADD CHECK ("goalScoreSource" = 'manager' OR "goalPeriodType" IS NOT NULL);

-- HRA-5: what the goal score was made of when the appraisal was submitted.
ALTER TABLE "HrAppraisal" ADD COLUMN performance JSONB;

-- Standard tenant policy (V214, as in V866), like every table with an organizationId column.
DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['PerfReason', 'PerfEvaluation', 'PerfGoalResult', 'PerfAction'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
