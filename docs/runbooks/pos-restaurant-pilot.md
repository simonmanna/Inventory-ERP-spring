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
8. **Split.** Split T101 equally three ways. Settle one third by card from the till and two thirds by cash. Change is
   shown correctly.
9. **Double settle.** On a new table, press Pay on T1 and on the till together, with different keys. Exactly one payment
   and one invoice are recorded; the other side is refused.
10. **Hold / recall.** Take a walk-in takeaway order, Hold it, serve another customer, then recall and settle the held
    order.
11. **Void after fire.** Void the steak with a manager PIN and reason "Dropped". It appears in kitchen waste, and stock
    shows the ingredients consumed once.
12. **Close shift** with blind close (if the capability is on). The Z-report matches the payments.

## 3. Offline drill (web till)

1. Unplug the till's network mid-shift. Sell two takeaway orders. Receipts show `OFF-<device prefix>-<seq>`.
2. Reload the page while offline. The cart and the queued sales survive.
3. Reconnect. Both sales sync, get final numbers, and appear once in the shift.
4. Deploy a new web build during the shift. The till shows "An update is ready — it installs after this sale". It never
   reloads with items in the cart or a payment pending.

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

  Login is limited to 10 per 5 minutes per address, so the drill caches the tokens next to the seed state file (mode
  0600) and refreshes them.
- **Fixtures.** The drill creates these once and records them in `drill-state.<ORG>.json`:
  - a DRILL register;
  - a tracked "DRILL sirloin steak" whose recipe is one unit of `--ingredient`, because §2.11 needs stock to move;
  - a DRILL service product;
  - for §2.5, a DRILL printer, station and dish on the stuck printer.
- **Re-runs.** Each run takes the next free table, starting from T101. An interrupted run leaves its shift open, and
  the next run continues that shift.
- **Missing options.** A step whose option is not passed is skipped:
  - `--psql` turns on the read-only SQL checks (stock, GL, payments, print jobs, dead letters);
  - the printer and restart commands turn on §2.4, §2.5 and §5.

| Step | What the drill checks |
|---|---|
| 2.1 | The shift opens. The KDS and the waiter open their streams with one-time stream tickets (`hello` with `listening=true`); a reused ticket gets 401. |
| 2.2–2.3 | Nothing goes to the kitchen on save. Sending course 1 prints one kitchen KOT (soup only) and one bar KOT (juices), creates KDS tickets, and signals in under 2 s. |
| 2.4 | With the printer down, the job is `queued` with its error and listed in print health. A retry prints exactly one ticket, and no KDS line is duplicated. |
| 2.5 | The API is killed while the job is `printing` (stuck printer). After the restart the job is `uncertain` and not re-sent. A retry gets 409 and a waiter's reprint gets 403. The COPY prints once and the original becomes `superseded`. |
| 2.6 | The KDS "ready" signal reaches the waiter's stream. |
| 2.7 | Two saves race with the same version: one gets 201, the other 409. Nothing is lost, and the loser reloads and re-adds its item. |
| 2.8 | Equal split in 3, paid by card plus cash with change. Each share is in whole currency units, and invoices = payments = the bill. |
| 2.9 | Parallel settles with different keys record one payment. With the same key: one payment, and the replay returns the same result. |
| 2.10 | Hold an order, serve another customer, recall the hold once, and settle it. |
| 2.11 | Void after fire: without a PIN it gets 403. With a PIN it works and a replay changes nothing. One kitchen-waste ledger row; stock consumed once. |
| 2.12 | Close the shift (the manager approves leaving card and MoMo uncounted). Z-report tenders = payments by tender. |
| 3 | The device is enrolled and gets `devicePrefix` on pull. Two `sale.checkout` ops numbered `OFF-<prefix>-<seq>` are applied; the replay answers `replayed`; each sale is in the shift once. |
| 4 | A branch relay pulls and acks. Two relays pulling in parallel never get the same job. A branch-B relay sees and acks nothing of branch A. A revoked relay gets 401, and its leased jobs end `uncertain` and listed in print health. |
| 5 | Replica 2's stream gets replica 1's signal in under 2 s. After replica 2 restarts, the old ticket gets 401, and a new ticket gets `hello` and then signals. |
| 6 | Each shift invoice has a balanced journal equal to its total. Allocations = invoices and Z = payments. No print job is left failed or uncertain, and no dead letter is open on the drill device. |

**Still manual:**
- paper legibility on a real printer;
- in the browser: the terminal's print banner, the "queued" toast and the "Ready" badge;
- a browser till offline across a reload (§3.1–3.2), and the update prompt (§3.4);
- the Android relay and `tools/print-relay` on real hardware;
- a real load balancer for §5.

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
- [ ] **Offline partial-save recovery: open gap.** A stepped `sale.checkout` that fails after part of it was saved
  (`PARTIAL_COMMIT`) is covered only at the sync-ledger level, with no end-to-end test. Before go-live, either:
  - add a test-only fault hook and an end-to-end IT, or
  - the owner accepts the gap and the supervisor recovery steps are rehearsed in the offline drill.
- [ ] Service-charge tax treatment confirmed by the owner (only if service charge is enabled; not built yet).
- [ ] Known limitation accepted: loyalty points and customer tabs post no GL (Nest behaviour).
- [ ] Known bug accepted or fixed: store credit cannot be issued again once a customer's balance has reached 0 (409).
- [ ] Known bug accepted or fixed: a customer tab settled to 0 cannot be opened or charged again (409).
- [ ] Known bug accepted or fixed (scripted drill, 2026-11-30): "split equally" gives bills in fractions of a shilling.
  For example, 35,000 UGX split 3 ways gives 11,666.662 + 11,666.662 + 11,666.676. The invoices, cash payments,
  change (1,333.338) and the drawer's expected cash carry those fractions.
- [ ] Database backup taken and rollback build ready (§0).

**Not in this pilot:**
- service charge and tips (decided, not built)
- split by seat and shared Android table tabs (deferred)
- EFRIS fiscal receipts (deferred)

Do not pilot a customer whose bill needs these.
