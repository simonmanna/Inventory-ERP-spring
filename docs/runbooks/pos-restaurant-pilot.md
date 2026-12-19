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
- **Till roles (W4):** the seeded Cashier and Waiter roles are enough for the web till. Since W4 the till reads its
  registers through a route of its own, so a till role needs no back-office permission such as `cash_register:read`.
  Opening a shift needs `cash_session:open` (Cashier has it; a waiter works on the cashier's shift).
- **Waiter on the web till:** the cashier signs in on the till and opens the shift (or signs in while their shift is
  open); a waiter who then signs in by PIN on that till takes orders and sends them to the kitchen. The waiter does
  not see the shift button. A waiter takes payments on the cashier's drawer only when the shared-drawer setting is on;
  otherwise the till answers "This register is open under another cashier…" and the cashier settles the table. A
  payment refused that way stays in the till's "Rejected offline sales" list until someone discards it.
- **Waiter on a device of their own (W5):** the waiter signs in on the tablet with their own login, opens the till and
  signs in by PIN. The locked screen lists the tills whose shift is open ("Or pick the till you are working with");
  one tap joins that till and the tablet remembers it. If no till is listed, no cashier has opened a shift yet.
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

**Terminals readiness W3, before the close** (drill steps 7.1–7.3). On the terminal open More:
- Safe drop: amount, the safe, a manager's e-mail and PIN. Expected cash falls; without the manager it is refused.
- Bank deposit: amount, the bank, the slip number. The cashier of the shift does this alone.
- Cash In, Cash Out and No sale are in the same dialog. All of them need a connection.
- A stock-tracked dish shows the servings left on its tile (amber at 5 or fewer, red at zero).
- Merge two tables, void one line with a manager PIN, settle: one bill, both tables free.

## 3. Offline drill (web till)

1. Unplug the till's network mid-shift. Sell two takeaway orders. Receipts show `OFF-<device prefix>-<seq>`.
2. Reload the page while offline. The cart and the queued sales survive.
3. Reconnect. Both sales sync, get final numbers, and appear once in the shift.
4. Deploy a new web build during the shift. The till shows "An update is ready — it installs after this sale". It never
   reloads with items in the cart or a payment pending.
5. Unplug the network, take one cash sale, and close the shift without reconnecting. The close dialog lists the
   unconfirmed payment and does not close. Reconnect and sync: the list empties and the shift closes. Repeat, but close
   offline-side with a supervisor: the close needs a reason, and the audit log shows `sync_pending_override` with the
   reason and the count. A cashier without `pos:override` is refused.
6. Start a payment, then switch cashier with the PIN screen while the payment still shows "confirming". The cart stays
   with a warning; it clears only when the server answers. The sale is in the shift once.
7. Scan three barcodes quickly, then type a name in the search box. All three items are in the cart, in order; the typed
   text adds nothing until Enter.
8. Void the middle line of a three-line order, settle, then refund the last line "back to stock". Stock on hand moves
   only for the two sold items, and the refund returns the refunded item, not its neighbour.
9. Customer dialog → Tab: take a tab payment in cash. It appears in the shift's payments, in expected drawer cash and in
   the ledger (Dr drawer / Cr receivable). With no open shift it is refused.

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

1. Revoke the relay device. The revoked relay gets 401. Its leased jobs are not re-queued: when their lease (60 s) runs
   out they turn `uncertain` and wait in print health for a person to confirm or reprint them (ADR-S096 C1,
   `docs/spec/pos.md` W2 item 4). Jobs still queued go to the branch's other relays.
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

## 7. Scripted drill (non-production stack)

`tools/demo-data/restaurant/drill.py` runs §2–§6 through the HTTP API. For each step it prints PASS, FAIL or SKIP with
evidence (ids, counts, amounts), and it exits non-zero when any step fails. It needs only the Python 3 standard library.

**Never run it on production.** It sells, voids, splits, closes a shift and kills the API process. It refuses port 3001
and any host that is not loopback, unless `--i-know-this-is-not-production` is passed. Use a copy of the database on
its own port with its own API process, after `run.py --confirm DEMO --restaurant-mode` with server printers.

```bash
cd tools/demo-data/restaurant
# Fake ESC/POS printers: each job is saved as DIR/<port>-<n>.bin; --stuck accepts no connection (a hung printer).
python3 drill.py serve-printer 9101 /tmp/printers &   # kitchen
python3 drill.py serve-printer 9102 /tmp/printers &   # bar
python3 drill.py serve-printer 9103 --stuck &         # for §2.5
ERP_BASE=http://127.0.0.1:3021/api/v1 DRILL_PASSWORD='<drill users password>' python3 drill.py --confirm DEMO \
  --psql "docker exec <db container> psql -U postgres -d erp" --printer-dir /tmp/printers \
  --kitchen-down '<stop the 9101 printer>' --kitchen-up '<start it again>' \
  --slow-printer 127.0.0.1:9103 --api-restart '<kill -9 the API, then start it>' \
  --replica2 http://127.0.0.1:3022/api/v1 --replica2-start '<start replica 2>' --replica2-stop '<stop it>' \
  --ingredient <tracked product id with stock in the POS warehouse> [--steps 2.1,2.2,...]
```

- **Users.** The drill uses these accounts, which share one password:

  | Account | Role in the drill |
  |---|---|
  | admin | setup |
  | manager | approvals (the drill sets an override PIN) |
  | john | waiter 1 |
  | peter.okello | waiter 2 |
  | sarah | cashier |
  | chef | KDS |

  `--waiter2-email` puts another user in the second waiter's place (they need `pos:checkout` and `pos:void`).
  `--cashier-email` puts another user on the till. When that user is the manager, the admin approves the close, and
  the drill gives the admin the reversed manager PIN.

  Login is limited to 10 per 5 minutes per address, so the drill caches the tokens next to the seed state file (mode
  0600) and refreshes them.
- **Fixtures.** The drill creates these once and records them in `drill-state.<ORG>.json`:
  - a DRILL register;
  - a tracked "DRILL sirloin steak" whose recipe is one unit of `--ingredient`, because §2.11 needs stock to move;
  - a DRILL service product (walk-in, offline and refund sales);
  - for §2.5, a DRILL printer, station and dish on the stuck printer.
- **Re-runs.** Each run takes the next free table, starting from T101. An interrupted run leaves its shift open, and
  the next run continues that shift.
- **Service charge.** §2.12 saves the old service-charge setting in the drill state and restores it at the end. If a
  run is interrupted, the next run's setup restores it.
- **Missing options.** A step whose option is not passed is skipped:
  - `--psql` turns on the read-only SQL checks (stock, GL, payments, print jobs, dead letters);
  - the printer and restart commands turn on §2.4, §2.5 and §5.

| Step | What the drill checks |
|---|---|
| 2.1 | The shift opens. The KDS and the waiter open their streams with one-time stream tickets (`hello` with `listening=true`); a reused ticket gets 401. |
| 2.2–2.3 | Nothing goes to the kitchen on save. Sending course 1 prints one kitchen KOT (soup only) and one bar KOT (juices), creates KDS tickets, and signals in under 2 s. |
| 2.4 | With the printer down, the job is `queued` with its error and listed in print health. A retry prints exactly one ticket, and no KDS line is duplicated. |
| 2.5 | The API is killed while the job is `printing` (stuck printer). After the restart the job is `uncertain` and not re-sent. A retry gets 409 and a waiter's reprint gets 403. The COPY prints once and the original becomes `superseded`. |
| 2.6 | The KDS "ready" signal reaches the waiter's stream. The signal and the ticket are labelled with the table (`T101 · ORD-…`). |
| 2.7 | Two saves race with the same version: one gets 201, the other 409. Nothing is lost, and the loser reloads and re-adds its item. |
| 2.8 | Equal split in 3, paid by card plus cash with change. Every share and every change amount is in whole currency units (35,000 → 11,667 / 11,667 / 11,666). The shares add up to the tab, and invoices = allocations = the bill. |
| 2.9 | Parallel settles with different keys record one payment. With the same key: one payment, and the replay returns the same result. |
| 2.10 | Hold an order, serve another customer, recall the hold once, and settle it. |
| 2.11 | Void after fire: without a PIN it gets 403. With a PIN it works and a replay changes nothing. One kitchen-waste ledger row; stock consumed once. |
| 2.12 | Service charge: the drill turns it on (10 %, taxable, dine-in) and restores the old setting afterwards, even after a failure. It uses the default sales tax, or the first VAT when none is set. A table bill shows the charge on the quote, the pre-bill and the invoice line (account 4150), in whole UGX; the GL has Cr 4150 = the charge and Cr VAT = the tax on it. A takeaway walk-in gets no charge. Refunding 1 of 2 items reverses half the charge (`refundedQty` 0.5). |
| 2.13 | Tips. A cash tip: 40,000 handed for 26,000 with a 5,000 tip gives 9,000 change; the drawer grows by bill + tip; GL Dr drawer / Cr 2190. Replaying the same key records one tip. A card tip: Dr card account / Cr 2190, drawer unchanged. A tip on a split bill. Invoices exclude tips; X `tipsCollected` grows by the tips and `salesTotal` by the bills only. |
| 2.14 | The manager (`cash_session:cash_out`) pays out the outstanding tips on the cashier's shift; the cashier, without that permission, gets 403. One unit more than outstanding is refused (400); the exact amount posts Dr 2190 / Cr drawer, expected cash drops by it, and 2190 for the shift nets to 0. Then close the shift (the manager approves leaving card and MoMo uncounted). Z tenders = payments by tender, net of refunds. Z shows the tips collected and paid out with 0 outstanding, and `serviceChargeTotal` = the service-charge lines of the shift's invoices. |
| 7.1 | Stock badge (W3): `GET /pos/stock-levels` lists the tracked steak with servings = the ingredient left at the till's stock location (on hand less reserved); a dish that is not stock-tracked gets no figure. |
| 7.2 | Merge and void (W3): one table is merged into another, a line of the merged order is voided with a manager PIN and the table is settled. One invoice of the lines that were left, paid in full; the merged-away order can no longer be settled; both tables are free. |
| 7.3 | Safe drop and bank deposit from the till (W3): the drop targets list the safes and banks without balances; a pay-out without a manager is refused; with the manager's PIN the drop posts; the cashier banks cash alone; expected cash falls by both. |
| 3 | The device is enrolled and gets `devicePrefix` on pull. Two `sale.checkout` ops numbered `OFF-<prefix>-<seq>` are applied; the replay answers `replayed`; each sale is in the shift once. |
| 4 | A branch relay pulls and acks. Two relays pulling in parallel never get the same job. A branch-B relay sees and acks nothing of branch A. A revoked relay gets 401, and its leased jobs end `uncertain` and listed in print health. |
| 5 | Replica 2's stream gets replica 1's signal in under 2 s. After replica 2 restarts, the old ticket gets 401, and a new ticket gets `hello` and then signals. |
| 6 | Each shift invoice has a balanced journal equal to its total. Allocations = invoices and Z = payments. Service-charge lines = GL Cr 4150 on sales = Z, and the refunded share = GL Dr 4150 on refunds. Tips: `PosTip` collected / paid out = Z, and 2190 for the shift = collected − paid out (0). No print job is left failed or uncertain, and no dead letter is open on the drill device. |

Since W3, §2.5 also checks that the unconfirmed ticket raises the `pos_print_failed` alert once (when the alerts module
is on, `ENABLE_ALERTS=true`), and §6 checks that the drawer's ledger balance equals the cash counted at close after the
drop and the deposit. The float of a new shift is read from the drawer's ledger when `--psql` is given.

**Still manual:**
- paper legibility on a real printer;
- in the browser: the terminal's print banner, the "queued" toast and the "Ready" badge;
- a browser till offline across a reload (§3.1–3.2), and the update prompt (§3.4);
- the Android relay and `tools/print-relay` on real hardware;
- a real load balancer for §5;
- the More dialog on the till (Cash In, Cash Out, No sale, Safe drop, Bank deposit) and the stock badge on the tiles,
  in a browser.

## Go / no-go

| Gate | Evidence | Go when |
|---|---|---|
| No silent failure | §2.4, §2.5, print banner / Printers page | every unprinted ticket was visible and retryable |
| No financial inconsistency | §2.8–2.9, §3, §6, §7.2–7.3 | one payment per bill; Z = payments = GL; drawer ledger = counted cash |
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
- [x] Known bug accepted or fixed (scripted drill, 2026-11-30): "split equally" gave bills in fractions of a shilling
  (35,000 UGX / 3 = 11,666.662 + 11,666.662 + 11,666.676). **Fixed in PR #120**: shares are rounded to the currency
  decimals and the last bill takes the remainder (11,667 / 11,667 / 11,666). The drill's §2.8 checks for this.
- [ ] Database backup taken and rollback build ready (§0).

**Not in this pilot:**
- split by seat and shared Android table tabs (deferred)
- EFRIS fiscal receipts (deferred)

Do not pilot a customer whose bill needs these.
