# Accounting Wave D — release-gate rehearsal (2026-12-15)

A rehearsal of release gates 2 to 4 of the Wave D plan, before the Wave D pull requests are merged. It does not
replace the gates: they are run again on `main` after the merge and after the deploy.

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
   to the bank by a journal, after which the shift closed with no variance. On live this is a data decision for
   the owner; nothing was changed there.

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

- The gates on `main` after the merge, and the browser pass on the deployed server.
- A point-in-time-recovery drill on the server (WAL archiving is off on the demo server). One was run on a scratch
  copy afterwards: `2026-12-15-acct-wave-d-pitr-drill.md`.
- Companies other than DEMO.
