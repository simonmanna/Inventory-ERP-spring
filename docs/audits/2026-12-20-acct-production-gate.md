# Accounting: release gate for the production server (2026-12-20)

The owner decided on 2026-12-20 that the current server is the production server (decision S10, replaces S2).
Granite Demo (GQDEMO) stays as it is and no data is cleared. This is the gate that was run for PR #212 (Wave D12 to
D14 and the currency fix) before its deploy.

**Code:** main 12ae46d2 merged into the branch, backend as built at 0538d29a, web at 53657682.
**Data:** a copy of the live database taken the same day (migration head V863, 771 journal entries) in a scratch
PostgreSQL 16 container. All flows ran in DEMO, on the copy only.

| Gate | Result |
|---|---|
| Targeted backend tests | 93 tests in 16 classes, 0 failed |
| Ledger checks on the copy, before any flow | 29 checks, 0 failing |
| One flow per posting module through the API, all ledger checks after each | 0 failing after every flow |
| Period close: close FY2026, reopen, close again | same net income both times (805,996,718.361585); checks clean after each step; a posting into the closed year was refused |
| Screens: the new web build on the copy | 35 screens (HR, rental, repair, finance): no console error, no failed request, no "Rp" |
| Restore of the nightly backup of 2026-12-20 | checksum good, 0 errors, 70 s; posted ledger equal to live in all four companies |

Flows: customer invoice, credit note, receipt and its void; goods receipt, supplier bill and payment; landed cost
voucher and its reversal; stock adjustment and stock out; till sale, part refund and shift close; supplier expense and
part payment; payroll run, settlement and the refused reversal (D12); rental checkout, deposit forfeit and refund;
repair parts, billing and payment.

## Fixed

- 29 payroll, rental and repair screens printed every amount as Indonesian Rupiah whatever the company's currency.

## Worth knowing

- A company with several active warehouses needs a stock location on each till, or `pos.stockLocationId`. Without one
  the till's stock postings wait ("No active warehouse configured"), the shift cannot be reconciled and the period
  cannot close. An alert is raised. In the live data only Granite Demo has such a till.
- A period closes only when every shift in it is reconciled.

## Deployed (2026-12-20)

PR #212 was merged as 1640657d after all eight CI checks passed, and deployed to this server: no migration (head
V863), healthy after 92 s, no error logged. After the deploy: 29 ledger checks clean in DEMO and its trial balance
equal; 35 screens clean. The nightly run before it was clean for DEMO, MENA and LIQUOR; GQDEMO shows its known
difference only. `BACKUP_ENV_FILE` is set and one
configuration backup ran with success. That file holds the server's secrets in plain text until
`BACKUP_ENCRYPTION_PASSWORD` is set, so the backup folder was closed to other accounts (mode 750, `ierp` and root).

## Still open

- **WAL archiving.** The PostgreSQL of this server also serves other projects, so its restart needs the owner's OK.
  With `archive_timeout = 300` an uncompressed archive can grow by up to 4.6 GB a day (288 segments of 16 MB), more
  than this disk can hold: the archive command must compress, and old segments must be removed on a schedule. The
  commands in `docs/runbooks/wal-pitr.md` do neither.
- **Backups off the server.** Every backup is on the same disk as the database.
- **`BACKUP_ENCRYPTION_PASSWORD`**, chosen and kept by the owner outside the server: backups are not encrypted today.
- **Mail settings**, so that alerts reach someone outside the app.
- **Sign-off** of `docs/spec/inventory-accounting-policy.md` (11 rows) and ADR-S080.
