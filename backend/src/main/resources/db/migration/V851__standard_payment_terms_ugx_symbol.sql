-- Owner request 2026-12-13.
--
-- 1. Currency: UGX is shown as "UGX", not the locale symbol "USh".
-- 2. Payment terms: one standard list (PaymentTermService.DEFAULT_TERMS), no duplicates. In every organisation:
--    a. a term that differs from a standard name only in case or spacing ("30 days", "7 Days ") takes the standard
--       name, and "Cash before delivery" / "Cash on delivery" take "Cash Before Delivery (CBD)" / "Cash on Delivery
--       (COD)" and the standard place in the list — only when its calculation is the standard one (method + days),
--       so no due date moves;
--    b. live terms with the same name (case and spacing ignored) AND the same calculation (method, days, discount)
--       are merged: every document, customer and supplier pointing at a duplicate points at the kept term (a
--       standard code first, else the oldest), and the duplicate is archived (soft-deleted). Same name with a
--       different calculation is left alone: merging it would move due dates;
--    c. organisations that already have terms get the four new standard ones (CBD, COD, 60 Days, 90 Days) unless
--       they hold one by that name or, for 60 / 90 days, a plain net-days term with the same days. Organisations
--       without terms get the whole list on first use (PaymentTermService.ensureDefaults).
--    Immediate Payment and Cash Before Delivery stay separate terms (different conditions, same due date).

UPDATE "Currency" SET symbol = 'UGX' WHERE code = 'UGX' AND symbol = 'USh';

CREATE TEMP TABLE pt_v851_std (code TEXT PRIMARY KEY, name TEXT NOT NULL, method TEXT NOT NULL, days INT NOT NULL,
    sort INT NOT NULL, is_new BOOLEAN NOT NULL);
INSERT INTO pt_v851_std VALUES
    ('immediate', 'Immediate Payment', 'immediate', 0, 10, FALSE),
    ('cbd', 'Cash Before Delivery (CBD)', 'immediate', 0, 12, TRUE),
    ('cod', 'Cash on Delivery (COD)', 'immediate', 0, 14, TRUE),
    ('net-7', '7 Days', 'net_days', 7, 20, FALSE),
    ('net-15', '15 Days', 'net_days', 15, 30, FALSE),
    ('net-30', '30 Days', 'net_days', 30, 40, FALSE),
    ('net-45', '45 Days', 'net_days', 45, 50, FALSE),
    ('net-60', '60 Days', 'net_days', 60, 52, TRUE),
    ('net-90', '90 Days', 'net_days', 90, 54, TRUE),
    ('eom', 'End of Following Month', 'end_of_following_month', 0, 60, FALSE),
    ('eom-10', '10 Days After End of Next Month', 'end_of_following_month', 10, 70, FALSE);

-- other spellings of a standard name
CREATE TEMP TABLE pt_v851_alias (norm TEXT PRIMARY KEY, code TEXT NOT NULL);
INSERT INTO pt_v851_alias VALUES
    ('cash before delivery', 'cbd'),
    ('cash before delivery (cbd)', 'cbd'),
    ('cash on delivery', 'cod'),
    ('cash on delivery (cod)', 'cod');
INSERT INTO pt_v851_alias SELECT lower(name), code FROM pt_v851_std ON CONFLICT DO NOTHING;

-- a. standard names
UPDATE "PaymentTerm" t
SET name = s.name, "sortOrder" = s.sort, "updatedAt" = now()
FROM pt_v851_alias a JOIN pt_v851_std s ON s.code = a.code
WHERE t."deletedAt" IS NULL
  AND lower(regexp_replace(btrim(t.name), '\s+', ' ', 'g')) = a.norm
  AND ((t.method::TEXT = s.method AND t."netDays" = s.days)
       -- "0 days" falls due on the invoice day, like "immediate"
       OR (s.method = 'immediate' AND t.method = 'net_days' AND t."netDays" = 0))
  AND t.name <> s.name;

-- b. merge duplicates
CREATE TEMP TABLE pt_v851_merge AS
WITH live AS (
    SELECT id, "organizationId" AS org, code, method, "netDays", "discountDays", "discountPercent", "createdAt",
           lower(regexp_replace(btrim(name), '\s+', ' ', 'g')) AS norm
    FROM "PaymentTerm"
    WHERE "deletedAt" IS NULL
), ranked AS (
    SELECT l.id, first_value(l.id) OVER (
               PARTITION BY l.org, l.norm, l.method, l."netDays", l."discountDays", l."discountPercent"
               ORDER BY (l.code IN (SELECT code FROM pt_v851_std)) DESC, l."createdAt", l.id) AS keeper
    FROM live l
)
SELECT id AS dup, keeper FROM ranked WHERE id <> keeper;

DO $$
DECLARE
    r RECORD;
BEGIN
    FOR r IN
        SELECT c.table_name
        FROM information_schema.columns c
        JOIN information_schema.tables tb ON tb.table_schema = c.table_schema AND tb.table_name = c.table_name
        WHERE c.table_schema = 'public' AND c.column_name = 'paymentTermId' AND tb.table_type = 'BASE TABLE'
    LOOP
        EXECUTE format('UPDATE public.%I x SET "paymentTermId" = m.keeper FROM pt_v851_merge m'
                       ' WHERE x."paymentTermId" = m.dup', r.table_name);
    END LOOP;
END $$;

UPDATE "PaymentTerm" SET "deletedAt" = now(), "updatedAt" = now()
WHERE id IN (SELECT dup FROM pt_v851_merge);

-- c. the new standard terms
INSERT INTO "PaymentTerm" (id, "organizationId", code, name, method, "netDays", "sortOrder", "isActive", "updatedAt")
SELECT gen_random_uuid()::TEXT, o.org, s.code, s.name, CAST(s.method AS "PaymentTermMethod"), s.days, s.sort, TRUE, now()
FROM (SELECT DISTINCT "organizationId" AS org FROM "PaymentTerm" WHERE "deletedAt" IS NULL) o
CROSS JOIN pt_v851_std s
WHERE s.is_new
  AND NOT EXISTS (
      SELECT 1 FROM "PaymentTerm" t
      WHERE t."organizationId" = o.org AND t."deletedAt" IS NULL
        AND lower(regexp_replace(btrim(t.name), '\s+', ' ', 'g')) IN (SELECT a.norm FROM pt_v851_alias a WHERE a.code = s.code))
  AND NOT (s.method = 'net_days' AND EXISTS (
      SELECT 1 FROM "PaymentTerm" t
      WHERE t."organizationId" = o.org AND t."deletedAt" IS NULL AND t.method = 'net_days'
        AND t."netDays" = s.days AND t."discountPercent" IS NULL))
ON CONFLICT ("organizationId", code) DO NOTHING;

DROP TABLE pt_v851_merge;
DROP TABLE pt_v851_alias;
DROP TABLE pt_v851_std;
