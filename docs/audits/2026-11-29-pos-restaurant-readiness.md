# POS restaurant / cafe readiness audit — 2026-11-29

Scope: a read-only code audit of `main` dcd9d9c1, covering:
- the backend `pos/` module
- the web terminal, KDS and tables screens
- the Android POS
- sync / offline
- printing and fiscal
- tests

The headline findings were checked by hand in the code. This is a code audit; it is not evidence of production
readiness. The pilot drills in W6 are that evidence.

## Verdict

**Fit for a pilot at one counter-service cafe on the web till. Not yet fit for a busy table-service restaurant.**

The money core is strong:
- idempotent checkout and settle
- an invoice row lock that stops double payment
- exact decimal tender checks
- shift, variance and Z-report controls
- manager-PIN overrides with lockout
- audited voids and refunds
- durable stock-posting jobs
- an offline op ledger
- all 219 routes ported, with POS ITs and a CI e2e sell loop

The gaps are in three areas:
- kitchen reliability
- real-time behaviour across terminals
- table-service UX

## Findings

### P1 — operational and financial risk

| # | Finding | Where | Wave | Status |
|---|---|---|---|---|
| 1 | The KOT is marked printed before it is sent. A printer failure returns `ok:false` with no retry; with no printer configured it returns `ok:true` and logs to the console only. Android also marks lines fired when the print fails | `PosReceiptsService` printKotDelta; Android `TerminalViewModel` | W2 | **fixed** (ADR-S096 print-job outbox; Android keeps a failed round unfired) |
| 2 | One printer per organisation, driven by the server. `KitchenStation.printerId` is unused, and a cloud API cannot reach the LAN printer | `PosReceiptsService` resolvePrintTarget | W2 | **fixed** (`PosPrinter` per station, server/relay delivery, Android relay) |
| 3 | The SSE hub is in memory: other replicas miss events, the 15-minute URL token is never refreshed, and the web polls | `PosSseHub`, `web/src/features/tables/sse.ts` | W3 | **fixed** (ADR-S097 NOTIFY signals, one-time stream tickets, web subscribes) |
| 4 | fire-kitchen on a cancelled order raised KDS tickets | `PosOrdersService.fireKitchen` | W1 | **fixed** |
| 5 | KDS transitions raced (read, then update by id); the line kitchen status stopped at `sent` | `PosKdsService.transition` | W1 | **fixed** |
| 6 | Provisional receipt numbers can collide (web `OFF-<4 hex>`, Android default prefix `D1`) | `web/src/features/pos/pos-ops.ts`, Android `SetupScreen` | W5 | fixed (W5: server-issued `devicePrefix` on pull) |
| 7 | `POST /pos/tables/:id/split-bill` had no permission (Nest gap) | `PosTablesController` | W1 | **fixed** (deviation) |
| 8 | Reopen could create a second open tab on a table | `PosOrdersService.reopenOrder` | W1 | **fixed** |
| 9 | Opposite merges locked target before source and could deadlock | `PosOrdersService.mergeOrders` | W1 | **fixed** |
| 10 | Doubles in the discount allocation, refund share, recipe snapshot and void quantity | `PricingPolicy`, `PosInvoiceService`, `PosOrdersService` | W1 | **fixed** |
| 11 | POS fact events were published even when the write rolled back | `EventBus.publish` call sites in `pos/application` | W1 | **fixed** |
| 12 | The settle-time table/order lock commits straight away; no test proved double-pay safety | `PosService.settleTab/settleOrder` | W1 | **proven safe** by concurrent ITs (invoice lock) |
| C2 | Kitchen waste was written after the void committed (crash window) | `PosOrdersService.voidItem/cancelOrder`, `KitchenWaste` | W1 | **fixed** (in-transaction, savepoint per line) |

### P2 — table-service workflow (W4)

- **No course firing in the UI.** Every auto-save fires the kitchen. — **fixed in W4** (capabilities; restaurant holds
  the kitchen, "Send course n"; course kept across tab saves; paper KOT per course).
- **No hold/recall in cafe mode.** — **fixed in W4** (Hold / Held for walk-ins when the mode has hold/recall).
- **Split-equal is fixed at 2.** — **fixed in W4** (2–12 ways).
- **A 409 at settle only shows a toast.** — **fixed in W4** ("order changed / price changed" refusals reload the order
  and close the payment; an in-progress payment keeps the existing recovery path).
- **No service charge, tips or blind cash count.** — blind count **existed** (`showClosingAmounts=false`, now also the
  `blindClose` capability); service charge and tips **open** (need the owner's GL decision; W7). Split by seat **open**
  (needs a seat on order lines; W7).

### P3

- **Loyalty and customer-tab routes** take no lock and post no GL. This matches Nest; changing it is a deviation (W7).
  Locking **fixed** in W7 (lost tab charges and double point redemption reproduced first). GL **open** (owner decision).
- **No restaurant demo seed** (W6). **Fixed** in W6: `tools/demo-data/restaurant/` (not run against any environment).
- **Order create was not retry-safe** (found in W6): a create whose response was lost opened a second order. **Fixed** in W6
  (optional `Idempotency-Key` on `POST /pos/orders`, still 201).
- **POS fiscalisation is not implemented.** Deferred by the owner (W7).

### Rejected finding

"Store credit is never consumed" is false. POS payments go through `PaymentService.createReceipt`, which locks the
`StoreCredit` row and decrements it.

## Reviewer's feature list checked against the code

| Feature | State |
|---|---|
| Shift management, drawer reconciliation | Exists (`CashSessionService`); no blind count |
| Table transfer, merge, reopen | Exists in the backend; reopen guard fixed in W1; the item-transfer UI is not wired |
| Modifiers | Exists |
| Recipe / ingredient deduction | Exists (`StockPostingJob`, frozen recipe snapshot, `inventory.stockPostingTiming`) |
| Wastage | Exists (fired-line void → `KitchenWaste`; refund disposition) |
| Cancel / refund authorisation, discount authorisation | Exists |
| Service charge, tips | Missing (W4, W7) |

## Remediation waves

| Wave | Content |
|---|---|
| W1 | Correctness |
| W2 | Print-job outbox with relay and lost-ack handling |
| W3 | NOTIFY fan-out and SSE tickets |
| W4 | Restaurant workflow, operating modes via a capability profile |
| W5 | Offline and multi-branch verification |
| W6 | Tests, demo and pilot |
| W7 | Fiscal, tips, loyalty |

Every wave is bound by the owner's considerations C1–C5 (lost acks, double consumption, relay authorisation, no
mode branching, migration safety). Each wave stops for owner review.

Lifecycle: `docs/spec/pos-restaurant-lifecycle.md`. W1 deviations: `docs/spec/pos.md` → "Restaurant readiness W1".
