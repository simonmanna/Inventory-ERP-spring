-- SF-19: the audit trail is evidence. No application path updates or deletes an audit row; the trigger makes that a
-- database rule, with the same escape as the other evidence tables (an operator-run organization purge).
CREATE OR REPLACE FUNCTION guard_audit_log() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  RAISE EXCEPTION 'AuditLog % is append-only and cannot be %', OLD.id, lower(TG_OP)
    USING ERRCODE = 'integrity_constraint_violation';
END $$;

DROP TRIGGER IF EXISTS "AuditLog_append_only" ON "AuditLog";
CREATE TRIGGER "AuditLog_append_only" BEFORE UPDATE OR DELETE ON "AuditLog"
    FOR EACH ROW EXECUTE FUNCTION guard_audit_log();
