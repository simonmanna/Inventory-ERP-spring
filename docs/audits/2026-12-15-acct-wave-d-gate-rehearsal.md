# Accounting Wave D — release-gate rehearsal (2026-12-15)

A rehearsal of release gates 2 to 4 of the Wave D plan, before the Wave D pull requests are merged. It does not
replace the gates: they are run again on `main` after the merge and after the deploy (done 2026-12-17, see the
last section).

## What was run

- **Code:** a local merge of the Wave D stack (D1…D7) with `main` 4e14842b (migration head V855). The merge had no
  conflicts. Web: the D8 branch.
- **Data:** last night's full backup of the live server (2026-12-15 02:00 UTC; checksum verified), restored into a
  scratch Postgres 16 container. 940 tables, 4 companies, migration head V855. Roles as on live: `erp` owns the
  schema and runs the migrations, `erp_app` is the API role.
- **Instance:** the merged backend started on the copy with scheduled jobs off, no mail settings and the module
  flags of live. Only DEMO was used. The live server was not touched (one catalog read of role memberships).

## Results

| Gate | Result |
|---|---|
| Migrations on real data | V860, V861, V862 applied in 0.15 s as the owner role. |
| Ledger checks, DEMO (gate 2) | 29 checks: 25 clean, 4 skipped (features not in use), 0 failing. The supplier tie-out finding that has been open on live since 2026-12-05 resolved itself on the first run (D1). |
| D0 data checks, DEMO (gate 2) | Every "expect no rows" block is empty; every tie-out row has difference 0. |
| Year-end close, DEMO (gate 3) | Passed after two repairs of the copy (below): close FY2026 in 0.5 s, a posting dated in the closed year refused, reopen, close again with the same net income; all ledger checks clean after each step; trial balance balanced. |
| Finance screens (gate 4) | 21 screens loaded with the D8 web, zero console errors. Account categories: no New, Edit or Delete. Ledger integrity: "All checks (last run)". Amounts without `.00` (UGX). |

Skipped checks and why: `tips_payable` and `rental_deposits` (no account mapped), `payroll_net_pay` (no posted
payroll run), `intercompany` (no intercompany document).

DEMO has yearly periods only, so "close a month" was not possible; the year was closed twice.

## What the close rehearsal found

1. **No screen reconciles a till shift (fixed in Wave D9).** A period closes only when every shift opened up to its
   end is `reconciled`. The only path is `PATCH /cash-sessions/:id/reconcile` (or the daily route), and neither the
   web nor the Android app calls it. On live no shift is reconciled and no period has been closed in any company.
   In the rehearsal the shifts were reconciled through the API.
2. **A note on reconcile was a server error (fixed in Wave D9).** Reconciling with a note a shift that was closed
   with notes returned 500: the service replaced the notes and the database guard allows only appending.
3. **DEMO data: one shift cannot be closed as it stands.** The shift opened on 2026-11-08 uses the company's
   general Cash account (1100) as its drawer. That account holds 1,210,926 while the shift expects 88,180, and two
   orders were still open on it. In the copy the orders were cancelled and the difference (1,122,746) was moved
   to the bank by a journal, after which the shift closed with no variance. On live this was a data decision for
   the owner; corrected on the demo server on 2026-12-18 (see the last section).

## Found while setting up

- **The after-migrate grants needed the migration owner to be a member of the API role (fixed in Wave D9).** On
  live `erp` is a member of `erp_app`; the fresh copy was not. Without it the grants failed ("permission denied for
  sequence …") because the API role owns the document-number sequences it creates, and the app did not start. A new
  production server would have met this at its first restart after the first document. The grants now skip
  sequences the owner cannot grant on (`docs/OPERATIONS.md` §4b).

## After the Wave D9 fixes (same copy)

- As a manager who is not the cashier, in the browser: **Reconcile** on a closed shift made it `reconciled` and
  kept the cashier's note with the manager's under it. **Reconcile the day's closed shifts** left out a shift with
  an open variance and showed the register and the reason. The close checklist linked to the History tab.
- With the owner's membership in the API role removed again, the app started (111 sequences owned by the API role).

## Not covered

- The gates on `main` after the merge, and the browser pass on the deployed server: done 2026-12-17, see below.
- A point-in-time-recovery drill on the server (WAL archiving is off on the demo server). One was run on a scratch
  copy afterwards: `2026-12-15-acct-wave-d-pitr-drill.md`.
- Companies other than DEMO.

## Repeated on `main` and on the deployed server (2026-12-17)

The Wave D pull requests #195 to #205 were merged in order (`main` d56f3211, CI green on that commit) and the build
of that commit was deployed to the demo server.

| Step | Where | Result |
|---|---|---|
| Migrations V860 to V862 with the release jar | a copy of the live database taken that day (940 tables, head V855, 112 sequences owned by the API role) | applied in 0.2 s, no failed migration; the API started on the copy with no error line |
| Ledger checks for DEMO (`POST /reports/accounting/integrity/run`) | the copy | 29 checks, none failing; the `ar_ap_tieout` finding open since 2026-12-05 resolved itself |
| Report snapshots rebuilt, then `GET /reports/accounting/tieout` | the copy | receivables and payables balanced (before the rebuild the stored snapshot of the old code still showed 1,280,000) |
| Deploy | the demo server | migrations applied in 0.4 s (head V862), healthy after 110 s, no error line |
| Ledger checks for DEMO, read only (`GET /reports/accounting/integrity/live`) | the demo server | 29 checks, none failing; trial balance 1,097,033,258.895549 on both sides |
| The same two operator steps as on the copy (run the checks, rebuild the snapshots), for DEMO | the demo server | no open finding; receivables and payables balanced |
| D0 script (`2026-12-14-acct-d0-checks.sql`) | a second copy, taken after the deploy | every "expect no rows" block is empty and every difference is 0; the output equals that of 2026-12-15 |
| Browser pass as the DEMO administrator, read only | the demo server | 24 finance screens (the 21 of the rehearsal, with the till history, payables aging and the flow page): no crash, zero console errors, no failed request |

Not repeated: the close rehearsal (close, reopen, close). It changes the books, the close code on `main` is the
rehearsed code, and DEMO could not close a period on the demo server until the shift of 2026-11-08 was decided
(finding 3 above; corrected 2026-12-18, below). The other companies get their first stored check result from the
nightly run.

## DEMO till shifts corrected on the demo server (2026-12-18)

The owner allowed corrections of the demo data on 2026-12-18. The steps of the rehearsal were repeated on the live
database through the API, after a database backup taken just before. Everything is in DEMO.

| Step | Result |
|---|---|
| The two unpaid orders left on the shift of 2026-11-08 (ORD-20261204-000001, 371,333; ORD-20261208-000001, 18,000) | cancelled; nothing had been posted for them |
| The customer cash received outside the till that sat on the till's account, Cash 1100: 1,210,926 on the account, 88,180 expected in the drawer | 1,122,746 moved to the bank by journal GEN/2026/00043 (drafted by the administrator, posted by the manager) |
| The shift closed by its cashier, the administrator | 88,180 counted, 88,180 expected, no difference |
| The shift reconciled by the manager (the cashier may not) | reconciled, with the cashier's note kept |
| The two closed KRD Counter Till shifts of 2026-12-01 (cashier Sarah, no difference) | reconciled by the administrator |
| The Main Counter Register's own drawer account, as every till created in the app gets | account `DRW-MAIN-REG` "Cash Drawer - Main Counter Register" (cash) created; the 88,180 moved there from 1100 by GEN/2026/00044; the register now uses it, so customer cash on 1100 no longer mixes with the till |
| Ledger checks for DEMO, run now | 29 checks, none failing; no open finding |
| The FY2026 close checklist | ready to close; register shifts reconciled |

The period itself was not closed.
