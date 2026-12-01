# Inventory integration audit and production plan (IIP) — 2026-11-30

| | |
|---|---|
| Audited code | `main` 9a6bd5d6 (live). 148 commits since the IPR merge 0f3b651b: ADR-S094 centralized sales, ADR-S095 retired cash sales, POS restaurant W1–W8. |
| Method | Read-only review by 5 reviewers: sales, POS and sync, engine and P2 backlog, other modules and GL, web/ops/features. The integrator re-traced every finding marked ✔ in code. No tests were run for the audit. |
| Verdict | **No P0.** The IPR engine fixes still hold, and the sales, procurement, manufacturing, repair and close paths are sound. There are **10 P1s**: 7 at the new POS-restaurant and sales-return seams, 3 older ones. There are about 25 P2s and 10 enhancement gaps. |
| Owner request | "make the inventory management production ready, enhance it, check it, and make sure it integrates well with other modules." |
| Numbering | Migrations V750–V759 are reserved; V746–V749 are left free for parallel work. ADR-S101 is reserved if a decision needs an ADR. |

The closure rule is unchanged from the IPR. A finding is closed only when all of these are recorded:
1. root cause;
2. fix commit;
3. a regression IT that fails on `main` 9a6bd5d6;
4. a workflow IT;
5. the integrity report green after the scenario;
6. the GL tie-out green;
7. independent review.

## Findings register

### P1

| id | Area | Finding | Evidence | Stage |
|---|---|---|---|---|
| P1-A ✔ | POS | After a split bill is settled, the source tab can still be voided, cancelled, merged, moved or table-split. Its items are then wasted or billed and issued a second time (revenue, COGS and stock doubled). | `PosOrdersService.java:1359` `assertEditable` has no split-bill check; the guard exists only in saveTab, settle, generateInvoice and absorb | J1 |
| P1-B ✔ | POS | Voiding the unfired part of a partly fired line wastes units that were never cooked. The void count treats voided units as unfired, but the waste quantity is `asked.min(firedQty)`. Nest has the same bug, so the fix is a **deviation**. | `PosOrdersService.java:593-616`, `:542` | J1 |
| P1-C | Beverage | Submitting a bottle count does not drain pending POS stock jobs and has no late-count correction, so a sale that posts later is deducted twice. | `BeverageCountService.java:476-519`; `StockService.correctLateCountRows` matches only `InventoryCountSession` | J3 |
| S1 ✔ | Sales return | Inspection (scrap, quarantine, damaged, reject) moves the oldest serial or lot, not the one returned. Under `serialPolicy=required` the return is stuck in `received`. A reject is an unlinked issue, so later returns are refused. | `SalesReturnService.java:599-618` | J2 |
| N1 ✔ | Sales return | A return of a product sold in several variants cannot be credited: the credit-note line has no variant, so the credit fails with "Choose a variant". | `SalesReturnService.java:774-779` | J2 |
| N2 ✔ | Security | The sales-return receive and inspect steps never check location scope. A branch-restricted user can move stock into another branch's warehouse. | `SalesReturnService.java:361, 594` (no `LocationScope` in the file) | J2 |
| N3 ✔ | Offline | An offline stock-out that goes negative while negative stock is disallowed gets 400 and is dead-lettered. The "flag, don't refuse" code after it never runs. | `SyncPushService.java:1141-1149`; `DirectStockService.java:211-215` | J3 |
| OI-1 ✔ | GL | Fleet tyre, project, quarry and quality-decision issues post the journal rounded to cents, while the ledger keeps 6 decimals. The drift per product passes the 0.01 tolerance and blocks period close. | `FleetTyreService.java:532-533`; `ProjectCostService.java:170-181`; `QuarryExplosiveService.java:486`; `QualityDecisionService.java:273, 285` | J4 |
| N8 | Invoicing | A lot-tracked manual invoice can issue from another branch's warehouse. `lotWarehouse` searches the whole org and ignores the variant. | `InvoiceGoodsService.java:126-145` | J4 |
| P2-1 | POS | ATP checks and POS reservations use the default warehouse, not the till's location. Under strict mode an offline checkout (already paid) is dead-lettered. | `PosInvoiceService.java:488-490, 693-697, 1814` | J1 |

### P2

**J1 POS**
- P2-2: kitchen waste skips combo, modifier and paid-extra components, and books at the wrong location when the tab has no session (`KitchenWaste.java:174-177, 246-282`).
- X-6: an online restock refund is refused while the sale's stock job is pending, and forever once the job is `abandoned` (`PosInvoiceService.java:1404-1411, 1207-1214`).
- P2-4: an offline `tab.settle` does not run under `OfflineReplay` (`SyncPushService.java:878-885`).
- P2-5: there is no integrity check for "POS invoice with stock lines but no job and no issue".
- X-10: if a kitchen-waste failure row cannot be written, the failure is only logged.
- `double` quantities are passed to `KitchenWaste.Line`.

**J2 Sales returns**
- S2: a quarantine transfer is flagged by `unlinked_restocks` (false positive).
- S3: lock order. Fleet dispatch, POD and load return lock the trip, then stock, then the SO lines. Inspect locks stock before the lines. This can deadlock and show up as a 409.
- S4: `invoice_undelivered` misreads sales-order invoices that have a product-less undelivered credit.
- S5: the revenue deferral subtracts credited returns while the accrual subtracts received ones. A return received but not closed keeps its revenue while its COGS is already reversed. **Policy question.**
- A generic `/credit-notes` credit against an SO invoice writes no `SalesInvoiceLink`.
- F10 closed by N2.

**J3 Counts, offline and engine**
- C-4: count and adjustment deltas ignore strict negative stock (`StockService.java:1155-1158, 1199-1204`).
- S6: an adjustment line naming a lot is measured against the whole cell (`StockDocService.java:609-611, 720`).
- S10: a count adjustment can be reversed while its session stays submitted.
- S8: a pending stock-out cannot be cancelled.
- S12: no size limits on the count DTOs.
- N15 / M-17: a draft GRN is dated at creation, so the backdate limit refuses it after 7 days.

**J4 Other modules and GL**
- OI-2: a fleet work-order part reversal restocks with no link, lot or serial, at line cost (`FleetWorkOrderCostService.java:326-333`) ✔.
- OI-3 / M-10: a quarry extraction reverse is not strict on hand.
- OI-4: the integrity catalogue does not list the `*_reversal` kinds.
- X-7: the rental serial is only preferred, not pinned (`RentalPostingService.java:171-174`).
- F7 / M-20: the RTV location and lot are wrong when a return consumed receipts in two warehouses.
- GL-9: a revaluation journal is dated at `revaluationDate` but valued on today's quantity, with no date limits.
- C-6: reversing a FIFO revaluation flattens the lots.
- LK-2: GRN reverse does not take the supplier lock.
- LK-4: inline `followOrder` during dispatch.
- N19: legacy cash-sale rows in un-cleared orgs.

**J5 Web and ops**
- D1 ✔ (P1 usability): Stock Levels shows the first 25 products only, with no pager (`InventoryItemsPage.tsx:73-84, 236`).
- D2: adjustment and transfer lists are capped at 500 with no notice.
- D3: Locations write buttons are not permission-gated.
- D4: the Warehouse page shows a skeleton forever on error.
- D5: raw quantity formatting and no unit column.
- D6: Stock Levels lists services and fees.
- D7: three min-stock systems, and the inventory replenishment page has no menu entry.
- D8 ✔: no ledger index on `batchId` or `serialId`, plus redundant indexes.
- D9 / S-9: `/inventory/stats` loads every product into Java and is polled every 30 s.
- N18: the feature-risk map still promotes 7 fixed items as go-live blockers.
- S-10: reports are not paged.

### Enhancements (J6), ranked by value ÷ effort

| # | Enhancement | Value | Effort |
|---|---|---|---|
| E1 | Lots & Serials tab on the item page, plus a "where is serial X" lookup (G2) | High | Low |
| E2 | Alert for expiring lots, with a configurable days threshold (G3) | High | Low |
| E3 | Product-master CSV/Excel import with preview, validation and idempotency (G1) | High | Med |
| E4 | Barcode-scan input on the count, adjustment, transfer and waste screens (G5) | Med | Low |
| E5 | Printable count sheet; CSV export on Stock Levels, Ledger and Counts (G6) | Med | Low |
| E6 | Lot / prep-date / use-by label templates, PDF and ZPL (G4) | Med-High | Med |
| E7 | Serial capture on PO/GRN receipt (F8), so `serialPolicy=required` works end to end | Med | Med |
| E8 | Scheduled ABC refresh and cycle-count due alerts (G8) | Med | Low |
| — | Not planned: drop-ship (G10), automatic pick-order creation (G7), merging the two reorder engines (D7, needs an owner decision) | | |

## Stages (one PR each, base `main`, branch `phase/IIP-<stage>`)

| Stage | Scope | Exit condition |
|---|---|---|
| J1 POS ↔ stock | P1-A, P1-B, P2-1, P2-2, X-6, P2-4, P2-5, X-10 | A red → green IT per finding; integrity and GL tie-out green after split, void, merge, refund and offline scenarios; `PosSaleIT`, `PosVoidWasteStockIT`, `PosResilienceW6IT` and sync ITs green |
| J2 Sales returns | S1, N1, N2, S2, S3, S4, S5 (after sign-off), SO credit-link | Serial, lot and variant return ITs; scope 403 IT; a deadlock race IT for fleet POD against a return; integrity green |
| J3 Counts / offline / engine | P1-C, N3, C-4, S6, S10, S8, S12, N15 | Bottle count with pending and late jobs; offline negative stock-out flagged; strict negative-stock IT |
| J4 Cross-module GL | OI-1, OI-2, OI-3, OI-4, N8, X-7, F7, GL-9, C-6, LK-2, LK-4 | Odd-cost ITs show the per-product GL tie-out is exact; linked reversal ITs; the period close passes |
| J5 Web / ops | D1–D9, N18, S-10, migration V750 (ledger indexes) | Web typecheck and tests; screen checks in DEMO; `EXPLAIN` on the trace query |
| J6 Enhancements | E1–E8 | Route, screen, IT and web test per feature; DEMO demo data |

The order is J1 → J2 → J3 → J4 (correctness, with J1 first because DEMO now runs restaurant mode), then J5, then J6.
Each PR states which tests ran; the full build is left to CI.

## Owner sign-off items

| # | Question | Recommended |
|---|---|---|
| 1 | P1-B: waste only the fired units that were actually voided. This deviates from Nest. | Yes |
| 2 | S5: count a return as received (not as credited) when deferring revenue, so revenue and COGS move together. | Yes (received) |
| 3 | N3 / P2-1: an offline stock-out or checkout that goes negative under strict mode is accepted and flagged, never refused. This matches ADR-S083 S4. | Yes |
| 4 | D7: keep both reorder engines for now and only add the menu entry, or merge them into one. | Menu entry now; merge later |
| 5 | Merge and deploy: as before, only on the owner's word. | — |

Owner answers (2026-11-30): build all of J1–J6; items 1–4 approved as recommended.

## Build status (2026-12-01)

All stages are built on `phase/IIP-j1` … `phase/IIP-j6` and integrated on `phase/IIP-int`, together with the
independent-review fixes (R1). Evidence per stage: [J1](iip-evidence/J1.md), [J2](iip-evidence/J2.md),
[J3](iip-evidence/J3.md), [J4](iip-evidence/J4.md), [J5](iip-evidence/J5.md), [J6](iip-evidence/J6.md),
[R1](iip-evidence/R1-review-fixes.md). Migrations V750, V752–V756 (V751 unused).

| Stage | Result |
|---|---|
| J1 POS ↔ stock | P1-A, P1-B, P2-1, P2-2, X-6, P2-4, P2-5, X-10 fixed; `IipJ1PosStockIT` red → green |
| J2 Sales returns | S1, N1, N2, S2, S3, S4, S5 fixed; the generic credit note with restock on an SO invoice is refused (owner review); `SalesReturnStockIT` red → green |
| J3 Counts / offline / engine | P1-C, N3, C-4, S6, S10, S8 (new route), S12, N15 fixed; `IipCountsEngineIT`, `NegativeStockPolicyIT` red → green |
| J4 Cross-module GL | OI-1, N8, OI-2, OI-3, OI-4, X-7, F7, GL-9, C-6, LK-2, LK-4 fixed (V752); 12 regression tests red → green |
| J5 Web / ops | D1–D9, N18 fixed (V750); S-10 deferred (would change the report response shape: needs an owner-approved design) |
| J6 Enhancements | E1–E8 built (V753, V754); not in Nest, listed under "IIP enhancements" in `docs/spec/inventory.md` |
| R1 Review fixes | An independent review of J1–J4 found no P1. Its 2 P2s and 8 P3s are fixed (V755, V756): returns closed as replacement/none no longer stay deferred; historical fleet `reversal_in` rows no longer fail `unlinked_restocks`; a part-paid split tab is no longer stuck; plus 7 smaller fixes |

**Tests run.** Each stage's targeted classes plus the touched-area ITs (CLASS lines are in the evidence files). On the
integrated branch:
- the R1 combined regression set (22 classes);
- `ApplicationIT`, `InventoryIT` (auth matrix, 156 routes), `ProcurementIT`, `PoBillApplicationIT`;
- the J6 feature ITs, the alerts, labels and procurement-readiness ITs;
- `ArchitectureTests` and `ModularityTests`;
- web: typecheck clean, vitest 42 files / 327 tests passed, i18n check passed.

The full `./gradlew build` was not run locally; CI runs it.

**Not done yet:**
- browser check in DEMO of the new and changed screens;
- race ITs for LK-2 and LK-4 (lock-order changes only);
- a read-only query on live DEMO for historical unlinked `*_reversal` rows before deploy;
- the owner's reviewer sign-off (closure step 7, second half).

**Deviations (approved by the owner on 2026-12-01):**
- P1-B kitchen waste;
- C-4 strict adjustments;
- S8 stock-out cancel route;
- S10 count-reversal refusal;
- N15 GRN draft dating;
- J2 credit-note refusal;
- R1 split-tab void rule;
- J4 notes (project WIP sub-cent, GL-9 "moved after date" refusal, LK-4 after-commit re-plan);
- J5 `stockOnly` parameter;
- all J6 enhancements, including the E7 `serialNumbers` field on goods-receipt lines.

Each is recorded under Deviations in its `docs/spec/*.md`.

## Go-live gates (2026-12-01, after deploy)

Evidence: [G-gates-2026-12-01](iip-evidence/G-gates-2026-12-01.md).

| Gate | Status |
|---|---|
| Browser pass (live DEMO) | 26/26 resolved pages error-free. Detail pages and interactive flows still need a manual pass |
| LK-2 / LK-4 proofs | `IipLockOrderRaceIT`: red (deadlock) with the fixes reverted, 4/4 green with them |
| Recovery drill | Trial balance, integrity and valuation identical on a restored copy |
| Parity harness | N/A on this host (no Nest reference server) |
| Data (DEMO) | Owner decision on the 2 zero-value negative quants of untracked products, and on the 3 promoted P2s (X-9, F5, S13) |
| Sign-off | Owner and reviewer: 20 IPR items, IIP closure step 7 |
