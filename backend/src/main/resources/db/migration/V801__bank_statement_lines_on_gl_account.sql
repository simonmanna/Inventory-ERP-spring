-- Wave C (C2, accounting readiness 2026-12-03): POST /bank-reconciliation/import-file stored statement lines under the
-- BankAccount row id, while reconciliation, matching and the bank lock read them by the bank's GL account id, so
-- imported lines never showed on the reconciliation screen. The service now resolves the GL account; this moves the
-- lines already imported. A line that already exists under the GL account with the same duplicate key is a duplicate
-- import and stays where it is (still invisible), so nothing is counted twice.
UPDATE "BankStatementLine" l
   SET "bankAccountId" = b."accountId"
  FROM "BankAccount" b
 WHERE b.id = l."bankAccountId"
   AND b."organizationId" = l."organizationId"
   AND b."accountId" IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM "BankStatementLine" g
                    WHERE g."organizationId" = l."organizationId"
                      AND g."bankAccountId" = b."accountId"
                      AND g."dedupeKey" IS NOT DISTINCT FROM l."dedupeKey");
