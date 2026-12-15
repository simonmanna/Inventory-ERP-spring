# Point-in-time-recovery drill (2026-12-15)

Release gate 5 of the accounting Wave D plan asks for a recorded recovery drill. This is the first one. It followed
`docs/runbooks/wal-pitr.md` step by step, found three faults in the runbook and corrected them in the same change.

## Limits of this drill

- It ran on a scratch PostgreSQL 16 container, not on the live server. On the live (demo) server WAL archiving is
  still off: turning it on is a server change that needs the owner's OK (runbook section 1).
- It proves the procedure and the settings. It does not prove that the production server is set up. That needs
  the same drill there once archiving is on.

## Setup

- Data: last night's full backup of the live server (2026-12-15 02:00 UTC, checksum verified), restored in 63 s:
  940 tables, 4 companies, 115 MB.
- Archiving turned on with the runbook's section 1 commands. Base backup with the section 2 command: 5 s, 17 MB.
- Code: a local merge of the Wave D stack (D1…D9) with `main` 4e14842b. No conflicts. V860–V862 applied.
- Two manual journal entries in DEMO through the API, created by one user and posted by another:

| Time (UTC) | Event |
|---|---|
| 09:59:00 | Entry A posted (`GEN/2026/00043`) |
| 10:00:25 | Recovery target |
| 10:01:41 | Entry B posted (`GEN/2026/00044`) |

## Result

| Step | Result |
|---|---|
| Unpack the base backup into a new directory | 4 s |
| Start the second instance until it paused at the target | 3 s. The log named the first transaction left out (10:01:41) |
| Data at the target | Entry A present, entry B absent. 505 posted entries (the source had 506). Migration head V862 |
| Resume (`pg_wal_replay_resume()`) | Writable after 1 s, on timeline 2 |
| API on the recovered copy | Started. Live ledger scan for DEMO: 29 checks, 25 clean, 4 skipped (features not in use), 0 failing. Trial balance balanced |

Recovery point: any moment that has reached the archive, so at most `archive_timeout` (5 minutes) behind when the old
cluster is lost with its disk. Recovery time for this size: under a minute for the database, plus the API start.

## What the drill found in the runbook

1. **The check query did not run** (`column "archive_mode" does not exist`). Corrected.
2. **A resumed copy wrote into the live WAL archive.** The base backup carries the archive settings. After
   `pg_wal_replay_resume()` the copy was on timeline 2 and archived `00000002.history` and its own segment next to
   the live ones.
3. **After that, a real recovery to a later moment did not start.** With the settings as written, a recovery to
   10:01:50 (after entry B) followed timeline 2 from the archive and stopped with `FATAL: recovery ended before
   configured recovery target was reached`. With `recovery_target_timeline = 'current'` the same recovery reached
   the target and showed both entries.

The runbook now sets `archive_mode = 'off'` and `recovery_target_timeline = 'current'` for every recovery copy,
says how to get the last minutes into the archive before a recovery, gives the unpack commands, and says what to
do when the copy becomes the live database. The retention command of section 2 was run as written and works.

## Also seen

- The merged backend started on a database where the migration owner is not a member of the API role, with 111
  sequences owned by the API role (the Wave D9 fix of the after-migrate grants).

## Still open

- Archiving, weekly base backups and an off-site copy of both on the production server (owner).
- The drill repeated there, and then once a quarter.
