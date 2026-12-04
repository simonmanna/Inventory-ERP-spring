-- EXP-R3 (expenses readiness audit 2026-12-03): one live expense per recurring template and run date. The template
-- row lock already serialises the daily job and a manual run; this is the backstop.
CREATE UNIQUE INDEX "Expense_recurrence_occurrence" ON "Expense" ("recurrenceId", "expenseDate")
    WHERE "recurrenceId" IS NOT NULL AND "deletedAt" IS NULL AND status NOT IN ('VOID', 'CANCELLED', 'REJECTED');
