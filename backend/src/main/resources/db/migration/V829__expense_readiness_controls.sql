-- EXP-R2 (expenses readiness audit 2026-12-03, owner decision D2): a petty-cash custodian's own count posts a
-- difference only up to the fund's count tolerance; above it the count waits for an approver other than the custodian.
ALTER TABLE "PettyCashFund" ADD COLUMN "countTolerance" NUMERIC(20, 6) NOT NULL DEFAULT 0
    CHECK ("countTolerance" >= 0);

ALTER TABLE "PettyCashCount" ADD COLUMN status TEXT NOT NULL DEFAULT 'posted'
    CHECK (status IN ('posted', 'pending', 'rejected'));
ALTER TABLE "PettyCashCount" ADD COLUMN "decidedById" TEXT;
ALTER TABLE "PettyCashCount" ADD COLUMN "decidedAt" TIMESTAMP(3);
ALTER TABLE "PettyCashCount" ADD COLUMN "decisionNotes" TEXT;

-- one count of a fund waits at a time
CREATE UNIQUE INDEX "PettyCashCount_one_pending" ON "PettyCashCount" ("fundId") WHERE status = 'pending';
