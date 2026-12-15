# WAL archiving and point-in-time recovery (PostgreSQL 16)

Wave C, C6 (accounting readiness 2026-12-03, P1-7). The nightly `pg_dump` loses everything posted since the last
dump. With WAL archiving, the database can be recovered to any moment, for example the minute before a bad import.
The application does not configure this: it is a server setting. **Turning it on for live needs the owner's explicit
OK**, and it needs a PostgreSQL restart (about 10 s with the API stopped).

## 1. Turn it on (native install, Ubuntu 24.04 / PostgreSQL 16)

```bash
sudo install -d -o postgres -g postgres -m 700 /var/backups/pg-wal /var/backups/pg-base
sudo -u postgres psql -c "ALTER SYSTEM SET wal_level = 'replica'"
sudo -u postgres psql -c "ALTER SYSTEM SET archive_mode = 'on'"
sudo -u postgres psql -c "ALTER SYSTEM SET archive_command = 'test ! -f /var/backups/pg-wal/%f && cp %p /var/backups/pg-wal/%f'"
sudo -u postgres psql -c "ALTER SYSTEM SET archive_timeout = '300'"   # close a segment at least every 5 min
sudo systemctl stop inventory-erp-api        # or the API unit of the install
sudo systemctl restart postgresql@16-main
sudo systemctl start inventory-erp-api
```

Check: `SELECT archive_mode, last_archived_wal, failed_count FROM pg_settings, pg_stat_archiver WHERE name =
'archive_mode';` must show `on`, and a file name after `SELECT pg_switch_wal();`. **Backups → Incremental** in the app
now succeeds. It records each segment switch, and it warns when `failed_count` grows.

Copy `/var/backups/pg-wal` and `/var/backups/pg-base` off the box. Use the same destination as the nightly dump
(rsync or rclone to the offsite target). WAL kept only on the database disk does not protect against losing that
disk.

## 2. Base backups and retention

Recovery needs a base backup taken *before* the target time, plus every WAL segment from then on.

```bash
# weekly (cron, as postgres): a compressed base backup with its own WAL
pg_basebackup -D /var/backups/pg-base/$(date +%F) -Ft -z -X stream -c fast --checkpoint=fast
# keep the last 2 base backups; each one leaves a *.backup history file in the WAL archive.
# Delete the older base backups by hand, then drop the WAL from before the oldest one kept:
KEEP=$(ls /var/backups/pg-wal/*.backup | sort | tail -n 2 | head -n 1)
pg_archivecleanup /var/backups/pg-wal "$(basename "$KEEP")"
```

Size it: WAL volume is roughly the daily write volume. `SELECT pg_size_pretty(sum(size)) FROM pg_ls_waldir();` after
a busy day gives a first estimate.

## 3. Recover to a moment (always into a NEW data directory first)

1. Stop the API. Keep the current cluster untouched: it is the evidence if the recovery goes wrong.
2. Unpack the latest base backup taken before the target time into a new directory, e.g.
   `/var/lib/postgresql/16/pitr`. Then add `recovery.signal`, plus this in `postgresql.auto.conf`:
   ```
   restore_command = 'cp /var/backups/pg-wal/%f %p'
   recovery_target_time = '2026-12-03 14:59:00+03'
   recovery_target_action = 'pause'
   ```
3. Start a second instance on another port (`pg_ctl -D …/pitr -o '-p 5499' start`). Then check the data with
   `psql -p 5499`: the last journal entries, the open shifts, and `GET /reports/accounting/integrity/live` from an
   API pointed at it (the live scan; `GET /reports/accounting/integrity` only shows the last recorded run, which is as
   old as the copy).
4. If the moment is right, run `SELECT pg_wal_replay_resume();`. Then either switch the API to this instance (stop
   the old cluster, swap the data directories) or `pg_dump` the rows you need from it.
5. Start the API. The nightly integrity check and the close checklist confirm the ledger. Run **Check now** on the
   Ledger Integrity page.

## 4. Drill

Once a quarter, do step 3 on a copy, with a target 10 minutes before a known posting. Record the time to recover and
the last entry seen in `docs/audits/`. A drill that is not repeated does not prove recovery.

## 5. Restore of a nightly dump (no WAL)

`POST /backups/restore` (and `scripts/rollback.sh --restore-db`) restore with `--no-owner --no-privileges --no-acl`.
This is needed because the backup role is not the dump's owner and may not replay the owner's `ALTER DEFAULT
PRIVILEGES` (C6, `RestorePrivilegesIT`). A restored database gets the API role's grants from Flyway's afterMigrate
callback: start the API against it once, or run `./gradlew flywayMigrate` with the owner role.
