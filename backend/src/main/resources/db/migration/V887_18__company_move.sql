-- ADR-S120: a company that works on its own server now. Its rows stay here as they were on that day, but no program
-- connection can work for it any more, so two main servers for one company cannot exist.
-- The row is written by the operator (infra/shop/move/axen-move), never by the program.
CREATE TABLE "CompanyMove" (
    id TEXT PRIMARY KEY REFERENCES "Organization"(id),
    "movedAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Called for every connection the program takes, before row-level security gets its company: without that value no row
-- of a company can be written. The owner's rights, because the connection may still belong to another company.
CREATE FUNCTION company_here(org TEXT) RETURNS TEXT LANGUAGE plpgsql STABLE SECURITY DEFINER
    SET search_path = public, pg_temp AS $$
BEGIN
    IF org <> '' AND EXISTS (SELECT 1 FROM "CompanyMove" WHERE id = org) THEN
        RAISE EXCEPTION 'this company works on its own server' USING ERRCODE = 'AX001';
    END IF;
    RETURN org;
END $$;
