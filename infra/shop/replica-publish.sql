-- Main server (the shop): what the online copy receives. Run as the database owner, needs wal_level = logical.
-- Every table with a primary key, except what belongs to one server only. Unlogged tables cannot be published.
-- Run it again after each database update: tables added by the update join the publication.
DO $$
DECLARE
  stays text[] := ARRAY['RefreshToken', 'LoginAttempt', 'CredentialThrottle', 'flyway_schema_history', 'shedlock'];
  list text;
  nokey text;
BEGIN
  SELECT string_agg(c.relname, ', ') INTO nokey FROM pg_class c
    WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relpersistence = 'p'
      AND c.relname <> ALL (stays) AND c.relreplident = 'd'
      AND NOT EXISTS (SELECT 1 FROM pg_index i WHERE i.indrelid = c.oid AND i.indisprimary);
  IF nokey IS NOT NULL THEN
    RAISE EXCEPTION 'tables without a primary key cannot be copied: %', nokey;
  END IF;
  SELECT string_agg(format('public.%I', c.relname), ', ') INTO list FROM pg_class c
    WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relpersistence = 'p'
      AND c.relname <> ALL (stays);
  IF EXISTS (SELECT 1 FROM pg_publication WHERE pubname = 'erp_copy') THEN
    EXECUTE 'ALTER PUBLICATION erp_copy SET TABLE ' || list;
  ELSE
    EXECUTE 'CREATE PUBLICATION erp_copy FOR TABLE ' || list;
  END IF;
END $$;
