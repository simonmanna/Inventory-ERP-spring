-- Accounting Wave D (D6, readiness review 2026-12-14): two ledger rules the application already enforces in
-- PostingService are now also refused by the database, whatever writes the row (a raw statement, a seeder, a code path
-- that skips PostingService). Rows that exist are not checked: the nightly ledger checks report those.
--
-- 1. A journal line belongs to the organization of its entry and uses an account of that organization (drafts
--    included). The foreign keys only checked that the entry and the account exist.
-- 2. An entry that is not a draft cannot be written into closed books: on or before the organization's books lock
--    date, or inside a closed or locked fiscal period. Checked when the entry is inserted as posted and when a draft is
--    posted; a posted entry's date cannot change (journal_entry_immutable_after_post). Marking an entry reversed is not
--    checked: the reversal is its own entry, with its own date.
--
-- Rule 2 mirrors FiscalPeriodControl.assertOpen comparison for comparison, so it never refuses what the application
-- accepts: the posting instant is read as the organization's wall clock and compared with the stored bounds
-- ("startDate" <= t AND "endDate" >= t; books lock: t <= "booksLockDate"). It does not repeat the two rules that depend
-- on settings (a required fiscal period, the furthest posting date ahead).

-- The posting instant (stored as UTC) as the organization's wall clock, the way AccountingDay.toWallClock reads it:
-- UTC when the zone is unset; a stored fixed offset (+03:00, kept from before zones were validated) by arithmetic,
-- because Postgres reads a text offset as a POSIX zone with the sign inverted; an Area/Location name through the time
-- zone database. NULL when the database cannot tell which wall clock the application uses (a name without '/', which
-- Postgres may read as an abbreviation without daylight saving, or a name its time zone database does not know): the
-- caller then leaves the decision to the application. The inner block only reads, so it takes no transaction id.
CREATE OR REPLACE FUNCTION public.journal_wall_clock(at timestamp, tz text) RETURNS timestamp
    LANGUAGE plpgsql STABLE
    SET search_path = pg_catalog
    AS $$
DECLARE
  hours int;
  minutes int;
BEGIN
  IF tz IS NULL OR tz = '' OR tz IN ('UTC', 'GMT', 'Z') THEN RETURN at; END IF;
  IF tz ~ '^[+-][0-9]{2}:[0-9]{2}$' THEN
    hours := substr(tz, 2, 2)::int;
    minutes := substr(tz, 5, 2)::int;
    -- outside what java.time accepts (18:00 at most): the application falls back to UTC
    IF hours > 18 OR minutes > 59 OR (hours = 18 AND minutes > 0) THEN RETURN at; END IF;
    RETURN at + (CASE WHEN left(tz, 1) = '-' THEN -1 ELSE 1 END) * make_interval(hours => hours, mins => minutes);
  END IF;
  IF position('/' IN tz) = 0 THEN RETURN NULL; END IF;
  BEGIN
    RETURN (at AT TIME ZONE 'UTC') AT TIME ZONE tz;
  EXCEPTION WHEN invalid_parameter_value THEN
    RETURN NULL;
  END;
END $$;

-- SECURITY DEFINER (both guards): the entry, the account, the organization and its periods are read whatever the
-- caller's tenant; row-level security would hide another organization's account and let the line through.
CREATE OR REPLACE FUNCTION public.guard_journal_line_company() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public
    AS $$
DECLARE
  entry_org text;
  entry_number text;
  account_org text;
BEGIN
  SELECT e."organizationId", e."entryNumber" INTO entry_org, entry_number
    FROM public."JournalEntry" e WHERE e.id = NEW."journalEntryId";
  SELECT a."organizationId" INTO account_org FROM public."Account" a WHERE a.id = NEW."accountId";
  -- No entry or no account: the foreign key refuses the row.
  IF entry_org IS NULL OR account_org IS NULL THEN RETURN NEW; END IF;
  IF NEW."organizationId" IS DISTINCT FROM entry_org THEN
    RAISE EXCEPTION 'A line of journal entry % belongs to another organization than the entry', entry_number
        USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  IF account_org IS DISTINCT FROM entry_org THEN
    RAISE EXCEPTION 'A line of journal entry % uses an account of another organization', entry_number
        USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS journal_line_same_company ON public."JournalLine";
CREATE TRIGGER journal_line_same_company
    BEFORE INSERT OR UPDATE OF "journalEntryId", "accountId", "organizationId" ON public."JournalLine"
    FOR EACH ROW EXECUTE FUNCTION public.guard_journal_line_company();

-- evidence_purge_enabled(): the same supervised bypass as the other ledger guards (V513), off for the API role.
CREATE OR REPLACE FUNCTION public.guard_journal_entry_closed_books() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, public
    AS $$
DECLARE
  org_zone text;
  books_lock timestamp;
  wall timestamp;
  period_name text;
  period_status text;
BEGIN
  IF NEW.status::text = 'draft' THEN RETURN NEW; END IF;
  IF TG_OP = 'UPDATE' AND OLD.status::text <> 'draft' THEN RETURN NEW; END IF;
  IF public.evidence_purge_enabled() THEN RETURN NEW; END IF;
  SELECT o.timezone, o."booksLockDate" INTO org_zone, books_lock
    FROM public."Organization" o WHERE o.id = NEW."organizationId";
  wall := public.journal_wall_clock(NEW."postingDate", org_zone);
  IF wall IS NULL THEN RETURN NEW; END IF;
  IF books_lock IS NOT NULL AND wall <= books_lock THEN
    RAISE EXCEPTION 'Books are locked through %; journal entry % cannot be posted on %',
        books_lock::date, NEW."entryNumber", wall::date
        USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  -- A closed or locked period keeps its dates closed even when soft-deleted, like the application's check.
  SELECT p.name, p.status::text INTO period_name, period_status
    FROM public."FiscalPeriod" p
   WHERE p."organizationId" = NEW."organizationId" AND p."startDate" <= wall AND p."endDate" >= wall
     AND p.status::text IN ('closed', 'locked')
   ORDER BY CASE p.status::text WHEN 'locked' THEN 0 ELSE 1 END, p."startDate"
   LIMIT 1;
  IF period_status IS NOT NULL THEN
    RAISE EXCEPTION 'Fiscal period ''%'' is %; journal entry % cannot be posted on %',
        period_name, period_status, NEW."entryNumber", wall::date
        USING ERRCODE = 'integrity_constraint_violation';
  END IF;
  RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS journal_entry_closed_books ON public."JournalEntry";
CREATE TRIGGER journal_entry_closed_books
    BEFORE INSERT OR UPDATE OF status ON public."JournalEntry"
    FOR EACH ROW EXECUTE FUNCTION public.guard_journal_entry_closed_books();
