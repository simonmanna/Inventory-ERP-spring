-- Part of `axen-move take`, and `back`, before the commit. Counters of the whole server go on above the highest row; then every
-- reference must find its row (they are not checked while the rows are loaded).
DO $$
DECLARE r record; hangs boolean; n bigint := 0;
BEGIN
  FOR r IN SELECT c.relname, a.attname, pg_get_serial_sequence(format('public.%I', c.relname), a.attname) AS seq
      FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
     WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND a.attnum > 0 AND NOT a.attisdropped
       AND (a.attidentity <> '' OR a.atthasdef) LOOP
    CONTINUE WHEN r.seq IS NULL;
    -- never lower: on the shared server the other companies go on with the same counter
    EXECUTE format('SELECT setval(%L, greatest(coalesce((SELECT max(%I) FROM public.%I), 0) + 1, (SELECT last_value + is_called::int FROM %s)), false)',
      r.seq, r.attname, r.relname, r.seq);
  END LOOP;
  FOR r IN SELECT c.conname, c.conrelid::regclass AS child, c.confrelid::regclass AS parent,
      (SELECT string_agg(format('p.%I = c.%I', pa.attname, ca.attname), ' AND ') FROM unnest(c.conkey, c.confkey) k(a, b)
         JOIN pg_attribute ca ON ca.attrelid = c.conrelid AND ca.attnum = k.a JOIN pg_attribute pa ON pa.attrelid = c.confrelid AND pa.attnum = k.b) AS j,
      (SELECT string_agg(format('c.%I IS NOT NULL', ca.attname), ' AND ') FROM unnest(c.conkey) k(a)
         JOIN pg_attribute ca ON ca.attrelid = c.conrelid AND ca.attnum = k.a) AS nn
      FROM pg_constraint c WHERE c.contype = 'f' AND c.connamespace = 'public'::regnamespace LOOP
    EXECUTE format('SELECT EXISTS (SELECT 1 FROM %s c WHERE %s AND NOT EXISTS (SELECT 1 FROM %s p WHERE %s))', r.child, r.nn, r.parent, r.j) INTO hangs;
    IF hangs THEN RAISE EXCEPTION 'reference % of % finds no row: nothing was written', r.conname, r.child; END IF;
    n := n + 1;
  END LOOP;
  RAISE NOTICE '% references checked', n;
END $$;
