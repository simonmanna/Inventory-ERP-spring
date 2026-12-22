# POS multi-currency tills: reconciliation gate (ADR-S106, phase MC-3.5)

Date: 2026-12-22. Scope: the backend of phases MC-1 to MC-3 (till rates, tender, change, refunds, shift per currency),
before any screen is built on it. Decision record: [ADR-S106](../adr/ADR-S106-pos-multi-currency-tender.md), section
"Reconciliation gate".

A till can look right and still post wrong figures. This gate proves, through the API and against the ledger, that
cash in another currency is where the books say it is. Nothing here reads a screen.

## Result

All seven proofs pass. Each is an integration test that runs on every build, and the same checks can be run at any
time on a live company in three ways (below). No check found a fault that needed a change to MC-1, MC-2 or MC-3.

| # | Proof | Result | Evidence |
|---|---|---|---|
| 1 | Foreign cash equals the ledger | pass | `PosTillCurrencyReconciliationIT.everythingTies`; report section `drawers` |
| 2 | Shifts reconcile per currency | pass | same test; `PosTillShiftCurrencyIT`; report section `shifts`; integrity check I29 |
| 3 | Refunds reverse correctly | pass | `PosTillCurrencySaleIT` (three policies, the cap, mobile money); report section `refunds` |
| 4 | Exchange differences | pass | `everythingTies` (7,600 three ways); `PosTillCurrencySaleIT` examples A, B, C |
| 5 | No negative drawer | pass | `parallelChangeNeverOverdrawsTheDrawer` |
| 6 | No duplicate from offline | pass | `aReplayedSaleIsOneSale` |
| 7 | Existing tills untouched | pass | `PosTillCurrencySaleIT` (a sale in the company's currency posts the journal it posted before); 923 existing tests |

The gate also proves that the checks can fail: `aMovementWithoutItsEntryIsFound` writes a drawer movement that has no
journal entry and expects the report, integrity check I29 and the shift reconciliation each to name it.

## What was built for the gate

| Piece | What it is |
|---|---|
| `GET /pos/reports/currency-reconciliation` | Read-only report (`pos:reports`). Query: `cashRegisterId` (optional), `days` (shifts looked at, default 35, at most 400). It never writes |
| Integrity check **I29** `currency_drawers` | One more check of `GET /reports/accounting/integrity/live` and of the nightly ledger monitor, next to I12 (the drawer in the company's currency). Skipped for a company whose tills hold no other currency |
| [`2026-12-22-pos-multi-currency-checks.sql`](2026-12-22-pos-multi-currency-checks.sql) | The same checks as plain SQL for `psql` (read-only), for a database the API cannot reach. A healthy company returns no rows from any block except block 0, the list of drawers |

The report answers with six sections. Every section says how many rows it checked and lists only the rows that fail.

| Section | What it compares | A row fails when |
|---|---|---|
| `drawers` | Per register, currency and drawer account: the ledger balance in the currency and its carrying value, split by where the entries came from (shift movements, opening counts, over or short, banking after a close, anything else), against the movements the shifts recorded | the balance is below zero, or the movements do not add up to what their entries put on the account |
| `shifts` | Per shift and drawer: float + movements = what the drawer should hold. Open shift: against the ledger. Counted shift: counted − expected against the over or short that was posted, in the currency and in value | the two differ. A drawer left uncounted (an offline close) is listed with a note, not as a failure |
| `payments` | Each cash tender in another currency against its `sale` movement; each cash-out leg (change or refund) against its movement | a tender or a leg has no movement of its amount |
| `refunds` | Per original payment: `tenderRefundedAmount` against the refund payments linked to it; each refund payment has its original and its journal entry | more went back in a currency than the links account for, or a link is missing |
| `exchangeDifferences` | Three figures that must be equal: Σ (value given − carrying value) over cash-out legs; Σ `fxAmount` on the payments; what the same entries posted to the exchange gain and loss accounts | they differ by more than 0.01 |
| `issues` | One plain sentence per failure, for a person | not empty |

## The proofs in figures

Test company: functional currency SSP-like, two till currencies at buy 4,500 / sell 4,600 ("USD") and 1.2 / 1.25
("UGX"), one register with a drawer account per currency, one product at 100,000.

### 1 and 2: one shift, every kind of movement

| Step | USD drawer | Company drawer |
|---|---|---|
| Sale A: 10 USD + 20,000 UGX + 40,000 for 100,000, change 9,000 | +10 | +31,000 |
| Sale in the company's currency, 100,000 | | +100,000 |
| Sale B: 100 USD for 100,000, change 76 USD + 400 | +100 − 76 | −400 |
| Refund of sale B, policy `tender_original`: 22 USD + 1,000 | −22 | −1,000 |
| Pay-in 50 USD from an equity account | +50 | |
| Pay-out 5 USD to an expense account (manager approval) | −5 | |
| Banking 10 USD into a bank in the company's currency, 46,000 credited | −10 | |
| **Should hold** | **47** | **129,600** |

Report after these steps: USD ledger 47, carrying value 211,500 (47 × 4,500: every dollar came in at 4,500); movements
recorded 47; nothing on the account from outside a shift; UGX ledger 20,000; no issue.

The shift is then closed with a count of 46 USD, 20,000 UGX and 129,600. Report after the close: counted 46,
difference −1, posted difference −1 in the currency and −4,500 in value (one dollar at the carrying rate); no issue.
`GET /reports/accounting/integrity/live` has no failing check and I29 is not skipped.

### 3: refunds

`PosTillCurrencySaleIT`, example C of the ADR. A sale of 100,000 paid with 25 USD at 4,500, change 12,500; the rate then
moves to 4,700 / 4,800.

| Policy | Paid out | Exchange difference |
|---|---|---|
| `base_original` | 100,000 | none |
| `tender_original` | 22 USD + 1,000 | none (drawer carried at 4,500) |
| `tender_current` (manager approval) | 20 USD + 4,000 | gain 6,000 |

Each entry balances, each refund payment names its original, and no policy pays back more than the 25 USD received.

### 4: exchange differences

Sale B gives 76 USD as change at the sell rate (value 349,600) out of a drawer carried at 4,500 (342,000). The
difference, 7,600, is found three times and is equal each time: from the cash-out legs, on the payment, and on the
exchange gain account. The banking step posts its own difference of 1,000 (46,000 received for 10 USD carried at
45,000) on the banking entry; the three figures above cover sales and refunds.

### 5: sales at the same moment

Eight sales start together on one shift. The USD drawer holds 30; each sale wants 10 USD of change. Result: exactly
three sales succeed and five are refused ("The USD drawer holds only …" or "… has insufficient funds"), the drawer
ends at 0, nothing deadlocks, and the report is clean. The drawer account is locked while its balance is checked, so
the check and the posting cannot be separated by another sale.

### 6: a sale sent twice

The same `Idempotency-Key` twice: one invoice, one USD payment. A sale made offline at 4,500 and pushed after the rate
moved to 4,700: applied once, answered `replayed` the second time; the payment keeps rate 4,500 and the rate row the
till named, is marked for review (`tenderRateReview`), and the drawer holds the 50 USD once.

### 7: a till without other currencies

A sale paid in the company's currency posts the same journal lines as before MC-2 (`PosTillCurrencySaleIT`), and the
existing suites of the POS, accounting, sync and expenses modules pass unchanged (923 tests, with MC-3).

## Running the checks on a live company

Read-only, in this order of convenience:

1. `GET /pos/reports/currency-reconciliation` as a user with `pos:reports`. `ok: true` and an empty `issues` list
   mean every section ties.
2. `GET /reports/accounting/integrity/live`: the row `currency_drawers`.
3. `psql -v org_code=<CODE> -f docs/audits/2026-12-22-pos-multi-currency-checks.sql` as a role that may read the
   company's rows.

A failure names the drawer, the shift or the payment. It is never repaired by editing rows: a missing entry is posted
through the route that should have posted it, and a wrong one is reversed.

## Limits

- The report looks at the shifts of the last `days` days (default 35). Drawer balances are always complete; a shift
  older than the window is checked by I29, which has no window.
- A drawer left uncounted by an offline close is listed, not failed: its money is still on the ledger and the next
  shift opens with it.
- Cash that entered a drawer account outside a shift (a journal entered by hand) shows under `ledgerBySource.other`.
  It is not a failure by itself; treasury moves, expense payments and petty cash already refuse these accounts.
- Not covered here: the screens (MC-4) and a check in the browser on demonstration data (MC-5).

## Tests that ran for this gate

`PosTillCurrencyReconciliationIT` (5), `PosTillCurrencySaleIT` (12), `PosTillShiftCurrencyIT` (7), `PosSaleIT` (14),
`LedgerIntegrityIT` (6), `AcctD2IT` (4), `AcctC3IT` (3), on a fresh Postgres 16: 51 tests, none failed. A second run,
also on a fresh database: `GetRouteSweepIT` (35), `AuthorizationMatrixIT` (2), `TenantRowSecurityIT` (3),
`AssetAndDrawerIntegrityIT` (2) and the gate's own test again: 47 tests, none failed. `ModularityTests` and
`ArchitectureTests`: 8 tests, none failed. The full build was not run locally; CI runs it on the pull request.
