#!/usr/bin/env bash
# The online copy of a shop's own server (PostgreSQL logical replication). Both databases are reached through the
# commands in MAIN and COPY, for example MAIN="psql service=shop" COPY="psql service=copy".
#
#   copy.sh compare            every copied table: same number of rows and same contents? Exit 1 when not.
#   copy.sh update <command>   a program update. <command> brings both databases to the new version (Flyway) while the
#                              programs on both sides are stopped. Needs the connection.
#   copy.sh repair             fetches every differing table again, also after an update that was interrupted.
#   copy.sh numbers            takes the document counters over to the copy. Only when the copy becomes the main server.
set -euo pipefail
: "${MAIN:?command for the main database}" "${COPY:?command for the copy}"
here=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
main() { $MAIN -XAtq -v ON_ERROR_STOP=1 "$@"; }
copy() { $COPY -XAtq -v ON_ERROR_STOP=1 "$@"; }

# Waits until the copy has everything the main server had when this was called.
drain() {
  local until_lsn r; until_lsn=$(main -c 'SELECT pg_current_wal_lsn()')
  for _ in $(seq "${DRAIN_SECONDS:-600}"); do
    r=$(main -c "SELECT coalesce(max(replay_lsn) >= '$until_lsn', false) FROM pg_stat_replication WHERE application_name = 'erp_copy'")
    [ "$r" = t ] && return 0; sleep 1
  done
  echo "the copy has not caught up" >&2; return 1
}

# Names of the tables that differ. Columns by name: their order may differ after updates.
different() {
  main -c "SELECT format('SELECT %L || ''|'' || count(*) || ''|'' || coalesce(sum(hashtextextended(row(%s)::text, 0)), 0) FROM public.%I;',
      p.tablename, (SELECT string_agg(quote_ident(a.attname), ',' ORDER BY a.attname) FROM pg_attribute a
        WHERE a.attrelid = format('public.%I', p.tablename)::regclass AND a.attnum > 0 AND NOT a.attisdropped), p.tablename)
    FROM pg_publication_tables p WHERE p.pubname = 'erp_copy' ORDER BY p.tablename" > "$tmp/q.sql"
  { echo "SET timezone = 'UTC';"; cat "$tmp/q.sql"; } > "$tmp/q2.sql"
  main < "$tmp/q2.sql" > "$tmp/main" & local p=$!
  copy < "$tmp/q2.sql" > "$tmp/copy"; wait "$p"
  { diff "$tmp/main" "$tmp/copy" || true; } | sed -n 's/^[<>] \([^|]*\)|.*/\1/p' | sort -u
}

case "${1:-}" in
  compare)
    drain; d=$(different); echo "$(wc -l < "$tmp/main") tables compared"
    [ -z "$d" ] && { echo "all the same"; exit 0; }; echo "different: $d"; exit 1 ;;
  update)
    shift; drain; d=$(different); [ -z "$d" ] || { echo "the copy differs before the update: $d" >&2; exit 1; }
    copy -c 'ALTER SUBSCRIPTION erp_copy DISABLE'
    "$@"
    main < "$here/program/replica-publish.sql"
    # Both sides did the same update from the same rows: what it changed on the main server is not sent again. A row
    # inserted by the update would otherwise exist twice, and the copy would stop.
    for _ in $(seq 30); do [ "$(main -c "SELECT active FROM pg_replication_slots WHERE slot_name = 'erp_copy'")" = f ] && break; sleep 1; done
    main -c "SELECT pg_replication_slot_advance('erp_copy', pg_current_wal_lsn())" > /dev/null
    exec "$0" repair ;;
  repair)
    # The differing tables are emptied and fetched again. The programs on the main server must be stopped.
    copy -c 'ALTER SUBSCRIPTION erp_copy DISABLE'
    d=$(different)
    for t in $d; do main -c "ALTER PUBLICATION erp_copy DROP TABLE public.\"$t\""; done
    copy -c 'ALTER SUBSCRIPTION erp_copy ENABLE' -c 'ALTER SUBSCRIPTION erp_copy REFRESH PUBLICATION WITH (copy_data = false)'
    for t in $d; do copy -c 'SET session_replication_role = replica' -c "DELETE FROM public.\"$t\""; done
    main < "$here/program/replica-publish.sql"
    copy -c 'ALTER SUBSCRIPTION erp_copy REFRESH PUBLICATION'
    for _ in $(seq "${DRAIN_SECONDS:-600}"); do
      [ "$(copy -c "SELECT count(*) FROM pg_subscription_rel WHERE srsubstate <> 'r'")" = 0 ] && break; sleep 1
    done
    echo "fetched again:" ${d:-nothing}; exec "$0" compare ;;
  numbers)
    { echo 'SET client_min_messages = warning;'; main -c "SELECT format('CREATE SEQUENCE IF NOT EXISTS public.%I; SELECT setval(%L, %s, %L);', sequencename,
        format('public.%I', sequencename), coalesce(last_value, start_value), last_value IS NOT NULL)
      FROM pg_sequences WHERE schemaname = 'public'"; } | copy > /dev/null
    echo "counters taken over: $(copy -c "SELECT count(*) FROM pg_sequences WHERE schemaname = 'public'")" ;;
  *) sed -n '2,11p' "$0"; exit 2 ;;
esac
