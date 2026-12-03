-- SF-02 (sales flow audit 2026-12-01): POS invoices ("Invoice") and sales invoices ("Document") printed the same
-- INV-YYYY-NNNNNN format from two counters, so one number could be issued twice. From now on both take their number
-- from the gap-free counter "invoice:<year>". Start every organization's counter after the highest INV number already
-- issued in either table, so no future number repeats an existing one. Existing duplicates are left as issued (a legal
-- number is never rewritten); they are listed by the sales integrity check.
INSERT INTO "GaplessCounter" ("organizationId", key, last)
SELECT org, 'invoice:' || yr, max(n)
  FROM (SELECT "organizationId" AS org, substring("documentNumber" FROM 5 FOR 4) AS yr,
               substring("documentNumber" FROM 10)::bigint AS n
          FROM "Document"
         WHERE "documentNumber" ~ '^INV-[0-9]{4}-[0-9]+$'
        UNION ALL
        SELECT "organizationId", substring("invoiceNumber" FROM 5 FOR 4), substring("invoiceNumber" FROM 10)::bigint
          FROM "Invoice"
         WHERE "invoiceNumber" ~ '^INV-[0-9]{4}-[0-9]+$') x
 GROUP BY org, yr
ON CONFLICT ("organizationId", key) DO UPDATE
   SET last = GREATEST("GaplessCounter".last, EXCLUDED.last), "updatedAt" = CURRENT_TIMESTAMP;
