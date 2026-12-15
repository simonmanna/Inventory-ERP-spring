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

Check: `SELECT setting AS archive_mode, last_archived_wal, failed_count FROM pg_settings, pg_stat_archiver WHERE name
= 'archive_mode';` must show `on`, and a file name after `SELECT pg_switch_wal();`. **Backups → Incremental** in the
app now succeeds. It records each segment switch, and it warns when `failed_count` grows.

Copy `/var/backups/pg-wal` and `/var/backups/pg-base` off the box. Use the same destination as the nightly dump
(rsync or rclone to the offsite target). WAL kept only on the database disk does not protect against losing that
disk.

## 2. Base backups and retention

Recovery needs a base backup taken *before* the target time, plus every WAL segment from then on.

```bash
# weekly (cron, as postgres): a compressed base backup with its own WAL
pg_basebackup -D /var/backups/pg-base/$(date +%F) -Ft -z -X stream -c fast
# keep the last 2 base backups; each one leaves a *.backup history file in the WAL archive.
# Delete the older base backups by hand, then drop the WAL from before the oldest one kept:
KEEP=$(ls /var/backups/pg-wal/*.backup | sort | tail -n 2 | head -n 1)
pg_archivecleanup /var/backups/pg-wal "$(basename "$KEEP")"
```

Size it: WAL volume is roughly the daily write volume. `SELECT pg_size_pretty(sum(size)) FROM pg_ls_waldir();` after
a busy day gives a first estimate.

## 3. Recover to a moment (always into a NEW data directory first)

1. Stop the API. Keep the current cluster untouched: it is the evidence if the recovery goes wrong. If it still
   runs, run `SELECT pg_switch_wal();` first, so that the last segment reaches the archive. A segment is archived
   only when it is full or `archive_timeout` has passed, so without this the last minutes are not in the archive.
   If the cluster is down, copy the files of its `pg_wal` directory into the new directory's `pg_wal` in step 2.
2. Unpack the latest base backup taken before the target time into a new, empty directory owned by `postgres`
   with mode 700, e.g. `/var/lib/postgresql/16/pitr`:
   ```bash
   tar -xzf /var/backups/pg-base/<date>/base.tar.gz   -C /var/lib/postgresql/16/pitr
   tar -xzf /var/backups/pg-base/<date>/pg_wal.tar.gz -C /var/lib/postgresql/16/pitr/pg_wal
   touch /var/lib/postgresql/16/pitr/recovery.signal
   ```
   Then add this at the end of its `postgresql.auto.conf`:
   ```
   restore_command = 'cp /var/backups/pg-wal/%f %p'
   recovery_target_time = '2026-12-03 14:59:00+03'
   recovery_target_action = 'pause'
   recovery_target_timeline = 'current'
   archive_mode = 'off'
   ```
   The last two lines matter (drill of 2026-12-15, `docs/audits/2026-12-15-acct-wave-d-pitr-drill.md`):
   - `archive_mode = 'off'`: the base backup carries the live archive settings. A copy that is resumed (step 4)
     starts a new timeline and, without this line, writes that timeline into the live WAL archive.
   - `recovery_target_timeline = 'current'`: stay on the timeline of the base backup. The default (`latest`)
     follows any newer timeline found in the archive. After an earlier drill or recovery left one there, a recovery
     to a later moment does not start: `FATAL: recovery ended before configured recovery target was reached`.
3. Start a second instance on another port (`pg_ctl -D …/pitr -o '-p 5499' start`). It replays up to the target and
   pauses (`SELECT pg_get_wal_replay_pause_state();` shows `paused`; the log names the first transaction it left
   out). Then check the data with `psql -p 5499`: the last journal entries and the open shifts. It is read-only
   while paused.
4. If the moment is right, run `SELECT pg_wal_replay_resume();`. The copy now accepts writes, on a new timeline.
   Point an API at it and call `GET /reports/accounting/integrity/live` (the live scan; `GET
   /reports/accounting/integrity` only shows the last recorded run, which is as old as the copy). Then either
   `pg_dump` the rows you need from it, or switch the API to this instance (stop the old cluster, swap the data
   directories).
5. Only when the copy becomes the live database: set `archive_mode = 'on'` again, restart it, and take a new base
   backup at once (section 2). Later recoveries start from that base backup.
6. Start the API. The nightly integrity check and the close checklist confirm the ledger. Run **Check now** on the
   Ledger Integrity page.

If the recovery does not start with "recovery ended before configured recovery target was reached": the target is
later than the last archived segment (step 1), or the recovery followed another timeline (the
`recovery_target_timeline` line is missing).

## 4. Drill

Once a quarter, do steps 2 to 4 of section 3 on a copy, with a target 10 minutes before a known posting. Record the
time to recover and the last entry seen in `docs/audits/`. A drill that is not repeated does not prove recovery.

- The drill copy must never archive (`archive_mode = 'off'`, as above). Delete its data directory afterwards.
- After the drill, the archive must hold no timeline newer than the live database's
  (`SELECT timeline_id FROM pg_control_checkpoint();`, normally 1; file names start with the timeline number, e.g.
  `00000002.history`). A newer one means a copy archived its own timeline: move those files out of the archive
  before the next recovery.

Last drill: 2026-12-15, on a scratch copy of the live backup (not on the live server, where archiving is off). 4 s to
unpack, 3 s to reach the target, the posting after the target was absent, all ledger checks clean on the copy.

## 5. Restore of a nightly dump (no WAL)

`POST /backups/restore` (and `scripts/rollback.sh --restore-db`) restore with `--no-owner --no-privileges --no-acl`.
This is needed because the backup role is not the dump's owner and may not replay the owner's `ALTER DEFAULT
PRIVILEGES` (C6, `RestorePrivilegesIT`). A restored database gets the API role's grants from Flyway's afterMigrate
callback: start the API against it once, or run `./gradlew flywayMigrate` with the owner role.
