#!/bin/sh
# Runs once, when the database is created: the login that writes the log and the full copies to the second disk.
set -eu
psql -v ON_ERROR_STOP=1 -v pw="$LOG_PASSWORD" -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<'SQL'
CREATE ROLE axen_log LOGIN REPLICATION PASSWORD :'pw';
SQL
echo 'host replication axen_log all scram-sha-256' >> "$PGDATA/pg_hba.conf"
