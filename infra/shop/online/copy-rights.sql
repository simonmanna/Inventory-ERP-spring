-- The login of the program on the copy. It reads everything and can change only what belongs to this server alone:
-- sign-ins and locks. So the program cannot change a copied row, whatever it tries, and the copying cannot collide.
SELECT 'CREATE ROLE erp_copy_app' WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'erp_copy_app') \gexec
ALTER ROLE erp_copy_app LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE PASSWORD :'pw';
ALTER ROLE erp_copy_app SET statement_timeout = '10min';
ALTER ROLE erp_copy_app SET idle_in_transaction_session_timeout = '5min';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO erp_copy_app;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO erp_copy_app;
GRANT SELECT ON ALL SEQUENCES IN SCHEMA public TO erp_copy_app;
GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO erp_copy_app;
GRANT INSERT, UPDATE, DELETE ON "RefreshToken", "LoginAttempt", "CredentialThrottle", shedlock TO erp_copy_app;
-- The second step of a sign-in keeps its question here for a few minutes, under a random key.
GRANT INSERT, DELETE ON "IdempotencyRecord" TO erp_copy_app;
-- Tables that hold live state only are not copied.
SELECT format('GRANT INSERT, UPDATE, DELETE ON public.%I TO erp_copy_app', relname) FROM pg_class
 WHERE relnamespace = 'public'::regnamespace AND relkind = 'r' AND relpersistence = 'u' \gexec
-- Some pages create their default rows when they are opened for the first time. On a copied table such a write is
-- accepted and ignored, so that the page opens. What people change is refused earlier, with a message (403). The
-- trigger and the right belong together: a table without the trigger gives no right. Copying does not fire it.
CREATE FUNCTION copy_ignores_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF session_user = 'erp_copy_app' THEN RETURN NULL; END IF;
  IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
  RETURN NEW;
END $$;
SELECT format('CREATE TRIGGER "0_copy" BEFORE INSERT OR UPDATE OR DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION copy_ignores_write();
GRANT INSERT, UPDATE, DELETE ON public.%I TO erp_copy_app', relname, relname) FROM pg_class
 WHERE relnamespace = 'public'::regnamespace AND relkind = 'r' AND relpersistence = 'p'
   AND relname NOT IN ('RefreshToken', 'LoginAttempt', 'CredentialThrottle', 'shedlock', 'IdempotencyRecord', 'flyway_schema_history') \gexec
SELECT format('GRANT USAGE ON SCHEMA %I TO erp_copy_app', nspname) FROM pg_namespace WHERE nspname = 'reporting' \gexec
SELECT format('GRANT SELECT ON ALL TABLES IN SCHEMA %I TO erp_copy_app', nspname) FROM pg_namespace WHERE nspname = 'reporting' \gexec
