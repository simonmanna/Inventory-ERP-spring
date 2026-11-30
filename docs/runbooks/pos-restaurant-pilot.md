# Restaurant POS pilot runbook

POS remediation W6 (audit `docs/audits/2026-11-29-pos-restaurant-readiness.md`, waves W1–W6). Use this to run a
restaurant pilot on tenant DEMO, or on a pilot customer once the owner approves. The drills prove the go/no-go gates on
the real deployment shape. ITs alone do not.

## 0. Preconditions

- W1–W6 merged and deployed together (PRs #108 → #113). Migrations V742 (printing) and V743 (stream tickets) are
  additive.
- Database backup taken. If anything goes wrong, roll back to the earlier build; the new tables can stay (C5).
- Owner approvals for the recorded deviations: split-bill needs `pos:checkout` (W1); print delivery and reprint as COPY
  (W2); stream tickets (W3); capability profiles (W4).
- Demo data: `tools/demo-data/restaurant/run.py --confirm DEMO [--restaurant-mode]` (zones, 18 tables, Kitchen and Bar
  stations with printers, menu, modifiers).
- Every terminal, KDS screen and relay is registered as a device with a branch. The server issues each device a unique
  receipt prefix (`GET /sync/devices` lists them; W5).

## 1. Choose the deployment drill

| Mode | Printers | Realtime | Drill |
|---|---|---|---|
| On-prem (API on the LAN) | `server` delivery to `host:9100` | one replica | §2 + §3 |
| Cloud, one site | `relay` delivery (Android till or `tools/print-relay`) | one replica | §2 + §3 + §4 |
| Cloud, many branches | `relay` per branch | two replicas behind the load balancer | §2 + §3 + §4 + §5 |

## 2. Service drill (every mode, about 30 minutes)

Use two waiter terminals (T1, T2), one KDS per station, and the cashier till.

1. **Open shift** on the till. Open the KDS. When realtime is connected it refreshes on signals; if it is not, it falls
   back to polling every 2 s, which still works but is slower.
2. **Restaurant mode:** T1 opens table T101 with 4 guests. Add soup (course 1), steak medium rare (course 2) and two
   juices (course 1). Save, and check that nothing reaches the kitchen.
3. **Send course 1.** The Kitchen KDS shows the soup and the Bar KDS shows the juices within about 1 s. The Kitchen
   paper KOT lists the soup only.
4. **Kitchen printer unplugged.** Send course 2.
   - T1 shows "Kitchen ticket queued, not printed yet".
   - The red print banner on the terminals and the Printers page list the job as failed or queued.
   - Plug the printer back in and press Retry. Exactly one ticket prints, marked COPY if it was re-sent.
5. **Kill the API while a job is printing** (on-prem: stop the service). When it restarts, the job shows
   **uncertain**. It is never re-sent automatically. Confirm it, or reprint it as COPY (needs `pos:override`).
6. **Ready.** The KDS bumps the soup to ready, and T1 shows "Ready: T101 …" within about 1 s.
7. **Two waiters.** T1 and T2 both add an item to T101 at the same moment. One saves; the other is told the order changed
   and reloads, then re-adds its item. Nothing is silently dropped, duplicated, or mixed between the two saves.
8. **Split.** Split T101 equally three ways. Every bill is in whole currency units and the bills add up to the tab
   (e.g. 35,000 → 11,667 / 11,667 / 11,666). Settle one third by card from the till and two thirds by cash. Change is
   shown correctly, in whole units.
9. **Double settle.** On a new table, press Pay on T1 and on the till together, with different keys. Exactly one payment
   and one invoice are recorded; the other side is refused.
10. **Hold / recall.** Take a walk-in takeaway order, Hold it, serve another customer, then recall and settle the held
    order.
11. **Void after fire.** Void the steak with a manager PIN and reason "Dropped". It appears in kitchen waste, and stock
    shows the ingredients consumed once.
12. **Service charge (if enabled, ADR-S099).** In POS Settings set Service charge on, 10 %, taxable. Open table T105,
    add two mains, print the pre-bill: it shows "Service charge 10%" as its own row and the total includes it plus its
    VAT. Settle by card. The receipt shows the same row; the GL entry credits Service Charge Income (4150) with the
    charge and VAT payable with the VAT on items and charge. A takeaway sale on the same till has no charge.
13. **Tips (restaurant mode, ADR-S100).** Settle a cash bill of 118,000: the customer hands 130,000 and leaves a 5,000
    cash tip (enter 5,000, method Cash, in the payment dialog): change shown and returned is 7,000. Settle a card bill
    with a 3,000 card tip. Check: neither invoice total includes the tip; the GL shows Dr drawer / Cr Tips Payable 2190
    5,000 and Dr card account / Cr 2190 3,000; the X-report shows "Tips collected 8,000" apart from sales and the
    expected drawer cash includes the 5,000. At shift close, "Pay out tips" 8,000 (card tips too are paid from the
    drawer): expected cash drops by 8,000 and Tips Payable for the shift is 0. Paying out more is refused.
14. **Close shift** with blind close (if the capability is on). The Z-report matches the payments; with the service
    charge on, it shows `Service charge` in the categories and the service-charge total; with tips, the tips collected
    and paid out on their own.

## 3. Offline drill (web till)

1. Unplug the till's network mid-shift. Sell two takeaway orders. Receipts show `OFF-<device prefix>-<seq>`.
2. Reload the page while offline. The cart and the queued sales survive.
3. Reconnect. Both sales sync, get final numbers, and appear once in the shift.
4. Deploy a new web build during the shift. The till shows "An update is ready — it installs after this sale". It never
   reloads with items in the cart or a payment pending.

**Partial save (`PARTIAL_COMMIT`), supervisor recovery.** A synced sale that failed after its invoice was saved shows in
`/sync/dead-letters` as `PARTIAL_COMMIT` (its code becomes `OPERATION_INCOMPLETE` once the till re-sends it). The
server never re-runs it: a re-send answers `OPERATION_INCOMPLETE` and writes nothing, and Retry / Recover refuse it.
The supervisor:

1. Investigates the dead letter, with a note.
2. Opens the sale's invoice. Its order carries the op id as `clientOperationKey`; the dead letter shows the cart and
   the till's provisional number. If the invoice is unpaid, collects the payment once against that invoice (POS
   invoice payment, with one `Idempotency-Key`). If the sale stopped before its invoice, settles the open order instead.
   Never rings the sale again.
3. Resolves the dead letter with a note naming the invoice. The sync reconciliation then stops reporting the op.

## 4. Relay drill (cloud modes)

1. Revoke the relay device. Its leased jobs return to the queue; the revoked relay gets 401.
2. Re-enrol a second relay for the same printer. Jobs print once, never on both relays.
3. A relay in branch A cannot see or acknowledge branch B jobs (also proven by W2 ITs).

## 5. Two-replica drill (cloud, many branches)

1. Point T1 at replica 1 and the KDS at replica 2 (or pin them through the load balancer).
2. Fire from T1. The KDS on the other replica updates within about 1 s (Postgres NOTIFY fan-out, W3).
3. Restart replica 2. Its clients reconnect with a fresh stream ticket and resync.

## 6. Reconciliation after the drill

- For the drill shift, the Z-report equals the sum of payments by tender, and each sale's GL entry equals its invoice.
  Run the existing reconciliation report.
- Print jobs: none left `failed` or `uncertain` unacknowledged (Printers page).
- Sync: no dead letters on the pilot devices (`/sync/dead-letters`).
- Kitchen waste: the voided steak only, with its ingredients consumed once.

## Go / no-go

| Gate | Evidence | Go when |
|---|---|---|
| No silent failure | §2.4, §2.5, print banner / Printers page | every unprinted ticket was visible and retryable |
| No financial inconsistency | §2.8–2.9, §3, §6 | one payment per bill; Z = payments = GL |
| Deployment drill | §2–§5 for the chosen mode | all steps pass |
| Deviations approved | owner sign-off | recorded in `docs/spec/pos.md` |

## Release checklist (before production)

Every item must be ticked, or explicitly waived by the owner in writing.

- [ ] PRs #108 → #114 reviewed and merged in order; CI green on `main` after the last merge.
- [ ] The demo seed has been run on a non-production DEMO stack, and §2–§6 have passed for the chosen deployment mode.
- [x] Deviations approved by the owner on 2026-11-30 (`docs/spec/pos.md`):
  - split-bill needs `pos:checkout`
  - print delivery and reprint as COPY
  - stream tickets (`pos:read` or `pos:kds`)
  - capability profiles
  - retry-safe order create
  - voided quantity as a running total, and the kitchen-waste retry route (W1)
  - per-customer locking of loyalty, store credit and tabs (W7)
- [x] **Offline partial-save recovery** (W8). A stepped `sale.checkout` that fails after part of it was saved
  (`PARTIAL_COMMIT`) is proven end to end by `SyncPartialCommitIT`, using the test-only fault hook
  `FaultPoints.POS_CHECKOUT_AFTER_INVOICE`: it is never run twice, and the supervisor recovery below completes it
  exactly once. Also covered at the ledger level by `SyncLedgerIT`.
- [x] Service-charge tax treatment decided by the owner (2026-11-30: configurable, default taxable at the default sales
  tax; income to Service Charge Income 4150). Built in W8a (ADR-S099); drill §2.12.
- [x] Tips decided by the owner (2026-11-30: liability Tips Payable 2190, out of sales, paid out from the shift's drawer,
  `cash_session:cash_out`). Built in W8b (ADR-S100); drill §2.13.
- [ ] Known limitation accepted: loyalty points and customer tabs post no GL (Nest behaviour).
- [x] Known bug accepted or fixed: store credit cannot be issued again once a customer's balance has reached 0 (409).
  **Fixed in W8** (`PosLoyaltyReopenIT`).
- [x] Known bug accepted or fixed: a customer tab settled to 0 cannot be opened or charged again (409).
  **Fixed in W8** (`PosLoyaltyReopenIT`).
- [ ] Database backup taken and rollback build ready (§0).

**Not in this pilot:**
- split by seat and shared Android table tabs (deferred)
- EFRIS fiscal receipts (deferred)

Do not pilot a customer whose bill needs these.
