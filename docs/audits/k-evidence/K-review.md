# K-review: independent review findings on K1–K4 (2026-12-01)

Branch `phase/K-review` (based on `phase/K-int`). No migration (V778 unused), no ADR, no new route. Owner additions of
2026-12-01 applied:
- the unified check counts every reservation type;
- the measure runs under the cell locks;
- POS sales accept and flag;
- R4 changes the register only;
- the N3 behaviour is documented, not changed.

Spec: `docs/spec/inventory.md`, sections "K-review" and deviation 74 (N3); `docs/spec/inventory-accounting-policy.md`
row P11 (N3).

Red runs were made with the fix files copied to the scratchpad, reverted in place, run, and copied back. `git stash`
was not used. Reading `build/` is blocked, so the red column gives the failing assertion: the test line plus what it
checked.

## Findings

| # | Verdict | Root cause | Fix | Regression IT | Red (unfixed code) | Integrity / GL asserted |
|---|---|---|---|---|---|---|
| R1 (P1) | confirmed (fix 359293ab) | Each guard measured one reservation type. The processing / repair guard used `onHand − processing − repair`. The sales guard used `onHand − sales`. Their sum was never checked, so two types could be promised the same units | `StockService.held()` reads every active reservation at the cell by type (sales, processing, repair, other), excluding holder ids, under the L4/L5 cell lock. `requireFree` layers processing → repair → other → sales; the first layer the move does not fit beside names the refusal. The three existing messages are kept verbatim; one is new: `... reserved for other documents <r> ...`. The same function serves the engine issue, the transfer path and `assertNotReservedForSalesOrders`. Holders: repair part = part id; production consume and stage material = order id; POS drains = invoice id; sales delivery = its line (as before) | `KReviewIT.mixedSalesAndRepairOnOneCell` | `KReviewIT.java:171`: the direct stock-out of 5 should be refused (400), but it went through | yes (strict, report-only included) |
| R2 (P2) | confirmed (fix 359293ab) | The flag measured sales reservations only. The gating `reservations` carve-out set aside only `sales_order_line` | The flag measures every type (reason names them; payload adds per-type amounts). The report-only `reservations_overdrawn` check now covers sales, repair and processing reservations. The gating carve-out takes the larger of the sales overdraw and the open `reservation_overdrawn` quantity at the cell | `KReviewIT.posSaleOverRepairReservation`, `posSaleOverSalesAndRepairReservations` | `:200` and `:219`: "exactly one reservation_overdrawn", but none was raised | yes (the expected `reservations_overdrawn` report-only row is allowed) |
| R3 (P2) | confirmed (fix 359293ab) | `reserveFromStock` and `issuePart` never called `LocationScope.assertAllowed` | `scope.assertAllowed` in `StockReservationService.reserveFromStock` and in `RepairPartsService.issuePart` (server side) | `KReviewIT.repairPartsFollowBranchScope` (reserve and issue: 403 at another location, 201 in their own) | `:249`: expected 403, got 201 | yes |
| R4 (P2) | confirmed (fix 359293ab) | `postProductionVariances` got the last Complete's quantity and value only | Pass `qtyProducedBase + partials.quantityBase()` and `outputValue + partials.wipCredit()`. The residual (journal) is unchanged | `ManufacturingLifecycleIT.partialOutputStandardVarianceRegister` (partial + complete register = one complete) | `ManufacturingLifecycleIT.java:549`: register maps differ | yes (`green()`: integrity, GL, WIP) |
| R5 (P2) | **not real, no change** | For `operation = manufacturing`, `QcGate.onCompleted` does not read the line quantities. It closes the pre-completion checks; their `coveredQty` comes from `sync` at the planned quantity. It quarantines `failedQty` from the check, and uses the lines only in `withBatch` to pick a batch. Lines generate checks only for `receipt` (POST phase) | none | none | n/a | n/a |
| R6 (P2) | confirmed (fix 359293ab) | `issuePart` consumed the reservation (L6) before `stock.issue` took L4/L5 | The issue runs first with `honourReservations(List.of(partId))`, then `consume` | covered by `mixedSalesAndRepairOnOneCell` (consumed after the issue, not counted against itself) and the race below | see R1 | yes |
| R7 (P2) | confirmed (fix b1fb380c) | The product picker loaded a single page (500) and the screen had no variant picker | `RepairOrderDetailPage`: server-searched `useProductSearch` (with a footer when there are more matches) plus `VariantSelect`. Reserve sends `variantId` and is disabled until a variant is chosen. The reserve body is a map that already reads `variantId` | web: `pnpm web:typecheck`, `pnpm web:i18n` pass | n/a | n/a |
| N1 | confirmed (fix 359293ab) | Javadoc stranded above another method | moved | – | – | – |
| N2 | confirmed (fix 359293ab) | location / product names were read without `organizationId` | `locationName()` and the product-name read are filtered by org | – | – | – |
| N3 | owner-approved as built | – | documented only (shared expiry key; a reason mapping wins over the ADJUSTMENT_GAIN/LOSS rule) | – | – | – |

Required extra ITs:
- **Release:** `KReviewIT.repairReservationsAreReleased`. Delete, cancel and close each restore ATP; integrity is green after each. This passed on the unfixed code too; the release existed since K4.
- **Fulfilment:** `ProcessingIT.salesOrderDeliversBesideRepairAndProcessing`. A sales order, a repair part and a draft job share a cell. The back office is refused beyond what is free. The sales order delivers its 6 and the part issues its 5. Red at `ProcessingIT.java:438`: the stock-out of 5 should be refused, but it went through.
- **Race:** `KReviewIT.backOfficeIssuersRaceForFreeUnits`. Over 5 rounds, a repair issue and two direct stock-outs race on a cell holding a sales reservation of 6 and a part of 2 (free: 2). Each round: no deadlock or 409; the part issues; exactly one stock-out succeeds; on hand ends at 6; no flag; integrity and GL green. Red at `KReviewIT.java:333`: the repair issue was refused on the unfixed code, because both stock-outs fitted the single-type guards.

Red run:
```
CLASS com.inventoryerp.inventory.audit.KReviewIT: 6 run, 1 passed, 5 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ManufacturingLifecycleIT: 1 run, 0 passed, 1 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ProcessingIT: 1 run, 0 passed, 1 failed, 0 skipped
```

Green run (fresh DB 5778):
```
CLASS com.inventoryerp.inventory.audit.KReviewIT: 6 run, 6 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ManufacturingLifecycleIT: 16 run, 16 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ProcessingIT: 20 run, 20 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.fleet.DeliveryResidualsIT: 3 run, 3 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryIntegrityIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryIntegrityP0IT: 16 run, 16 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.K1SalesReservationsIT: 4 run, 4 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.K4RepairBinsIT: 3 run, 3 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.StandardUnitsYieldIT: 1 run, 1 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosSaleIT: 14 run, 14 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.procurement.PurchaseReadinessReturnsIT: 10 run, 10 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.qualitycontrol.QualityControlFlowIT: 14 run, 14 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.repair.RepairIT: 12 run, 12 passed, 0 failed, 0 skipped
```

Second batch (reservation-adjacent, same DB):
```
CLASS com.inventoryerp.fleet.FleetFuelIT: 10 run, 10 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.StockReservationOverviewIT: 3 run, 3 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IipJ1PosStockIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.InventoryAuditConcurrencyIT: 8 run, 8 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IprPosRefundRestockIT: 6 run, 6 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IprReview1IT: 11 run, 11 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ManufacturingResidualsIT: 13 run, 13 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.rental.RentalStockLifecycleIT: 4 run, 4 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sales.SalesAtpIT: 4 run, 4 passed, 0 failed, 0 skipped
```

Architecture suites (`./gradlew test --tests`):
```
CLASS com.inventoryerp.ArchitectureTests: 6 run, 6 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.ModularityTests: 2 run, 2 passed, 0 failed, 0 skipped
```

Web: `pnpm web:typecheck` passed; `pnpm web:i18n` passed (untranslated-phrase warnings only, as before).

Lock levels:
- **Issue:** L4 advisory → L5 `StockItem` (engine) → measure → ledger. The repair reservation consume (L6) comes after the issue.
- **Reserve:** `reserveFromStock` takes L4 → L5 → L6 upsert, then measures in the same transaction.
- **Integrity checks:** read-only.

## Open / unverified
- **Processing jobs** still consume their input reservations (L6) before the stage issue (L4/L5). The same pattern R6
  fixed for repair, but outside the review's scope; not changed.
- **Behaviour change (all types counted).** Manual, production-order and POS-bill reservations now refuse back-office
  issuers that honour reservations. Production consumption, stage materials and POS drains pass their own document as
  holder.
  - `assertNotReservedForSalesOrders` passes no holder. That is safe for invoice issues and non-sales-order deliveries,
    which hold no reservation of their own.
  - Not covered: a fleet delivery of a POS order whose bill reservation is still active would be refused by its own bill
    reservation.
- **R2 carve-out.** The gating carve-out for non-sales types follows the open `reservation_overdrawn` flags.
  Resolving a flag while the cell is still over-reserved turns the gating check red; this is intended.
- **Unrun / CI-only paths.** ITs that read `StockReservation` / `InventoryBatch` with plain jdbc in `ProcessingIT`
  follow that class's existing pattern; their behaviour under CI RLS was not checked locally.
- **Full build.** It did not run.

## Second review (2026-12-01)

Owner principle: refuse only on reservations that were checked against free stock when made; flag the rest. Same
branch, no migration, no ADR, no route. Red runs: the new IT `KReview2IT` was written and run on HEAD 124bcf87 before
any fix (fresh DB 5778); FAILMSG lines below. Spec: `docs/spec/inventory.md` "K-review, second review" and deviation 75.

| # | Verdict | Fix | Regression IT | Red (HEAD 124bcf87) |
|---|---|---|---|---|
| K-1 (P1) | confirmed | `StockService.HARD_RESERVATION_TYPES` = `sales_order_line`, `processing_job_input`, `repair_part`, `manual`. `Held` splits checked types from unchecked (`soft`: `production_order`, `invoice`, any other). `requireFree` layers checked types only (messages verbatim; the "other documents" layer = manual). A refusable back-office move that fits beside the checked reservations but eats into unchecked ones is accepted and flagged (`Issued <q> of <p> …`); the transfer path flags too. `reserveForUser` (manual route, the only manual caller: `StockReservationController`) and `reserveFromStock` share `reserveWithinFree`: reserve under L4 → L5 → L6, then refuse when checked reservations exceed on hand (wording of `reserveFromStock`). Gating `reservations` and report-only `reservations_overdrawn` judge checked types only | `KReview2IT.productionReservationsDoNotBlockEachOther`, `manualReservationBeyondFreeStockIsRefused`, `manualReservationBlocksBackOffice` (guard; passes on HEAD too), `posBillReservationOnlyFlags` | `order B is not refused by A's unchecked reservation: "Insufficient unreserved stock for KR2-FLOUR: on hand 60, reserved for other documents 100, requested 20."` expected 201 but was 400; manual beyond stock: expected 400 but was 201; POS bill: `"Insufficient unreserved stock for KR2-BILL: on hand 5, reserved for other documents 5, requested 2."` expected 200 but was 400 |
| K-2 (P2) | confirmed | The flag payload adds `reservationIds` (the reservations eaten into: unchecked ones for a back-office move, non-sales ones for a refusable POS drain, all for a non-refusable drain) plus `manualReserved` / `uncheckedReserved`. The gating `f` CTE counts an open flag only while one of its listed reservations is active and checked; a flag without the list sets nothing aside | `KReview2IT.oldFlagDoesNotMaskNewOverReservation` | `the old flag must not mask it: {"key":"reservations","ok":true,...}` expected false |
| K-3 (P2) | confirmed for the retry path | `KitchenWaste.wasteLine` reads the order's `invoiceId` (the bill reservation's `sourceId`, as `PosInvoiceService.holders`) and passes it as holder. Live voids need an unbilled order (`assertEditable`, `cancelOrder`), so the bill exists only when a failed waste line is retried after billing; a device void has no server bill and holds nothing | `KReview2IT.kitchenWasteHoldsItsBill` (calls `KitchenWaste.record` on a billed order, as the retry does) | `the waste does not flag its own bill's reservation`: one flag `Sold 1 of KR2-KW … reserved for other documents …` |
| K-4 (P2) | not reachable as described; no code change | Fleet delivers a POS `Order` only on the legacy path (`fromSalesOrder`): a till / table sale is refused, and an order billed at creation gets `stockMode = invoiced` (no stock moves at dispatch). An `invoice` reservation can exist at dispatch only if the order is billed after a dispatch-mode delivery order was made; that reservation is now unchecked (K-1), so `assertNotReservedForSalesOrders` does not refuse on it and raises no flag, and the engine move on that path does not honour reservations (no flag either) | none (covered by the K-1 rule; `DeliveryResidualsIT`, `DeliveryConcurrencyIT` green) | n/a |
| K-5 (P2) | confirmed | `ProcessingJobService` start: `stages.issue(stageId, issue, List.of(inputId))` first (new overload `StageExecutionService.issue(stageId, dto, holderIds)`, order id still a holder), then `reservations.consume` | no deterministic red: the lock order cannot be raced reliably (no second path takes L4/L5 and then an input's reservation row); workflow covered by `ProcessingIT` (20/20) | n/a |
| N-1 | done | `reservations_overdrawn` covers all checked types incl. `manual`. Unchecked types are not reported there or in the gating check (they run ahead of stock by design); they are judged for a closed / missing source and through the flags of the moves that eat into them | via `KReview2IT` (strict report-only asserts) | – |
| N-2 | done | Javadoc back on `factorOf`; indentation of the two holder lines fixed | – | – |
| N-3 | done | `StockReservationService.requireVariant` at reserve time (repair parts and manual): 404 `Variant not found` unless the variant is the product's in the org; a product with variants and no variant is 400 `Choose a variant for <p>` unless the location holds stock without one. Web: `VariantSelect allowNoVariant` adds "No variant (existing stock)" on the repair part form | `KReview2IT.repairPartVariantIsChecked` | `"Insufficient unreserved stock for KR2-VAR: on hand 0, already reserved 0, requested 1."` expected 404 but was 400 |

Red run (HEAD):
```
CLASS com.inventoryerp.inventory.audit.KReview2IT: 7 run, 1 passed, 6 failed, 0 skipped
```

Fixture changes forced by deviation 75 (manual route refuses beyond free stock): `StockReservationOverviewIT` seeds its
over-reservation of an empty location directly; `InventoryBranchScopeIT` and `StockConcurrencyIT` stock the cell first.

`IipJ1PosStockIT.unpostedPosSaleIsReported` (the known flake) failed in batch 2 with `pos_invoice_unposted … "ok":true
… Expecting value to be false`. Root cause: the test settled under `at_invoice` and then deleted the job, racing the
scheduled `StockPostingWorker` (every 30 s), which could post it first. Fixed in the test: the sale is settled under
`at_fulfillment_complete` (no job at settle) and the test asserts no job exists before the check.

Green runs (fresh DB 5778, after the fixes; `fastTest` in batches of ≤ 8 classes):
```
CLASS com.inventoryerp.inventory.audit.KReview2IT: 7 run, 7 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.K1SalesReservationsIT: 4 run, 4 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.K4RepairBinsIT: 3 run, 3 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.KReviewIT: 6 run, 6 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ManufacturingLifecycleIT: 16 run, 16 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ProcessingIT: 20 run, 20 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosSaleIT: 14 run, 14 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosVoidWasteStockIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.repair.RepairIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.fleet.DeliveryConcurrencyIT: 3 run, 3 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.fleet.DeliveryResidualsIT: 3 run, 3 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryIntegrityIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryIntegrityP0IT: 16 run, 16 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.MultiStageProductionIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sales.SalesAtpIT: 4 run, 4 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.StockReservationOverviewIT: 3 run, 3 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IipJ1PosStockIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryBranchScopeIT: 7 run, 7 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryEngineHardeningIT: 14 run, 14 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.ReplenishmentIT: 10 run, 10 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.StockConcurrencyIT: 6 run, 6 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.InventoryAuditConcurrencyIT: 8 run, 8 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.NegativeStockPolicyIT: 8 run, 8 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryIT: 21 run, 21 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IprReview1IT: 11 run, 11 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IprStockControlsIT: 9 run, 9 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.manufacturing.ManufacturingResidualsIT: 13 run, 13 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.rental.RentalStockLifecycleIT: 4 run, 4 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sync.SyncInventoryIT: 9 run, 9 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.ArchitectureTests: 6 run, 6 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.ModularityTests: 2 run, 2 passed, 0 failed, 0 skipped
```
Before the fixture fixes, batch 2 had `StockReservationOverviewIT` 0/1 (its setup reserved 5 at an empty location) and
batch 3 had `NegativeStockPolicyIT.dispatchOverReservations` red: a manual reservation now refuses the dispatch
(`Insufficient unreserved stock for RES: on hand 5, reserved for other documents 4, requested 3.`). That one was
already red on HEAD (R1 counted manual reservations); the test now asserts the refusal, then dispatches after the
release. `IipJ1PosStockIT` was 11/12 in batch 2 (the flake above) and 12/12 after the test fix.

Web: `pnpm web:typecheck` passed; `pnpm web:i18n` passed (untranslated-phrase warnings only).

Lock levels: reserve L4 → L5 → L6 then the measure (manual and repair); processing start L4/L5 (issue) → L6 (consume);
integrity checks read-only. GL posting logic unchanged.

Open / unverified (second review):
- K-5 has no red IT (lock order only).
- K-3 is covered only through the retry path (direct `KitchenWaste.record` on a billed order); a live void cannot reach
  a billed order.
- K-4: no IT for a legacy order billed after its dispatch-mode delivery order was created.
- Raw jdbc reads in `KReview2IT` run inside tenant transactions (`asOrg`); CI RLS was not checked locally.
- The full build did not run.
