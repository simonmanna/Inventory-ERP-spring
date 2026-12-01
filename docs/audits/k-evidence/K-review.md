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
