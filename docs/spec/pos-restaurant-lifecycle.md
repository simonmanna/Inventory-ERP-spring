# POS restaurant lifecycle (target model)

Source: the restaurant readiness audit (`docs/audits/2026-11-29-pos-restaurant-readiness.md`) and the approved
remediation plan (W1–W7). This file records **what each state means and which event moves stock and money**. Rows
marked *W2+* describe behaviour that later waves add; everything else is how the code behaves after W1.

## Status dimensions

The model keeps four status dimensions apart. They are never merged into one field.

| Dimension | Where | Values |
|---|---|---|
| Order | `Order.status` | `confirmed` → `in_progress` → `closed`; `cancelled` (cancel, or merged away = superseded) |
| Kitchen, per line | `OrderItem.kitchenStatus` | `pending` → `sent` → `preparing` → `ready` → `served` (mirrored from KDS, W1) |
| Kitchen ticket | `KitchenTicket.status` | `new` → `preparing` → `ready` → `served`; `ready` → `preparing` (recall); any live state → `cancelled` |
| Print job (*W2+*) | `PrintJob.status` | `queued` → `printing` → `printed` / `failed` / `uncertain` (lease expired, no ack) |

Delivery and acceptance are separate facts:
- A printer or relay **ack** proves delivery only.
- **Kitchen acceptance** is the KDS ticket leaving `new`.

## Lifecycle

| # | Step | Order | Line kitchen | Stock / GL |
|---|---|---|---|---|
| 1 | Open a tab (table) or start a walk-in order; one open tab per table (enforced on open, move and reopen) | `confirmed` | `pending` | none |
| 2 | Add or edit lines (expectedVersion; fired quantities can't be cut without a void) | `confirmed` | `pending` | none |
| 3 | Fire: un-sent quantities go to the KDS, one ticket per station, by course when a course is given. A cancelled order is refused | `in_progress` | `sent` | none |
| 4 | Kitchen starts | — | `preparing` | none |
| 5 | Kitchen marks ready (recall goes back to `preparing`) | — | `ready` | none |
| 6 | Served | — | `served` | none |
| 7 | Bill / invoice (`generateInvoice`, under the order lock; one invoice per order) | — | — | Sale GL (AR, revenue, output tax) in the invoice transaction. Stock job queued when timing = `at_invoice` (default) |
| 8 | Payment(s): full, partial or split tender; split bills settle their own invoice. The payment is taken under the invoice lock, so a second terminal is refused | `closed` when settled | — | Receipt GL. Stock job queued on `order.closed` when timing = `at_payment` |
| 9 | Stock job drains (worker, frozen recipe snapshot) | — | — | Issue at AVCO/FIFO cost, COGS per line |

## Side paths

| Path | Rule | Stock / GL |
|---|---|---|
| Void a line before it was fired | Needs a reason | None (the line never reaches the stock job) |
| Void a fired line | Reason + manager PIN | Fired part issued as `waste` **in the void's transaction** (savepoint per line). If the job already issued the line, the voided share is returned first (R4) |
| Cancel an unbilled order | Fired food needs void authority | Fired lines wasted in the cancel transaction; the stock job is abandoned or its issue returned (R4) |
| Merge orders | Both orders locked in id order | Source superseded; its goods are sold through the target |
| Reopen a cancelled order | `pos:override`; refused while the table has another open tab | Abandoned jobs run again |
| Refund after payment | Reason + manager approval; disposition `restock`, `waste` or `no_return` | Revenue and tax reversed. `restock` returns stock against the line's issue rows; `waste` and `no_return` move nothing more |
| KDS ticket cancelled by a void or cancel | Automatic | None |

**Invariant, proven by `PosVoidWasteStockIT`:** every unit leaves stock exactly once, so
`consumed = sold − restocked + wasted`. A replayed void, a retried outbox pass or a second worker run changes nothing.

## Events

Order, invoice, table, hold, KDS and fulfilment facts are published **on commit** (`EventBus.publishOnCommit`), so a
rolled-back write announces nothing. The outbox delivers at least once, so subscribers must be idempotent.
