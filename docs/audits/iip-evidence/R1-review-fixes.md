# IIP R1 — independent review fixes on `phase/IIP-int`: evidence

Branch `phase/IIP-int` (origin/main + J1–J5). Findings: the R1 independent review of the integrated branch (P2-1, P2-2,
P3-1 … P3-8). Each claim was re-verified in the code first; all ten held. Migrations: `V755` (P3-4), `V756` (P3-7), in
the reserved V750–V759 range (V750 / V752 used by J5 / J4, V753 by J6). Deviations recorded in `docs/spec/pos.md`,
`sales.md`, `inventory.md` ("IIP R1" notes under the IIP stage entries).

Red runs: the regression ITs below on the unfixed integrated code (fixes reverted, tests added), fresh DB on 5757.
Green: same tests with the fixes, then the combined regression set (bottom).

## Findings

| Finding | Root cause (verified) | Fix | Regression IT (red → green) | Integrity / GL asserted | Locks |
|---|---|---|---|---|---|
| P2-1 | Deferral target used `qtyReturned` for every physical return, so a return closed `replacement` / `none` kept T = returned qty deferred forever; the unbilled accrual mirrored it | R in the deferral = returns open (received / inspected) + closed with `credit_note` / `refund`; the accrual's `ret.returned` drops returns closed `replacement` / `none` before the cut-off. `qtyReturned` itself unchanged (read by delivery / handover / order views) | `SalesRevenueDeferralIT.returnClosedWithoutCreditReleases` — red: `[replacement: nothing credited, the deferral is released] expected: 0.0 but was: 2.0` | receivable tie-out + trial balance zero; liability 0, revenue −1000; resync idempotent | none |
| P2-2 | `unlinked_restocks` keyed "linked since" by `referenceType` only, so a fleet `reversal_in` (newly listed) written after the long-linked `return_in` counted as a regression | `firsts` CTE keyed by (referenceType, ledger type) | `IprSerialRestockIT.unlinkedRestockLinkedSincePerLedgerType` — red: check `ok:false, failures:1` with only historical rows; green: ok, then a new unlinked one → fails 1 | the check itself | read only |
| P3-1 | `@OneOf` on `kind` lacked `offline_atp_shortfall` (400); the flag payload had no device / branch | kind added; flag payload carries `deviceId`, `branchId`, `documentType/Id/Code` from the order; `SyncPushService.stampSale` adds the device to the sale's flags (the order is stamped after the replay) | `IipJ1PosStockIT.offlineShortfallIsFlaggedNotRefused` (extended) — red: `kind must be one of the following values: offline_negative_stock, offline_held_posting, offline_awaiting_dispatch` (400); first green attempt found the device missing (flag written before the stamp) → stamp fix | `assertBooksGreen` (existing) | none |
| P3-2 | `pendingStockPostingJobs` used `<> 'done'`, so an offline restock refund of an abandoned job held the restock; the online restock pre-drain ran before reason / approval checks | jobs `NOT IN ('done','abandoned')`; `refund()` checks reason + manager approval before the X-6 drain (same messages) | `offlineRestockRefundAfterAbandonedJob` — red: `[an abandoned job is not pending: nothing to hold] expected: 0L but was: 1L`; `restockRefundValidatesBeforeDrain` — red: `[a refused refund posts nothing] expected: "pending" but was: "done"` | `assertBooksGreen` | none |
| P3-3 | `assertNoSplitInProgress` counted settled bills; `cancelSplit` deletes only open bills → part-paid tab could never be voided | `voidItem`: refused while any bill is open; with settled bills only, units no settled bill took may be voided (else 400 `Those units were paid on a split bill and cannot be voided`); the tab closes when settled bills cover every line left. Cancel / add / save / move / merge / table ops unchanged (still refused), so P1-A cannot reopen | `IipJ1PosStockIT.voidUnbilledAfterCancelledSplit` — red: void of the 2 unbilled units → 400 `Split in progress — …`; green: billed-unit void refused, cancel refused, unbilled void OK, tab closed, on hand 9 (stock left once) | `assertBooksGreen` | order lock (L1) as before |
| P3-4 | S6 lot lines of drafts made before the upgrade hold the whole-quant `qtySystem` | V755 `StockAdjustmentItem.lotBasis` (existing rows false); new drafts record it; approval (forced or not) of a lot line without it → 400 `Adjustment <code> was drafted before lot lines were counted per lot; cancel it and draft it again` | `IipCountsEngineIT.preUpgradeLotAdjustmentRefused` (row inserted as the old code wrote it) — red: `expected: 400 but was: 200` (status completed, "Force-approved over drift") | `assertBooksGreen`; lot / on hand unchanged | before the claim; no new lock |
| P3-5 | RTV parts issued in receipt order | parts sorted by `StockMove.inLockOrder(parts, location, lot)` | none deterministic (a deadlock race); covered by `ProcureToPayGapsIT` (green) | — | quant locks in a fixed order |
| P3-6 | raw lookups without org filter | `InventorySerial` (fleet take-back), `ProductVariant` (return credit line), `InventoryLocation` branch subquery (invoice lot warehouse) filter `organizationId` | defence in depth (ids are UUIDs, RLS on); covered by `FleetMaintenanceIT`, `SalesReturnStockIT`, `DeliveryLifecycleIT` | — | none |
| P3-7 | `followAfterCommit` only logged a failed reservation re-plan | on failure the order is flagged (`SalesOrder.reservationFollowPending`, V756); `SalesReconcileJob.refollowReservations` (nightly tick) re-plans flagged orders one transaction each and clears the flag | `SalesRevenueDeferralIT.failedReservationFollowIsRerun` (new mechanism: no red possible) | reservations restored, flag cleared | follow runs as before (L1 → cells) |
| P3-8 | `assertNotMovedSince` cut the day at UTC midnight | cut at midnight of `BusinessZone` | `ValuationGapsIT.revaluationDateUsesBusinessDay` (zone UTC+14, receipt 12:00 UTC on D) — red: `expected: 400 but was: 200` | avg cost unchanged | none |

Feature-risk map (`InventoryFeatureUsageService.P2_FEATURES` + `docs/spec/inventory-feature-risk-map.md`): fixed with
their stage evidence, each verified in this branch's code — X-6 (J1, `PosInvoiceService.refund` drain + abandoned
rule), F4 / N1 and F10 / N2 (J2, `creditLine` variant, `allowsLocation` in receive / inspect), X-4 / N3, C-4, S6, S8,
S10, S12 (J3, `acceptShortfall`, `StockService.adjust` negative check, `systemQty`, `cancelStockOut`,
`assertNotCountAdjustment`, count DTO `@Size`), X-7, F7, F9 / N8, C-6, GL-9 (J4, `RentalPostingService` serial pin,
`returnParts`, `lotWarehouse` branch, `costsBefore`, revaluation date checks). `InventoryFeatureRiskMapDocTest` green.

## Test runs

Only `compileJava compileTestJava`, `spotlessApply` and `fastTest --tests` ran; the full build did not run.

### Red (unfixed code)

```
CLASS com.inventoryerp.inventory.IipCountsEngineIT: 1 run, 0 passed, 1 failed, 0 skipped
CLASS com.inventoryerp.inventory.ValuationGapsIT: 1 run, 0 passed, 1 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IipJ1PosStockIT: 4 run, 0 passed, 4 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IprSerialRestockIT: 1 run, 0 passed, 1 failed, 0 skipped
CLASS com.inventoryerp.sales.SalesRevenueDeferralIT: 1 run, 0 passed, 1 failed, 0 skipped
```

### Green (new tests, fixes applied)

```
CLASS com.inventoryerp.inventory.ValuationGapsIT: 1 run, 1 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.IipCountsEngineIT: 1 run, 1 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryFeatureRiskMapDocTest: 1 run, 1 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IipJ1PosStockIT: 4 run, 4 passed, 0 failed, 0 skipped   (3 + 1 after the stamp fix)
CLASS com.inventoryerp.inventory.audit.IprSerialRestockIT: 1 run, 1 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sales.SalesRevenueDeferralIT: 2 run, 2 passed, 0 failed, 0 skipped
```

### Combined regression set (fresh DB, batches of ≤ 6)

```
CLASS com.inventoryerp.inventory.IipCountsEngineIT: 9 run, 9 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.NegativeStockPolicyIT: 8 run, 8 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.ValuationGapsIT: 13 run, 13 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IipJ1PosStockIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IipJ5StockLevelsOpsIT: 4 run, 4 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sales.SalesReturnStockIT: 8 run, 8 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.fleet.FleetMaintenanceIT: 10 run, 10 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryFeatureRiskMapDocTest: 1 run, 1 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryIntegrityP0IT: 16 run, 16 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IprSerialRestockIT: 18 run, 17 passed, 1 failed, 0 skipped
CLASS com.inventoryerp.sales.SalesRevenueDeferralIT: 14 run, 14 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sales.SalesUnbilledAccrualIT: 5 run, 5 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.InventoryIT: 21 run, 21 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosResilienceW6IT: 8 run, 8 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosSaleIT: 14 run, 14 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosVoidWasteStockIT: 2 run, 2 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosVoidWasteStockIT: 2 run, 2 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosVoidWasteStockIT: 2 run, 2 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosVoidWasteStockIT: 2 run, 2 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.pos.PosVoidWasteStockIT: 12 run, 12 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sync.SyncIT: 10 run, 10 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sync.SyncInventoryIT: 9 run, 9 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.sync.SyncInventoryReplayIT: 7 run, 7 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.fleet.DeliveryLifecycleIT: 8 run, 8 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.CountCutoffIT: 11 run, 11 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.procurement.ProcureToPayGapsIT: 20 run, 20 passed, 0 failed, 0 skipped
CLASS com.inventoryerp.inventory.audit.IprSerialRestockIT: 18 run, 18 passed, 0 failed, 0 skipped   (rerun after the P2-2 fallback fix, same DB)
```

The first IprSerialRestockIT run failed `unlinkedDocumentReversalFails` (OI-4): keyed only by (source, ledger type),
a ledger type with no linked row yet (the unlinked `goods_receipt_reversal` issue) had no "linked since". Fix: per
(source, ledger type) when that type has a linked row, else the source type's first linked row. Re-run 18/18 (the
class is rerun-safe). PosVoidWasteStockIT prints one CLASS line per nested class. SyncInventoryIT ran too (matched by
`*InventoryIT`). Full build not run.
