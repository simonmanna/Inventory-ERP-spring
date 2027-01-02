-- Part of `axen-move compare`: figures a person can check against the reports.
SELECT 'total journal lines: ' || count(*) || ', debit ' || coalesce(sum("baseDebit"), 0) || ', credit ' || coalesce(sum("baseCredit"), 0) FROM "JournalLine" WHERE "organizationId" = :ORG;
SELECT 'total account ' || a.code || ': ' || sum(l."baseDebit" - l."baseCredit") FROM "JournalLine" l JOIN "Account" a ON a.id = l."accountId" WHERE l."organizationId" = :ORG GROUP BY a.code ORDER BY a.code;
SELECT 'total stock: ' || coalesce(sum(quantity), 0) || ' pieces, value ' || coalesce(sum(round(quantity * "runningAverageCost", 6)), 0) FROM "StockItem" WHERE "organizationId" = :ORG;
SELECT 'total owed by customers: ' || coalesce("currencyId", '-') || ' ' || sum("amountResidual") FROM "Invoice" WHERE "organizationId" = :ORG GROUP BY "currencyId" ORDER BY "currencyId";
