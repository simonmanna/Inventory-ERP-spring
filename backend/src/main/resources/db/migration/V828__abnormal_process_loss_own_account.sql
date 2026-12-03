-- Account 5970 had two owners: process costing posted abnormal process loss to "5970 Abnormal Process Loss"
-- (ADR-S008), and absorption settlement posted unabsorbed fixed overhead to "5970 Unabsorbed Production Overhead"
-- (ADR-S034). Both find their account by mapping first and by code second, so whichever ran first took 5970 and the
-- other adopted it: two different IAS 2 costs on one line of the P&L (costing review 2026-11-17, item 16).
-- From now on abnormal process loss is 5971; 5970 stays unabsorbed overhead. For each organisation whose
-- abnormal_process_loss mapping points at an account coded 5970:
--   * the account carries only process loss (no unabsorbed_overhead mapping on it): it is recoded 5971, history and
--     all, so absorption creates its own 5970 later;
--   * both mappings share the account: a new 5971 "Abnormal Process Loss" takes the abnormal_process_loss mapping
--     from here on; the entries already posted stay on 5970 (posted lines are not moved).
-- An organisation whose 5971 is already another account is left as it is, with a notice: map abnormal_process_loss
-- by hand in the account mappings.
DO $$
DECLARE
    r record;
    taken text;
    new_id text;
BEGIN
    FOR r IN
        SELECT m."organizationId" AS org, a.id AS account_id, a."categoryId", a."normalBalance",
               EXISTS (SELECT 1 FROM "AccountMapping" u WHERE u."organizationId" = m."organizationId"
                        AND u.key = 'unabsorbed_overhead' AND u."accountId" = a.id AND u."deletedAt" IS NULL) AS shared
          FROM "AccountMapping" m
          JOIN "Account" a ON a.id = m."accountId"
         WHERE m.key = 'abnormal_process_loss' AND m."deletedAt" IS NULL AND a.code = '5970'
    LOOP
        SELECT id INTO taken FROM "Account" WHERE "organizationId" = r.org AND code = '5971';
        IF taken IS NOT NULL THEN
            RAISE NOTICE 'V828: organisation % already has an account 5971; abnormal_process_loss left on 5970', r.org;
            CONTINUE;
        END IF;
        IF NOT r.shared THEN
            UPDATE "Account" SET code = '5971', "updatedAt" = now() WHERE id = r.account_id;
        ELSE
            new_id := gen_random_uuid()::text;
            INSERT INTO "Account" (id, "organizationId", code, name, "categoryId", "normalBalance", "isSystem",
                                   "isProtected", "isActive", "isPostable", "updatedAt")
            VALUES (new_id, r.org, '5971', 'Abnormal Process Loss', r."categoryId", r."normalBalance", true, true, true,
                    true, now());
            UPDATE "AccountMapping" SET "accountId" = new_id, "updatedAt" = now()
             WHERE "organizationId" = r.org AND key = 'abnormal_process_loss';
        END IF;
    END LOOP;
END $$;
