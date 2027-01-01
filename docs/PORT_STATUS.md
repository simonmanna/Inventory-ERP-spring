# Port status

Tick a route only when it meets the definition of done in `AGENTS.md` §7 (contract parity, tests, authz).
Format: `- [x] METHOD /path — handler`. Regenerate missing rows with `node tools/specs/port-status.mjs`.

## Summary

| Module | Phase | Routes | Done |
|---|---|---|---|
| [kernel](spec/kernel.md) | P1 | 79 | 79 |
| [core](spec/core.md) | P2 | 81 | 81 |
| [accounting](spec/accounting.md) | P2 | 110 | 110 |
| [inventory](spec/inventory.md) | P3a | 69 | 69 |
| [invoicing](spec/invoicing.md) | P3b | 30 | 30 |
| [expenses](spec/expenses.md) | P3b | 18 | 18 |
| [crm](spec/crm.md) | P3c | 21 | 21 |
| [task](spec/task.md) | P3c | 16 | 16 |
| [documents](spec/documents.md) | P3c | 28 | 28 |
| [procurement](spec/procurement.md) | P4 | 36 | 36 |
| [pos](spec/pos.md) | P5 | 219 | 219 |
| [sync](spec/sync.md) | P6 | 8 | 8 |
| [backup](spec/backup.md) | P6 | 13 | 13 |
| [beverage](spec/beverage.md) | P7 | 10 | 10 |
| [fixedasset](spec/fixedasset.md) | P7 | 54 | 54 |
| [hr](spec/hr.md) | P7 | 140 | 140 |
| [manufacturing](spec/manufacturing.md) | P7 | 42 | 42 |
| [rental](spec/rental.md) | P7 | 47 | 47 |
| [repair](spec/repair.md) | P7 | 64 | 64 |
| [orders](spec/orders.md) | P7 | 11 | 11 |
| [communication](spec/communication.md) | P7 | 22 | 22 |
| **total** | | **1118** | **1118** |

Health endpoints (`/api/v1/health*`) were completed in P0.

**Extensions beyond Nest (ADR-S005, not counted above):** 21 routes. `/budgets` (9), `/reports/accounting/consolidated`,
`/opening-balances` (GET, POST), `/reports/tax/summary`, AR / AP statements (JSON, PDF, e-mail; 5), `/invoices/:id/pdf`
and `/invoices/:id/email`. The tests are `AccountingExtensionsIT`. `/reports/accounting/integrity` (finance
readiness audit A0; since Wave D7 the report of the last recorded run, with `/integrity/live` for the live scan and
`/integrity/run` to record one) is tested by `LedgerIntegrityIT` and `AcctD7IT`.

**Document management and helpdesk (Spring-native, ADR-S044 / S045 / S046; not counted above):**

| Phase | Scope | Status |
|---|---|---|
| DM-0 | `/files` hardening (permissions, org-bound signed URLs, blocked file types, S3 streaming) | done — `DmsIT`, `SecurityChecklistIT` |
| DM-1 | [dms](spec/dms.md) workspaces, folders, documents, versions, tags, access rules, bulk | done — `DmsIT` |
| DM-2 | Record attachments (14 record types) + web `AttachmentPanel` on 7 record pages | done — `DmsIT` |
| DM-3 | Documents app (web `/dms`) | done |
| DM-4 | Surfacing module attachments read-only | done — `DmsIT` |
| DM-5 | Full-text search + optional OCR (tesseract CLI) | done — `DmsIT` |
| DM-6 | Expiry reminders, document requests, approvals | done — `DmsIT` |
| DM-7 | External share links (public routes + `/share/:token`) | done — `DmsIT` |
| HD-0..2, HD-5 | [helpdesk](spec/helpdesk.md) tickets, correspondence register, letter PDFs, web | done — `HelpdeskIT` |
| HD-3, HD-4, HD-6 | IMAP e-mail ingestion, SLA policies, portal ticket form | not started |

**HR and payroll to ERP grade (Spring-native, [plan](roadmap/hr-payroll-plan.md); not counted above):**

| Phase | Scope | Status |
|---|---|---|
| HP-0 | Payroll settings, pay groups + calendars, period lock, maker-checker (ADR-S047, V241, 14 routes) | done — `HrPayrollSetupIT`, `HrPayCalendarTest` |
| HP-1..HP-10 | Compensation, engine v2, UG + AE statutory packs, leave, time→pay, separation, payslips / bank / WPS files, ESS, talent, reports (ADR-S048, V242–V250, 108 routes) | done — `HrPayrollEngineTest`, `HrPayrollV2IT`, `HrPeopleOpsIT` |

**Cost accounting to production:** roadmap [PC-0 … PC-9](roadmap/costing-production-ready-plan.md) (proposed 2026-11-03; LC-0 is part of PC-0).

**Stock engine hardening (`phase/inv-hardening`, V460; owner-approved deviations 2–9 in [inventory](spec/inventory.md#deviations)):**
one quant lock order + lines posted in lock order (no deadlocks), lock conflicts → 409, negative-stock cost correction
on every receipt, lot shortfall netting (open lots = max(0, on-hand)), strict `allowNegativeStock=false`, transit lines
move their own lots/serials (`StockTransferLayer`), variant / serial / reservation / ATP guards — `StockConcurrencyIT`,
`LockConflictMappingTest`.

**Counts / warehouse / idempotency hardening (`phase/inv-hardening`, V465; owner-approved deviations 10–16 in
[inventory](spec/inventory.md#deviations), ADR-S026 amendment):** count variance posted against the count time (delta
under the quant lock), value-based `inventory_count_submit` approval + `stock_adjustment` maker-checker, validation
before the approval gate, per-lot count lines and serial units on count lines, branch scope on preview / draft / submit
/ cancel, required `Idempotency-Key` on direct stock in / out and count submit (web sends one per action); manual pick
orders issue stock + GL on ship, no empty shipments, bin adjust (`POST /warehouse/bins/:id/adjust`) and reconcile
(`POST /warehouse/locations/:id/reconcile`), release capped by ledger on-hand, `WarehouseSettings.enabled` enforced,
bin row lock in putaway, order-then-task lock order — `InventoryIT`, `WarehouseIT`.

**Valuation / reports / infrastructure hardening (`phase/inv-hardening`, V470; owner-approved deviations 17–27 in
[inventory](spec/inventory.md#deviations)):** costing method locked while stock is on hand, STANDARD cost-price change
revalues stock, POS COGS dated at the sale, GL tie-out on one date basis + daily `inventory-gl-tieout-check`
(`inventory.glTieOut.*`), register reports in SQL with the cap in SQL, method-correct set-based valuation report,
BigDecimal report sums, batched item / expiring / reorder lookups, validated posting-rule / replenishment bodies
(literal account checked on save), duplicate ledger indexes dropped, evidence-guard bypass limited to the schema owner,
stock events only after commit, cost policy / standard activation hourly on the organisation calendar —
`InventoryHardeningIT`, `InventoryRegisterIT`, `InventoryValuationReportIT`, `DetachedWritesTest`, `PosStockPostingIT`,
`InventoryIT`, `ReplenishmentIT`.

**Inventory audit suites ported (`phase/inv-hardening`):** the Nest `test/integration/audit/inv-*` suites run against
Spring in `inventory/audit/` on isolated organisations — concurrency (INV-024/025, INV-002, last unit, count submits),
conservation (classified movements, valuation = GL, reversals, transit, whole-org quant invariants, tie-out variance 0),
crash boundaries (posting key replay, failing drain line, job-completion crash, injected mid-document / GL / count
failures: nothing half-commits), period lock (H9), POS drain (INV-004/005/028/25), tenancy + POS location (RLS probe,
H2, H10), engine remediations (skip_expired, serials on base quantity, count modes, stock health, FIFO valuation) —
`InventoryAuditConcurrencyIT`, `InventoryAuditConservationIT`, `InventoryAuditCrashBoundaryIT`,
`InventoryAuditTenancyLocationIT`, `InventoryAuditRemediationIT`; what is covered elsewhere or not ported:
[inventory → Status](spec/inventory.md#status). A tie-out variance is now its own advisory close-checklist item
(`inventory_gl_tieout`) and no longer blocks a period close — `PeriodCloseChecklistIT`.

**Inventory readiness check and variant adjustments** (Spring-native, 2026-12-08, branch `fix/inventory-variant-adjust`):
- `GET /inventory/items/{productId}/variant-stock` (`inventory:read`). Item detail gains `hasVariants` and a `variant` on
  each stock row; stock document lines gain `variantName`
  ([spec](spec/inventory.md#variant-stock-on-adjustments-2026-12-08-owner-request-not-in-nest-awaiting-owner-approval)).
- Variant-aware adjustment form, picker, waste, transfer and item screens.
- Quarantine release / scrap lock order fixed ([sales](spec/sales.md)).
- Untracked recipe ingredients no longer issued ([pos deviation](spec/pos.md)).
- Tests: `VariantStockAdjustmentIT`, `SalesQuarantineLockOrderRaceIT`,
  `PosStockPostingIT.untrackedRecipeIngredientIsNotIssued`, `InventoryIT` matrix 157.

**Posting integrity (ACC-8 tests, salvaged from `phase/acc-hardening`):** the VAT-period lock holds for invoice
cancellations (reversed today), explicit back-dated reversals and drafts approved after settlement; concurrent
reversals of one entry yield exactly one — `Acc8PostingIntegrityIT`.

**Sales / variant / UOM / inventory integrity (Phase I, [audit](audits/2026-11-15-sales-variant-uom-inventory-audit.md); not counted above):**

| Phase | Scope | Status |
|---|---|---|
| I0 | Read-only audit + owner decisions D1–D5 | done |
| I1a | POS variant stock issue / refund and price extras, per-line stock-posting transactions, kitchen waste in the sold unit and variant with recorded failures (ADR-S072) | done — `PosVariantIntegrityIT` |
| I1b | Unit validation (no silent factor 1), bill↔receipt matcher in real units, unit-aware transfer / adjustment, return quarantine in base units ([ADR-S003 addendum](adr/ADR-S003-product-units.md)) | done — `ProductUnitsIT` |
| I1c | Web: retail POS variant picker and variant barcode scan (`/products/resolve-barcode` now answers variant barcodes and is filtered by organisation); posting monitor in the POS menu behind `pos:reports`, with status/kind filters, assign and invoice links | done — `PosVariantIntegrityIT.variantBarcodeResolves`; web typecheck/lint |
| I-web | Web fixes for I1b–I5 that need no new backend: unknown-unit warnings instead of a stale price or factor 1, variant prices kept on unit change, variant on goods receipt / purchase request / stock screens, archived variants kept read-only, stock value from the server, pack price per D1, invoice / credit-note / goods-receipt errors shown with no duplicate on retry, return dispositions sent as shown | done — web typecheck/lint |
| I1d | Review stabilization ([review](audits/2026-11-15-phase-I-regression-and-gap-review.md)): R1 quotation keeps the picked unit, R2 POS availability/reservations per variant in base units, R3 posting-job claims and CAS retry (pending jobs retryable), R4 retried line closes its exception; PO lines name their variant | done — `ProductUnitsIT`, `PosVariantIntegrityIT`, `PosStockPostingIT`, `ProductVariantIT` |
| I2 (revised) | N1–N6, D2 + V-4…V-10, U-4…U-10, U-5, R-1 ledger traceability, C-1/C-2, production reservation units, purchasing gaps, offline POS posting hold (Decision 1); M-1…M-12, N7 tracked | in progress |
| I6 | Android POS integrity ([addendum](audits/2026-11-15-ui-android-addendum.md) §2): variant catalog + picker + variant scan, server-exact totals (tax row inclusivity, menu-item tax, currency scale) with `expectedTotal`, offline price difference kept at the server price (Decision 1), partial refunds by line with dispositions, `kitchen.void` with manager PIN, per-variant counts / stock in-out; Room v14 | built, not merged — `SyncDeviceIntegrityIT`; Android unit tests |
| I3–I5 | Variant pricing, `salesPrice` meaning (D1 — **not implemented**: `SalesPricingEngine` still multiplies by the unit factor), POS timings, posting CAS, opening stock, reconciliation | planned |

**Landed cost to ERP grade (Spring-native, [plan](roadmap/landed-cost-plan.md), ADR-S053; not counted above):**

| Phase | Scope | Status |
|---|---|---|
| LC-0 | Accounting audit: implementation map, GL trace, `LandedCostAuditIT`; tax recoverability on charges (V290, `landed_cost:override_tax`, `costing.landedCost.taxRecoverableDefault`) | done — `LandedCostAuditIT` |
| LC-1 | Valuation correctness (V292): `InventoryTransferLineage` + exact backfill, `LineageFollower` (landed cost follows the goods through transfers, cycle/depth guards, unpaired → 1396 + `LineageException`), AVCO/lot/STANDARD voucher path on lineage, returns policy (`costing.landedCost.returnPolicy`), completed orders → WIP for the CM-10 cascade, STANDARD adjunct moves with transfers on release, accruals follow transfers, mirrored reversal, credit vouchers (`POST /procurement/landed-cost-vouchers/{id}/credit`), exception workspace (`GET /inventory/lineage-exceptions`, `…/{id}/assign`, `…/{id}/write-off`, `landed_cost:resolve_lineage`) | done — `LandedCostLineageIT`, `AvcoLandedMathTest`, audit cases 2–3 |
| LC-2 | Financial controls (V293): strict approval + limits, `approvedHash`, per-target disposition with the OR re-approval tolerance, `reopen`, normalised duplicate invoices on a per-voucher registry with one-use overrides (`/procurement/invoice-duplicate-overrides`, `landed_cost:override_duplicate`), weight / volume validation and stored drivers, basis split on `AllocationCalculator` | done — `LandedCostControlsIT` |
| LC-3 | Reconciliation (`GET /procurement/landed-cost-reports/reconciliation`: 2155, 2156, 1396, stock, COGS, WIP with drill-down; classification and location checks; open exceptions), trace (`…/trace?voucherId|chargeId|journalLineId`), period-close item; final acceptance `LandedCostEndToEndIT` | done — `LandedCostEndToEndIT` |
| LC-4 | Accrual management (V294): rules with periods, rate types (percent / per unit / per kg), currency, unit, weight basis and settlement days; overlap rejected; partial clearing with exact pro-rata unwinding (`LandedCostAccrualClearing`), close, FX kept apart from the estimate variance, monitor | done — `LandedCostAccrualManagementIT` |
| LC-5 | Voucher UX: preview with journal, disposition, hash, warnings; edit stepper with autosave and sticky summary; detail tabs (allocation, accounting, approval diff, trace), supplier credit; Landed Cost Control page (reconciliation, exceptions, accruals, overrides, trace) | done — typecheck + UI walk-through |
| LC-6 | Reports (`/procurement/landed-cost-reports/analysis/{kind}`): estimate variance with realised FX apart, valuation impact, by warehouse, by cost centre, profitability by cost layer, production cost structure per output unit; CSV export | done — `LandedCostReportsIT` |
| LC-7 | Advanced (V295): Incoterm responsibility warnings (shipment / PO Incoterm), versioned customs tariff lines with immutable reproducible calculations and audited manual adjustments, allocation templates, freight and supplier cost history | done — `LandedCostCustomsIT` |
| PC-0 | Shared currency resolution (explicit → table → refuse, `JournalEntryFxRate` snapshot) and realised FX on payments / credit notes (ADR-S054, V291); cost-flow GL trace, `CostingAuditIT`, `BooksGuard` on 24 regression suites; bill-tax impact analysis for review | done — gate met ([record](audits/pc0-accounting-baseline.md)); D-PC3 awaits owner |
| PC-1 | Valuation correctness ([plan](phases/PC-1-valuation-correctness.md)). WP1: one target → account function for posting and release; NRV allowance released to cost of sales (V1), scrap to stock adjustment expense (V2) (ADR-S055) | in progress — WP1 done (`CostingAuditIT`, `LandedCostAuditIT`); WP2 transfer lineage superseded by LC-1 (V292, ADR-S053) |

**Sales gap closure SG-1..12** (Spring-native, [ADR-S059](adr/ADR-S059-sales-gap-closure.md), [spec](spec/sales.md)): access, orders, quotes, proforma, customers, deliveries, pricing tools, returns and credit, credit policy, statements, commissions, targets. Migrations V401-V409. Release gate not run.

**Sales flow readiness fixes** (Spring-native, 2026-12-01, [spec](spec/sales.md#sales-flow-readiness-fixes-2026-12-01-v790v791-owner-request-fix--enhance)): partial-invoice rounding, one INV series for POS and sales (V790), server-side price source, amendment approval rules, done-order reopen, outcome after voids / reversals, gate pass capped at issued goods, return location and per-invoice credit, service lines, down-payment refunds, sales role templates (V791), tax invoice PDF, future receipts, customer checks; round 2: per-product stock block, hold / draft-deposit guards, discount scale, invoice due date / branch / fiscal position, return attachments, credit-refund void (V792), line warehouse at dispatch, isolated recurring runs, serialised dunning, order-form leave guard; round 3 (V793–V797): outbox-in-transaction events with a 5-minute projection retry, audit in the command transaction + append-only AuditLog + order timeline, cash-before-dispatch setting, SoD pair `sales_return` and `credit_note` / `sales_credit_refund` approvals, send-again of lost units and rejected-goods release / scrap, reversed credit on the return, foreign-currency orders end to end; `SalesFlowControlsIT`, `SalesFlowReadinessIT`, `GatePassIT`, `RoleTemplatesTest`, `InvoicePdfFormatTest`, `SalesDiscountsTest`. Full build not run.

**Sales Order settings** (Spring-native, 2026-12-07, [spec](spec/sales.md#sales-order-settings-2026-12-07-owner-decision-v833)): Delivery % by lines or value (one server formula), "No tax (exempt)" line choice, fleet delivery-order button and unsaved-changes guard as settings, and D1 discount limits per role (`SalesRoleDiscountLimit`, limit of the last saver stored on the order); V833; `SalesOrderSettingsIT`, `SalesDeliveryProgressTest`. Full build not run.

**Sales Order New and Detail screens** (Spring-native, 2026-12-05, [flow](spec/sales-order-flow.md)): header fields, customer credit panel, SKU / variant / availability columns, line validation, Detail progress (approval / delivery / invoicing / collection) and Invoices / Payments / Approvals / Activity tabs, one primary action per state; routes `GET /sales/orders/{id}/payments`, `POST /sales/orders/preview`, `POST /sales/orders/{id}/preview` (server preview = the save, rolled back), idempotent create (optional key, 201 kept), no migration; `SalesOrderPaymentsIT`, `SalesOrderPreviewIT`, `SalesOrderCreateIdempotencyIT`, `order-progress.test.ts`. Full build not run.

**Sales delivery & fulfilment management** (Spring-native, [spec](spec/sales.md#delivery--fulfilment-management-2026-11-13-v484-owner-request)): many deliveries per order with own method / schedule / transport / outcome, order delivery summary, edit / re-plan / cancel / fail / return / reschedule, history, `sales_delivery` documents; 5 new routes, V484, `SalesDeliveryManagementIT`. Done 2026-11-13; full build not run. Delivery columns (date scheduled, deadline, picked, invoiced, returned…), delivery note PDF for invoices / cash sales and a Returns tab on all three: 2 new routes, V485, `SalesHandoverIT`, `CashSaleIT`.

**Phase A1 — weighbridge tickets on Sales deliveries** ([spec](spec/sales.md#weighbridge-tickets-on-sales-deliveries-phase-a1-2026-11-14-no-migration)): Sales delivery detail, list and delivery note show the Fleet ticket read-only (verification, weighings, void / reissue chain), plus a PDF view copy that is not counted as a print. 1 new route, no migration. Includes a fix: tickets can now be registered from a Sales delivery. `SalesWeighbridgeIT`, `FleetDeliveryNoteWeighLineTest`. 2026-11-14; full build not run. A2–A4 done (below).

**Phase A2 — customer weight evidence on the proof of delivery** ([spec](spec/sales.md#customer-weight-evidence-on-the-proof-of-delivery-phase-a2-2026-11-16-v496)): the customer's weighing is compared with the quarry weight under the station tolerance. The tolerance triggers an investigation; it is not a deduction. Lighter beyond tolerance raises a full-variance weight claim through the approval engine, with the split confirmed for multi-product trucks. Heavier is flagged only. The ticket, stock and documents are unchanged. 4 new routes (2 Sales, 2 Fleet) and `confirm` accepts `customerWeight`. V496 (renumber at merge). `SalesCustomerWeightIT`, `WeightAllocationTest`. 2026-11-16; full build not run.

**Phase A3 — quantity buckets, POD correction, line history** ([spec](spec/sales.md#quantity-buckets-pod-correction-and-line-history-phase-a3-2026-11-16-v497)):
- Every delivered quantity sits in one bucket: accepted + returned + damaged + confirmed shortage + pending dispute =
  dispatched, with excess beside it. Billable = accepted.
- A dismissed POD shortage stays disputed until an authorised, evidenced POD correction reconciles it.
- Claims raised before A3 keep their old meaning.
- Damaged is its own fact with its own claim.
- Each line has an immutable quantity history.
- A nightly operational reconciliation records findings and repairs drifted billable quantities.
- M-6 cumulative base rounding at dispatch.
- 5 new routes (2 Sales, 3 Fleet), new permission `sales:delivery:pod_correct`, V497.
- Tests: `LoadLineQuantitiesTest`, `SalesQuantityBucketsIT`.
- 2026-11-16; full build not run.

**Phase A4 — invoiceability, invoice ownership, legacy Fleet invoices** ([spec](spec/sales.md#invoiceability-invoice-ownership-and-legacy-fleet-invoices-phase-a4-2026-11-16-v500)):
- One goods-invoicing owner per delivery-order source: Sales for Sales-module orders, Fleet otherwise.
- Fleet invoices through the immutable `FleetDeliveryInvoiceLine` ledger.
- Invoiceable = billable − live allocations: accepted / weighed bill the accepted, undisputed quantity (weighed only after the POD); the `ordered` basis and policy keep ordered-quantity billing.
- An `InvoicePostGuard` SPI rechecks at post time.
- Late-dispute draft credit notes.
- Historical Fleet goods invoices on Sales orders block the order until a review is approved through the approval engine.
- Financial reconciliation on both sides.
- 8 new Sales routes (incl. `/legacy-invoice-reviews/{id}/reject`), V500.
- Tests: `SalesInvoiceabilityIT`, `InvoiceLedgerWritersTest`.
- Owner review 2026-11-16 returned two corrections, both made: ordered-quantity billing preserved for the `ordered`
  basis / policy; the legacy review approved through the kernel approval engine. No deviations remain.
- Financial sign-off by the owner 2026-11-16; merged into main.
- 2026-11-16; full build not run.

**Branch cash sales → head-office invoicing** (Spring-native, ADR-S056, [spec](spec/cash-sales.md), [phases](spec/sales-phases.md#cs--branch-cash-sales--head-office-invoicing-adr-s056); not counted above): CS-0..CS-4 done 2026-11-04 (V340, 29 routes under `/sales/cash-sales` + `/sales/branch-profiles`, `CashSaleIT`); CS-5/6 deferred; 6 deviations owner-approved 2026-11-27. Approve & invoice in one step (deviation 10, 2026-11-22): `POST /sales/cash-sales/{id}/approve-and-invoice`, `GET /sales/invoices/{id}/cash-sale`; invoice payments carry the sale's tender / reference / payer / branch; the invoice delivery mirrors the sale (`CashSaleIT`).

**Accounting remediation (Spring-native; [verification](accounting/ACC-0-verification.md), [plan](accounting/ACC-EXECUTION-PLAN.md), [tests](accounting/ACCOUNTING-TEST-STRATEGY.md)):**

| Phase | Scope | Status |
|---|---|---|
| ACC-0 | Verification suite, `LedgerInvariants`, `acc0VerificationTest`, lifecycle test; 15 defects confirmed | done |
| ACC-1 | Closing-aware P&L / ranged reports, `trial-balance?view=`, FY close in base, snapshot + inactive-account fixes (B1, B2, B10) | done — `Acc0FinancialReportingIT` |
| ACC-2 | Per-organization FX rates (V320), revaluation lifecycle + `/fx-revaluations`, FX expenses (B3, B4, B14) | done — `Acc0FxIT` |
| ACC-3 | Reversal-date policy, invoice cancel returns stock, decimal splits / payroll tax, posting-key race, payroll date (B6, B7, B12, P1-a, B13) | done — `Acc0ReversalIT`, `Acc0MoneyPrecisionIT`, `Acc0IdempotencyIT` |
| ACC-4 | PO-bill open payable, credit-note caps + `CreditAllocation` (V321) + `/credit-notes/:id/allocate`, debit-note VAT (B15, B9, B8) | done — `Acc0ArApIT`, `Acc0LifecycleIT` |
| ACC-5 | Fixed-asset GL lifecycle: capitalise on acquisition, revaluation (surplus / loss), disposal with gain / loss, DDB 2× (B11) | done — `Acc0FixedAssetIT` |
| ACC-6 | Direction-aware bank auto-match only (B5), reconciliation statement proof + lock (V322, `/bank-reconciliation/statement`) | done — `Acc0BankReconciliationIT`, `BankReconciliationIT` |
| ACC-7 | Fiscal-position tax mapping + partner default (V323, `/fiscal-positions/:id/taxes|partners`), VAT settlement + tax-period lock (`/tax-settlements`) | done — `Acc7TaxIT` |
| ACC-8 | Web: TB (range, pre/post closing, export, drill-down), P&L (other income/expense, net, export), AR aging (as-of, filter, export), Period-end page, 32 route guards | done — typecheck + lint + browser walk-through |
| REV-1 | 2026-11-15 accounting review fixes: report end-day inclusive, closing filter in budget / commitment / consolidated / dashboard / cost-centre / analytic, snapshot staleness, VAT settlement measure + lock on drafts / reversals, FX settlement lines in document currency, period / year reopen rules, foreign-currency balance + V499 line checks, bill-cancel stock return, RTV VAT + bill residual, POS tax-group split, credit-note currency, asset clearing, ageing in base; web: account form, draft post / discard, drill-down, server filters, local dates, bank-rec sign-off; group accounts created directly ([review](audits/2026-11-15-accounting-review.md)) | done, merged to main 2026-11-16 — full build not run |
| R-8 | Foreign-currency treasury (ADR-S076, V510–V511): functional / account currency locks, legacy designation, foreign deposits / withdrawals / transfers with realised FX, payments through foreign accounts, reconciliation in the account currency, revaluation per currency, `/fx-treasury/*` | built — `FxTreasuryIT`, `FxPaymentsIT`, `ForeignCashTest`; **R-8 open until independently verified**; full `./gradlew build` green on main 2026-11-17 (2234 tests) |
| R-8a | Foreign-currency customer deposits (ADR-S080, V583): receipt into a designated account held in the currency at a stated / table rate, never revalued (IFRIC 22), same-currency application with realised FX via the payment FX settlement, refund at the account's carrying value with realised FX, functional-value statement / credit / reports, receipt PDF shows the rate; web currency / account / rate fields | built — `FxDepositsIT`; regression `SalesBillingIT`, `FxPaymentsIT`, `CashSaleIT`, credit ITs, `InvoicingIT`, `SalesOrderPolicyIT`; **accounting policy pending owner sign-off**; full build not run |
| FX-1 | FX gain/loss correctness (ADR-S081, no migration): rate UI asOf, rate ≤ 0 refused, expense cash leg base-only, credit-note FX tag, bill effective rate, landed-cost table rate, foreign payment funds check, revaluation lock / reversal guard / prepaid excluded | built — `FxGainLossFx1IT`; branch `phase/fx-gainloss-fx1`; full build not run |
| FX-2 A–G | Functional currency mandatory (V584); rate types, approval with maker-checker, per-context rate policies, tolerance override, richer rate snapshots (V585); account monetary setting, partner-level revaluation, engine foreign-line validation, run warnings (V586); deposit kind advance/refundable with review queue and classification transfer (V587); expenses paid from functional or currency accounts with realised FX; PO receipts at the receipt-date rate (V588); advance and credit allocation FX, foreign loans and opening balances — ADR-S082 | built — A–G merged + deployed 2026-11-20; FX-3..FX-8 (foreign credit refunds, PO pay FX, foreign advances / petty cash / shift banking, rental deposit kind, FX report + close item, rate fetch; V590–V592) on main — `FxCashManagementIT`, `FxReportingIT`, `FunctionalCurrencyIT`, `FxRatePolicyIT`, `FxRevaluationPartnerIT`, `FxDepositKindIT`, `FxExpenseFundingIT`, `FxAdvancesIT` + FX, deposit, expense and procurement regression; full build 2026-11-20: 2,722 tests, 1 failure (FxRevaluationPartnerIT, fixed in 4cad8caa) |
| CUST-1 | Customers production readiness: server-side `type`/`status` list filters + `sortBy` whitelist, partner address CRUD, delete guard for partners with transactions (409), `/sales/customers/stats` + `/balances`; redesigned `/customers` list (KPIs, balances, credit, status tabs, sort) and editable addresses + balance strip on the customer page (see `docs/spec/core.md`) | built — `PartnerProfileIT`, `SalesCustomerIT`, `CoreIT` |
| SUPP-1 | Suppliers production readiness: `/procurement/suppliers/stats` + `/balances` on the AP aging measure, delete guard extended to debit notes / supplier quotations / claims / expenses; redesigned `/suppliers` list (KPIs, payables, qualification, activity) and payables strip + vendor bills tab on the supplier page, duplicate warning on create (see `docs/spec/core.md`) | built — `VendorBillListIT`, `ProcurementSupplierPolicyIT`, `PartnerProfileIT` |
| STMT-1 | Customer and supplier statements: supplier statement e-mail route, AP statement aging on the AP measure, professional statement PDF (letterhead, partner block, amount due, open items, aging, page footer), shared statement panel (period presets, print / PDF / e-mail) on customer + supplier pages, lists and `/statements` (see `docs/spec/invoicing.md`) | built — `VendorBillListIT`, `StatementPdfTest`, `SalesBillingIT`, `AccountingExtensionsIT`, `InvoicingIT` |
| REV-2 | 2026-11-17 accounting and costing review fixes ([audit](audits/2026-11-17-accounting-costing-review.md), [deviations](spec/costing.md#review-2026-11-17--accounting-and-costing-fixes); branch `phase/acr-costing-integrity`, V530–V534). Purchasing: PO payments applied to the bill (no double AP), bill price / VAT true-up, optional three-way match. Period close: second reopen, abandon a failed POS posting job, close counts only documents up to the period end. Costing: reversals dated in their period and under the costing lock, overlapping cycle runs refused, exact reciprocal allocation, no double WIP credit, late cost follows transferred goods, unit-consistent variances, yield in the roll-up, process-costing guards, quarry double-posting guards, every-item close gates, optional materials-on-hand rule. New: mix / input yield, labour rate, machine and overhead spending / efficiency, energy, variance reconciliation; joint cost by NRV; normal / abnormal rework; cost explanation (`GET /inventory/cost-explanation`); screens for cost explanation, cost close, profitability + simulation, GRNI | merged into `main` 2026-11-17 (not pushed) — new `PeriodReopenIT`, `PoBillApplicationIT`, `PostingMonitorAbandonIT`, `CostingReversalIT`, `LateCostWipCascadeIT`, `ProductionReversalOverheadIT`, `StandardUnitsYieldIT`, `ProcessCostingGuardsIT`, `ProductionMaterialsOnHandIT`, `CostExplanationIT`, plus additions to 12 existing classes. fastTest on a fresh private Postgres: 599 tests, 598 pass; `InventoryHardeningIT.ledgerGuardBypass` fails only because the external-DB setup gives no owner connection. `ModularityTests` and `ArchitectureTests` green. Web typecheck, lint and i18n clean; not exercised in a browser. Full `./gradlew build` not run. Fiscal-period edits, sub-ledger reversals, the recurring approver and AR / AP control accounts came with REV-3; debit notes on unbilled receipts and in foreign currency (A5) are still open |
| REV-3 | 2026-11-17 accounting controls, ERP capability assessment R1–R15 ([deviations](spec/accounting.md#accounting-controls-deviations-2026-11-17-owner-approved-fix-all-the-above-issues), [deploy checks](runbooks/acc-erp-controls-deployment.md); branch `phase/acc-erp-controls`, V512–V520). Fiscal-period edits limited, no overlapping periods; commit-time journal balance; recurring / deferral second approver; AR / AP control accounts with maker-checker adjustments; document-level reversals (invoice cancel, bill void, payment void, credit / debit note, deposit application) recorded in `DocumentReversal`; supplier bill write-off; supplier claims post their own credit with verified quantities; payroll deductions need an account, minor-unit rounding; inclusive / compound tax per tax; units-of-production and declining-balance depreciation; FA-to-GL reconciliation; consolidation average rates; bank matching to GL lines; cash-flow FX effect | merged into `main` 2026-11-17 (not pushed) — written by another session that could not compile. At merge: compiles; its 28 new / changed test classes ran on a private Postgres; 12 failures fixed (V519 tenant policy: a claim's quantity lines were invisible outside a tenant transaction; four test expectations: credit note on a product the invoice did not sell, payment void without an Idempotency-Key, 201 for an idempotent route, refusal wording); re-run green except `InventoryHardeningIT.ledgerGuardBypass` (external-DB setup). The combined run of both branches on merged `main` (191 classes + `ModularityTests` / `ArchitectureTests`) was stopped by low memory on the box after 15 min, with no failures so far: **not completed**. Full `./gradlew build` not run. Open owner decisions: separation of duties on by default for document reversals; reversals for supplier claims, opening balances, POS write-offs and PO entries; the bill page listing write-offs |
| A0 | Finance readiness audit A0, ledger integrity check ([spec](spec/accounting.md#ledger-integrity-check-finance-readiness-audit-a0-2026-11-23)): `GET /reports/accounting/integrity` runs checks I1–I7, I9, I11 read-only; nightly `LedgerIntegrityJob` keeps one `LedgerIntegrityFinding` per failing check (V650) and alerts when one opens; read-only data checks D0–D9 in `docs/audits/` | done — `LedgerIntegrityIT` (full build not run) |
| A1 | Finance readiness audit A1, period end dates ([deviations](spec/accounting.md#finance-readiness-audit-deviations-owner-approved-2026-11-23-with-the-audit-plan)): a date-only period end is stored as 23:59:59.999 of that day (POST/PATCH `/fiscal-periods`, onboarding, demo seed; `WallClockDays`), the web shows stored bounds as calendar days; reviewed repair script for existing open periods in `docs/audits/2026-11-24-repair-midnight-period-ends.sql` (dry run by default) | done — `PeriodBoundsIT`, `WallClockDaysTest` (full build not run) |
| A2 | Finance readiness audit A2, generic reversal allowlist ([deviations](spec/accounting.md#accounting-controls-deviations-2026-11-17-owner-approved-fix-all-the-above-issues)): `POST /journal-entries/:id/reverse` (and the `journal_entry` workflow) accepts only manual entries and `recurring_entry`; every other source is refused by default with a 400 naming its own route or an adjusting journal (`GENERIC_REVERSAL_SOURCE_TYPES` in `packages/shared`); the web shows Reverse only where allowed | done — `GenericReversalAllowlistIT` (full build not run) |
| A3 | Finance readiness audit A3, close process ([deviations](spec/accounting.md#finance-readiness-audit-a3-the-close-process-owner-approved-2026-11-23-with-the-audit-plan)): a period with no P&L to close closes without an entry, break-even closes account against account, the year close waits only for open P&L, ledger totals never skip an account, VAT settlement undo (`POST /tax-settlements/:id/reverse`, V651), late POS cost of sales held by sale date, lock under the row lock | done — `CloseProcessIT` (full build not run) |
| A4 | Finance readiness audit A4, permissions ([deviations](spec/accounting.md#finance-readiness-audit-a4-permissions-and-the-database-role-owner-approved-2026-11-23-and-2026-11-24)): dashboard KPIs / activity need `report:accounting`, VAT settle and undo need the new `tax:settle` (V652), snapshot rebuild also needs `fiscal_period:update`, prod start-up refuses a `DB_USER` outside row-level security (`APP_DB_ROLE_CHECK=warn` to override), wrong-permission matrix over every write route | done — `GlControlPermissionsIT`, `DatabaseRoleValidatorIT`, `AuthorizationMatrixIT` (full build not run) |
| A5 | Finance readiness audit A5, AR / AP tie-out ([deviations](spec/accounting.md#finance-readiness-audit-a5-receivables-and-payables-tie-out-owner-approved-2026-11-23-with-the-audit-plan)): one measure — base currency at the posting rate, less unapplied payments, every control account, per partner — behind the AR / AP reconciliation reports, the tie-out snapshot (`GET /reports/accounting/tieout`), integrity check I8 `ar_ap_tieout` (nightly finding and alert) and an advisory close-checklist item; foreign documents storing rate 1 are measured at their posting rate; a customer's credit-note refund is no unapplied supplier payment | done — `ArApTieOutIT` (full build not run) |
| A6 | Finance readiness audit A6, posting-key reuse ([deviations](spec/accounting.md#finance-readiness-audit-a6-posting-key-reuse-owner-approved-2026-11-23-with-the-audit-plan)): a posting key replayed with other lines (net base per account and partner) is logged and recorded (`PostingKeyConflict`, V653) and listed by integrity check I13 `posting_key_reuse`; setting `accounting.postingKeyReuse` = `refuse` answers 409 instead; gratuity accrual posts one entry per run | done — `PostingKeyReuseIT` (full build not run) |
| G1 | Finance readiness audit gate G1, the last two ledger integrity checks ([spec](spec/accounting.md#finance-readiness-audit-gate-g1-integrity-checks-i10-and-i12-owner-approved-2026-11-23-with-the-audit-plan)): I10 `fixed_assets` (register against the fixed-asset accounts, the `fa.reconciliation` measure) and I12 `cash_drawers` (a closed shift's own journals against its count less its float); the integrity report now runs all 13 checks | done — `AssetAndDrawerIntegrityIT` (full build not run) |
| B0 | Finance readiness audit B0, the asset register ([spec](spec/accounting.md#finance-readiness-audit-b0-the-asset-register-owner-approved-2026-11-24)): `fa.register` / `fa.reconciliation` / I10 count a project-capitalised asset from its capitalisation date; the granite quarry demo seed registers its plant (register rows only); reviewed script `docs/audits/2026-11-24-register-gqdemo-plant.sql` for a company seeded before (dry run by default) | done — `FixedAssetReconciliationIT`, `GraniteQuarryDemoSeedIT` (full build not run) |
| B1 | Finance readiness audit B1, period coverage ([spec](spec/accounting.md#finance-readiness-audit-b1-period-coverage-owner-approved-2026-11-24)): `GET` and `PUT /fiscal-periods/controls` (books lock date for the whole day, before today, no older drafts, earlier needs `fiscal_period:reopen`; require a period; automatic periods; furthest date ahead) with a "Period controls" card on the fiscal periods page; nightly `FiscalPeriodCoverageJob` creates next year's periods 60 days ahead or alerts once a week; postings more than `accounting.futurePostingLimitDays` (default 366 since Wave D D5, 3650 before) ahead are refused | done — `PeriodControlsIT`, `FiscalPeriodCoveragePlanTest` (full build not run) |
| B-ORD | Stock ledger insertion order (V654): `InventoryLedger.seq` (identity) records insertion order; returns, cancellations and ledger-source reversals read issue rows by (`createdAt`, `seq`) instead of a random-UUID tie-break, so a return across lots made in the same millisecond follows issue order (fixes the `InventoryReturnsIdentityIT` flake) | done — `InventoryReturnsIdentityIT`, `DocumentReversalIT`, `InventoryAuditConservationIT`, `InventoryEngineGapsIT`, `CashSaleIT`, `ApplicationIT` (full build not run) |
| B2 | Finance readiness audit B2, opening-balance batch reversal ([spec](spec/accounting.md#finance-readiness-audit-b2-reversing-an-opening-balance-batch-owner-approved-2026-11-24)): `POST /opening-balances/{batchId}/reverse` (`opening_balance:post` and `journal_entry:reverse`, reason, optional date) cancels the batch's invoices, voids its bills and reverses its GL entry in one transaction; the generic reversal names the route; "Reverse batch" on the opening balances page | done — `OpeningBalanceReverseIT`, `GenericReversalAllowlistIT`, `GlControlPermissionsIT` (full build not run) |
| B4 | Finance readiness audit B4, database and deployment hardening ([spec](spec/accounting.md#finance-readiness-audit-b4-database-and-deployment-hardening-owner-approved-2026-11-24)): V655 pins the trigger functions' `search_path` (also in `afterMigrate`), validates the finance CHECKs, adds a positive line rate, a unique `reversalOfId` and reversal foreign keys; V656 statement-line `dedupeKey` with `ON CONFLICT DO NOTHING`; `--migrate-only` and a backup role so the API never holds the owner login (`docker-compose.prod.yml` `migrate` service, OPERATIONS 4b) | done — `FinanceDbHardeningIT`, `BankReconciliationIT` (full build not run) |
| B5a | Finance readiness audit B5, cash and bank account delete ([spec](spec/accounting.md#finance-readiness-audit-b5-fixes-for-issues-found-during-the-audit-owner-approved-2026-11-24)): `DELETE /accounts/cash-flow/:id` also makes the checks of `DELETE /accounts/:id` (protected or system account, child accounts, journal lines, account mapping) with the same messages, so an account with history is never soft-deleted out of the reports | done — `CashAccountDeleteIT` (full build not run) |
| B5b | Finance readiness audit B5, foreign AP relief ([spec](spec/accounting.md#finance-readiness-audit-b5-fixes-for-issues-found-during-the-audit-owner-approved-2026-11-24)): a bill write-off and a supplier claim settled against a bill relieve a foreign bill at its carrying rate (the rate it posted at), not at the table rate of the day, so AP ties after the rate moves | done — `ArApTieOutIT` (full build not run) |
| B5c | Finance readiness audit B5, journal rules ([spec](spec/accounting.md#finance-readiness-audit-b5-fixes-for-issues-found-during-the-audit-owner-approved-2026-11-24)): a draft is discarded only by its author or a `journal_entry:post` holder, audited; a reversal cannot be dated before its original; balance sheet without a valid `asOf` → 400 (was 500); idempotency keys released when a request is refused before its handler runs, multipart uploads fingerprinted by file hash | done — `JournalRulesB5IT`, `IdempotencyB5IT`, `GetRouteSweepIT` (full build not run) |
| B5d | Finance readiness audit B5, cash and bank dates ([spec](spec/accounting.md#finance-readiness-audit-b5-fixes-for-issues-found-during-the-audit-owner-approved-2026-11-24)): a shift's cash movements, deposits and variance post on its business date (end of an earlier day, or now when it is closed); a locked bank reconciliation refuses postings to the account on or before its day, and a default-dated reversal moves to today | done — `CashBankDatesB5IT` (full build not run) |
| B5e | Finance readiness audit B5, close reminders and small fixes ([spec](spec/accounting.md#finance-readiness-audit-b5-fixes-for-issues-found-during-the-audit-owner-approved-2026-11-24)): close checklist items `vat_settled`, `depreciation_posted`, `payroll_posted`, `recurring_failed`, `deferrals_released` (advisory); `ensureByCode` creation serialised (no 500 on a race); expense amount label in the org currency; bank-rule auto-post failures logged at WARN; debit-note lines posted as exact decimals; recurring drafts keep their posting key and maker through the engine | done — `PeriodCloseChecklistIT` (full build not run) |
| EXP-R | Expenses readiness ([audit](audits/2026-12-03-expenses-readiness-audit.md), [spec](spec/expenses.md#deviations)): R1 ledger / approval integrity, R2 VAT + controls (V829), R3 schedules + prepaid (V830), R4 web, R5 replay / isolation tests + docs, R6 statement currency + org timezone + parity scenario | built — PRs #149–#154 (stacked); `ExpenseIntegrityIT`, `ExpenseControlsReadinessIT`, `ExpenseScheduleReadinessIT`, `ExpenseReplayIsolationIT` + all `*Expense*IT` (full build not run) |
| B6 | Finance readiness audit B6, missing tests: `LedgerInvariantsCheck` runs after every accounting IT class (balanced entries, line/account tenancy, reversal links and mirrors; I10 fixed-asset and I12 cash-drawer tie-outs in the organizations the class created); `FinanceGapsB6IT` covers cross-tenant refusals, replay of reversal / period close, parallel transfers vs the funds check, parallel draft posts and parallel session opens | done (full build not run) |
| S094-C1a | ADR-S094 C1a, idempotency lease and fencing ([kernel deviation](spec/kernel.md#deviations), CONTRACT §6, V730; owner-approved OD-14): fixes D-IDEM-1 (a money request running past 2 minutes could run twice). Attempts with an owner token and a lease; compare-and-set takeover only without commit evidence; every write transaction fenced at commit; nested `REQUIRES_NEW` commits leave `IdempotencyEvidence`. TA-6: system-location find-or-create is retry-safe; the sales settings save creates `SALES-QUARANTINE` | done — `IdempotencyLeaseIT` (IL-1…IL-10, TP-6) plus 26 existing idempotency / POS / sync / sales / treasury classes (full build not run) |
| S094-C1b | ADR-S094 C1b, D-VAT-1 fix ([sales-postings §5a](spec/sales-postings.md), V731; AD-14 / AD-15 / AD-17): with `depositTaxPoint = receipt` the final invoice deducts each taxed down payment (deposit account, same tax, pro-rata, the last invoice takes the rest) instead of applying the net deposit, which charged the advance's VAT twice. Consumption in the posting transaction (`InvoicePostGuard.afterPost`); post-guard recheck; release on cancel; credit note on a down-payment invoice consumes its deposit; P9 / P10 refused for taxed down payments; zero-total invoices post as paid | done — `SalesDownPaymentVatIT` (9) plus 22 sales / invoicing / deposit / credit / tax classes (full build not run) |
| S094-C1 | ADR-S094 C1, sale state dimensions and explicit approval ([sales deviation](spec/sales.md#deviations), V732; OD-7 / OD-8): `status` is draft / confirmed / done / cancelled, with `approvalStatus` (not_required, required, pending, approved, rejected) and `saleType` beside it; the legacy value is returned as `stage` for one release and still filters. `POST /sales/orders/:id/submit-approval` and `/withdraw-approval`; confirm never submits. The approval is bound to a hash of the commercial content and to the reasons approved; the creator, submitter and last editor cannot approve unless `allowSelfApproval` (audited); `confirmOnApproval` confirms an order (never a cash sale) on approval, in a savepoint. Backfill with a count proof and database checks (I1, cash ⇒ paymentMode cash); TA-6 quarantine rows. Inbox decisions load the decider's permissions. Web: submit / withdraw buttons from `actions`, stage and approval badges, two new settings | done — `SalesApprovalIT` (11), `SalesApprovalContentTest` (5) plus 62 existing sales / CRM / credit / fleet / PLM / project / quality / sync classes, the architecture and modularity tests (full build not run) |
| S094-C2 | ADR-S094 C2, returns, credits, financial outcome and completion ([sales deviation](spec/sales.md#deviations), V733; AD-9 / AD-19 / AD-20): the sale stores its outcome (`paymentStatus` incl. credit_balance / refunded / credited / written_off / no_charge, `creditStatus`, `settlementStatus`, invoiced / credited / written off / received / refunded / kept as credit / outstanding / advance held), recomputed in every sales command, on `payment.allocated` / `payment.voided` / `creditnote.issued`, on deposit changes (new `DepositChangeListener` hook) and nightly; `POST /sales/orders/:id/keep-credit`; list filters. Billable B = physical − returned-and-credited − written off (new `qtyReturnCredited`, `qtyWrittenOff`), zero-value lines never billed, to-invoice / post guard / reconciliation net of credits, credit exposure and forecast on the same basis. Done also waits for every POD, open return and held advance. Returns name their delivery (`loadLineId`, `GET /sales/returns/returnable`), come back at that delivery's cost / lot / serials, serials checked, condition at inspection (no restock of damaged goods), refund over the original tender; claims without goods need `sales:return:write_off` and another approver; the credit flow refuses `return` credits on sale invoices. Web: payment badges and column, outcome panel, keep-credit, delivery / serial / condition inputs on returns | done — `SalesOutcomeIT` (12), `SalesReturnIssueIT` (5), `SalesOutcomeRulesTest` (4), `SalesReturnIT` (updated) plus 66 existing sales / invoicing / credit / CRM / fleet / PLM / project / quality / sync classes, the architecture and modularity tests; web tsc / eslint / i18n (full build not run) |
| S094-C2b | ADR-S094 C2b, revenue deferral for invoice-before-delivery ([sales deviation](spec/sales.md#deviations), V734; AD-2 = contract liability, AD-16 = dispatch): per sale line T = net invoiced − (net dispatched − returned-and-credited − written off), held in `SalesRevenueDeferral` layers per posted invoice line at that invoice's rate, every change a `SalesRevenueMovement` and a difference entry (Dr revenue / Cr contract liability, source `sales_revenue_deferral`; reverse, source `sales_revenue_release`). Hooks inside the changing transaction: invoice post (`afterPost`), cancel of a posted invoice (new `InvoicePostGuard.afterCancel`), fleet dispatch / POD bring-back / load return (new `DeliverySourcePort.deliveryChanged`), quantity credits, fulfilment rebuild, nightly re-sync. New `POST /sales/orders/:id/lines/:lineId/credit-undelivered` (quantity credit notes + close short); close-short refused while deferred. Sources registered in `SubledgerSources`. Web: deferred quantity per line, "Credit undelivered" action, deferred revenue on the billing tab . Lock order: event reactions (`recomputeInvoiced`, fulfilment rebuild) take the sale before its lines, as commands do (fixes a deadlock with return / invoice commands) | done — `SalesRevenueDeferralIT` (10, incl. LO-1 lock order) plus 37 existing classes — sales: SalesBillingIT, SalesInvoiceabilityIT, SalesDownPaymentVatIT, SalesInvoiceIntegrityIT, SalesFulfilmentIT, SalesOrderIT, SalesOutcomeIT, SalesReturnIT, SalesReturnFlowIT, SalesReturnIssueIT, SalesDeliveryIT, SalesDeliveryManagementIT, SalesLifecycleIntegrityIT, SalesReadinessR2R4IT, SalesReadinessR6IT, SalesWeighbridgeIT, SalesQuantityBucketsIT, SalesStabilizationIT, SalesHandoverIT, CashSaleIT, SalesApprovalIT, SalesAccountingPolicyIT, SalesCustomerWeightIT, SalesCreditPolicyIT; fleet: FleetDispatchIT, FleetWeighbridgeDispatchIT, FleetPhase1EndToEndIT; accounting / invoicing / kernel: GenericReversalAllowlistIT, TenantRowSecurityIT, DocumentReversalIT, Acc0ReversalIT, InvoicingIT; other: IntegrityI2IT, InventoryReturnsIdentityIT, GatePassIT, QuarryIT, CentralCreditIT, the architecture and modularity tests; web tsc / eslint / i18n (full build not run) |
| S094-C3a | ADR-S094 C3a, the branch cash sale as a Sale of type `cash` ([sales deviation](spec/sales.md#deviations), V735; AD-1 / AD-5 / AD-6 / AD-7 / AD-8, OD-1 / OD-6 / OD-8 / OD-9): drafted at the branch from its sales profile (walk-in customer, `CSS-` number, organization currency, buyer identity); tender lines `SalesOrderPayment` (cash with change, MTN / Airtel mobile money, bank, card; verification and segregation of duties; excess refused); one confirm transaction = counter pickup (stock issue and POD with the handover, no delivery approval or QC, prepaid credit decision), invoice from the sale posted as a system step from the single gap-free series, one receipt per tender, fiscal outbox row (`FiscalDocument.salesOrderId`), timeline `SalesOrderEvent`; postings P4 + P8 + P11 only. Generic order routes accept the order or the cash-sale permission by type; new routes payments / verify / events / fiscal / fiscal retry / payment-modes; visibility by type (cash: `read_all`, working branch or creator). Legacy `/sales/cash-sales` unchanged; no web change (C6) | done — `SalesCashSaleIT` (11: F1 exact journals, TP-1 one transaction, FI-1/5/6/8/9, PM, segregation, PH, CC-3 / CC-5 / CC-7, AP-8, authorization) plus 42 existing sales / fleet / invoicing / accounting / credit / CRM / quality / inventory / sync classes, the architecture and modularity tests (full build not run) |
| S094-C3b | ADR-S094 C3b, the cash Reverse and the fiscal outbox recovery ([sales deviation](spec/sales.md#deviations), V736): `POST /sales/orders/:id/reverse` (`sales:cash_sale:void`, Idempotency-Key). Credit-note approval first, on a prepared draft (TA-10); then the fiscal cancel in its own committed transaction (phase 1, TA-5; refused while the document's outcome is unknown, FR-5); then one transaction for the return of every line on its delivery, the credit note (prepared draft checked), the refund per original tender or the credit kept, and the sale `cancelled` with `reversedAt` and its outcome kept (I6, database check). Detail: `reverse` action and `reversalStage`. Fiscal outbox: claim / call outside any transaction / record by attempt; unknown outcomes looked up first and resent under the same reference after the provider's settlement time; `review` and `POST /sales/orders/:id/fiscal/:fiscalId/resolve` (`sales:cash_sale:review`) for providers without lookup or deduplication; stuck alert after 30 minutes. No web change (C6) | done — `SalesCashReversalIT` (7: refund over two tenders, credit, approval before the fiscal cancel, RV-1…RV-4, FR-5 / phase 1, checks, CC-6), `SalesFiscalRecoveryIT` (5: FR-1…FR-4, RC-5, alert), `SalesCashSaleIT` (+2: TP-3, TP-4 / RC-6) plus the C3a regression set; see the PR for the run (full build not run) |
| S094-C4 | ADR-S094 C4, the typed source contract of customer documents ([invoicing deviation](spec/invoicing.md#deviations), [sales deviation](spec/sales.md#deviations), V737; AD-13, OD-3): `SourceRef` (14 kinds, each with its owner module and document types); `DocumentBuilderService` is the only `Document` insert point (the recurring job and the documents engine write through ports it implements, rows unchanged); `Document.sourceKind` backfilled from stored evidence, then required on sales invoices and credit notes by a validated check; not serialized (parity). Organization setting `invoicing.manualCustomerInvoices` (`allowed` default, `blocked` refuses `POST /invoices` and standalone `POST /credit-notes`). No route or response change; no web change | done — `DocumentInsertScanTest` (2), `DocumentSourceKindIT` (2), `ManualInvoicePolicyIT` (1), a `sourceKind` assertion per creator in 18 existing ITs (+1 batch-invoice test in `SalesBillingIT`, +1 transport-only case in `SalesInvoiceabilityIT`), `FinancialReportIntegrityIT` fixture; see the PR for the run (full build not run) |
| S094-C4b | ADR-S094 C4b, fiscal documents of a Sale's invoices and credit notes ([sales deviation](spec/sales.md#deviations), [invoicing deviation](spec/invoicing.md#deviations), V738; AD-5): every posted invoice of an order-type Sale (`sale`, `sale_down_payment`, `sale_milestone`, zero-total included) queues a fiscal `issue` in its posting transaction, and a posted credit note on a registered sale invoice queues a `credit_note` (new `InvoicePostGuard.afterCreditNotePost`, called by `CreditNoteService.post`), sent once the invoice is registered, with its fiscal number. Rows `FiscalDocument.ownerKind = document` (`doc:<documentId>:<op>:<n>`, one live operation per document; the sale's `fiscalStatus` untouched); provider = the sale's branch profile, else `none`. A registered invoice is credited, not cancelled (409 while open, 400 once registered outside; `none` records a cancel). Fiscal routes of a sale follow its type (`sales:order:read`, `sales:invoice:create` for orders). Cash sales unchanged (one sale-level document; Reverse credit note not registered). No new route or response field; no web change | done — `SalesInvoiceFiscalIT` (8), `SalesCashReversalIT` and `SalesDownPaymentVatIT` assertions; see the PR for the regression run (full build not run) |
| S094-C6 | ADR-S094 C6, the cash sale on the Sale screens ([sales deviation](spec/sales.md#deviations), no migration): Sales → Cash Sales (`/sales/cash`, `/sales/cash/new`; detail `/sales/orders/:id`, now open to `sales:cash_sale:read`); the sale list filters by type (orders, cash sales, all). Cash screen: buyer identity, branch and counter, tender lines (payment mode or method + MTN / Airtel provider, cash handed over and change, card approval code, attachments, verify / not received / remove), "Confirm sale & hand over" with the handover block and serial numbers (sale lines now carry `serialTracking`), fiscal operations with Send again / Reconcile, the Reverse wizard, partial return, timeline. Order-type sales list their invoices' fiscal registrations (C4b). The sale list search also matches a cash sale's buyer name. Legacy cash sales: no new sale from the web, drafts discard-only, confirmed ones finish head-office processing; legacy routes unchanged until C8. Tours `sales.cash-sale` v3 and `sales.branch-cash-full` v2 | done — web: vitest `sale-cash-api.test.ts` (7), tour catalog, offline cache policy, typecheck, lint, i18n check; backend: `SalesCashSaleIT` (serialTracking, buyer-name search), `SalesOrderIT`, `SalesCashReversalIT` (full build not run; no browser e2e suite exists) |
| S094-C7 | ADR-S094 C7, central sales reporting ([sales deviation](spec/sales.md#deviations), V739): channel per billed sale (12 keys from `sourceKind`; a credit note follows the invoice it credits; old keys `sales_order` / `branch_cash` still filter); POS invoice and refund lines in the report center fact; functional amounts at each document's carrying rate (fixes foreign API documents reported at the stated rate 1); Branch Cash Sales on cash Sales plus legacy submissions; new category `reconciliation` (`report:accounting`): `ledger-reconciliation` (R5a–R5g per document, tolerance 0.01), `revenue-bridge` (R5f), `reconciliation-exceptions`; views `reporting.sales_orders`, `reporting.sales_register`, `bi.sales_orders`, `bi.sales_lines` + `channel` / `functionalSubtotal`; BI datasets `sales-orders`, `sales-register`. Web: Sales → Reporting → Ledger Reconciliation page | done — `SalesCentralReportingIT` (7: channels, POS facts, branch cash, views, reconciliation incl. a planted difference, FX carrying rate, authorization), `SalesReportCenterIT`, `BiExportIT`, `CashSaleIT`, `SalesCashSaleIT`, `SalesStabilizationIT`, `SalesAccessIT`, `SalesCommissionTargetIT`; web tsc / eslint / i18n / vitest (full build not run) |
| S094-C7b | ADR-S094 C7b, period-end accrual of revenue delivered but not invoiced ([sales deviation](spec/sales.md#deviations), V740; AD-3 = period-end accrual): per sale line A = max(D − R − W − N, 0) as of the end of the period-end day (org time zone), valued at the net unit price and the sale's rate; `SalesUnbilledAccrual` / `SalesUnbilledAccrualLine` (RLS; one posted accrual per organization and day); accrual Dr `unbilled_receivable` / Cr the invoice's revenue account, no VAT, dated the period end (source `sales_unbilled_accrual`) and its mirror dated `reverseOn` (source `sales_unbilled_accrual_reversal`), posted together; cancel reverses both. Routes `GET /sales/unbilled-accruals`, `GET /sales/unbilled-accruals/preview`, `GET /sales/unbilled-accruals/:id` (`report:accounting`), `POST /sales/unbilled-accruals` (`journal_entry:post`), `POST /sales/unbilled-accruals/:id/cancel` (`journal_entry:reverse`), both commands with a required Idempotency-Key. Sources registered in `SubledgerSources`; classified by the R5f bridge. Refused under revenue policy `at_ownership_transfer`. Web: Sales → Reporting → Unbilled Revenue Accruals (preview, problems, post, list, cancel) | done — `SalesUnbilledAccrualIT` (5: entries and dates, 409 on a second accrual, R5f difference 0; figures as of the period end incl. backdated dispatch and a return; foreign sale at its rate; cancel reverses both and frees the day; authorization and validation), `GenericReversalAllowlistIT`, `TenantRowSecurityIT`, `SalesCentralReportingIT`, `SalesReportCenterIT`, `SalesRevenueDeferralIT`, the architecture and modularity tests; web tsc / eslint / i18n / vitest (full build not run) |
| Invoice lock order 2026-12-23 | Posting or cancelling an invoice of a sale and posting a credit note on it take the sale first ([ADR-S094](adr/ADR-S094-centralized-sales.md), LO-2; no migration): no more HTTP 409 from a deadlock with the reaction to an earlier delivery or invoice |
| S095 | ADR-S095, cash sales retired ([sales deviation](spec/sales.md#deviations), V741, owner request 2026-11-29): branch cash sales (`/sales/cash-sales`, `/sales/branch-profiles`, `SalesSubmission*`) and the cash Sale (`saleType = cash`, payments / events / reverse routes, `SalesOrderPayment`, `SalesOrderEvent`, cash-only columns) removed with their permissions, events, reports and web screens; users sell through sales orders. Fiscal outbox kept for order invoices and credit notes, provider now `SalesSettings.fiscalProvider` (AD-5 deviation). V741 refuses to run while cash-sale transactions remain | done — `CashSaleRetiredIT`, `SalesInvoiceFiscalIT`, `SalesFiscalRecoveryIT`, `SalesCentralReportingIT`, `SalesAccountingPolicyIT`, `GatePassIT`, `ApplicationIT` plus the sales / delivery / credit / fleet regression set; V741 applied to a copy of live (full build not run) |
| Sales reports 2026-12-22 | Sales → Reporting made reliable ([sales reports](spec/sales-reports.md), [ADR-S057](adr/ADR-S057-sales-report-center.md) and [ADR-S094 §9.4](adr/ADR-S094-centralized-sales.md), revisions of 2026-12-22; no new route; V876 rewrites the function `company_between` with the same answers): every filter a report offers is applied to the whole report, an unknown one is refused with 400, and the answer names what was applied, cut and compared; till sales, till returns (also those without a receipt) and menu items are in the invoice, billing, collection, tax and return reports; the report center, analytics, targets, presentation and performance KPIs take the same figure from one query; periods are compared by one rule, which goes by what the page says the period stands for (`span`); a past "as of" date rebuilds balances; new report Orders to Invoice; money paid back is not "paid", write-offs are shown apart, deposits count when they are received (M4), commissions follow the invoice, and the unbilled revenue accrual leaves out what can never be invoiced (damaged, missing or refused on delivery); a report over a year of 60,000 sales answers in seconds instead of minutes, and one that runs longer than 60 seconds is stopped ([speed](spec/sales-reports.md#speed)). Web: the six pages of the menu keep their filters in the address, ask again on every change and say which figures are still loading; files and prints follow the screen; all of their phrases in ti, lg, sw, am and ar (the titles, descriptions and column names of the reports, which the server sends, stay English) | done — `SalesReportFilterIT` (13), `SalesReportFiguresIT` (19, worked out by hand), `SalesTillReportingIT` (3), `SalesReportQueriesIT` (5), `SalesReportPeriodTest`, `SalesReportFileTest`, extended `SalesCommissionTargetIT` (18), `SalesUnbilledAccrualIT` (7), `SyncSalesIT` (10), `CompanyDayFunctionsIT` (5), `SalesCentralReportingIT`, `SalesKpiSourceIT`; the other sales, performance and till report tests, the architecture and modularity tests; web tsc / eslint / i18n / vitest (full build not run) |
| Sales report totals 2026-12-25 | The rows of a sales report add up to the total under them ([sales reports](spec/sales-reports.md#rows-and-their-total); no migration, no new route, same fields): lists by day, week, month, quarter and year leave out the periods without activity and say so (the chart keeps them), rows are drawn inside the list as the reader scrolls instead of stopping at 200 above the total, a total that counts a customer or invoice once says so, Slow-Moving Products totals every product, the target reports say which targets their total leaves out; a period opens its sales or receipts and a figure of Sales Summary opens the list it is made of. The totals themselves were right and are unchanged. `SalesReportRowsTest`, `SalesReportFiguresIT`, `SalesReportFilterIT`, `SalesCommissionTargetIT` |
| Excel files of the sales reports 2026-12-25 | Each Excel file of a sales report is built through a temporary file of its own, no longer through the library's shared folder `/tmp/poifiles`: when another user of the machine had made that folder, every Excel export answered 500 (no migration, no new route, same files). Tests: `SalesReportFileTest` |
| Own password and PIN 2026-12-23 | Web only: *Change password* in the user menu for everybody (`POST /auth/change-password`); *Change PIN* and *Change password* in the user menu of the till, for the person signed in there (`/pos/auth/change-pin`, `/pos/auth/change-password`); one window for the menu, the settings page and the till; the till says when a password or PIN was refused or changed; the branch picker only for logins with `branch:read` |
| Wave C | Accounting readiness audit 2026-12-03, C0–C8 ([spec](spec/accounting.md#accounting-readiness-wave-c-audit-2026-12-03-owner-approved); V820–V828): posting correctness in the posting modules, bank statement files into reconciliation, sub-ledger tie-outs with alerting and the close gate, close and periods, controls and audit trail, operations and performance, rental deposits on the GL, hygiene | done, on main and live (PRs #142, #143) |
| Wave D | Accounting readiness review 2026-12-14, D0–D11 ([spec](spec/accounting.md#accounting-readiness-wave-d-review-2026-12-14-owner-approved); V860–V862; decisions S1–S7): D1 unpaid supplier expenses are supplier debts, D2 tie-outs I21–I28 for the remaining sub-ledgers, D3 a ledger finding reminds daily and reaches someone, D4 money requests sent twice post once, D5 posting correctness (manual post audit, delivery-loss date, no-receipt return tax, tips, 366-day limit), D6 controls (sign-off permission, POS write-off pairs, closed-books and same-company guards), D7 evidence (stored integrity report, restore test compares the ledger, VAT reports count POS returns, volume result), D8 web and documents, D9 till shifts can be reconciled on screen (found by the gate rehearsal of 2026-12-15, [record](audits/2026-12-15-acct-wave-d-gate-rehearsal.md)), D10 recovery drill record and runbook fixes ([record](audits/2026-12-15-acct-wave-d-pitr-drill.md)), D11 rental amounts are exact decimals | built, tests green per step; PRs #195–#205 merged 2026-12-17 (`main` d56f3211, CI green) and deployed to the demo server the same day. Release gates rehearsed on a restored copy 2026-12-15 and repeated on `main` and on the deployed server 2026-12-17 ([record](audits/2026-12-15-acct-wave-d-gate-rehearsal.md)). The production-server checklist is in the spec |
| Wave D go-live | Follow-ups of the Wave D review, decided 2026-12-18 ([spec](spec/accounting.md#d12--a-paid-payroll-run-is-not-reversed-decision-s8-finding-n1); no migration; decisions S8–S10): D12 a payroll run whose pay was sent or paid, or whose deductions were remitted, is not reversed; D13 the "Till shift reconciliation" separation-of-duties pair (on until a company switches it off) lets a company with one user reconcile its own shift, audited; D14 the landed-cost reconciliation report measures clearing as the nightly check I26 does | done, on main and live (PR #212); gate of 2026-12-20: [record](audits/2026-12-20-acct-production-gate.md) |
| Past-day lists 2026-12-23 | Open receivables and payables at a past day follow the ledger ([spec](spec/reporting.md#deviations-and-limits); no migration, no new route, same fields): AR / AP ageing, open documents, the reconciliation reports and the AR / AP line of the month-end checklist count refunds, applied credit notes, deposits, write-offs, debit notes, claims, and voids, reversals and cancellations made after the month was closed; the order of a list is fixed. `OpenItemsAtPastDayIT` (4), `ArApTieOutIT`, `FinancialReportIntegrityIT` |
| later | Accounting-policy engine, posting-rule versioning | open. Built since this row was written: the ledger-integrity screen (A0, D7), recurring and deferred entries and impairment (ADR-S073, `GlAutomationIT`), assets under construction (ADR-S074), tax groups (`core/TaxesIT`), bank matching rules (`BankLedgerMatchIT`) |

## kernel

- [x] GET /api/v1/approval-policies — ApprovalPolicyController.list
- [x] POST /api/v1/approval-policies — ApprovalPolicyController.create
- [x] DELETE /api/v1/approval-policies/:id — ApprovalPolicyController.remove
- [x] GET /api/v1/approval-policies/:id — ApprovalPolicyController.findOne
- [x] PATCH /api/v1/approval-policies/:id — ApprovalPolicyController.update
- [x] GET /api/v1/approval-workflows — ApprovalWorkflowController.list
- [x] POST /api/v1/approval-workflows — ApprovalWorkflowController.create
- [x] DELETE /api/v1/approval-workflows/:id — ApprovalWorkflowController.remove
- [x] GET /api/v1/approval-workflows/:id — ApprovalWorkflowController.findOne
- [x] PATCH /api/v1/approval-workflows/:id — ApprovalWorkflowController.update
- [x] GET /api/v1/approvals — ApprovalsController.list
- [x] GET /api/v1/approvals/:id — ApprovalsController.findOne
- [x] POST /api/v1/approvals/:id/decide — ApprovalsController.decide
- [x] POST /api/v1/approvals/request — not offered: a document files its own request (approved deviation 2026-12-20, ADR-S061)
- [x] GET /api/v1/audit-logs — AuditLogController.list
- [x] POST /api/v1/auth/change-password — AuthController.change
- [x] POST /api/v1/auth/forgot-password — AuthController.forgot
- [x] POST /api/v1/auth/login — AuthController.login
- [x] GET /api/v1/auth/me — AuthController.me
- [x] POST /api/v1/auth/mfa-login — AuthController.mfaLogin
- [x] POST /api/v1/auth/mfa/disable — AuthController.disable
- [x] POST /api/v1/auth/mfa/enroll — AuthController.enroll
- [x] POST /api/v1/auth/mfa/verify — AuthController.verifyEnroll
- [x] GET /api/v1/auth/permissions — PermissionsController.catalog
- [x] POST /api/v1/auth/refresh — AuthController.refresh
- [x] POST /api/v1/auth/reset-password — AuthController.reset
- [x] GET /api/v1/auth/sessions — AuthController.sessions
- [x] DELETE /api/v1/auth/sessions/:id — AuthController.revoke
- [x] GET /api/v1/files — FilesController.list
- [x] DELETE /api/v1/files/:id — FilesController.remove
- [x] GET /api/v1/files/:id/download — FilesController.download
- [x] POST /api/v1/files/:id/signed-url — FilesController.signedUrl
- [x] POST /api/v1/files/upload — FilesController.upload
- [x] GET /api/v1/health — HealthController.liveness
- [x] GET /api/v1/health/live — HealthController.liveness
- [x] GET /api/v1/health/ready — HealthController.readiness
- [x] GET /api/v1/health/startup — HealthController.startup
- [x] GET /api/v1/metrics — MetricsController.metrics
- [x] GET /api/v1/notifications — NotificationsController.list
- [x] DELETE /api/v1/notifications/:id — NotificationsController.remove
- [x] PATCH /api/v1/notifications/:id/read — NotificationsController.markRead
- [x] GET /api/v1/notifications/preferences — NotificationsController.prefs
- [x] PATCH /api/v1/notifications/preferences — NotificationsController.setPref
- [x] POST /api/v1/notifications/read-all — NotificationsController.markAllRead
- [x] POST /api/v1/notifications/test — NotificationsController.test
- [x] DELETE /api/v1/push/subscribe — PushController.unsubscribe
- [x] POST /api/v1/push/subscribe — PushController.subscribe
- [x] DELETE /api/v1/push/subscribe/:id — PushController.unsubscribeById
- [x] GET /api/v1/push/vapid-public-key — PushController.publicKey
- [x] GET /api/v1/reports/access/catalog — ReportAccessController.catalog
- [x] GET /api/v1/reports/access/me — ReportAccessController.me
- [x] GET /api/v1/reports/access/roles — ReportAccessController.roles
- [x] PUT /api/v1/reports/access/roles/:roleId — ReportAccessController.setRole
- [x] GET /api/v1/roles — RolesController.list
- [x] POST /api/v1/roles — RolesController.create
- [x] DELETE /api/v1/roles/:id — RolesController.remove
- [x] GET /api/v1/roles/:id — RolesController.findOne
- [x] PATCH /api/v1/roles/:id — RolesController.update
- [x] GET /api/v1/search — SearchController.global
- [x] GET /api/v1/settings — SettingsController.list
- [x] DELETE /api/v1/settings/:key — SettingsController.unset
- [x] PUT /api/v1/settings/:key — SettingsController.set
- [x] GET /api/v1/settings/company — CompanySettingsController.getCompanySettings
- [x] PUT /api/v1/settings/company — CompanySettingsController.putCompanySettings
- [x] GET /api/v1/settings/developer — CompanySettingsController.getDeveloperSettings
- [x] PUT /api/v1/settings/developer — CompanySettingsController.putDeveloperSettings
- [x] GET /api/v1/settings/effective — SettingsController.effective
- [x] GET /api/v1/settings/features — CompanySettingsController.getFeatures
- [x] GET /api/v1/settings/inventory-defaults — SettingsController.getInventoryDefaults
- [x] PUT /api/v1/settings/inventory-defaults — SettingsController.setInventoryDefaults
- [x] GET /api/v1/users — UsersController.list
- [x] POST /api/v1/users — UsersController.create
- [x] DELETE /api/v1/users/:id — UsersController.remove
- [x] GET /api/v1/users/:id — UsersController.findOne
- [x] PATCH /api/v1/users/:id — UsersController.update
- [x] DELETE /api/v1/users/:id/pin — UsersController.clearPin
- [x] POST /api/v1/users/:id/pin — UsersController.setPin
- [x] POST /api/v1/users/:id/reset-password — UsersController.resetPassword
- [x] POST /api/v1/users/:id/unlock — UsersController.unlock

Not in the generated table (the extractor misses one-line handlers) but ported in P1 with the same contract:

- [x] GET /api/v1/feature-flags — FeatureFlagsController.list
- [x] POST /api/v1/feature-flags — FeatureFlagsController.set
- [x] DELETE /api/v1/feature-flags/:key — FeatureFlagsController.unset
- [x] GET /api/v1/feature-flags/modules/catalog — FeatureFlagsController.catalog
- [x] GET /api/v1/feature-flags/modules — FeatureFlagsController.modules
- [x] POST /api/v1/feature-flags/modules/:name/enable — FeatureFlagsController.enable
- [x] PATCH /api/v1/feature-flags/modules/:name/disable — FeatureFlagsController.disable
- [x] GET /api/v1/recurring — RecurringController.list
- [x] GET /api/v1/recurring/:id — RecurringController.findOne
- [x] POST /api/v1/recurring — RecurringController.create
- [x] PATCH /api/v1/recurring/:id/pause|resume|end — RecurringController.pause/resume/end
- [x] GET /api/v1/webhooks/endpoints — WebhooksController.list
- [x] POST /api/v1/webhooks/endpoints — WebhooksController.create
- [x] PATCH /api/v1/webhooks/endpoints/:id — WebhooksController.update
- [x] POST /api/v1/webhooks/endpoints/:id/rotate — WebhooksController.rotate
- [x] DELETE /api/v1/webhooks/endpoints/:id — WebhooksController.remove
- [x] GET /api/v1/webhooks/deliveries — WebhooksController.deliveries

P1 complete. `/procurement/three-way-match/*` (3 routes; Nest service lives in kernel) moved to the
procurement section (P4) with the procurement tables it reads.

## core

- [x] GET /api/v1/addresses — AddressController.list
- [x] POST /api/v1/addresses — AddressController.create
- [x] DELETE /api/v1/addresses/:id — AddressController.remove
- [x] GET /api/v1/addresses/:id — AddressController.findOne
- [x] PATCH /api/v1/addresses/:id — AddressController.update
- [x] GET /api/v1/branches — BranchController.list
- [x] POST /api/v1/branches — BranchController.create
- [x] DELETE /api/v1/branches/:id — BranchController.remove
- [x] GET /api/v1/branches/:id — BranchController.findOne
- [x] PATCH /api/v1/branches/:id — BranchController.update
- [x] GET /api/v1/contacts — ContactController.list
- [x] POST /api/v1/contacts — ContactController.create
- [x] DELETE /api/v1/contacts/:id — ContactController.remove
- [x] GET /api/v1/contacts/:id — ContactController.findOne
- [x] PATCH /api/v1/contacts/:id — ContactController.update
- [x] GET /api/v1/fiscal-periods — FiscalPeriodController.list
- [x] POST /api/v1/fiscal-periods — FiscalPeriodController.create
- [x] DELETE /api/v1/fiscal-periods/:id — FiscalPeriodController.remove
- [x] GET /api/v1/fiscal-periods/:id — FiscalPeriodController.findOne
- [x] PATCH /api/v1/fiscal-periods/:id — FiscalPeriodController.update
- [x] GET /api/v1/fiscal-positions — FiscalPositionController.list
- [x] POST /api/v1/fiscal-positions — FiscalPositionController.create
- [x] DELETE /api/v1/fiscal-positions/:id — FiscalPositionController.remove
- [x] GET /api/v1/fiscal-positions/:id — FiscalPositionController.get
- [x] PATCH /api/v1/fiscal-positions/:id — FiscalPositionController.update
- [x] PATCH /api/v1/fiscal-positions/:id/restore — FiscalPositionController.restore
- [x] GET /api/v1/fiscal-positions/deleted — FiscalPositionController.deleted
- [x] POST /api/v1/organizations/accept-invite — OrganizationsController.acceptInvite
- [x] POST /api/v1/organizations/bootstrap — OrganizationsController.bootstrap
- [x] GET /api/v1/organizations/me — OrganizationsController.me
- [x] PATCH /api/v1/organizations/me/branch — OrganizationsController.setMyBranch
- [x] PATCH /api/v1/organizations/me/settings — OrganizationsController.updateSettings
- [x] GET /api/v1/organizations/users — OrganizationsController.listUsers
- [x] PATCH /api/v1/organizations/users/:id/deactivate — OrganizationsController.deactivate
- [x] POST /api/v1/organizations/users/invite — OrganizationsController.invite
- [x] GET /api/v1/partner-categories — PartnerCategoryController.list
- [x] POST /api/v1/partner-categories — PartnerCategoryController.create
- [x] DELETE /api/v1/partner-categories/:id — PartnerCategoryController.remove
- [x] GET /api/v1/partner-categories/:id — PartnerCategoryController.findOne
- [x] PATCH /api/v1/partner-categories/:id — PartnerCategoryController.update
- [x] GET /api/v1/partners — PartnerController.list
- [x] POST /api/v1/partners — PartnerController.create
- [x] DELETE /api/v1/partners/:id — PartnerController.remove
- [x] GET /api/v1/partners/:id — PartnerController.findOne
- [x] PATCH /api/v1/partners/:id — PartnerController.update
- [x] GET /api/v1/payment-terms — PaymentTermController.list
- [x] POST /api/v1/payment-terms — PaymentTermController.create
- [x] DELETE /api/v1/payment-terms/:id — PaymentTermController.remove
- [x] GET /api/v1/payment-terms/:id — PaymentTermController.get
- [x] PATCH /api/v1/payment-terms/:id — PaymentTermController.update
- [x] PATCH /api/v1/payment-terms/:id/restore — PaymentTermController.restore
- [x] GET /api/v1/payment-terms/deleted — PaymentTermController.deleted
- [x] GET /api/v1/product-categories — ProductCategoryController.list
- [x] POST /api/v1/product-categories — ProductCategoryController.create
- [x] DELETE /api/v1/product-categories/:id — ProductCategoryController.remove
- [x] GET /api/v1/product-categories/:id — ProductCategoryController.findOne
- [x] PATCH /api/v1/product-categories/:id — ProductCategoryController.update
- [x] GET /api/v1/products — ProductController.list
- [x] POST /api/v1/products — ProductController.create
- [x] DELETE /api/v1/products/:id — ProductController.remove
- [x] GET /api/v1/products/:id — ProductController.findOne
- [x] PATCH /api/v1/products/:id — ProductController.update
- [x] PATCH /api/v1/products/:id/restore — ProductController.restore
- [x] GET /api/v1/products/resolve-barcode — ProductController.resolveBarcode
- [x] GET /api/v1/products/search — ProductController.search
- [x] GET /api/v1/taxes — TaxController.list
- [x] POST /api/v1/taxes — TaxController.create
- [x] DELETE /api/v1/taxes/:id — TaxController.remove
- [x] GET /api/v1/taxes/:id — TaxController.findOne
- [x] PATCH /api/v1/taxes/:id — TaxController.update
- [x] GET /api/v1/uom-categories — UomCategoryController.list
- [x] POST /api/v1/uom-categories — UomCategoryController.create
- [x] DELETE /api/v1/uom-categories/:id — UomCategoryController.remove
- [x] GET /api/v1/uom-categories/:id — UomCategoryController.findOne
- [x] PATCH /api/v1/uom-categories/:id — UomCategoryController.update
- [x] GET /api/v1/uoms — UomController.list
- [x] POST /api/v1/uoms — UomController.create
- [x] DELETE /api/v1/uoms/:id — UomController.remove
- [x] GET /api/v1/uoms/:id — UomController.findOne
- [x] PATCH /api/v1/uoms/:id — UomController.update
- [x] POST /api/v1/uoms/convert — UomController.convert

### core — post-parity additions (per-product units, ADR-S003)

No new routes. `POST/PATCH /products` accept `units[]`; purchase / sales / return lines accept a unit and
freeze `uomId` + `uomFactor` (V5). Owner-approved 2026-11-27 — see "Deviations" in `spec/core.md`,
`spec/procurement.md`, `spec/invoicing.md`, `spec/pos.md`. Tests: `ProductUnitsIT`.

## accounting

- [x] GET /api/v1/account-categories — AccountCategoryController.list
- [x] GET /api/v1/account-categories/:id — AccountCategoryController.findOne
- [x] GET /api/v1/account-categories/usage — AccountCategoryController.usage
- [x] GET /api/v1/account-mappings — AccountMappingController.list
- [x] PUT /api/v1/account-mappings/:key — AccountMappingController.set
- [x] GET /api/v1/account-mappings/missing — AccountMappingController.missing
- [x] GET /api/v1/account-mappings/registry — AccountMappingController.registry
- [x] GET /api/v1/accounts — AccountController.list
- [x] POST /api/v1/accounts — AccountController.create
- [x] DELETE /api/v1/accounts/:id — AccountController.remove
- [x] GET /api/v1/accounts/:id — AccountController.findOne
- [x] PATCH /api/v1/accounts/:id — AccountController.update
- [x] PATCH /api/v1/accounts/:id/deprecate — AccountController.deprecate
- [x] GET /api/v1/accounts/cash-flow — CashFlowController.listAccounts
- [x] POST /api/v1/accounts/cash-flow — CashFlowController.create
- [x] DELETE /api/v1/accounts/cash-flow/:id — CashFlowController.remove
- [x] PATCH /api/v1/accounts/cash-flow/:id — CashFlowController.update
- [x] GET /api/v1/accounts/cash-flow/:id/transactions — CashFlowController.transactions
- [x] GET /api/v1/accounts/cash-flow/activity — CashFlowController.activity
- [x] POST /api/v1/accounts/cash-flow/deposit — CashFlowController.deposit
- [x] GET /api/v1/accounts/cash-flow/operation-types — CashFlowController.operationTypes
- [x] GET /api/v1/accounts/cash-flow/overview — CashFlowController.overview
- [x] GET /api/v1/accounts/cash-flow/report — CashFlowController.report
- [x] GET /api/v1/accounts/cash-flow/transactions — CashFlowController.allTransactions
- [x] POST /api/v1/accounts/cash-flow/withdraw — CashFlowController.withdraw
- [x] GET /api/v1/accounts/pos-payment-methods — PosPaymentMethodController.list
- [x] POST /api/v1/accounts/pos-payment-methods — PosPaymentMethodController.create
- [x] DELETE /api/v1/accounts/pos-payment-methods/:id — PosPaymentMethodController.remove
- [x] PATCH /api/v1/accounts/pos-payment-methods/:id — PosPaymentMethodController.update
- [x] PATCH /api/v1/accounts/reorder — AccountController.reorder
- [x] GET /api/v1/accounts/tree — AccountController.tree
- [x] GET /api/v1/bank-accounts — TreasuryController.listBankAccounts
- [x] POST /api/v1/bank-accounts — TreasuryController.createBankAccount
- [x] DELETE /api/v1/bank-accounts/:id — TreasuryController.removeBankAccount
- [x] PATCH /api/v1/bank-accounts/:id — TreasuryController.updateBankAccount
- [x] POST /api/v1/bank-reconciliation/import — BankReconciliationController.import
- [x] POST /api/v1/bank-reconciliation/match — BankReconciliationController.match
- [x] GET /api/v1/bank-reconciliation/status — BankReconciliationController.status
- [x] POST /api/v1/bank-reconciliation/unmatch/:lineId — BankReconciliationController.unmatch
- [x] GET /api/v1/bank-reconciliation/statements — BankReconciliationController.statements (extension)
- [x] POST /api/v1/bank-reconciliation/statements/:id/reopen — BankReconciliationController.reopen (extension)
- [x] GET /api/v1/cash-registers — CashRegisterController.list
- [x] POST /api/v1/cash-registers — CashRegisterController.create
- [x] DELETE /api/v1/cash-registers/:id — CashRegisterController.remove
- [x] GET /api/v1/cash-registers/:id — CashRegisterController.findOne
- [x] PATCH /api/v1/cash-registers/:id — CashRegisterController.update
- [x] GET /api/v1/cash-registers/:id/drawer-balance — CashRegisterController.drawerBalance
- [x] GET /api/v1/cash-sessions/:id — CashSessionController.findOne
- [x] POST /api/v1/cash-sessions/:id/banking — CashSessionController.banking
- [x] GET /api/v1/cash-sessions/:id/expected — CashSessionController.expected
- [x] POST /api/v1/cash-sessions/:id/force-close — CashSessionController.forceClose
- [x] GET /api/v1/cash-sessions/:id/movements — CashSessionController.getMovements
- [x] PATCH /api/v1/cash-sessions/:id/reconcile — CashSessionController.reconcile
- [x] GET /api/v1/cash-sessions/:id/reconciliation — CashSessionController.reconciliation
- [x] PATCH /api/v1/cash-sessions/:id/variance — CashSessionController.updateVariance
- [x] POST /api/v1/cash-sessions/close — CashSessionController.close
- [x] GET /api/v1/cash-sessions/history — CashSessionController.history
- [x] POST /api/v1/cash-sessions/movement — CashSessionController.recordMovement
- [x] GET /api/v1/cash-sessions/open — CashSessionController.findOpen
- [x] POST /api/v1/cash-sessions/open — CashSessionController.open
- [x] POST /api/v1/cash-sessions/reconcile/daily — CashSessionController.dailyReset
- [x] GET /api/v1/cash-sessions/report/daily — CashSessionController.dailyReconciliation
- [x] GET /api/v1/cash-sessions/tender-settlements — CashSessionController.settlementHistory
- [x] POST /api/v1/cash-sessions/tender-settlements — CashSessionController.settleTender
- [x] GET /api/v1/cash-sessions/tender-settlements/sources — CashSessionController.settlementSources
- [x] GET /api/v1/cost-centers — CostCenterController.list
- [x] POST /api/v1/cost-centers — CostCenterController.create
- [x] DELETE /api/v1/cost-centers/:id — CostCenterController.remove
- [x] GET /api/v1/cost-centers/:id — CostCenterController.findOne
- [x] PATCH /api/v1/cost-centers/:id — CostCenterController.update
- [x] GET /api/v1/currencies — CurrencyController.list
- [x] POST /api/v1/currencies — CurrencyController.createCurrency
- [x] GET /api/v1/currencies/rate — CurrencyController.rateAt
- [x] GET /api/v1/currencies/rates — CurrencyController.rates
- [x] POST /api/v1/currencies/rates — CurrencyController.createRate
- [x] GET /api/v1/fiscal-periods — FiscalPeriodCrudController.list
- [x] POST /api/v1/fiscal-periods — FiscalPeriodCrudController.create
- [x] GET /api/v1/fiscal-periods/:id — FiscalPeriodCrudController.findOne
- [x] PATCH /api/v1/fiscal-periods/:id — FiscalPeriodCrudController.update
- [x] POST /api/v1/fiscal-periods/:id/close — PeriodCloseController.close
- [x] POST /api/v1/fiscal-periods/:id/lock — PeriodCloseController.lock
- [x] POST /api/v1/fiscal-periods/:id/reopen — PeriodCloseController.reopen
- [x] GET /api/v1/journal-entries — JournalEntryController.list
- [x] POST /api/v1/journal-entries — JournalEntryController.create
- [x] DELETE /api/v1/journal-entries/:id — JournalEntryController.discard
- [x] GET /api/v1/journal-entries/:id — JournalEntryController.findOne
- [x] POST /api/v1/journal-entries/:id/post — JournalEntryController.post
- [x] POST /api/v1/journal-entries/:id/reverse — JournalEntryController.reverse
- [x] GET /api/v1/journals — JournalController.list
- [x] POST /api/v1/journals — JournalController.create
- [x] DELETE /api/v1/journals/:id — JournalController.remove
- [x] GET /api/v1/journals/:id — JournalController.findOne
- [x] PATCH /api/v1/journals/:id — JournalController.update
- [x] GET /api/v1/reports/accounting/account-ledger/:accountId — AccountingReportingController.accountLedger
- [x] GET /api/v1/reports/accounting/balance-sheet — AccountingReportingController.balanceSheetReport
- [x] GET /api/v1/reports/accounting/balance-sheet/detailed — AccountingReportingController.balanceSheetDetailed
- [x] GET /api/v1/reports/accounting/cash-flow — AccountingReportingController.cashFlowReport
- [x] GET /api/v1/reports/accounting/detailed — AccountingReportingController.detailedReport
- [x] GET /api/v1/reports/accounting/general-ledger — AccountingReportingController.generalLedger
- [x] GET /api/v1/reports/accounting/pos-gl-reconciliation — AccountingReportingController.posGlReconciliation
- [x] GET /api/v1/reports/accounting/profit-and-loss — AccountingReportingController.profitAndLoss
- [x] POST /api/v1/reports/accounting/rebuild-snapshots — AccountingReportingController.rebuildSnapshots
- [x] GET /api/v1/reports/accounting/tieout — AccountingReportingController.tieout
- [x] GET /api/v1/reports/accounting/trial-balance — AccountingReportingController.trialBalance
- [x] GET /api/v1/reports/dashboard-activity — ReportsDashboardController.activity
- [x] GET /api/v1/reports/dashboard-kpi — ReportsDashboardController.kpi
- [x] GET /api/v1/reports/export/ar-aging.csv — ExportController.arAgingCsv
- [x] GET /api/v1/reports/export/invoice/:id.pdf — ExportController.invoicePdf
- [x] GET /api/v1/reports/export/trial-balance.csv — ExportController.trialBalanceCsv
- [x] GET /api/v1/reports/inventory/gl-tieout — InventoryValuationController.getTieOut
- [x] GET /api/v1/reports/inventory/valuation — InventoryValuationController.getValuation
- [x] POST /api/v1/treasury/transfer — TreasuryController.transfer

## inventory

- [x] GET /api/v1/inventory/adjustments — InventoryController.listAdjustments
- [x] POST /api/v1/inventory/adjustments — InventoryController.createAdjustment
- [x] POST /api/v1/inventory/adjustments/:id/approve — InventoryController.approveAdjustment
- [x] POST /api/v1/inventory/adjustments/:id/cancel — InventoryController.cancelAdjustment
- [x] POST /api/v1/inventory/adjustments/:id/reverse — InventoryController.reverseAdjustment
- [x] GET /api/v1/inventory/counts — InventoryCountController.list
- [x] GET /api/v1/inventory/counts/:id — InventoryCountController.get
- [x] POST /api/v1/inventory/counts/:id/cancel — InventoryCountController.cancel
- [x] PATCH /api/v1/inventory/counts/:id/draft — InventoryCountController.saveDraft
- [x] GET /api/v1/inventory/counts/:id/review — InventoryCountController.review
- [x] POST /api/v1/inventory/counts/:id/submit — InventoryCountController.submit
- [x] GET /api/v1/inventory/counts/preview — InventoryCountController.preview
- [x] POST /api/v1/inventory/counts/start — InventoryCountController.start
- [x] POST /api/v1/inventory/direct-stock/in — InventoryController.directStockIn
- [x] POST /api/v1/inventory/direct-stock/out — InventoryController.directStockOut
- [x] GET /api/v1/inventory/items — InventoryController.listItems
- [x] GET /api/v1/inventory/items/:productId — InventoryController.itemDetail
- [x] GET /api/v1/inventory/ledger — InventoryController.ledger
- [x] GET /api/v1/inventory/ledger/:id — InventoryController.ledgerEntry
- [x] GET /api/v1/inventory/locations — InventoryController.listLocations
- [x] POST /api/v1/inventory/locations — InventoryController.createLocation
- [x] DELETE /api/v1/inventory/locations/:id — InventoryController.removeLocation
- [x] GET /api/v1/inventory/locations/:id — InventoryController.findLocation
- [x] PATCH /api/v1/inventory/locations/:id — InventoryController.updateLocation
- [x] GET /api/v1/inventory/posting-rules — PostingRuleController.list
- [x] POST /api/v1/inventory/posting-rules — PostingRuleController.create
- [x] DELETE /api/v1/inventory/posting-rules/:id — PostingRuleController.remove
- [x] PATCH /api/v1/inventory/posting-rules/:id — PostingRuleController.update
- [x] GET /api/v1/inventory/posting-rules/movement-types — PostingRuleController.movementTypes
- [x] GET /api/v1/inventory/posting-rules/overview — PostingRuleController.overview
- [x] GET /api/v1/inventory/posting-rules/resolve-preview — PostingRuleController.resolvePreview
- [x] POST /api/v1/inventory/posting-rules/restore-defaults — PostingRuleController.restoreDefaults
- [x] GET /api/v1/inventory/product-stock-levels — InventoryController.productStockLevels
- [x] GET /api/v1/inventory/reports/expiring — InventoryController.expiring
- [x] GET /api/v1/inventory/reports/item-movements — InventoryController.itemMovements
- [x] GET /api/v1/inventory/reports/movement-analysis — InventoryController.movementAnalysis
- [x] GET /api/v1/inventory/reports/movements — InventoryController.movements
- [x] GET /api/v1/inventory/reports/negative-stock — InventoryController.negativeStock
- [x] GET /api/v1/inventory/reports/reconciliation — InventoryController.reconciliation
- [x] GET /api/v1/inventory/reports/register/:kind — InventoryController.movementRegister
- [x] GET /api/v1/inventory/reports/reorder — InventoryController.reorder
- [x] GET /api/v1/inventory/reports/stock-health — InventoryController.stockHealth
- [x] GET /api/v1/inventory/reports/valuation — InventoryController.valuation
- [x] GET /api/v1/inventory/reservations — StockReservationController.list
- [x] POST /api/v1/inventory/reservations — StockReservationController.reserve
- [x] GET /api/v1/inventory/reservations/atp — StockReservationController.atp
- [x] POST /api/v1/inventory/reservations/consume — StockReservationController.consume
- [x] POST /api/v1/inventory/reservations/release — StockReservationController.release
- [x] GET /api/v1/inventory/stats — InventoryController.stats
- [x] GET /api/v1/inventory/stock-outs — InventoryController.listStockOuts
- [x] POST /api/v1/inventory/stock-outs — InventoryController.createStockOut
- [x] POST /api/v1/inventory/stock-outs/:id/approve — InventoryController.approveStockOut
- [x] POST /api/v1/inventory/stock-outs/:id/reverse — InventoryController.reverseStockOut
- [x] POST /api/v1/inventory/stock-outs/:id/cancel — InventoryController.cancelStockOut (IIP S8, not in Nest)
- [x] GET /api/v1/inventory/transfers — InventoryController.listTransfers
- [x] POST /api/v1/inventory/transfers — InventoryController.createTransfer
- [x] GET /api/v1/inventory/transfers/:id — InventoryController.getTransfer
- [x] POST /api/v1/inventory/transfers/:id/approve — InventoryController.approveTransfer
- [x] POST /api/v1/inventory/transfers/:id/cancel — InventoryController.cancelTransfer
- [x] POST /api/v1/inventory/transfers/:id/dispatch — InventoryController.dispatchTransfer
- [x] POST /api/v1/inventory/transfers/:id/recall — InventoryController.recallTransfer
- [x] POST /api/v1/inventory/transfers/:id/receive — InventoryController.receiveTransfer
- [x] POST /api/v1/inventory/transfers/:id/reverse — InventoryController.reverseTransfer
- [x] GET /api/v1/inventory/waste — InventoryController.listWaste
- [x] POST /api/v1/inventory/waste — InventoryController.createWaste
- [x] GET /api/v1/inventory/waste/:id — InventoryController.getWaste
- [x] POST /api/v1/inventory/waste/:id/approve — InventoryController.approveWaste
- [x] POST /api/v1/inventory/waste/:id/cancel — InventoryController.cancelWaste
- [x] POST /api/v1/inventory/waste/:id/reverse — InventoryController.reverseWaste
- [x] GET /api/v1/inventory/waste/summary — InventoryController.wasteSummary

## invoicing

- [x] GET /api/v1/credit-notes — CreditNoteController.list
- [x] POST /api/v1/credit-notes — CreditNoteController.create
- [x] GET /api/v1/credit-notes/:id — CreditNoteController.findOne
- [x] POST /api/v1/credit-notes/:id/post — CreditNoteController.post
- [x] GET /api/v1/invoices — InvoiceController.list
- [x] POST /api/v1/invoices — InvoiceController.create
- [x] GET /api/v1/invoices/:id — InvoiceController.findOne
- [x] PATCH /api/v1/invoices/:id — InvoiceController.update
- [x] POST /api/v1/invoices/:id/cancel — InvoiceController.cancel
- [x] POST /api/v1/invoices/:id/post — InvoiceController.post
- [x] POST /api/v1/invoices/journal-preview — InvoiceController.journalPreview
- [x] GET /api/v1/payments — PaymentController.listReceipts
- [x] POST /api/v1/payments — PaymentController.createReceipt
- [x] GET /api/v1/payments/:id — PaymentController.findOne
- [x] POST /api/v1/payments/:id/void — PaymentController.voidPayment
- [x] GET /api/v1/reports/ap/aging — ArReportingController.apAgingReport
- [x] GET /api/v1/reports/ar/aging — ArReportingController.arAging
- [x] GET /api/v1/reports/ar/customer-balances — ArReportingController.customerBalances
- [x] GET /api/v1/reports/ar/outstanding — ArReportingController.outstanding
- [x] GET /api/v1/reports/ar/revenue-by-customer — ArReportingController.revenueByCustomer
- [x] GET /api/v1/reports/ar/revenue-by-period — ArReportingController.revenueByPeriod
- [x] GET /api/v1/supplier-payments — PaymentController.listSupplierPayments
- [x] POST /api/v1/supplier-payments — PaymentController.createSupplierPayment
- [x] GET /api/v1/vendor-bills — VendorBillController.list
- [x] POST /api/v1/vendor-bills — VendorBillController.create
- [x] GET /api/v1/vendor-bills/:id — VendorBillController.findOne
- [x] PATCH /api/v1/vendor-bills/:id — VendorBillController.update
- [x] POST /api/v1/vendor-bills/:id/cancel — VendorBillController.cancel
- [x] POST /api/v1/vendor-bills/:id/post — VendorBillController.post
- [x] GET /api/v1/vendor-bills/suppliers/:partnerId/ledger — VendorBillController.ledger

## expenses

- [x] GET /api/v1/expense-categories — ExpenseCategoriesController.list
- [x] POST /api/v1/expense-categories — ExpenseCategoriesController.create
- [x] DELETE /api/v1/expense-categories/:id — ExpenseCategoriesController.remove
- [x] GET /api/v1/expense-categories/:id — ExpenseCategoriesController.findOne
- [x] PATCH /api/v1/expense-categories/:id — ExpenseCategoriesController.update
- [x] GET /api/v1/expenses — ExpensesController.list
- [x] POST /api/v1/expenses — ExpensesController.create
- [x] DELETE /api/v1/expenses/:id — ExpensesController.remove
- [x] GET /api/v1/expenses/:id — ExpensesController.findOne
- [x] PATCH /api/v1/expenses/:id — ExpensesController.update
- [x] POST /api/v1/expenses/:id/approve — ExpensesController.approve
- [x] GET /api/v1/expenses/:id/audit — ExpensesController.audit
- [x] POST /api/v1/expenses/:id/pay — ExpensesController.pay
- [x] POST /api/v1/expenses/:id/reject — ExpensesController.reject
- [x] POST /api/v1/expenses/:id/void — ExpensesController.voidExpense
- [x] GET /api/v1/expenses/meta/accounts — ExpensesController.accounts
- [x] GET /api/v1/expenses/meta/suppliers — ExpensesController.suppliers
- [x] GET /api/v1/expenses/stats — ExpensesController.stats

## crm

- [x] GET /api/v1/crm/activities — ActivitiesController.list
- [x] POST /api/v1/crm/activities — ActivitiesController.create
- [x] DELETE /api/v1/crm/activities/:id — ActivitiesController.remove
- [x] PATCH /api/v1/crm/activities/:id — ActivitiesController.update
- [x] POST /api/v1/crm/activities/:id/complete — ActivitiesController.complete
- [x] PATCH /api/v1/crm/activities/:id/restore — ActivitiesController.restore
- [x] GET /api/v1/crm/activities/deleted — ActivitiesController.listDeleted
- [x] GET /api/v1/crm/activities/upcoming — ActivitiesController.upcoming
- [x] GET /api/v1/crm/analytics/forecast — CrmAnalyticsController.forecast
- [x] GET /api/v1/crm/analytics/partner/:partnerId — CrmAnalyticsController.partner360
- [x] GET /api/v1/crm/analytics/pipeline — CrmAnalyticsController.pipeline
- [x] GET /api/v1/crm/analytics/top-customers — CrmAnalyticsController.topCustomers
- [x] GET /api/v1/crm/analytics/win-rate — CrmAnalyticsController.winRate
- [x] GET /api/v1/crm/deals — DealsController.list
- [x] POST /api/v1/crm/deals — DealsController.create
- [x] DELETE /api/v1/crm/deals/:id — DealsController.remove
- [x] GET /api/v1/crm/deals/:id — DealsController.findOne
- [x] PATCH /api/v1/crm/deals/:id — DealsController.update
- [x] PATCH /api/v1/crm/deals/:id/restore — DealsController.restore
- [x] PATCH /api/v1/crm/deals/:id/stage — DealsController.changeStage
- [x] GET /api/v1/crm/deals/deleted — DealsController.listDeleted
- [x] Sales suite extension (ADR-S010): 67 routes, see docs/spec/crm.md
- [x] Marketing extension (ADR-S109): campaigns, audiences, messages, follow-ups, opt-outs, see docs/spec/crm.md

## task

- [x] GET /api/v1/tasks — TaskController.findAll
- [x] POST /api/v1/tasks — TaskController.create
- [x] DELETE /api/v1/tasks/:id — TaskController.remove
- [x] GET /api/v1/tasks/:id — TaskController.findOne
- [x] PATCH /api/v1/tasks/:id — TaskController.update
- [x] PATCH /api/v1/tasks/:id/checklist/:itemId — TaskController.toggleChecklist
- [x] POST /api/v1/tasks/:id/comments — TaskController.addComment
- [x] PATCH /api/v1/tasks/:id/reorder — TaskController.reorder
- [x] POST /api/v1/tasks/:id/verify — TaskController.verify
- [x] GET /api/v1/tasks/auto-rules — TaskController.listAutoRules
- [x] POST /api/v1/tasks/auto-rules — TaskController.createAutoRule
- [x] GET /api/v1/tasks/dashboard — TaskController.dashboard
- [x] GET /api/v1/tasks/labels — TaskController.listLabels
- [x] POST /api/v1/tasks/labels — TaskController.createLabel
- [x] GET /api/v1/tasks/templates — TaskController.listTemplates
- [x] POST /api/v1/tasks/templates — TaskController.createTemplate

## documents

- [x] GET /api/v1/documents — DocumentsController.list
- [x] GET /api/v1/documents/:id — DocumentsController.detail
- [x] PATCH /api/v1/documents/:id — DocumentsController.patch
- [x] POST /api/v1/documents/:id/actions/:action — DocumentActionsController.run
- [x] GET /api/v1/documents/:id/attachments — DocumentsController.listAttachments
- [x] POST /api/v1/documents/:id/attachments — DocumentsController.attach
- [x] DELETE /api/v1/documents/:id/attachments/:aid — DocumentsController.removeAttachment
- [x] GET /api/v1/documents/:id/preview — DocumentsController.preview
- [x] POST /api/v1/documents/:id/print — DocumentsController.printDoc
- [x] GET /api/v1/documents/:id/relations — DocumentsController.listRelations
- [x] POST /api/v1/documents/:id/relations — DocumentsController.createRelation
- [x] DELETE /api/v1/documents/:id/relations/:rid — DocumentsController.deleteRelation
- [x] GET /api/v1/documents/:id/relations/chain — DocumentsController.relationChain
- [x] GET /api/v1/documents/:id/sources — DocumentsController.listSources
- [x] POST /api/v1/documents/:id/sources — DocumentsController.addSource
- [x] DELETE /api/v1/documents/:id/sources/:sid — DocumentsController.removeSource
- [x] GET /api/v1/documents/:id/timeline — DocumentsController.timeline
- [x] GET /api/v1/documents/lifecycles — DocumentTypesController.listLifecycles
- [x] GET /api/v1/documents/lifecycles/:code — DocumentTypesController.lifecycle
- [x] GET /api/v1/documents/templates — DocumentsController.listTemplates
- [x] POST /api/v1/documents/templates — DocumentsController.createTemplate
- [x] POST /api/v1/documents/templates/:id/activate — DocumentsController.activateTemplate
- [x] GET /api/v1/documents/types — DocumentTypesController.types
- [x] POST /api/v1/documents/types — DocumentTypesController.create
- [x] DELETE /api/v1/documents/types/:code — DocumentTypesController.remove
- [x] GET /api/v1/documents/types/:code — DocumentTypesController.type
- [x] PATCH /api/v1/documents/types/:code — DocumentTypesController.update
- [x] GET /api/v1/documents/types/categories — DocumentTypesController.categories

## procurement

> 2026-10-30 S2P audit: [`docs/audit/procurement-current-state-audit.md`](audit/procurement-current-state-audit.md) — parity routes ticked below are ported; see its defect register (P0-1…P0-6) before building on them.


- [x] GET /api/v1/procurement/three-way-match — ThreeWayMatchController.list
- [x] POST /api/v1/procurement/three-way-match/recompute/:orderId — ThreeWayMatchController.recompute
- [x] POST /api/v1/procurement/three-way-match/validate-bill/:billId — ThreeWayMatchController.validateBill
- [x] GET /api/v1/procurement/debit-notes — DebitNotesController.list
- [x] POST /api/v1/procurement/debit-notes — DebitNotesController.create
- [x] GET /api/v1/procurement/debit-notes/:id — DebitNotesController.findOne
- [x] PATCH /api/v1/procurement/debit-notes/:id/cancel — DebitNotesController.cancel
- [x] PATCH /api/v1/procurement/debit-notes/:id/post — DebitNotesController.post
- [x] GET /api/v1/procurement/goods-receipts — GoodsReceiptsController.list
- [x] POST /api/v1/procurement/goods-receipts — GoodsReceiptsController.createDraft
- [x] GET /api/v1/procurement/goods-receipts/:id — GoodsReceiptsController.findOne
- [x] PATCH /api/v1/procurement/goods-receipts/:id/post — GoodsReceiptsController.post
- [x] PATCH /api/v1/procurement/goods-receipts/:id/reverse — GoodsReceiptsController.reverse
- [x] POST /api/v1/procurement/goods-receipts/adhoc — GoodsReceiptsController.createAdhoc
- [x] GET /api/v1/procurement/landed-costs — LandedCostController.list
- [x] POST /api/v1/procurement/landed-costs — LandedCostController.create
- [x] GET /api/v1/procurement/landed-costs/:id — LandedCostController.get
- [x] POST /api/v1/procurement/landed-costs/:id/cancel — LandedCostController.cancel
- [x] POST /api/v1/procurement/landed-costs/:id/post — LandedCostController.post
- [x] GET /api/v1/procurement/purchase-orders — PurchaseOrdersController.list
- [x] POST /api/v1/procurement/purchase-orders — PurchaseOrdersController.create
- [x] DELETE /api/v1/procurement/purchase-orders/:id — PurchaseOrdersController.remove
- [x] GET /api/v1/procurement/purchase-orders/:id — PurchaseOrdersController.findOne
- [x] PATCH /api/v1/procurement/purchase-orders/:id — PurchaseOrdersController.update
- [x] POST /api/v1/procurement/purchase-orders/:id/activate — PurchaseOrdersController.activate
- [x] POST /api/v1/procurement/purchase-orders/:id/cancel — PurchaseOrdersController.cancel
- [x] POST /api/v1/procurement/purchase-orders/:id/pay — PurchaseOrdersController.pay
- [x] POST /api/v1/procurement/purchase-orders/:id/receive — PurchaseOrdersController.receive
- [x] GET /api/v1/procurement/purchase-requests — PurchaseRequestsController.list
- [x] POST /api/v1/procurement/purchase-requests — PurchaseRequestsController.create
- [x] DELETE /api/v1/procurement/purchase-requests/:id — PurchaseRequestsController.remove
- [x] GET /api/v1/procurement/purchase-requests/:id — PurchaseRequestsController.findOne
- [x] PATCH /api/v1/procurement/purchase-requests/:id/approve — PurchaseRequestsController.approve
- [x] PATCH /api/v1/procurement/purchase-requests/:id/reject — PurchaseRequestsController.reject
- [x] PATCH /api/v1/procurement/purchase-requests/:id/submit — PurchaseRequestsController.submit
- [x] GET /api/v1/procurement/reports/grni — GrniReconciliationController.grni

### Source-to-Pay extension (ADR-PROCUREMENT-001; no Nest counterpart)

Built on top of the 36 parity routes, which keep their path, verb, permission and JSON. Deliberate behaviour changes on
parity routes are listed under *Deviations* in [`spec/procurement.md`](spec/procurement.md).

| Wave | Migration | Extension routes | Integration test |
|---|---|---|---|
| W1 P0 integrity fixes | V26 | — (parity routes fixed) | `ProcurementIntegrityIT` |
| W2 policies, suppliers, approvals | V27 | policies, supplier profile / bank / certificates / catalogue / prices | `ProcurementSupplierPolicyIT` |
| W3 requisition to order, PO lifecycle | V28 | sourcing workbench, send / acknowledge / short-close / close, open orders | `RequisitionToOrderIT` |
| W4 strategic sourcing | V29 | 13 RFQ + 8 agreement routes | `SourcingIT` |
| W5 enterprise controls | V30 | 16 (commitments, PO changes, duplicates, claims) | `ProcurementControlsIT` |
| W6 receiving quality | V31 | 9 (inspections, emergency purchases) | `ReceivingQualityIT` |
| W7 planning, portal, analytics | V32 | 14 authenticated + 4 public portal routes | `PlanningIT` |
| W8 end-to-end | — | — | `SourceToPayEndToEndIT` |

The authorization matrix covers all 158 procurement routes (`ProcurementIT`). Route tables per wave are in
`spec/procurement.md` under *Built — wave n*.

## pos

- [x] GET /api/v1/menu/public/catalog — DigitalMenuPublicController.catalog
- [x] POST /api/v1/menu/public/orders — DigitalMenuPublicController.placeOrder
- [x] GET /api/v1/menu/public/orders/:id/track — DigitalMenuPublicController.track
- [x] POST /api/v1/pos/auth/change-password — PosAuthController.changePassword
- [x] POST /api/v1/pos/auth/change-pin — PosAuthController.changePin
- [x] POST /api/v1/pos/auth/logoff — PosAuthController.logoff
- [x] POST /api/v1/pos/auth/pin-login — PosAuthController.pinLogin
- [x] GET /api/v1/pos/auth/staff — PosAuthController.listStaff
- [x] POST /api/v1/pos/checkout — PosController.checkout
- [x] GET /api/v1/pos/credit/open — PosCreditController.open
- [x] GET /api/v1/pos/customers/:partnerId/credit — PosCustomerStatementController.credit
- [x] GET /api/v1/pos/customers/:partnerId/statement — PosCustomerStatementController.statement
- [x] GET /api/v1/pos/holds — PosHoldsController.list
- [x] POST /api/v1/pos/holds — PosHoldsController.create
- [x] DELETE /api/v1/pos/holds/:id — PosHoldsController.cancel
- [x] GET /api/v1/pos/holds/:id — PosHoldsController.get
- [x] PATCH /api/v1/pos/holds/:id/notes — PosHoldsController.updateNotes
- [x] POST /api/v1/pos/holds/:id/recall — PosHoldsController.recall
- [x] POST /api/v1/pos/invoices/:id/credit — PosBillingController.settleCredit
- [x] POST /api/v1/pos/invoices/:id/payments — PosBillingController.receivePayment
- [x] POST /api/v1/pos/invoices/:id/refund — PosBillingController.refund
- [x] POST /api/v1/pos/invoices/:id/write-off — PosBillingController.writeOff
- [x] GET /api/v1/pos/kds/reports/live — PosKdsReportsController.live
- [x] GET /api/v1/pos/kds/reports/summary — PosKdsReportsController.summary
- [x] POST /api/v1/pos/kds/send-to-kitchen — PosKdsController.sendToKitchen
- [x] GET /api/v1/pos/kds/stream — PosKdsController.stream
- [x] GET /api/v1/pos/kds/tickets — PosKdsController.list
- [x] GET /api/v1/pos/kds/tickets/:id — PosKdsController.get
- [x] POST /api/v1/pos/kds/tickets/:id/assign — PosKdsController.assign
- [x] POST /api/v1/pos/kds/tickets/:id/priority — PosKdsController.priority
- [x] POST /api/v1/pos/kds/tickets/:id/transition — PosKdsController.transition
- [x] POST /api/v1/pos/kds/tickets/bulk-transition — PosKdsController.bulkTransition
- [x] GET /api/v1/pos/kitchen-stations — KitchenStationController.list
- [x] POST /api/v1/pos/kitchen-stations — KitchenStationController.create
- [x] DELETE /api/v1/pos/kitchen-stations/:id — KitchenStationController.remove
- [x] PATCH /api/v1/pos/kitchen-stations/:id — KitchenStationController.update
- [x] PATCH /api/v1/pos/kitchen-stations/reorder — KitchenStationController.reorder
- [x] POST /api/v1/pos/kitchen-stations/seed-defaults — KitchenStationController.seedDefaults
- [x] POST /api/v1/pos/line-voids — PosSalesController.recordLineVoids (R-series, new; not in Nest)
- [x] GET /api/v1/pos/lookup — PosController.lookup
- [x] GET /api/v1/pos/loyalty/balance/:partnerId — PosLoyaltyController.balance
- [x] GET /api/v1/pos/loyalty/credit/:partnerId — PosLoyaltyController.credit
- [x] POST /api/v1/pos/loyalty/credit/issue — PosLoyaltyController.issueCredit
- [x] POST /api/v1/pos/loyalty/credit/redeem — PosLoyaltyController.redeemCredit
- [x] POST /api/v1/pos/loyalty/earn — PosLoyaltyController.earn
- [x] GET /api/v1/pos/loyalty/earned/:partnerId — PosLoyaltyController.earned
- [x] GET /api/v1/pos/loyalty/program — PosLoyaltyController.getProgram
- [x] POST /api/v1/pos/loyalty/program/ensure — PosLoyaltyController.ensure
- [x] POST /api/v1/pos/loyalty/redeem — PosLoyaltyController.redeem
- [x] GET /api/v1/pos/loyalty/tab/:partnerId — PosLoyaltyController.tab
- [x] POST /api/v1/pos/loyalty/tab/charge — PosLoyaltyController.chargeTab
- [x] POST /api/v1/pos/loyalty/tab/open — PosLoyaltyController.openTab
- [x] POST /api/v1/pos/loyalty/tab/settle — PosLoyaltyController.settleTab
- [x] GET /api/v1/pos/menu/accompaniments/groups — PosMenuController.listAllAccompanimentGroups
- [x] POST /api/v1/pos/menu/accompaniments/groups — PosMenuController.createAccompanimentGroup
- [x] DELETE /api/v1/pos/menu/accompaniments/groups/:groupId — PosMenuController.deleteAccompanimentGroup
- [x] PATCH /api/v1/pos/menu/accompaniments/groups/:groupId — PosMenuController.updateAccompanimentGroup
- [x] POST /api/v1/pos/menu/accompaniments/groups/:groupId/options — PosMenuController.createAccompanimentOption
- [x] DELETE /api/v1/pos/menu/accompaniments/options/:optionId — PosMenuController.deleteAccompanimentOption
- [x] PATCH /api/v1/pos/menu/accompaniments/options/:optionId — PosMenuController.updateAccompanimentOption
- [x] GET /api/v1/pos/menu/accompaniments/report/sales — PosMenuController.accompanimentSalesReport
- [x] GET /api/v1/pos/menu/categories — PosMenuController.listCategories
- [x] POST /api/v1/pos/menu/categories — PosMenuController.createCategory
- [x] DELETE /api/v1/pos/menu/categories/:id — PosMenuController.deleteCategory
- [x] PATCH /api/v1/pos/menu/categories/:id — PosMenuController.updateCategory
- [x] PATCH /api/v1/pos/menu/categories/:id/restore — PosMenuController.restoreCategory
- [x] GET /api/v1/pos/menu/categories/deleted — PosMenuController.listDeletedCategories
- [x] GET /api/v1/pos/menu/items — PosMenuController.list
- [x] POST /api/v1/pos/menu/items — PosMenuController.create
- [x] DELETE /api/v1/pos/menu/items/:id — PosMenuController.remove
- [x] GET /api/v1/pos/menu/items/:id — PosMenuController.getOne
- [x] PATCH /api/v1/pos/menu/items/:id — PosMenuController.update
- [x] PATCH /api/v1/pos/menu/items/:id/availability — PosMenuController.setAvail
- [x] GET /api/v1/pos/menu/items/:id/bundle — PosMenuController.getBundle
- [x] DELETE /api/v1/pos/menu/items/:id/hard — PosMenuController.hardDelete
- [x] PATCH /api/v1/pos/menu/items/:id/restore — PosMenuController.restoreItem
- [x] GET /api/v1/pos/menu/items/:menuItemId/accompaniments — PosMenuController.listMenuItemAccompaniments
- [x] POST /api/v1/pos/menu/items/:menuItemId/accompaniments — PosMenuController.assignAccompanimentGroup
- [x] DELETE /api/v1/pos/menu/items/:menuItemId/accompaniments/:groupId — PosMenuController.unassignAccompanimentGroup
- [x] GET /api/v1/pos/menu/items/:menuItemId/variants — PosMenuController.listVariants
- [x] POST /api/v1/pos/menu/items/:menuItemId/variants — PosMenuController.createVariant
- [x] DELETE /api/v1/pos/menu/items/:menuItemId/variants/:variantId — PosMenuController.deleteVariant
- [x] PATCH /api/v1/pos/menu/items/:menuItemId/variants/:variantId — PosMenuController.updateVariant
- [x] GET /api/v1/pos/menu/items/available — PosMenuController.available
- [x] GET /api/v1/pos/menu/items/deleted — PosMenuController.listDeletedItems
- [x] GET /api/v1/pos/menu/orders — DigitalMenuController.listOrders
- [x] PATCH /api/v1/pos/menu/orders/:id/status — DigitalMenuController.updateStatus
- [x] GET /api/v1/pos/menu/sessions — DigitalMenuController.listSessions
- [x] POST /api/v1/pos/menu/sessions — DigitalMenuController.createSession
- [x] DELETE /api/v1/pos/menu/sessions/:id — DigitalMenuController.revokeSession
- [x] GET /api/v1/pos/modifiers/combos — PosModifiersController.listCombos
- [x] POST /api/v1/pos/modifiers/combos — PosModifiersController.createCombo
- [x] DELETE /api/v1/pos/modifiers/combos/:id — PosModifiersController.deleteCombo
- [x] GET /api/v1/pos/modifiers/combos/:id — PosModifiersController.getCombo
- [x] PATCH /api/v1/pos/modifiers/combos/:id — PosModifiersController.updateCombo
- [x] GET /api/v1/pos/modifiers/groups — PosModifiersController.listGroups
- [x] POST /api/v1/pos/modifiers/groups — PosModifiersController.createGroup
- [x] DELETE /api/v1/pos/modifiers/groups/:id — PosModifiersController.deleteGroup
- [x] PATCH /api/v1/pos/modifiers/groups/:id — PosModifiersController.updateGroup
- [x] GET /api/v1/pos/modifiers/groups/:id/menu-items — PosModifiersController.getGroupMenuItems
- [x] GET /api/v1/pos/modifiers/menu-items/:menuItemId/bundle — PosModifiersController.getMenuItemBundle
- [x] POST /api/v1/pos/modifiers/menu-items/:menuItemId/groups — PosModifiersController.assignGroupToMenuItem
- [x] DELETE /api/v1/pos/modifiers/menu-items/:menuItemId/groups/:groupId — PosModifiersController.unassignGroupFromMenuItem
- [x] POST /api/v1/pos/modifiers/modifiers — PosModifiersController.createModifier
- [x] DELETE /api/v1/pos/modifiers/modifiers/:id — PosModifiersController.deleteModifier
- [x] PATCH /api/v1/pos/modifiers/modifiers/:id — PosModifiersController.updateModifier
- [x] GET /api/v1/pos/modifiers/products/:productId/bundle — PosModifiersController.getProductBundle
- [x] POST /api/v1/pos/modifiers/products/:productId/groups — PosModifiersController.assignGroup
- [x] DELETE /api/v1/pos/modifiers/products/:productId/groups/:groupId — PosModifiersController.unassignGroup
- [x] GET /api/v1/pos/modifiers/report/sales — PosModifiersController.modifierSalesReport
- [x] POST /api/v1/pos/operation-approval — PosController.operationApproval
- [x] GET /api/v1/pos/orders — PosOrdersController.list
- [x] POST /api/v1/pos/orders — PosOrdersController.create
- [x] GET /api/v1/pos/orders/:id — PosOrdersController.get
- [x] POST /api/v1/pos/orders/:id/cancel — PosOrdersController.cancel
- [x] POST /api/v1/pos/orders/:id/fire-kitchen — PosOrdersController.fireKitchen
- [x] POST /api/v1/pos/orders/:id/invoice — PosOrdersController.generateInvoice
- [x] POST /api/v1/pos/orders/:id/items — PosOrdersController.addItems
- [x] PUT /api/v1/pos/orders/:id/items — PosOrdersController.saveItems
- [x] DELETE /api/v1/pos/orders/:id/items/:itemId — PosOrdersController.voidItem
- [x] POST /api/v1/pos/orders/:id/merge — PosOrdersController.merge
- [x] GET /api/v1/pos/orders/:id/milestones — PosOrdersController.milestones
- [x] POST /api/v1/pos/orders/:id/move — PosOrdersController.move
- [x] POST /api/v1/pos/orders/:id/reopen — PosOrdersController.reopen
- [x] GET /api/v1/pos/orders/:id/resume — PosController.resumeOrder
- [x] POST /api/v1/pos/orders/:id/settle — PosController.settleOrder
- [x] GET /api/v1/pos/orders/by-table/:tableId — PosOrdersController.byTable
- [x] GET /api/v1/pos/orders/open — PosOrdersController.listOpen
- [x] POST /api/v1/pos/orders/quote — PosOrdersController.quote
- [x] POST /api/v1/pos/override/pin — PosOverridesController.setPin
- [x] POST /api/v1/pos/override/verify — PosOverridesController.verify
- [x] POST /api/v1/pos/override/verify-pin — PosOverridesController.verifyPin
- [x] GET /api/v1/pos/payment-accounts — PosController.paymentAccounts
- [x] GET /api/v1/pos/payment-methods — PosController.listPaymentMethods
- [x] GET /api/v1/pos/posting-monitor/counts — StockPostingController.counts
- [x] GET /api/v1/pos/posting-monitor/exceptions — StockPostingController.exceptions
- [x] POST /api/v1/pos/posting-monitor/exceptions/:id/assign — StockPostingController.assign
- [x] POST /api/v1/pos/posting-monitor/exceptions/:id/resolve — StockPostingController.resolve
- [x] GET /api/v1/pos/posting-monitor/jobs — StockPostingController.jobs
- [x] POST /api/v1/pos/posting-monitor/jobs/:id/retry — StockPostingController.retryJob
- [x] GET /api/v1/pos/receipts — PosReceiptsController.list
- [x] GET /api/v1/pos/receipts/:invoiceId — PosReceiptsController.get
- [x] POST /api/v1/pos/receipts/:invoiceId/email — PosReceiptsController.email
- [x] GET /api/v1/pos/receipts/:invoiceId/pdf — PosReceiptsController.pdf
- [x] POST /api/v1/pos/receipts/:invoiceId/print — PosReceiptsController.print
- [x] POST /api/v1/pos/receipts/:invoiceId/print-additional-bill — PosReceiptsController.printAdditionalBill
- [x] POST /api/v1/pos/receipts/:invoiceId/print-bill — PosReceiptsController.printBill
- [x] POST /api/v1/pos/receipts/:invoiceId/print-kot — PosReceiptsController.printKot
- [x] POST /api/v1/pos/receipts/:invoiceId/reprint — PosReceiptsController.reprint
- [x] POST /api/v1/pos/receipts/:invoiceId/reprint-bill — PosReceiptsController.reprintBill
- [x] PATCH /api/v1/pos/receipts/:invoiceId/settings/receipt — PosReceiptsController.updateReceiptSettings
- [x] GET /api/v1/pos/receipts/:invoiceId/text — PosReceiptsController.text
- [x] POST /api/v1/pos/receipts/print-closing-statement — PosReceiptsController.printClosingStatement
- [x] GET /api/v1/pos/reports/cashier-report — PosReportsController.cashierReport
- [x] GET /api/v1/pos/reports/cashier-shift-summary — PosReportsController.cashierShiftSummary
- [x] GET /api/v1/pos/reports/filter-options — PosReportsController.filterOptions
- [x] GET /api/v1/pos/reports/item-sales — PosReportsController.itemSales
- [x] GET /api/v1/pos/reports/items-by-group — PosReportsController.itemsByGroup
- [x] GET /api/v1/pos/reports/items-by-server — PosReportsController.itemsByServer
- [x] GET /api/v1/pos/reports/order-report — PosReportsController.orderReport
- [x] GET /api/v1/pos/reports/reservations — PosReservationReportsController.reservations
- [x] GET /api/v1/pos/reports/sales-by-hour — PosReportsController.salesByHour
- [x] GET /api/v1/pos/reports/sales-report — PosReportsController.salesReport
- [x] GET /api/v1/pos/reports/sales-summary — PosReportsController.salesSummary
- [x] GET /api/v1/pos/reports/sold-items — PosReportsController.soldItems
- [x] GET /api/v1/pos/reports/tables/revenue — PosTableReportsController.revenue
- [x] GET /api/v1/pos/reports/tables/utilization — PosTableReportsController.utilization
- [x] GET /api/v1/pos/reports/top-items — PosReportsController.topItems
- [x] GET /api/v1/pos/reports/waiter-report — PosReportsController.waiterReport
- [x] GET /api/v1/pos/reports/x-report — PosReportsController.xReport
- [x] GET /api/v1/pos/reports/z-report — PosReportsController.zReport
- [x] GET /api/v1/pos/reports/z-report/:cashSessionId — PosReportsController.getZReport
- [x] GET /api/v1/pos/reservations — PosReservationsController.list
- [x] POST /api/v1/pos/reservations — PosReservationsController.create
- [x] GET /api/v1/pos/reservations/:id — PosReservationsController.get
- [x] PATCH /api/v1/pos/reservations/:id — PosReservationsController.update
- [x] POST /api/v1/pos/reservations/:id/cancel — PosReservationsController.cancel
- [x] POST /api/v1/pos/reservations/:id/complete — PosReservationsController.complete
- [x] POST /api/v1/pos/reservations/:id/no-show — PosReservationsController.noShow
- [x] POST /api/v1/pos/reservations/:id/seat — PosReservationsController.seat
- [x] POST /api/v1/pos/sales/:id/void — PosController.void
- [x] GET /api/v1/pos/settings — PosController.getSettings
- [x] PATCH /api/v1/pos/settings — PosController.updateSettings
- [x] POST /api/v1/pos/shift/handover — PosShiftController.handover
- [x] DELETE /api/v1/pos/split-bills/:billId — PosSplitController.deleteBill
- [x] POST /api/v1/pos/split-bills/:billId/assign — PosSplitController.assign
- [x] POST /api/v1/pos/split-bills/:billId/merge/:targetBillId — PosSplitController.merge
- [x] POST /api/v1/pos/split-bills/:billId/move/:targetBillId — PosSplitController.move
- [x] POST /api/v1/pos/split-bills/:billId/settle — PosSplitController.settle
- [x] POST /api/v1/pos/split-bills/:billId/unassign — PosSplitController.unassign
- [x] GET /api/v1/pos/tables — PosTablesController.list
- [x] POST /api/v1/pos/tables — PosTablesController.create
- [x] DELETE /api/v1/pos/tables/:id — PosTablesController.archive
- [x] GET /api/v1/pos/tables/:id — PosTablesController.get
- [x] PATCH /api/v1/pos/tables/:id — PosTablesController.update
- [x] POST /api/v1/pos/tables/:id/assign-waiter — PosTablesController.assignWaiter
- [x] POST /api/v1/pos/tables/:id/attach-sale — PosTablesController.attachSale
- [x] POST /api/v1/pos/tables/:id/merge/:targetId — PosTablesController.merge
- [x] POST /api/v1/pos/tables/:id/split-bill — PosTablesController.splitBill
- [x] PUT /api/v1/pos/tables/:id/status — PosTablesController.setStatus
- [x] POST /api/v1/pos/tables/:id/transfer-items/:targetId — PosTablesController.transferItems
- [x] POST /api/v1/pos/tables/:id/transfer/:targetId — PosTablesController.transfer
- [x] POST /api/v1/pos/tables/:id/unmerge — PosTablesController.unmerge
- [x] GET /api/v1/pos/tables/stats — PosTablesController.stats
- [x] GET /api/v1/pos/tables/stream — PosTablesController.stream
- [x] GET /api/v1/pos/tables/zones — PosTableZonesController.list
- [x] POST /api/v1/pos/tables/zones — PosTableZonesController.create
- [x] DELETE /api/v1/pos/tables/zones/:id — PosTableZonesController.archive
- [x] PATCH /api/v1/pos/tables/zones/:id — PosTableZonesController.update
- [x] PATCH /api/v1/pos/tables/zones/:id/restore — PosTableZonesController.restore
- [x] GET /api/v1/pos/tables/zones/deleted — PosTableZonesController.listDeleted
- [x] GET /api/v1/pos/tabs/:tableId — PosController.getTab
- [x] POST /api/v1/pos/tabs/:tableId/fire-kitchen — PosController.fireKitchen
- [x] POST /api/v1/pos/tabs/:tableId/items — PosController.addToTab
- [x] POST /api/v1/pos/tabs/:tableId/save — PosController.saveTab
- [x] POST /api/v1/pos/tabs/:tableId/settle — PosController.settleTab
- [x] GET /api/v1/pos/tabs/:tableId/split — PosSplitController.getState
- [x] POST /api/v1/pos/tabs/:tableId/split/bills — PosSplitController.addBills
- [x] POST /api/v1/pos/tabs/:tableId/split/cancel — PosSplitController.cancelSplit
- [x] POST /api/v1/pos/tabs/:tableId/split/equal — PosSplitController.splitEqually

### pos — post-parity hardening (owner-approved 2026-11-10)

End-to-end review of the POS terminal (PIN login → selling → close) on a copy of the DEMO data. No new routes; contract
additions and behaviour changes are listed in `docs/spec/pos.md` "Post-parity hardening".

- [x] Race-free PIN / approver-PIN lockout (`CredentialGuard`, V442 `CredentialThrottle`) — `PosHardeningIT`
- [x] Expired / invalid POS token → 401 `X-Pos-Session: revoked` — `KernelIT#posRevocation`
- [x] Opening shortage needs reason + variance approver — `PosHardeningIT`
- [x] Auto-adjusted close keeps variance review; `cash.varianceApprovalThreshold`; ambiguous-shift error
- [x] Split-in-progress re-check, BigDecimal tenders, exact last-unit refund, `pos:credit`, occupied-table move
- [x] Split route permissions (`pos:read` / `pos:checkout`) — `PosSaleIT` authorization matrix
- [x] Race-free original receipt; report range cap + business-day buckets — `PosHardeningIT`
- [x] Unpaid-sale monitor, bounded drain, debounced SSE, bounded KDS stream
- [x] Sync dead-letter redaction — `SyncDeadLetterRedactionTest`; outbox `claimed` status
- [x] Web: shift open / close dialogs, no refresh-retry on PIN 401s

### pos — post-parity additions (sales returns)

- [x] GET /api/v1/returns — SalesReturnsController.list
- [x] GET /api/v1/returns/:id — SalesReturnsController.get
- [x] GET /api/v1/returns/invoices — SalesReturnsController.returnableInvoices
- [x] GET /api/v1/returns/invoices/:invoiceId — SalesReturnsController.returnableInvoice
- [x] GET /api/v1/returns/registers — SalesReturnsController.openRegisters

## sync

- [x] GET /api/v1/sync/dead-letters — SyncController.listDeadLetters
- [x] POST /api/v1/sync/dead-letters/:id/resolve — SyncController.resolveDeadLetter
- [x] GET /api/v1/sync/dead-letters/counts — SyncController.deadLetterCounts
- [x] GET /api/v1/sync/devices — SyncController.list
- [x] POST /api/v1/sync/devices/:id/revoke — SyncController.revoke
- [x] POST /api/v1/sync/devices/register — SyncController.register
- [x] GET /api/v1/sync/pull — SyncController.pull
- [x] POST /api/v1/sync/push — SyncController.push


### sync — ADR-S083 O0 extensions (Spring-only, branch `phase/O0-sync-foundations`, not merged)

- [x] POST /api/v1/sync/devices/:id/policy — SyncController.devicePolicy
- [x] POST /api/v1/sync/dead-letters/:id/investigate — SyncController.investigateDeadLetter
- [x] POST /api/v1/sync/dead-letters/:id/retry — SyncController.retryDeadLetter
- [x] POST /api/v1/sync/dead-letters/:id/recover — SyncController.recoverDeadLetter (O0 correction 2)
- [x] POST /api/v1/sync/dead-letters/:id/book-into-shift — SyncController (2026-12-30)
- [x] POST /api/v1/sync/snapshot — SyncController.openSnapshot
- [x] GET /api/v1/sync/snapshot/:id/page — SyncController.snapshotPage
- [x] POST /api/v1/sync/snapshot/:id/complete — SyncController.completeSnapshot
- [x] Applied-op ledger, batch idempotency, protocol versions, token rotation/expiry, revocation cut-off, tombstones (protocol 2), menu-child triggers (V593) — tests `SyncLedgerIT`, `SyncO0IT`
- [x] O0 corrections (V594): ledger coverage for all 41 op types (`SyncOpCatalog`), server-controlled revocation with supervisor recovery, rejected money ops block cash-session close (override with reason + `pos:override`), `LEGACY_UNKNOWN` dead letters, sync protocol contract — tests `SyncLedgerCoverageIT`, `SyncRevocationIT`, `SyncCashCloseIT`, `SyncProtocolContractIT`, `SyncOpCatalogTest`
- [ ] Deferred (tracked in ADR-S083): S9 sync status dashboard + metrics; C2 post-restore reconciliation job
- [x] O1 web sync engine (`web/src/lib/offline/`, branch `phase/O1-web-sync-engine`, not merged): outbox, retry rules, snapshot client, offline PIN sessions, encrypted token, multi-tab lock — Vitest `src/lib/offline/__tests__` (41); snapshot pages now served as the exact hashed bytes (`SyncProtocolContractIT`)
- [x] O2 web POS on the protocol (branch `phase/O2-web-pos-sync`, not merged): offline sales / tab settle / shifts / drawer / customers as ops with provisional numbers, offline reads and PIN login, offline shift close, "This browser" registration; server resolves client ids across push batches (V595) — `SyncCrossBatchIT`, Vitest `src/features/pos/__tests__`
- [x] O3 read-only cached web app (branch `phase/O3-web-readonly-cache`, not merged): S3 cache policy with source-scan test, per org+user IndexedDB cache with retention, size cap and permission/sign-out/org-switch/revoke wipes, sticky server reachability driving React Query, offline write guard (`NEEDS_CONNECTION`), "Offline: data as of" banner — Vitest `src/lib/offline/__tests__/{cache-policy,query-cache}.test.ts`
- [x] O4 inventory & warehouse offline (branch `phase/O4-inventory-offline`, not merged): ops `transfer.dispatch` / `transfer.receive` / `stock.adjust` / `grn.receive`, warehouse pull scopes, S4 holds and negative-stock flags via `InventoryException`, receipts waiting for their dispatch (`SyncStockJob`), count as-at `occurredAt`, stock dead letters block period close, `GET /sync/stock-discrepancies` + `/inventory/offline-discrepancies`, warehouse tablet `/warehouse/tablet` with barcode scanning (V596) — `SyncInventoryIT`, `SyncOpCatalogTest`, Vitest `features/warehouse/__tests__/offline-stock.test.ts`
- [x] O5 sales & field orders offline (branch `phase/O5-sales-offline`, not merged): ops `salesOrder.create` / `quote.create` / `payment.receive`, server repricing with the price audit against `sync.varianceTolerance.*`, credit check + per-rep offline order cap (`sync.offlineOrderCap`), payments recorded as received with allocations clipped to what is open, review queue (`SyncReviewItem`, `/sync/sales-reviews`, `/sales/offline-review`), payment reconciliation (`/sync/payment-reconciliation`, `/sales/offline-payments`), field-sales scopes, field-sales page `/sales/field` (V597) — `SyncSalesIT`, `SyncOpCatalogTest`, Vitest `features/sales-field/__tests__/offline-sales.test.ts`
- [x] O6 Android alignment (branch `phase/O6-android-alignment`, not merged): Android on sync protocol 2 — S1 retries under the same opId with backoff, corrections (`supersedesOpId`) instead of re-keying, token rotation, expired token without wipe, 426, tombstones, offline window / PIN policy / idle timeout from `offlinePolicy`, Room v15; server `SEQ_REUSED` for protocol-2 clients (V598); web/Android parity fixtures + `SyncClientParityIT` — Android `SyncRepositoryTest`, `AuthRepositoryTest`, `OfflineWindowTest`, `SyncParityGoldenTest`; backend `SyncSeqReuseIT`, `SyncClientParityIT`; Vitest `parity.test.ts`
- [x] O7 branch server as a relay node (branch `phase/O7-branch-server`, not merged): `erp.sync.mode=branch` — HQ mirror for tills, relay outbox (accepted_local → pending_hq → hq_posted / hq_rejected) with inline pass-through, HQ `/sync/relay/feed`, `ORIGIN_NOT_ALLOWED` and branch hold markers at HQ, branch shift close / status / shift report, restore-safe relay watermark (V599) — `SyncBranchRelayIT`
- [x] C2 post-restore reconciliation (watermarks, committed ops, unbalanced journals, AR/AP subledger via `reporting.spi.SubledgerReconciliation`, stock vs movements, dead letters; start-up + nightly + on demand, alerts; V600) and the compose `branch` profile with enrolment and drill scripts — `SyncReconciliationIT`
- [x] S9 sync status dashboard (`GET /sync/status`, Settings → Sync Status with branch tiles and the reconciliation report; metrics `erp.sync.push.ops`, `erp.sync.lag.seconds.max`, `erp.sync.devices.stale` + alerts) — `SyncStatusIT`
- [x] Compose `branch-web` for browser tills at a branch (sync to the branch node, sign-in/back office to HQ, 444 when HQ is down) + branch picker on This browser registration

## backup

- [x] POST /api/v1/admin/backups/cleanup — BackupController.cleanup
- [x] POST /api/v1/admin/backups/config — BackupController.runConfig
- [x] POST /api/v1/admin/backups/files — BackupController.runFiles
- [x] POST /api/v1/admin/backups/full — BackupController.runFull
- [x] GET /api/v1/admin/backups/health — BackupController.health
- [x] POST /api/v1/admin/backups/incremental — BackupController.runIncremental
- [x] GET /api/v1/admin/backups/list — BackupController.list
- [x] POST /api/v1/admin/backups/restore — BackupController.restore
- [x] POST /api/v1/admin/backups/restore/test — BackupController.testRestore
- [x] POST /api/v1/admin/backups/restore/verify — BackupController.verifyRestore
- [x] GET /api/v1/admin/backups/settings — BackupController.getSettings
- [x] PUT /api/v1/admin/backups/settings — BackupController.updateSettings
- [x] GET /api/v1/admin/backups/status — BackupController.status

## beverage

- [x] GET /api/v1/beverage/counts — BeverageCountController.list
- [x] GET /api/v1/beverage/counts/:id — BeverageCountController.get
- [x] POST /api/v1/beverage/counts/:id/cancel — BeverageCountController.cancel
- [x] PATCH /api/v1/beverage/counts/:id/draft — BeverageCountController.saveDraft
- [x] POST /api/v1/beverage/counts/:id/submit — BeverageCountController.submit
- [x] POST /api/v1/beverage/counts/start — BeverageCountController.start
- [x] GET /api/v1/beverage/reports/bartender — BeverageReportController.bartender
- [x] GET /api/v1/beverage/reports/dashboard — BeverageReportController.dashboard
- [x] GET /api/v1/beverage/reports/variance — BeverageReportController.variance
- [x] GET /api/v1/beverage/reports/yield — BeverageReportController.yieldReport

## fixedasset

- [x] GET /api/v1/asset-categories — AssetCategoryController.list
- [x] POST /api/v1/asset-categories — AssetCategoryController.create
- [x] DELETE /api/v1/asset-categories/:id — AssetCategoryController.remove
- [x] GET /api/v1/asset-categories/:id — AssetCategoryController.findOne
- [x] PATCH /api/v1/asset-categories/:id — AssetCategoryController.update
- [x] GET /api/v1/asset-categories/all — AssetCategoryController.findAll
- [x] GET /api/v1/fixed-assets — AssetController.list
- [x] POST /api/v1/fixed-assets — AssetController.create
- [x] GET /api/v1/fixed-assets-dashboard/reports/:type — AssetDashboardController.reports
- [x] GET /api/v1/fixed-assets-dashboard/summary — AssetDashboardController.summary
- [x] GET /api/v1/fixed-assets-dashboard/upcoming — AssetDashboardController.upcoming
- [x] DELETE /api/v1/fixed-assets/:assetId/acquisition — AssetAcquisitionController.remove
- [x] GET /api/v1/fixed-assets/:assetId/acquisition — AssetAcquisitionController.find
- [x] POST /api/v1/fixed-assets/:assetId/acquisition — AssetAcquisitionController.upsert
- [x] GET /api/v1/fixed-assets/:assetId/assignments — AssetAssignmentController.list
- [x] POST /api/v1/fixed-assets/:assetId/assignments — AssetAssignmentController.create
- [x] PATCH /api/v1/fixed-assets/:assetId/assignments/:id/return — AssetAssignmentController.returnAsset
- [x] GET /api/v1/fixed-assets/:assetId/checkinout — AssetCheckInOutController.list
- [x] POST /api/v1/fixed-assets/:assetId/checkinout — AssetCheckInOutController.create
- [x] PATCH /api/v1/fixed-assets/:assetId/checkinout/:id/checkin — AssetCheckInOutController.checkIn
- [x] GET /api/v1/fixed-assets/:assetId/depreciation — AssetDepreciationController.list
- [x] POST /api/v1/fixed-assets/:assetId/depreciation/:id/post — AssetDepreciationController.postEntry
- [x] GET /api/v1/fixed-assets/:assetId/depreciation/period/:period — AssetDepreciationController.byPeriod
- [x] POST /api/v1/fixed-assets/:assetId/depreciation/run — AssetDepreciationController.run
- [x] GET /api/v1/fixed-assets/:assetId/disposal — AssetDisposalController.find
- [x] POST /api/v1/fixed-assets/:assetId/disposal — AssetDisposalController.create
- [x] GET /api/v1/fixed-assets/:assetId/inspections — AssetInspectionController.list
- [x] POST /api/v1/fixed-assets/:assetId/inspections — AssetInspectionController.create
- [x] GET /api/v1/fixed-assets/:assetId/insurance — AssetInsuranceController.list
- [x] POST /api/v1/fixed-assets/:assetId/insurance — AssetInsuranceController.create
- [x] PATCH /api/v1/fixed-assets/:assetId/insurance/:id — AssetInsuranceController.update
- [x] GET /api/v1/fixed-assets/:assetId/maintenance — AssetMaintenanceController.list
- [x] POST /api/v1/fixed-assets/:assetId/maintenance — AssetMaintenanceController.create
- [x] PATCH /api/v1/fixed-assets/:assetId/maintenance/:id — AssetMaintenanceController.update
- [x] GET /api/v1/fixed-assets/:assetId/maintenance/due — AssetMaintenanceController.due
- [x] GET /api/v1/fixed-assets/:assetId/repairs — AssetRepairController.list
- [x] POST /api/v1/fixed-assets/:assetId/repairs — AssetRepairController.create
- [x] PATCH /api/v1/fixed-assets/:assetId/repairs/:id — AssetRepairController.update
- [x] GET /api/v1/fixed-assets/:assetId/revaluations — AssetRevaluationController.list
- [x] POST /api/v1/fixed-assets/:assetId/revaluations — AssetRevaluationController.create
- [x] GET /api/v1/fixed-assets/:assetId/transfers — AssetTransferController.list
- [x] POST /api/v1/fixed-assets/:assetId/transfers — AssetTransferController.create
- [x] GET /api/v1/fixed-assets/:assetId/warranties — AssetWarrantyController.list
- [x] POST /api/v1/fixed-assets/:assetId/warranties — AssetWarrantyController.create
- [x] PATCH /api/v1/fixed-assets/:assetId/warranties/:id — AssetWarrantyController.update
- [x] GET /api/v1/fixed-assets/:assetId/warranties/expiring — AssetWarrantyController.expiring
- [x] DELETE /api/v1/fixed-assets/:id — AssetController.remove
- [x] GET /api/v1/fixed-assets/:id — AssetController.findOne
- [x] PATCH /api/v1/fixed-assets/:id — AssetController.update
- [x] PATCH /api/v1/fixed-assets/:id/restore — AssetController.restore
- [x] GET /api/v1/fixed-assets/by-barcode/:barcode — AssetController.findByBarcode
- [x] GET /api/v1/fixed-assets/by-code/:code — AssetController.findByCode
- [x] GET /api/v1/fixed-assets/dashboard — AssetController.dashboard
- [x] GET /api/v1/fixed-assets/search — AssetController.search

## hr

- [x] GET /api/v1/hr/access/linkable-users — HrController.linkableUsers
- [x] GET /api/v1/hr/advances — HrController.listAdvances
- [x] POST /api/v1/hr/advances — HrController.createAdvance
- [x] POST /api/v1/hr/advances/:id/approve — HrController.approveAdvance
- [x] POST /api/v1/hr/advances/:id/paid — HrController.markAdvancePaid
- [x] POST /api/v1/hr/advances/:id/reject — HrController.rejectAdvance
- [x] GET /api/v1/hr/assignments — HrController.listAssignments
- [x] POST /api/v1/hr/assignments — HrController.assignShift
- [x] DELETE /api/v1/hr/assignments/:id — HrController.revokeAssignment
- [x] GET /api/v1/hr/attendance — HrController.listAttendance
- [x] GET /api/v1/hr/attendance-logs — HrController.listLogs
- [x] GET /api/v1/hr/attendance/:id — HrController.getAttendance
- [x] POST /api/v1/hr/attendance/clock — HrController.clock
- [x] POST /api/v1/hr/attendance/manual — HrController.upsertManual
- [x] GET /api/v1/hr/attendance/summary — HrController.attendanceSummary
- [x] GET /api/v1/hr/bank-payments — HrController.listBankPayments
- [x] PATCH /api/v1/hr/bank-payments/:id/status — HrController.updateBankPaymentStatus
- [x] POST /api/v1/hr/bank-payments/generate — HrController.generateBankPayment
- [x] GET /api/v1/hr/dashboard — HrController.dashboard
- [x] GET /api/v1/hr/departments — HrController.listDepartments
- [x] POST /api/v1/hr/departments — HrController.createDepartment
- [x] DELETE /api/v1/hr/departments/:id — HrController.deleteDepartment
- [x] GET /api/v1/hr/departments/:id — HrController.getDepartment
- [x] PATCH /api/v1/hr/departments/:id — HrController.updateDepartment
- [x] GET /api/v1/hr/documents — HrController.listDocuments
- [x] POST /api/v1/hr/documents — HrController.createDocument
- [x] DELETE /api/v1/hr/documents/:id — HrController.deleteDocument
- [x] PATCH /api/v1/hr/documents/:id — HrController.updateDocument
- [x] GET /api/v1/hr/documents/expiring — HrController.expiringDocuments
- [x] GET /api/v1/hr/employees — HrController.listEmployees
- [x] POST /api/v1/hr/employees — HrController.createEmployee
- [x] DELETE /api/v1/hr/employees/:id — HrController.deleteEmployee
- [x] GET /api/v1/hr/employees/:id — HrController.getEmployee
- [x] PATCH /api/v1/hr/employees/:id — HrController.updateEmployee
- [x] GET /api/v1/hr/employees/:id/access — HrController.getAccess
- [x] PATCH /api/v1/hr/employees/:id/access — HrController.updateAccess
- [x] DELETE /api/v1/hr/employees/:id/access/pin — HrController.clearPin
- [x] POST /api/v1/hr/employees/:id/access/pin — HrController.setPin
- [x] POST /api/v1/hr/employees/:id/confirm — HrController.confirmEmployee
- [x] DELETE /api/v1/hr/employees/:id/link-user — HrController.unlinkUser
- [x] POST /api/v1/hr/employees/:id/link-user — HrController.linkUser
- [x] GET /api/v1/hr/employees/:id/pos-activity — HrController.posActivity
- [x] POST /api/v1/hr/employees/:id/provision-user — HrController.provisionUser
- [x] POST /api/v1/hr/employees/:id/reactivate — HrController.reactivate
- [x] GET /api/v1/hr/employees/:id/status-history — HrController.statusHistory
- [x] POST /api/v1/hr/employees/:id/suspend — HrController.suspend
- [x] POST /api/v1/hr/employees/:id/terminate — HrController.terminate
- [x] POST /api/v1/hr/employees/:id/transfer — HrController.transfer
- [x] GET /api/v1/hr/employees/:id/transfers — HrController.transferHistory
- [x] GET /api/v1/hr/holidays — HrController.listHolidays
- [x] POST /api/v1/hr/holidays — HrController.createHoliday
- [x] DELETE /api/v1/hr/holidays/:id — HrController.deleteHoliday
- [x] PATCH /api/v1/hr/holidays/:id — HrController.updateHoliday
- [x] GET /api/v1/hr/leave/balances — HrController.listLeaveBalances
- [x] POST /api/v1/hr/leave/balances/adjust — HrController.adjustBalance
- [x] GET /api/v1/hr/leave/requests — HrController.listLeaveRequests
- [x] POST /api/v1/hr/leave/requests — HrController.createLeaveRequest
- [x] POST /api/v1/hr/leave/requests/:id/approve — HrController.approveLeaveRequest
- [x] POST /api/v1/hr/leave/requests/:id/cancel — HrController.cancelLeaveRequest
- [x] POST /api/v1/hr/leave/requests/:id/reject — HrController.rejectLeaveRequest
- [x] GET /api/v1/hr/leave/types — HrController.listLeaveTypes
- [x] POST /api/v1/hr/leave/types — HrController.createLeaveType
- [x] DELETE /api/v1/hr/leave/types/:id — HrController.deleteLeaveType
- [x] PATCH /api/v1/hr/leave/types/:id — HrController.updateLeaveType
- [x] GET /api/v1/hr/loans — HrController.listLoans
- [x] POST /api/v1/hr/loans — HrController.createLoan
- [x] DELETE /api/v1/hr/loans/:id — HrController.deleteLoan
- [x] PATCH /api/v1/hr/loans/:id — HrController.updateLoan
- [x] GET /api/v1/hr/me — HrController.me
- [x] GET /api/v1/hr/me/attendance — HrController.myAttendance
- [x] POST /api/v1/hr/me/clock — HrController.clockSelf
- [x] GET /api/v1/hr/me/leave — HrController.myLeave
- [x] POST /api/v1/hr/me/leave — HrController.requestOwnLeave
- [x] POST /api/v1/hr/me/leave/:id/cancel — HrController.cancelOwnLeave
- [x] GET /api/v1/hr/me/leave/balances — HrController.myLeaveBalances
- [x] GET /api/v1/hr/me/payslips — HrController.myPayslips
- [x] GET /api/v1/hr/me/trainings — HrController.myTrainings
- [x] GET /api/v1/hr/payroll/components — HrController.listComponents
- [x] POST /api/v1/hr/payroll/components — HrController.createComponent
- [x] DELETE /api/v1/hr/payroll/components/:id — HrController.deleteComponent
- [x] PATCH /api/v1/hr/payroll/components/:id — HrController.updateComponent
- [x] GET /api/v1/hr/payroll/periods — HrController.listPeriods
- [x] POST /api/v1/hr/payroll/periods — HrController.createPeriod
- [x] PATCH /api/v1/hr/payroll/periods/:id — HrController.updatePeriod
- [x] GET /api/v1/hr/payroll/runs — HrController.listRuns
- [x] POST /api/v1/hr/payroll/runs — HrController.createRun
- [x] DELETE /api/v1/hr/payroll/runs/:id — HrController.deleteRun
- [x] GET /api/v1/hr/payroll/runs/:id — HrController.getRun
- [x] POST /api/v1/hr/payroll/runs/:id/approve — HrController.approveRun
- [x] POST /api/v1/hr/payroll/runs/:id/calculate — HrController.calculateRun
- [x] POST /api/v1/hr/payroll/runs/:id/reverse — HrController.reverseRun
- [x] GET /api/v1/hr/payroll/tax-tables — HrController.listTaxTables
- [x] POST /api/v1/hr/payroll/tax-tables — HrController.createTaxTable
- [x] DELETE /api/v1/hr/payroll/tax-tables/:id — HrController.deleteTaxTable
- [x] PATCH /api/v1/hr/payroll/tax-tables/:id — HrController.updateTaxTable
- [x] GET /api/v1/hr/payslips — HrController.listPayslips
- [x] GET /api/v1/hr/payslips/:id — HrController.getPayslip
- [x] POST /api/v1/hr/payslips/:id/paid — HrController.markPayslipPaid
- [x] GET /api/v1/hr/positions — HrController.listPositions
- [x] POST /api/v1/hr/positions — HrController.createPosition
- [x] DELETE /api/v1/hr/positions/:id — HrController.deletePosition
- [x] PATCH /api/v1/hr/positions/:id — HrController.updatePosition
- [x] GET /api/v1/hr/reports/attendance-register — HrController.attendanceRegister
- [x] GET /api/v1/hr/reports/headcount-trend — HrController.headcountTrend
- [x] GET /api/v1/hr/reports/leave-overview — HrController.leaveOverview
- [x] GET /api/v1/hr/reports/payroll-register/:runId — HrController.payrollRegister
- [x] GET /api/v1/hr/reports/workforce-access — HrController.workforceAccess
- [x] GET /api/v1/hr/reports/workforce-sales — HrController.workforceSales
- [x] GET /api/v1/hr/reviews — HrController.listReviews
- [x] POST /api/v1/hr/reviews — HrController.createReview
- [x] DELETE /api/v1/hr/reviews/:id — HrController.deleteReview
- [x] PATCH /api/v1/hr/reviews/:id — HrController.updateReview
- [x] GET /api/v1/hr/shifts — HrController.listShifts
- [x] POST /api/v1/hr/shifts — HrController.createShift
- [x] DELETE /api/v1/hr/shifts/:id — HrController.deleteShift
- [x] PATCH /api/v1/hr/shifts/:id — HrController.updateShift
- [x] GET /api/v1/hr/team — HrController.team
- [x] GET /api/v1/hr/team/leave — HrController.teamLeave
- [x] POST /api/v1/hr/team/leave/:id/approve — HrController.approveTeamLeave
- [x] POST /api/v1/hr/team/leave/:id/reject — HrController.rejectTeamLeave
- [x] GET /api/v1/hr/team/today — HrController.teamToday
- [x] GET /api/v1/hr/timesheets — HrController.listTimesheets
- [x] POST /api/v1/hr/timesheets — HrController.createTimesheet
- [x] DELETE /api/v1/hr/timesheets/:id — HrController.deleteTimesheet
- [x] GET /api/v1/hr/timesheets/:id — HrController.getTimesheet
- [x] PATCH /api/v1/hr/timesheets/:id — HrController.updateTimesheet
- [x] POST /api/v1/hr/timesheets/:id/approve — HrController.approveTimesheet
- [x] POST /api/v1/hr/timesheets/:id/entries — HrController.addEntry
- [x] POST /api/v1/hr/timesheets/:id/reject — HrController.rejectTimesheet
- [x] POST /api/v1/hr/timesheets/:id/submit — HrController.submitTimesheet
- [x] DELETE /api/v1/hr/timesheets/entries/:entryId — HrController.deleteEntry
- [x] PATCH /api/v1/hr/timesheets/entries/:entryId — HrController.updateEntry
- [x] GET /api/v1/hr/training/enrolments — HrController.listEnrolments
- [x] POST /api/v1/hr/training/enrolments — HrController.enrol
- [x] DELETE /api/v1/hr/training/enrolments/:id — HrController.deleteEnrolment
- [x] PATCH /api/v1/hr/training/enrolments/:id — HrController.updateEnrolment
- [x] GET /api/v1/hr/training/programs — HrController.listPrograms
- [x] POST /api/v1/hr/training/programs — HrController.createProgram
- [x] DELETE /api/v1/hr/training/programs/:id — HrController.deleteProgram
- [x] PATCH /api/v1/hr/training/programs/:id — HrController.updateProgram

## manufacturing

- [x] GET /api/v1/manufacturing/boms — BomController.list
- [x] POST /api/v1/manufacturing/boms — BomController.create
- [x] DELETE /api/v1/manufacturing/boms/:id — BomController.remove
- [x] GET /api/v1/manufacturing/boms/:id — BomController.get
- [x] PATCH /api/v1/manufacturing/boms/:id — BomController.update
- [x] POST /api/v1/manufacturing/boms/:id/activate — BomController.activate
- [x] POST /api/v1/manufacturing/mrp/from-document/:id — MrpController.fromDocument
- [x] POST /api/v1/manufacturing/mrp/run — MrpController.run
- [x] POST /api/v1/manufacturing/mrp/scan-min-stock — MrpController.scanMinStock
- [x] GET /api/v1/manufacturing/plans — ProductionPlanController.list
- [x] POST /api/v1/manufacturing/plans — ProductionPlanController.create
- [x] GET /api/v1/manufacturing/plans/:id — ProductionPlanController.get
- [x] POST /api/v1/manufacturing/plans/:id/cancel — ProductionPlanController.cancel
- [x] POST /api/v1/manufacturing/plans/:id/confirm — ProductionPlanController.confirm
- [x] POST /api/v1/manufacturing/plans/:id/lines — ProductionPlanController.addLines
- [x] GET /api/v1/manufacturing/production-orders — ProductionController.list
- [x] POST /api/v1/manufacturing/production-orders — ProductionController.create
- [x] GET /api/v1/manufacturing/production-orders/:id — ProductionController.get
- [x] POST /api/v1/manufacturing/production-orders/:id/cancel — ProductionController.cancel
- [x] POST /api/v1/manufacturing/production-orders/:id/complete — ProductionController.complete
- [x] POST /api/v1/manufacturing/production-orders/:id/confirm — ProductionController.confirm
- [x] POST /api/v1/manufacturing/production-orders/:id/qc — ProductionController.recordQc
- [x] POST /api/v1/manufacturing/production-orders/:id/reverse — ProductionController.reverse
- [x] POST /api/v1/manufacturing/production-orders/:id/start — ProductionController.start
- [x] POST /api/v1/manufacturing/production-orders/finished-goods/:productId/menu-item — ProductionController.createMenuItem
- [x] GET /api/v1/manufacturing/reports/capacity — ProductionReportController.capacity
- [x] GET /api/v1/manufacturing/reports/forecast — ProductionReportController.demandForecast
- [x] GET /api/v1/manufacturing/reports/genealogy/backward/:orderId — ProductionReportController.backward
- [x] GET /api/v1/manufacturing/reports/genealogy/forward/:productId — ProductionReportController.forward
- [x] GET /api/v1/manufacturing/reports/ingredient-usage — ProductionReportController.ingredientUsage
- [x] GET /api/v1/manufacturing/reports/kpis — ProductionReportController.kpis
- [x] GET /api/v1/manufacturing/reports/shortage/:productId — ProductionReportController.shortage
- [x] GET /api/v1/manufacturing/reports/trends — ProductionReportController.trends
- [x] GET /api/v1/manufacturing/reports/wip-reconciliation — ProductionReportController.wip
- [x] GET /api/v1/manufacturing/reports/yield-by-bom — ProductionReportController.yieldByBom
- [x] GET /api/v1/manufacturing/requests — ProductionRequestController.list
- [x] POST /api/v1/manufacturing/requests — ProductionRequestController.create
- [x] GET /api/v1/manufacturing/requests/:id — ProductionRequestController.get
- [x] POST /api/v1/manufacturing/requests/:id/approve — ProductionRequestController.approve
- [x] POST /api/v1/manufacturing/requests/:id/cancel — ProductionRequestController.cancel
- [x] POST /api/v1/manufacturing/requests/:id/reject — ProductionRequestController.reject
- [x] POST /api/v1/manufacturing/requests/:id/submit — ProductionRequestController.submit

Also ported (registered by the Nest module, missed by the route extractor — `phase4.controller.ts` uses one-line
decorators): 19 routes, not counted in the table above.

- [x] GET /api/v1/manufacturing/work-centers — WorkCenterController.list
- [x] GET /api/v1/manufacturing/work-centers/capacity — WorkCenterController.capacity
- [x] POST /api/v1/manufacturing/work-centers — WorkCenterController.create
- [x] PATCH /api/v1/manufacturing/work-centers/:id — WorkCenterController.update
- [x] DELETE /api/v1/manufacturing/work-centers/:id — WorkCenterController.remove
- [x] GET /api/v1/manufacturing/resources — ResourceController.list
- [x] POST /api/v1/manufacturing/resources — ResourceController.create
- [x] PATCH /api/v1/manufacturing/resources/:id — ResourceController.update
- [x] DELETE /api/v1/manufacturing/resources/:id — ResourceController.remove
- [x] GET /api/v1/manufacturing/routings — RoutingController.list
- [x] GET /api/v1/manufacturing/routings/:id — RoutingController.get
- [x] POST /api/v1/manufacturing/routings — RoutingController.create
- [x] DELETE /api/v1/manufacturing/routings/:id — RoutingController.remove
- [x] GET /api/v1/manufacturing/production-orders/:orderId/work-orders — WorkOrderController.list
- [x] POST /api/v1/manufacturing/production-orders/:orderId/work-orders/generate — WorkOrderController.generate
- [x] PATCH /api/v1/manufacturing/work-orders/:id/assign — WorkOrderActionController.assign
- [x] POST /api/v1/manufacturing/work-orders/:id/start — WorkOrderActionController.start
- [x] POST /api/v1/manufacturing/work-orders/:id/pause — WorkOrderActionController.pause
- [x] POST /api/v1/manufacturing/work-orders/:id/complete — WorkOrderActionController.complete

ADR-S006 extensions (production-ready manufacturing; beyond the Nest contract, not counted): 39 routes.

- [x] GET /api/v1/manufacturing/planning-params — MrpPlanningController.params
- [x] PUT /api/v1/manufacturing/planning-params/:productId — MrpPlanningController.upsertParams
- [x] POST /api/v1/manufacturing/mrp/runs — MrpPlanningController.run
- [x] GET /api/v1/manufacturing/mrp/runs — MrpPlanningController.runs
- [x] GET /api/v1/manufacturing/mrp/runs/:id — MrpPlanningController.get
- [x] POST /api/v1/manufacturing/mrp/runs/:id/firm — MrpPlanningController.firmRun
- [x] POST /api/v1/manufacturing/mrp/planned-orders/:id/firm — MrpPlanningController.firm
- [x] POST /api/v1/manufacturing/mrp/planned-orders/:id/cancel — MrpPlanningController.cancel
- [x] GET /api/v1/manufacturing/work-centers/:id/calendar — ShopFloorController.calendar
- [x] PUT /api/v1/manufacturing/work-centers/:id/calendar — ShopFloorController.saveCalendar
- [x] POST /api/v1/manufacturing/production-orders/:id/schedule — ShopFloorController.schedule
- [x] GET /api/v1/manufacturing/schedule — ShopFloorController.scheduleView
- [x] GET /api/v1/manufacturing/work-orders/:id/time-logs — ShopFloorController.timeLogs
- [x] POST /api/v1/manufacturing/work-orders/:id/time-logs — ShopFloorController.addTimeLog
- [x] POST /api/v1/manufacturing/production-orders/:id/rework — ShopFloorController.rework
- [x] GET /api/v1/manufacturing/production-orders/:id/qc-plan — ShopFloorController.qcPlan
- [x] GET /api/v1/manufacturing/scrap-reasons — ShopFloorController.reasons
- [x] POST /api/v1/manufacturing/scrap-reasons — ShopFloorController.createReason
- [x] PATCH /api/v1/manufacturing/scrap-reasons/:id — ShopFloorController.updateReason
- [x] DELETE /api/v1/manufacturing/scrap-reasons/:id — ShopFloorController.removeReason
- [x] GET /api/v1/manufacturing/qc-plans — ShopFloorController.plans
- [x] POST /api/v1/manufacturing/qc-plans — ShopFloorController.createPlan
- [x] PATCH /api/v1/manufacturing/qc-plans/:id — ShopFloorController.updatePlan
- [x] DELETE /api/v1/manufacturing/qc-plans/:id — ShopFloorController.removePlan
- [x] GET /api/v1/manufacturing/boms/:id/cost — CostingController.cost
- [x] POST /api/v1/manufacturing/boms/:id/standard-cost — CostingController.freeze
- [x] GET /api/v1/manufacturing/boms/:id/standard-costs — CostingController.standards
- [x] GET /api/v1/manufacturing/boms/:id/substitutes — CostingController.substitutes
- [x] PUT /api/v1/manufacturing/boms/:id/lines/:lineId/substitutes — CostingController.saveSubstitutes
- [x] POST /api/v1/manufacturing/boms/:id/revise — CostingController.revise
- [x] GET /api/v1/manufacturing/boms/:id/compare/:otherId — CostingController.compare
- [x] GET /api/v1/manufacturing/engineering-changes — CostingController.changes
- [x] GET /api/v1/manufacturing/engineering-changes/:id — CostingController.change
- [x] POST /api/v1/manufacturing/engineering-changes/:id/approve — CostingController.approve
- [x] POST /api/v1/manufacturing/engineering-changes/:id/reject — CostingController.reject
- [x] POST /api/v1/manufacturing/engineering-changes/:id/apply — CostingController.apply
- [x] GET /api/v1/manufacturing/reports/variances — CostingController.variances
- [x] GET /api/v1/manufacturing/reports/where-used/:productId — CostingController.whereUsed
- [x] GET /api/v1/manufacturing/production-orders/:id/availability — CostingController.availability

## rental

- [x] GET /api/v1/rental/agreements — RentalController.listAgreements
- [x] POST /api/v1/rental/agreements — RentalController.createAgreement
- [x] GET /api/v1/rental/agreements/:id — RentalController.getAgreement
- [x] POST /api/v1/rental/agreements/:id/cancel — RentalController.cancelAgreement
- [x] POST /api/v1/rental/agreements/:id/checkout — RentalController.checkoutAgreement
- [x] POST /api/v1/rental/agreements/:id/confirm — RentalController.confirmAgreement
- [x] GET /api/v1/rental/agreements/:id/deposit — RentalController.getDeposit
- [x] POST /api/v1/rental/agreements/:id/deposit/collect — RentalController.collectDeposit
- [x] POST /api/v1/rental/agreements/:id/deposit/forfeit — RentalController.forfeitDeposit
- [x] POST /api/v1/rental/agreements/:id/deposit/refund — RentalController.refundDeposit
- [x] GET /api/v1/rental/availability — RentalController.checkAvailability
- [x] GET /api/v1/rental/availability/units — RentalController.availabilityUnits
- [x] GET /api/v1/rental/catalog — RentalController.listCatalog
- [x] POST /api/v1/rental/damages/:id/waive — RentalController.waiveDamage
- [x] GET /api/v1/rental/extensions — RentalController.listExtensions
- [x] POST /api/v1/rental/extensions — RentalController.extend
- [x] POST /api/v1/rental/locations/bootstrap — RentalController.bootstrapLocations
- [x] POST /api/v1/rental/packages — RentalController.createPackage
- [x] DELETE /api/v1/rental/packages/:id — RentalController.deletePackage
- [x] PATCH /api/v1/rental/packages/:id — RentalController.updatePackage
- [x] POST /api/v1/rental/rates — RentalController.createRate
- [x] DELETE /api/v1/rental/rates/:id — RentalController.deleteRate
- [x] PATCH /api/v1/rental/rates/:id — RentalController.updateRate
- [x] GET /api/v1/rental/reports/fleet — RentalController.fleet
- [x] GET /api/v1/rental/reports/revenue — RentalController.revenue
- [x] GET /api/v1/rental/reports/utilization — RentalController.utilization
- [x] GET /api/v1/rental/reservations — RentalController.listReservations
- [x] POST /api/v1/rental/reservations — RentalController.createReservation
- [x] POST /api/v1/rental/reservations/:id/cancel — RentalController.cancelReservation
- [x] POST /api/v1/rental/reservations/:id/confirm — RentalController.confirmReservation
- [x] GET /api/v1/rental/returns — RentalController.listReturns
- [x] POST /api/v1/rental/returns — RentalController.createReturn
- [x] GET /api/v1/rental/returns/:id — RentalController.getReturn
- [x] POST /api/v1/rental/returns/:id/inspect — RentalController.inspectReturn
- [x] POST /api/v1/rental/returns/:id/settle — RentalController.settleReturn
- [x] GET /api/v1/rental/scores/:partnerId — RentalController.getScore
- [x] PATCH /api/v1/rental/scores/:partnerId/hold — RentalController.scoreHold
- [x] GET /api/v1/rental/service-orders — RentalController.listServiceOrders
- [x] POST /api/v1/rental/service-orders — RentalController.createServiceOrder
- [x] POST /api/v1/rental/service-orders/:id/cancel — RentalController.cancelServiceOrder
- [x] POST /api/v1/rental/service-orders/:id/complete — RentalController.completeServiceOrder
- [x] GET /api/v1/rental/swaps — RentalController.listSwaps
- [x] POST /api/v1/rental/swaps — RentalController.swap
- [x] GET /api/v1/rental/units — RentalController.listUnits
- [x] PATCH /api/v1/rental/units/:id — RentalController.updateUnit
- [x] POST /api/v1/rental/units/:id/retire — RentalController.retireUnit
- [x] POST /api/v1/rental/units/generate — RentalController.generateUnits

Verified by `RentalIT` (lifecycle, money-route idempotency, GL balance, cron, tenant isolation, 47-route
authorization matrix), `RentalLifecycleIT` (catalog, units, availability, reservations + cron, agreement lifecycle,
deposits, score hold + override, reports) and `RentalMathTest`. Parity harness not yet run against a live Nest.

## repair

- [x] PATCH /api/v1/repair/claims/:claimId — RepairController.resolveClaim
- [x] GET /api/v1/repair/contracts — RepairController.listContracts
- [x] POST /api/v1/repair/contracts — RepairController.createContract
- [x] DELETE /api/v1/repair/contracts/:id — RepairController.deleteContract
- [x] PATCH /api/v1/repair/contracts/:id — RepairController.updateContract
- [x] POST /api/v1/repair/contracts/:id/activate — RepairController.activateContract
- [x] POST /api/v1/repair/contracts/:id/cancel — RepairController.cancelContract
- [x] GET /api/v1/repair/dashboard — RepairController.dashboard
- [x] PATCH /api/v1/repair/diagnosis/:id — RepairController.updateDiagnosis
- [x] POST /api/v1/repair/invoices/:invoiceId/pay — RepairController.payInvoice
- [x] GET /api/v1/repair/jobs — RepairController.listJobs
- [x] GET /api/v1/repair/jobs/:id — RepairController.getJob
- [x] PATCH /api/v1/repair/jobs/:id — RepairController.updateJob
- [x] POST /api/v1/repair/jobs/:id/cancel — RepairController.cancelJob
- [x] POST /api/v1/repair/jobs/:id/checklist — RepairController.setChecklistItem
- [x] POST /api/v1/repair/jobs/:id/complete — RepairController.completeJob
- [x] POST /api/v1/repair/jobs/:id/start — RepairController.startJob
- [x] POST /api/v1/repair/jobs/:id/test — RepairController.testJob
- [x] GET /api/v1/repair/labour-types — RepairController.listLabourTypes
- [x] POST /api/v1/repair/labour-types — RepairController.createLabourType
- [x] DELETE /api/v1/repair/labour-types/:id — RepairController.deleteLabourType
- [x] PATCH /api/v1/repair/labour-types/:id — RepairController.updateLabourType
- [x] GET /api/v1/repair/orders — RepairController.listOrders
- [x] POST /api/v1/repair/orders — RepairController.createOrder
- [x] GET /api/v1/repair/orders/:id — RepairController.getOrder
- [x] POST /api/v1/repair/orders/:id/attachments — RepairController.addAttachment
- [x] POST /api/v1/repair/orders/:id/bill — RepairController.bill
- [x] POST /api/v1/repair/orders/:id/diagnosis — RepairController.createDiagnosis
- [x] POST /api/v1/repair/orders/:id/items — RepairController.addItem
- [x] POST /api/v1/repair/orders/:id/jobs — RepairController.createJob
- [x] POST /api/v1/repair/orders/:id/notes — RepairController.addNote
- [x] POST /api/v1/repair/orders/:id/parts — RepairController.reservePart
- [x] POST /api/v1/repair/orders/:id/quotations — RepairController.createQuotation
- [x] PATCH /api/v1/repair/orders/:id/technician — RepairController.assignTechnician
- [x] POST /api/v1/repair/orders/:id/transition — RepairController.transitionOrder
- [x] DELETE /api/v1/repair/orders/attachments/:attachmentId — RepairController.removeAttachment
- [x] DELETE /api/v1/repair/orders/items/:itemId — RepairController.removeItem
- [x] GET /api/v1/repair/parts — RepairController.listParts
- [x] DELETE /api/v1/repair/parts/:id — RepairController.deletePart
- [x] POST /api/v1/repair/parts/:id/issue — RepairController.issuePart
- [x] GET /api/v1/repair/quotations — RepairController.listQuotations
- [x] DELETE /api/v1/repair/quotations/:id — RepairController.deleteQuotation
- [x] GET /api/v1/repair/quotations/:id — RepairController.getQuotation
- [x] POST /api/v1/repair/quotations/:id/approve — RepairController.approveQuotation
- [x] POST /api/v1/repair/quotations/:id/reject — RepairController.rejectQuotation
- [x] POST /api/v1/repair/quotations/:id/revise — RepairController.reviseQuotation
- [x] POST /api/v1/repair/quotations/:id/submit — RepairController.submitQuotation
- [x] GET /api/v1/repair/reports/contracts — RepairController.contractsOverview
- [x] GET /api/v1/repair/reports/operational — RepairController.operationalReport
- [x] GET /api/v1/repair/reports/revenue — RepairController.revenueByMonth
- [x] GET /api/v1/repair/reports/technician-load — RepairController.technicianLoad
- [x] GET /api/v1/repair/reports/warranty-health — RepairController.warrantyHealth
- [x] GET /api/v1/repair/schedules — RepairController.listSchedules
- [x] POST /api/v1/repair/schedules — RepairController.createSchedule
- [x] DELETE /api/v1/repair/schedules/:id — RepairController.deleteSchedule
- [x] PATCH /api/v1/repair/schedules/:id — RepairController.updateSchedule
- [x] GET /api/v1/repair/technicians — RepairController.listTechnicians
- [x] POST /api/v1/repair/technicians — RepairController.createTechnician
- [x] DELETE /api/v1/repair/technicians/:id — RepairController.deleteTechnician
- [x] PATCH /api/v1/repair/technicians/:id — RepairController.updateTechnician
- [x] GET /api/v1/repair/warranties — RepairController.listWarranties
- [x] POST /api/v1/repair/warranties — RepairController.createWarranty
- [x] PATCH /api/v1/repair/warranties/:id — RepairController.updateWarranty
- [x] POST /api/v1/repair/warranties/:id/claims — RepairController.createClaim

## orders

- [x] GET /api/v1/orders — OrdersController.list
- [x] POST /api/v1/orders — OrdersController.create
- [x] GET /api/v1/orders/:id — OrdersController.findOne
- [x] PATCH /api/v1/orders/:id — OrdersController.updateHeader
- [x] POST /api/v1/orders/:id/cancel — OrdersController.cancel
- [x] POST /api/v1/orders/:id/invoice — OrdersController.generateInvoice
- [x] POST /api/v1/orders/:id/items — OrdersController.addItems
- [x] PUT /api/v1/orders/:id/items — OrdersController.saveItems
- [x] POST /api/v1/orders/:id/reopen — OrdersController.reopen
- [x] GET /api/v1/orders/settings — OrdersController.getSettings
- [x] PATCH /api/v1/orders/settings — OrdersController.updateSettings

## communication

- [x] GET /api/v1/communication/channels — CommunicationController.listChannels
- [x] POST /api/v1/communication/channels — CommunicationController.createChannel
- [x] DELETE /api/v1/communication/channels/:id — CommunicationController.removeChannel
- [x] POST /api/v1/communication/channels/:id/connect — CommunicationController.connectChannel
- [x] POST /api/v1/communication/channels/:id/disconnect — CommunicationController.disconnectChannel
- [x] GET /api/v1/communication/channels/:id/pairing — CommunicationController.pairingState
- [x] GET /api/v1/communication/conversations — CommunicationController.list
- [x] POST /api/v1/communication/conversations — CommunicationController.create
- [x] GET /api/v1/communication/conversations/:id — CommunicationController.get
- [x] GET /api/v1/communication/conversations/:id/messages — CommunicationController.listMessages
- [x] POST /api/v1/communication/conversations/:id/messages — CommunicationController.send
- [x] POST /api/v1/communication/conversations/:id/read — CommunicationController.markRead
- [x] POST /api/v1/communication/conversations/resolve-context — CommunicationController.resolveContext
- [x] GET /api/v1/communication/rules — CommunicationController.listRules
- [x] POST /api/v1/communication/rules — CommunicationController.upsertRule
- [x] DELETE /api/v1/communication/rules/:id — CommunicationController.deleteRule
- [x] PATCH /api/v1/communication/rules/:id/enabled — CommunicationController.setRuleEnabled
- [x] GET /api/v1/communication/rules/eventable — CommunicationController.eventable
- [x] GET /api/v1/communication/stream — CommunicationController.streamInbox
- [x] GET /api/v1/communication/templates — CommunicationController.listTemplates
- [x] POST /api/v1/communication/templates — CommunicationController.upsertTemplate
- [x] POST /api/v1/communication/webhooks/telegram/:channelId — TelegramWebhookController.receive

## Discuss — staff and department communication (ADR-S064, extension: no Nest counterpart)

[Spec](spec/communication.md#discuss--staff-and-department-communication-adr-s064-extension-no-nest-counterpart). 37 routes in `DiscussController`. Migration V443 (participant settings, reactions, stars, inbox, department / DM keys, staff permissions for every role). Hourly `DiscussDepartmentSyncJob`. Tests: `DiscussIT`. Web: `/communication` (Discuss), header badge, `RecordChatter` on record detail pages.

- [x] GET /api/v1/communication/discuss/sidebar — DiscussController.sidebar
- [x] GET /api/v1/communication/discuss/counters — DiscussController.counters
- [x] GET /api/v1/communication/discuss/directory — DiscussController.directory
- [x] GET /api/v1/communication/discuss/presence — DiscussController.presence
- [x] GET /api/v1/communication/discuss/channels — DiscussController.channels
- [x] POST /api/v1/communication/discuss/channels — DiscussController.createChannel
- [x] POST /api/v1/communication/discuss/chats — DiscussController.chat
- [x] POST /api/v1/communication/discuss/departments/sync — DiscussController.syncDepartments
- [x] GET /api/v1/communication/discuss/conversations/:id — DiscussController.detail
- [x] PATCH /api/v1/communication/discuss/conversations/:id — DiscussController.update
- [x] POST /api/v1/communication/discuss/conversations/:id/join — DiscussController.join
- [x] POST /api/v1/communication/discuss/conversations/:id/leave — DiscussController.leave
- [x] POST /api/v1/communication/discuss/conversations/:id/members — DiscussController.addMembers
- [x] DELETE /api/v1/communication/discuss/conversations/:id/members/:userId — DiscussController.removeMember
- [x] PATCH /api/v1/communication/discuss/conversations/:id/settings — DiscussController.settings
- [x] POST /api/v1/communication/discuss/conversations/:id/archive — DiscussController.archive
- [x] POST /api/v1/communication/discuss/conversations/:id/unarchive — DiscussController.unarchive
- [x] POST /api/v1/communication/discuss/conversations/:id/typing — DiscussController.typing
- [x] POST /api/v1/communication/discuss/conversations/:id/read — DiscussController.read
- [x] GET /api/v1/communication/discuss/conversations/:id/messages — DiscussController.messages
- [x] POST /api/v1/communication/discuss/conversations/:id/messages — DiscussController.post
- [x] GET /api/v1/communication/discuss/conversations/:id/pinned — DiscussController.pinned
- [x] GET /api/v1/communication/discuss/conversations/:id/attachments — DiscussController.attachments
- [x] PATCH /api/v1/communication/discuss/messages/:id — DiscussController.edit
- [x] DELETE /api/v1/communication/discuss/messages/:id — DiscussController.delete
- [x] POST /api/v1/communication/discuss/messages/:id/reactions — DiscussController.react
- [x] POST /api/v1/communication/discuss/messages/:id/pin — DiscussController.pin
- [x] POST /api/v1/communication/discuss/messages/:id/star — DiscussController.star
- [x] POST /api/v1/communication/discuss/attachments — DiscussController.upload
- [x] GET /api/v1/communication/discuss/inbox — DiscussController.inbox
- [x] POST /api/v1/communication/discuss/inbox/read — DiscussController.inboxRead
- [x] GET /api/v1/communication/discuss/starred — DiscussController.starred
- [x] GET /api/v1/communication/discuss/search — DiscussController.search
- [x] GET /api/v1/communication/discuss/records/:type/:recordId — DiscussController.record
- [x] POST /api/v1/communication/discuss/records/:type/:recordId/messages — DiscussController.recordPost
- [x] POST /api/v1/communication/discuss/records/:type/:recordId/follow — DiscussController.follow
- [x] POST /api/v1/communication/discuss/records/:type/:recordId/unfollow — DiscussController.unfollow

## Configurable approval rules and hub (ADR-S061, extension: no Nest counterpart)

- [x] GET /api/v1/approvals/inbox — ApprovalsController.inbox
- [x] GET /api/v1/approvals/summary — ApprovalsController.summary
- [x] GET /api/v1/approvals/:id/timeline — ApprovalsController.timeline
- [x] GET /api/v1/approval-workflows/meta — ApprovalWorkflowController.meta
- [x] POST /api/v1/approval-workflows/simulate — ApprovalWorkflowController.simulate
- Rule / stage conditions, precedence, priority, user and role assignees (V421). Tests: `ApprovalConditionsTest` (run), `ApprovalRulesIT` (written, not run locally). Web: Approval Hub (`/approvals`), Workflow Configuration (`/approval-workflows`), typecheck clean.

## Multi-stage processing (ADR-S060, extension: no Nest counterpart)

- [x] Templates, jobs, routes, lots, WIP, genealogy, stage margin and dashboard under /api/v1/manufacturing/processing — ProcessingController; see docs/spec/processing.md

## Projects — job costing, contracts and project management (ADR-S038 / S039 / S062, extension: no Nest counterpart)

[Spec](spec/projects.md). 141 routes here (167 in the project family with the 26 ADR-S074 routes listed under "Bonds, subcontractor compliance and CIP capitalisation" below): job costing (`ProjectController`, 27), contracts (`ContractController`, 32), contractor billing / commitments / plant / overhead (`ContractorController`, 25, ADR-S075, V507–V509), project management workspace, tasks and timesheets (`ProjectWorkspaceController`, `ProjectTaskController`, `ProjectTimesheetController`, 57). Migrations V231, V232, V430. Tests: `ProjectCostScenarioIT`, `ContractRevenueScenarioIT`, `ProjectStructureIT`, `ProjectManagementIT`, `ProjectAuthorizationIT`, `ProjectTenantIsolationIT`, `ProjectTaskBehaviourIT`, `ProjectWorkspaceBehaviourIT`, `ContractorScenarioIT`. Web: `/projects/*` with Board, List, Overview, Timeline, Milestones, Status updates, Discussion, Costing, Contract and Settings tabs.

- [x] GET /api/v1/projects — ProjectController.list
- [x] POST /api/v1/projects — ProjectController.create
- [x] GET /api/v1/projects/:id — ProjectController.get
- [x] PATCH /api/v1/projects/:id — ProjectController.update
- [x] POST /api/v1/projects/:id/status — ProjectController.status
- [x] POST /api/v1/projects/:id/sites — ProjectController.site
- [x] POST /api/v1/projects/:id/wbs — ProjectController.wbs
- [x] PATCH /api/v1/projects/sites/:siteId — ProjectController.updateSite
- [x] DELETE /api/v1/projects/sites/:siteId — ProjectController.deleteSite
- [x] PATCH /api/v1/projects/wbs/:wbsId — ProjectController.updateWbs
- [x] DELETE /api/v1/projects/wbs/:wbsId — ProjectController.deleteWbs
- [x] GET /api/v1/projects/:id/budgets — ProjectController.budgets
- [x] POST /api/v1/projects/:id/budgets — ProjectController.budget
- [x] GET /api/v1/projects/budgets/:budgetId — ProjectController.getBudget
- [x] PATCH /api/v1/projects/budgets/:budgetId — ProjectController.updateBudget
- [x] DELETE /api/v1/projects/budgets/:budgetId — ProjectController.deleteBudget
- [x] POST /api/v1/projects/budgets/:budgetId/approve — ProjectController.approveBudget
- [x] GET /api/v1/projects/:id/forecast — ProjectController.forecast
- [x] PUT /api/v1/projects/:id/forecast — ProjectController.setForecast
- [x] GET /api/v1/projects/:id/costs — ProjectController.costs
- [x] GET /api/v1/projects/:id/costs/reclassable — ProjectController.reclassable
- [x] POST /api/v1/projects/:id/costs/issue — ProjectController.issue
- [x] POST /api/v1/projects/:id/costs/timesheets — ProjectController.timesheets
- [x] POST /api/v1/projects/:id/costs/equipment — ProjectController.equipment
- [x] POST /api/v1/projects/:id/costs/reclass — ProjectController.reclass
- [x] POST /api/v1/projects/costs/:costLineId/reverse — ProjectController.reverse
- [x] GET /api/v1/projects/:id/report — ProjectController.report
- [x] GET /api/v1/projects/:id/revenue-criteria — ContractController.criteriaAssessments
- [x] POST /api/v1/projects/:id/revenue-criteria — ContractController.criteria
- [x] POST /api/v1/projects/revenue-criteria/:assessmentId/approve — ContractController.approveCriteria
- [x] GET /api/v1/projects/:id/variations — ContractController.variations
- [x] POST /api/v1/projects/:id/variations — ContractController.variation
- [x] POST /api/v1/projects/variations/:variationId/approve — ContractController.approveVariation
- [x] POST /api/v1/projects/variations/:variationId/reject — ContractController.rejectVariation
- [x] GET /api/v1/projects/:id/advances — ContractController.advances
- [x] POST /api/v1/projects/:id/advances — ContractController.advance
- [x] GET /api/v1/projects/:id/claims — ContractController.claims
- [x] POST /api/v1/projects/:id/claims — ContractController.claim
- [x] GET /api/v1/projects/claims/:claimId — ContractController.getClaim
- [x] POST /api/v1/projects/claims/:claimId/certify — ContractController.certify
- [x] POST /api/v1/projects/claims/:claimId/cancel — ContractController.cancelClaim
- [x] GET /api/v1/projects/:id/subcontracts — ContractController.subcontracts
- [x] POST /api/v1/projects/:id/subcontracts — ContractController.subcontract
- [x] POST /api/v1/projects/subcontracts/:subcontractId/valuations — ContractController.valuation
- [x] POST /api/v1/projects/subcontracts/:subcontractId/complete — ContractController.completeSubcontract
- [x] POST /api/v1/projects/subcontracts/:subcontractId/cancel — ContractController.cancelSubcontract
- [x] GET /api/v1/projects/:id/retentions — ContractController.retentions
- [x] POST /api/v1/projects/retentions/:retentionId/back-charge — ContractController.backCharge
- [x] POST /api/v1/projects/retentions/:retentionId/release — ContractController.release
- [x] GET /api/v1/projects/:id/revenue-runs — ContractController.runs
- [x] GET /api/v1/projects/:id/revenue-runs/preview — ContractController.preview
- [x] POST /api/v1/projects/:id/revenue-runs — ContractController.run
- [x] POST /api/v1/projects/revenue-runs/:runId/reverse — ContractController.reverseRun
- [x] GET /api/v1/projects/:id/onerous-assessments — ContractController.onerous
- [x] POST /api/v1/projects/:id/onerous-assessments — ContractController.assess
- [x] POST /api/v1/projects/onerous-assessments/:assessmentId/approve — ContractController.approveOnerous
- [x] POST /api/v1/projects/onerous-assessments/:assessmentId/reject — ContractController.rejectOnerous
- [x] POST /api/v1/projects/onerous-assessments/:assessmentId/post — ContractController.postOnerous
- [x] GET /api/v1/projects/:id/contract-position — ContractController.position
- [x] GET /api/v1/projects/:id/sov — ContractorController.schedule
- [x] POST /api/v1/projects/:id/sov — ContractorController.addSovLine
- [x] PATCH /api/v1/projects/sov/:lineId — ContractorController.updateSovLine
- [x] DELETE /api/v1/projects/sov/:lineId — ContractorController.deleteSovLine
- [x] GET /api/v1/projects/claims/:claimId/payment-application — ContractorController.paymentApplication
- [x] GET /api/v1/projects/claims/:claimId/payment-application/pdf — ContractorController.paymentApplicationPdf
- [x] POST /api/v1/projects/subcontracts/:subcontractId/variations — ContractorController.subcontractVariation
- [x] POST /api/v1/projects/subcontract-variations/:variationId/approve — ContractorController.approveSubcontractVariation
- [x] POST /api/v1/projects/subcontract-variations/:variationId/reject — ContractorController.rejectSubcontractVariation
- [x] GET /api/v1/projects/:id/commitments — ContractorController.commitments
- [x] GET /api/v1/projects/plant-rates — ContractorController.plantRates
- [x] POST /api/v1/projects/plant-rates — ContractorController.createPlantRate
- [x] PATCH /api/v1/projects/plant-rates/:rateId — ContractorController.updatePlantRate
- [x] DELETE /api/v1/projects/plant-rates/:rateId — ContractorController.deactivatePlantRate
- [x] GET /api/v1/projects/:id/costs/fleet — ContractorController.fleetCandidates
- [x] POST /api/v1/projects/:id/costs/fleet — ContractorController.chargeFleet
- [x] GET /api/v1/projects/overhead-rules — ContractorController.overheadRules
- [x] POST /api/v1/projects/overhead-rules — ContractorController.createOverheadRule
- [x] PATCH /api/v1/projects/overhead-rules/:ruleId — ContractorController.updateOverheadRule
- [x] DELETE /api/v1/projects/overhead-rules/:ruleId — ContractorController.deleteOverheadRule
- [x] GET /api/v1/projects/:id/overhead-runs — ContractorController.overheadRuns
- [x] GET /api/v1/projects/:id/overhead-runs/preview — ContractorController.previewOverhead
- [x] POST /api/v1/projects/:id/overhead-runs — ContractorController.runOverhead
- [x] POST /api/v1/projects/overhead-runs — ContractorController.runOverheadAll
- [x] POST /api/v1/projects/overhead-runs/:runId/reverse — ContractorController.reverseOverhead
- [x] GET /api/v1/projects/workspace — ProjectWorkspaceController.board
- [x] POST /api/v1/projects/workspace — ProjectWorkspaceController.create
- [x] POST /api/v1/projects/from-sales-order — ProjectWorkspaceController.fromSalesOrder
- [x] GET /api/v1/projects/assignable-users — ProjectWorkspaceController.assignableUsers
- [x] GET /api/v1/projects/:id/workspace — ProjectWorkspaceController.get
- [x] PATCH /api/v1/projects/:id/workspace — ProjectWorkspaceController.settings
- [x] POST /api/v1/projects/:id/favorite — ProjectWorkspaceController.favorite
- [x] GET /api/v1/projects/:id/overview — ProjectWorkspaceController.overview
- [x] PUT /api/v1/projects/:id/members — ProjectWorkspaceController.members
- [x] POST /api/v1/projects/:id/stages — ProjectWorkspaceController.addStage
- [x] POST /api/v1/projects/:id/stages/reorder — ProjectWorkspaceController.reorderStages
- [x] PATCH /api/v1/projects/stages/:stageId — ProjectWorkspaceController.updateStage
- [x] DELETE /api/v1/projects/stages/:stageId — ProjectWorkspaceController.deleteStage
- [x] GET /api/v1/projects/:id/milestones — ProjectWorkspaceController.milestones
- [x] POST /api/v1/projects/:id/milestones — ProjectWorkspaceController.addMilestone
- [x] PATCH /api/v1/projects/milestones/:milestoneId — ProjectWorkspaceController.updateMilestone
- [x] DELETE /api/v1/projects/milestones/:milestoneId — ProjectWorkspaceController.deleteMilestone
- [x] GET /api/v1/projects/:id/updates — ProjectWorkspaceController.updates
- [x] POST /api/v1/projects/:id/updates — ProjectWorkspaceController.postUpdate
- [x] GET /api/v1/projects/:id/messages — ProjectWorkspaceController.messages
- [x] POST /api/v1/projects/:id/messages — ProjectWorkspaceController.postMessage
- [x] POST /api/v1/projects/:id/duplicate — ProjectWorkspaceController.duplicate
- [x] GET /api/v1/project-tags — ProjectWorkspaceController.tags
- [x] POST /api/v1/project-tags — ProjectWorkspaceController.createTag
- [x] PATCH /api/v1/project-tags/:id — ProjectWorkspaceController.updateTag
- [x] DELETE /api/v1/project-tags/:id — ProjectWorkspaceController.deleteTag
- [x] GET /api/v1/project-tasks — ProjectTaskController.list
- [x] POST /api/v1/project-tasks — ProjectTaskController.create
- [x] POST /api/v1/project-tasks/bulk — ProjectTaskController.bulk
- [x] PATCH /api/v1/project-tasks/checklist/:itemId — ProjectTaskController.updateChecklist
- [x] DELETE /api/v1/project-tasks/checklist/:itemId — ProjectTaskController.deleteChecklist
- [x] GET /api/v1/project-tasks/:id — ProjectTaskController.get
- [x] PATCH /api/v1/project-tasks/:id — ProjectTaskController.update
- [x] DELETE /api/v1/project-tasks/:id — ProjectTaskController.delete
- [x] POST /api/v1/project-tasks/:id/move — ProjectTaskController.move
- [x] POST /api/v1/project-tasks/:id/done — ProjectTaskController.done
- [x] POST /api/v1/project-tasks/:id/dependencies — ProjectTaskController.addDependency
- [x] DELETE /api/v1/project-tasks/:id/dependencies/:dependsOnId — ProjectTaskController.removeDependency
- [x] POST /api/v1/project-tasks/:id/checklist — ProjectTaskController.addChecklist
- [x] GET /api/v1/project-tasks/:id/messages — ProjectTaskController.messages
- [x] POST /api/v1/project-tasks/:id/messages — ProjectTaskController.postMessage
- [x] POST /api/v1/project-tasks/:id/follow — ProjectTaskController.follow
- [x] GET /api/v1/project-timesheets — ProjectTimesheetController.list
- [x] POST /api/v1/project-timesheets — ProjectTimesheetController.log
- [x] GET /api/v1/project-timesheets/week — ProjectTimesheetController.week
- [x] PUT /api/v1/project-timesheets/week — ProjectTimesheetController.setCell
- [x] GET /api/v1/project-timesheets/timer — ProjectTimesheetController.timer
- [x] POST /api/v1/project-timesheets/timer/start — ProjectTimesheetController.start
- [x] POST /api/v1/project-timesheets/timer/stop — ProjectTimesheetController.stop
- [x] POST /api/v1/project-timesheets/timer/discard — ProjectTimesheetController.discard
- [x] PATCH /api/v1/project-timesheets/:id — ProjectTimesheetController.update
- [x] DELETE /api/v1/project-timesheets/:id — ProjectTimesheetController.delete
- [x] GET /api/v1/project-reports/dashboard — ProjectTimesheetController.dashboard
- [x] GET /api/v1/project-reports/tasks — ProjectTimesheetController.taskAnalysis
- [x] GET /api/v1/project-reports/timesheets — ProjectTimesheetController.timesheetAnalysis
- [x] GET /api/v1/project-reports/workload — ProjectTimesheetController.workload
- [x] GET /api/v1/project-reports/gantt — ProjectTimesheetController.gantt

## Product lifecycle management (ADR-S063, extension: no Nest counterpart)

Module `plm` since ADR-S086 (was inside `manufacturing`). [Spec](spec/plm.md). 38 routes in `PlmController`; ECO routes of ADR-S006 now run through `PlmChangeService`. Migrations V440, V441 (apply queue, stock / WIP dispositions on apply, org-time-zone effectivity, hourly `PlmEffectivityJob`). Tests: `PlmIT`, `CostingEngineeringIT`. Web: `/manufacturing/plm/*` (overview, products and cockpit, change requests, change board and detail, documents, settings).

- [x] GET /api/v1/manufacturing/plm/overview — PlmController.overview
- [x] GET /api/v1/manufacturing/plm/items — PlmController.items
- [x] POST /api/v1/manufacturing/plm/items — PlmController.register
- [x] POST /api/v1/manufacturing/plm/items/register-active — PlmController.registerActive
- [x] GET /api/v1/manufacturing/plm/items/:id — PlmController.item
- [x] PATCH /api/v1/manufacturing/plm/items/:id — PlmController.updateItem
- [x] POST /api/v1/manufacturing/plm/items/:id/transition — PlmController.transition
- [x] GET /api/v1/manufacturing/plm/stages — PlmController.stages
- [x] POST /api/v1/manufacturing/plm/stages — PlmController.createStage
- [x] PATCH /api/v1/manufacturing/plm/stages/:id — PlmController.updateStage
- [x] DELETE /api/v1/manufacturing/plm/stages/:id — PlmController.deleteStage
- [x] PUT /api/v1/manufacturing/plm/stages/:id/approvers — PlmController.approvers
- [x] GET /api/v1/manufacturing/plm/requests — PlmController.requests
- [x] GET /api/v1/manufacturing/plm/requests/:id — PlmController.request
- [x] POST /api/v1/manufacturing/plm/requests — PlmController.createRequest
- [x] PATCH /api/v1/manufacturing/plm/requests/:id — PlmController.updateRequest
- [x] POST /api/v1/manufacturing/plm/requests/:id/review — PlmController.review
- [x] POST /api/v1/manufacturing/plm/requests/:id/convert — PlmController.convert
- [x] GET /api/v1/manufacturing/plm/changes — PlmController.changes
- [x] POST /api/v1/manufacturing/plm/changes — PlmController.createChange
- [x] GET /api/v1/manufacturing/plm/changes/:id — PlmController.change
- [x] PATCH /api/v1/manufacturing/plm/changes/:id — PlmController.updateChange
- [x] GET /api/v1/manufacturing/plm/changes/:id/impact — PlmController.impact
- [x] POST /api/v1/manufacturing/plm/changes/:id/stage — PlmController.moveStage
- [x] POST /api/v1/manufacturing/plm/changes/:id/decisions — PlmController.decide
- [x] POST /api/v1/manufacturing/plm/changes/:id/comments — PlmController.comment
- [x] POST /api/v1/manufacturing/plm/changes/:id/documents — PlmController.linkDocuments
- [x] PUT /api/v1/manufacturing/plm/changes/:id/routing-operations — PlmController.routingOperations
- [x] POST /api/v1/manufacturing/plm/changes/:id/apply — PlmController.apply
- [x] POST /api/v1/manufacturing/plm/changes/:id/cancel — PlmController.cancel
- [x] GET /api/v1/manufacturing/plm/documents — PlmController.documents
- [x] GET /api/v1/manufacturing/plm/documents/:id — PlmController.document
- [x] POST /api/v1/manufacturing/plm/documents — PlmController.createDocument
- [x] PATCH /api/v1/manufacturing/plm/documents/:id — PlmController.updateDocument
- [x] POST /api/v1/manufacturing/plm/documents/:id/release — PlmController.releaseDocument
- [x] POST /api/v1/manufacturing/plm/documents/:id/revise — PlmController.reviseDocument
- [x] POST /api/v1/manufacturing/plm/documents/:id/obsolete — PlmController.obsoleteDocument
- [x] DELETE /api/v1/manufacturing/plm/documents/:id — PlmController.deleteDocument

## PLM application (ADR-S086, extension: no Nest counterpart)

[Spec](spec/plm.md), [ADR-S086](adr/ADR-S086-plm-application.md). `plm` is its own module and an add-on application of
manufacturing (Modules screen switch, feature `plm`, `ENABLE_PLM`). ECO types with their own pipelines, tags, kanban
state, comment-only reviewers; revisions with snapshots, compare and as-built; BOM conflict detection and rebase;
superseded-BOM banner and update on production orders; product master-data ECOs; cost policy (propose / activate a
standard with stock revaluation) and financial view; lifecycle policy gating purchase, production, sale, the till
and replenishment, with authorized time-boxed exceptions (`plm:exception`); valuation figures masked without
`inventory_valuation:read`; first-article inspection through quality lots, optional or mandatory (organization or ECO
type); reports; settings; opt-in demo seed `SEED_PLM_DEMO`. Owner decisions of 2026-11-24 in ADR-S086 §12; the PR #39
integrity fixes are kept (§13). Migrations V670–V674. Tests: `PlmModuleIT`, `PlmModuleAccessTest`, `PlmTypesIT`,
`PlmVersionsIT`, `BomRebaseTest`, `PlmErpIntegrationIT`, `PlmPolicyIT`, `PlmExceptionsIT`, `PlmReportsIT`,
`PlmIntegrityIT`, `PlmDemoSeedIT`, plus `PlmIT`. Web: PLM sidebar section, `/manufacturing/plm/reports`, settings
sections, change detail panels, product Revisions and Rules & exceptions tabs, production order banner. 26 routes in
`PlmAppController`:

- [x] GET /api/v1/manufacturing/plm/change-types — PlmAppController.changeTypes
- [x] POST /api/v1/manufacturing/plm/change-types — PlmAppController.createChangeType
- [x] PATCH /api/v1/manufacturing/plm/change-types/:id — PlmAppController.updateChangeType
- [x] DELETE /api/v1/manufacturing/plm/change-types/:id — PlmAppController.deleteChangeType
- [x] GET /api/v1/manufacturing/plm/tags — PlmAppController.tags
- [x] POST /api/v1/manufacturing/plm/tags — PlmAppController.createTag
- [x] PATCH /api/v1/manufacturing/plm/tags/:id — PlmAppController.updateTag
- [x] DELETE /api/v1/manufacturing/plm/tags/:id — PlmAppController.deleteTag
- [x] POST /api/v1/manufacturing/plm/changes/:id/kanban-state — PlmAppController.kanbanState
- [x] POST /api/v1/manufacturing/plm/changes/:id/first-article — PlmAppController.firstArticle
- [x] GET /api/v1/manufacturing/plm/changes/:id/financial — PlmAppController.financial
- [x] POST /api/v1/manufacturing/plm/changes/:id/rebase — PlmAppController.rebase
- [x] GET /api/v1/manufacturing/plm/items/:id/revisions — PlmAppController.revisions
- [x] GET /api/v1/manufacturing/plm/revisions/compare — PlmAppController.compareRevisions
- [x] GET /api/v1/manufacturing/plm/revisions/:id — PlmAppController.revision
- [x] GET /api/v1/manufacturing/plm/items/:id/as-built — PlmAppController.asBuilt
- [x] GET /api/v1/manufacturing/plm/reports/changes — PlmAppController.changeReport
- [x] GET /api/v1/manufacturing/plm/reports/obsolete-stock — PlmAppController.obsoleteStock
- [x] GET /api/v1/manufacturing/plm/reports/stock-by-revision — PlmAppController.stockByRevision
- [x] GET /api/v1/manufacturing/plm/settings — PlmAppController.settings
- [x] PUT /api/v1/manufacturing/plm/settings — PlmAppController.saveSettings
- [x] GET /api/v1/manufacturing/plm/lifecycle-exceptions — PlmAppController.lifecycleExceptions
- [x] POST /api/v1/manufacturing/plm/lifecycle-exceptions — PlmAppController.grantLifecycleException
- [x] POST /api/v1/manufacturing/plm/lifecycle-exceptions/:id/revoke — PlmAppController.revokeLifecycleException
- [x] GET /api/v1/manufacturing/plm/orders/:orderId/bom-status — PlmAppController.orderBomStatus
- [x] POST /api/v1/manufacturing/plm/orders/:orderId/update-bom — PlmAppController.updateOrderBom

## Notification routing (ADR-S065, extension: no Nest counterpart)

Module `notificationrouting`. Spec: [docs/spec/notification-routing.md](spec/notification-routing.md). This feature
tells the people responsible for a record when one of 57 catalogued events happens, across sales, purchasing,
inventory, projects, helpdesk, HR, fleet, maintenance, production and quality. Organizations can add roles, users and
channels per event. The actor is never told.

- [x] GET /api/v1/notification-routing/events — NotificationRoutingController.events
- [x] PUT /api/v1/notification-routing/events/:event — NotificationRoutingController.save
- [x] DELETE /api/v1/notification-routing/events/:event — NotificationRoutingController.reset
- [x] GET /api/v1/notification-routing/activity — NotificationRoutingController.activity
- [x] `EventOutbox."actorId"` + `OutboxHandlers.subscribeDelivery` (row id and actor for subscribers)
- [x] New events: `hr.leave.requested`, `hr.leave.decided`, `manufacturing.order.completed`,
  `manufacturing.order.cancelled`, `task.assigned`, `crm.deal.assigned`, `quality.capa.created`
- [x] `NotificationRoutingIT` (catalog queries against the schema, routing, settings, tenancy, authorization)
- [x] Web: Settings → Customization → Notification Routing

## Sell by size and variant details (ADR-S066, extension: no Nest counterpart)

- [x] V446: `Product.sizingMode/sizingUnit/defaultLength/defaultWidth/defaultHeight`; `ProductVariant.length/width/height/description`; `pieces/length/width/height` on quotation, sales-order, cash-sale and invoice (`DocumentLine`) lines
- [x] `GET/PUT /products/{id}/sizing`; variant PATCH / list / picker carry size + description (`ProductSizingService`)
- [x] Quantity computed from the size on quotation, sales order, cash sale and invoice lines; size carried quotation → order → invoice and cash sale → invoice; printed on quotation PDF and cash-sale Excel
- [x] Web: "Sold by size" card + variant "Size & description" on the product's Attributes & Variants tab; size inputs and variant prefill (price, size, description) on cash sale, quotation, sales order and invoice lines; invoice create gains the variant picker
- [x] Fix: quotation approval authorizes variant lines at the variant price
- [x] Tests: `ProductSizingServiceTest`, `ProductSizingIT`, `CashSaleIT#soldBySize`

## Tax groups, withholding and reverse charge (ADR-S071)

- [x] ADR-S071 tax groups, multi-tax lines, withholding (bills, receipts, certificates: GET/PATCH /api/v1/withholding-certificates, GET /api/v1/withholding-certificates/report) and reverse-charge VAT — WithholdingCertificateController, TaxController
- [x] ADR-S073 GL automation (extension): 28 routes — recurring entries, deferral schedules, bank matching rules + grouped/partial matches, asset impairment (V501–V503); tests `GlAutomationIT`, `GlSchedulesTest`.

## Bonds, subcontractor compliance and CIP capitalisation (ADR-S074, extension: no Nest counterpart)

[Spec](spec/projects.md). 26 routes: `ProjectBondController` (10), `SubcontractComplianceController` (11), `CapitalProjectController` (5); compliance gates on subcontract valuations and supplier payments; `ProjectBondJob`; expiry alerts. Migrations V504–V506. Tests: `ConstructionControlsIT`, `ProjectAuthorizationIT` (142 routes).

## Inventory and procurement readiness blockers (2026-11-17, owner-approved deviations)

[Audit](audits/2026-11-17-inventory-procurement-readiness.md); deviations in [procurement](spec/procurement.md#deviations),
[inventory](spec/inventory.md#deviations), [core](spec/core.md#deviations) and
[ADR-S026](adr/ADR-S026-warehouse-management.md).

- [x] B1 goods receipts of a PO take the PO's supplier (V535 backfills posted receipts)
- [x] B2 PO pay is capped by stocked receipts, net of claims, and by the supplier's AP ledger
- [x] B3 manual pick orders cannot reference a stock document; the web form asks for the pick's purpose
- [x] B4 batch / expiry / serial tracking is locked while stock is on hand
- [x] B5 PO and RFQ quotation exchange rates: stated, else the table, else refused; PO currency defaults to functional
- [x] B6 (web) debit-note lines default to the purchase price for supplier notes
- [x] UB1 `GET /api/v1/inventory/staff-options` (`inventory:read`) feeds the stock forms' staff pickers
- [x] UB2 (web) the shared `Select` accepts an empty item value (Radix 2.x)
- [x] Tests: `ReadinessBlockersIT` (10), `WarehouseIT#manualPickWithDocumentReferenceRefused`; `PoBillApplicationIT` voids
  with a reason
- [x] P1 / P2 gaps listed in the audit ([handoff](audits/readiness-gaps/HANDOFF.md),
  [integration notes](audits/readiness-gaps/integration-2026-11-18.md)).
  - [x] Web screens (stream gW; [notes](audits/readiness-gaps/gW-web.md)).
  - [x] Six backend streams gA–gF, merged 2026-11-18 (`d7442438`, CI green).

## Purchase readiness fixes (2026-11-27, owner-approved)

[Audit](audits/2026-11-27-purchase-readiness.md). The behaviour changes are in
[procurement.md](spec/procurement.md). Migrations: V690, V692 and V696.

- [x] B1 supplier overpayment cap counts unallocated payments; payments to one supplier are serialised
- [x] B2 AP aging is in base currency, nets unapplied payments and counts stocked receipts only (ties to the AP ledger)
- [x] B3 two bill lines for the same product cannot consume one receipt quantity twice (V692 CHECK)
- [x] B4 legacy landed-cost create/post retired; the receipt screen uses landed cost vouchers
- [x] H1 `billWithoutReceipt` defaults to `block`; in auto-receive mode a later receipt absorbs bill-received stock
- [x] H2 duplicate-bill check: `block_reference` by default, references normalised, concurrent posts serialised
- [x] H3 / H4 return-to-vendor caps per bill; claims and returns deduct each other
- [x] H5 / H6 / H7 PO pay runs the supplier-payment controls; one approval = one payment; supplier status and
  verified bank accounts are checked (`procurement.supplierBankVerification`)
- [x] H8 bill approval override goes through the workflow; the last editor cannot approve
- [x] H9 receipt reversal needs the goods on hand; QC, quarantine and inspection are unwound
- [x] H10 PR line quantity/price and PO line tax-rate validation (V696 CHECKs)
- [x] Tests: `PurchaseReadinessPayIT`, `PurchaseReadinessBillsIT`, `PurchaseReadinessReturnsIT`,
  `PurchaseReadinessReceiptsIT` (full build not run)
- [ ] Read-only data checks in the audit, run on each database before deploy

## AI Operations (ADR-S102, extends ADR-S077; no Nest counterpart)

[ADR-S102](adr/ADR-S102-ai-operations-hybrid-intelligence.md). Phases AI-0 … AI-6; AI-0 approved 2026-12-01.

- [x] AI-0 PR-01 dashboard `freshness` (sources, agents, last run, replay detection) and an honest overview (state pill,
  freshness strip, no decorative AI ticks or detection brackets); agent-health alert links to `/ai-operations`.
  Tests: `LpFreshnessIT`, `freshness.test.ts`.
- [x] AI-0 PR-02 pilot engine fixes: service_vision reads the day before's sales and cancellations (V-K3); V-F1 skips
  station-linked counters; V-B1 counts only sales that drew a bar product when the bar's products are known; an
  insights day without events of its own is computed, not failed. Zones judging only after `createdAt` is kept (by
  design). Tests: `LpRestaurantEnginesTest`, `LpBarPourEngineTest`, `LpInsightsIT`.
- [x] AI-0 PR-03 Android line removals and drawer kick: sync op `sale.line_removed` → append-only
  `PosCartLineRemoval` (V810, RLS, unique per op + line) → `pos.cart.line_removed` → LP type `sale.line_removed`
  (source `cart_removals`; opens no case alone). Android queues it from remove / reduce / clear of unfired lines and
  pulses the drawer after a no-sale and with a cash receipt. Tests: `PosCartLineRemovalIT`, `SyncOpCatalogTest`,
  `PosCashDrawerIT`, Android `CartRemovalTest`.
- [x] AI-0 pilot runbook: `docs/runbooks/lp-pilot-single-site.md`.
- [x] AI-1 POS depth: projection of discounts, bill prints and reprints, split bills, transfers, PIN sign-ins, tips,
  payment methods and service charge (15 sources); engine `cashier_context` C12–C19; investigation priority
  (`LpRiskAssessment`, V811, nightly job, `/risk`, `/risk/compute`); rule performance (`/rules/performance`); web tab
  "Investigation priority" and "Rule performance". Tests: `LpCashierContextEngineTest`, `LpPosDepthIT`, `LpReconIT`,
  `risk.test.ts`.
- [x] AI-2 case workflow: `lp:assign` / `lp:close` (V812 grants), acknowledgement + SLA by severity + 5-minute job,
  confirmed loss / recovered, list filters, notifications on open (critical) / assign / escalate / SLA breach, LP SSE
  (`/loss-prevention/stream-ticket`, `/loss-prevention/stream`), web SLA badge + deep link + acknowledge / assign to me
  / loss, Android "Loss cases" inbox. Tests: `LpCaseWorkflowIT`, `LpReconIT` (matrix 26 + 5), `case-sla.test.ts`,
  `LpInboxParsersTest`.
- [x] AI-3 vision readiness (simulated devices only): model registry `LpVisionModel` (V813, evaluate / approve by a
  second person at precision ≥ 0.90 / retire, enforced on agent assignment and config), model version on vision
  events, LPE2 chunked evidence encryption + HTTP Range (206/416), edge allow-list, ONVIF discovery, NVR adapters,
  encrypted NVR credentials + CLI, local alert page. Tests: `LpEvidenceCipherTest`, `LpEvidenceStillsIT`,
  `LpVisionModelIT`, `LpVisionIT`, `LpVisionOpsIT`, edge pytest (214).
- [x] AI-4 correlation (shadow mode): `correlationId` / `causationId` on the envelope, `LpCorrelation` /
  `LpCorrelationItem` (V814), correlator over the cashier-vision input, run / list / compare / compliance routes,
  nightly job, POS-to-Service compliance with coverage (withheld below 0.80), web card. Engines unchanged. Tests:
  `LpVisionEngineTest.correlationShadow`, `LpCorrelationIT`, `LpReconIT`, `LpLedgerIT`, `LpEventValidatorTest`.
- [x] AI-4 replay regression (2026-12-03): `POST /loss-prevention/correlation/replay` (`lp:configure`), `GET
  /correlation/replay` and `/correlation/replay/{id}` (`lp:view`), `LpReplayRun` (V816, RLS, append-only), web card
  "Replay regression". Read-only evidence for the switch-over; engines still do not read correlations. Tests:
  `LpCorrelationReplayTest`, `LpCorrelationReplayIT`.
- [x] AI-5 operations: `/loss-prevention/operations/{service-times,abandonment,staffing,branches,briefing}` (read only,
  no migration), web tab "Operations". Tests: `LpOperationsIT`, `LpReconIT`, web `risk.test.ts`. Owner review 2026-12-01:
  abandonment matches one sale to one wait, counts duplicates once and leaves inferred / camera-gap waits out with a
  coverage figure — `LpAbandonmentIT` (served, abandoned, duplicate, out-of-order, incomplete), `LpOperationsMatchingTest`.
- [x] AI-6 read-only assistant (off by default): `LpAssistantSetting` / `LpAssistantLog` (V815), Claude and
  OpenAI-compatible adapters, case narrative + daily summary with citation and no-guilt checks, pseudonymised
  context, settings / log routes, web settings + draft buttons. Tests: `LpAssistantProvidersTest`, `LpAssistantIT`,
  `LpReconIT`, `ModularityTests`, `ArchitectureTests`. Owner review 2026-12-01: no fallback after a refusal, transient
  retries only, claims checked against the records cited (`LpClaimCheck`), key bound to its organization, rotation,
  daily limit, errors answered and logged — `LpClaimCheckTest`, `LpAssistantIT.{retries,keys,dailyLimit}`.

## Loss prevention (ADR-S077, extension: no Nest counterpart)

[Spec](spec/loss-prevention.md) · [LP0 brief](phases/LP0-exception-intelligence.md). Behind `ENABLE_LOSS_PREVENTION`.

27 routes: `LossPreventionEventController` (3), `LossPreventionRuleController` (6), `LossPreventionRunController` (6),
`LossPreventionCaseController` (8), `LossPreventionReportController` (4). Migrations V560–V562 (renumbered from V520–V522 at merge). Permissions `lp:*`,
licence feature `lossPrevention`, event `lp.case.opened`. Web: `/loss-prevention`.
Tests: `LpEventValidatorTest`, `LpEnginesTest`, `LpLedgerIT`, `LpReconIT`.

- [x] WP1 event ledger and ingest
- [x] WP2 projection from POS, kitchen, cash sessions and beverage counts (`LpProjectionService`)
- [x] WP3 reconciliation runs, late events, replay, comparison, verification (`LpReconService`)
- [x] WP4 cashier rules C01–C10 (`LpCashierEngine`)
- [x] WP5 bar rules B01–B03 (`LpBarEngine`); B03 off by default
- [x] WP6 cases (`LpCaseService`)
- [x] WP7 reports and web screens
- [x] WP8 integration contract schemas (`docs/spec/loss-prevention/`)

Not verified against live POS traffic: the projection has only run against the demo seed. See the spec, "Assumptions
to check on real data".

### LP1 camera platform and LP2 cashier vision (coded 2026-11-17, owner build pending)

[LP1 brief](phases/LP1-camera-platform.md) · [LP2 brief](phases/LP2-cashier-vision.md). Licence feature `lpVision`.

38 more routes: `LossPreventionAgentController` (7), `LossPreventionAgentApiController` (10, the edge agent's own),
`LossPreventionCameraController` (15), `LossPreventionEvidenceController` (6). Migrations V572–V573 (renumbered from V523–V524 at merge). Permission
`lp:evidence`, event `lp.agent.health_changed`, alert type `lp_agent_health`. Edge agent: `edge/` (Python).
Tests: `LpVisionIT`, `LpVisionOpsIT`, `LpVisionEngineTest`, `LpEvidenceCipherTest`, vision cases in
`LpEventValidatorTest`; `LpReconIT` updated. All loss-prevention classes pass on `fastTest`; the full build (with its
coverage gate) has not been run. `edge/tests`: 99 pass with a stand-in for pytest; the OpenCV tests and the edge
`docker build` first run in CI (new `edge` job).

- [x] LP1 agents, enrolment, heartbeats, health, commands (`LpAgentService`, `LpAgentCommandService`)
- [x] LP1 cameras and zones (`LpCameraService`), stills and live view (`LpLiveService`)
- [x] LP1 evidence: registration, chunked upload, encryption, integrity, access trail, retention (`LpEvidenceService`)
- [x] LP1 vision observations in the ledger; clips linked to new cases (`LpVisionCaseSubscriber`)
- [x] LP1 web: Cameras and Evidence tabs
- [x] LP1 edge agent (`edge/lp_edge`)
- [x] LP2 engine `cashier_vision`, rules V-C1–V-C3 (`LpCashierVisionEngine`); C11 and `cash_drawer.opened`
- [x] LP2 projection: `tillId` on POS events, cash movements as `cash.movement`
- [x] LP2b POS drawer openings (owner decision 2026-11-19): `POST /pos/cash-drawer/openings`, table
  `CashDrawerOpening` (V578), event `pos.cash_drawer.opened`, sync op `cash_drawer.open`, projection source
  `drawer_openings` → `cash_drawer.opened`; web and Android "No sale". `PosCashDrawerIT`, `LpReconIT`, `SyncIT` pass on
  `fastTest`; Android not compiled here (no SDK)

Detection accuracy not measured: no pilot footage, no detector model shipped.

### LP3 bar intelligence and LP4 restaurant and cafe (coded 2026-11-18, owner build pending)

[LP3 brief](phases/LP3-bar-intelligence.md) · [LP4 brief](phases/LP4-restaurant-cafe.md). No new licence key: pour
meters need the module only; the camera rules need `lpVision` zones.

5 more routes: `LossPreventionMeasurementController` (pour meters). Migration V575 (`LpMeasurementDevice`, engines
`bar_pour`, `kitchen_flow`, `service_vision`). Event types `pour.measured`, `measurement.gap`. Tests:
`LpBarPourEngineTest`, `LpRestaurantEnginesTest`, `LpBarRestaurantIT`, new cases in `LpEventValidatorTest`;
`LpReconIT` updated (rule count). All loss-prevention classes pass on `fastTest`; the full build has not been run.
`edge/tests`: 150 pass with the pytest stand-in.

- [x] LP3 pour meters: routes, agent configuration `measurementDevices`, ingest checks (`LpMeasurementService`)
- [x] LP3 engine `bar_pour`, rules B04, B05, V-B1, V-B2 (`LpBarPourEngine`)
- [x] LP3 projection: `ingredients` on `sale.completed` lines
- [x] LP3 edge meter adapters `jsonl_dir`, `csv_dir`, `http_poll` (`edge/lp_edge/measurements`)
- [x] LP4 engine `kitchen_flow`, rules K01, K02 (`LpKitchenFlowEngine`); `LpEngine.lookaheadDays()`
- [x] LP4 engine `service_vision`, rules V-K1, V-F1 (`LpServiceVisionEngine`)
- [x] LP4b rules V-K2, V-K3, V-F2 in `service_vision`; `cafe_counter` may link to a `station` (2026-11-18)
- [x] LP1b follow-ups (2026-11-19, V577): ledger retention job (`retentionMonths`; ingest and replay refuse older days), `DELETE /cameras/{id}` (soft, alias freed), `GET /agents/{id}/commands[/{commandId}]`, shared live view store (`LP_LIVE_STORE=database`), zone `createdAt` → edge `config_pending` gap, enrolment checks the module switch. Tests: `LpVisionFollowUpIT`, `LpRetentionAndLiveStoreIT`, edge `test_camera.py`; LP suites now use days within the 24-month retention
- [x] LP4 projection: `itemCount`, `orderType` on kitchen events
- [x] Web: Pour meters tab, engine and rule labels
- [ ] Translations of the new phrases (English fallback now); web tests; owner's full build and coverage gate

Nothing measured on a real bar, kitchen pass or counter; every threshold is a design value.

### LP6a operations insights without cameras (coded 2026-11-18, owner build pending)

[LP6a brief](phases/LP6a-camera-free-metrics.md). Licence feature `lpInsights`. 7 routes in
`LossPreventionInsightsController`; migration V574; job `LpInsightsJob`. Tests: `LpInsightsIT`, `LpInsightsKeysTest`
green on `fastTest`; the full build has not been run.

- [x] Dirty days at ingest, per-day computation, late-event recompute (`LpInsightsService`, `LpInsightsJob`)
- [x] The eight camera-free metrics: summary, hourly, kitchen, staff (role / person), tables, pour (`LpInsightsReportService`)
- [x] `POST /insights/recompute`
- [x] Projection: `tableId` on `sale.completed`
- [x] Web: Insights tab
- [x] Review checks 2026-11-18: `coverage` in the summary (table turnover marked partial, not historical), Insights
      phrases translated (ti, lg, sw; native-speaker check pending)
- [ ] Web tests; owner's full build and the 80 % coverage gate; deviations 4-6 approval

### LP5 retail checkout, LP6b camera insights, LP7 activity research (coded 2026-11-18, owner build pending)

[LP5 brief](phases/LP5-retail-checkout.md) · [LP6b brief](phases/LP6b-camera-metrics.md) ·
[LP7 brief](phases/LP7-activity-research.md). No new licence key: LP5 and LP7 run under `lpVision`, LP6b under
`lpInsights`.

6 more routes: `LossPreventionInsightsController` gains footfall, queues and occupancy (10 routes now), and
`LossPreventionResearchController` has 3. Migration V576: engine `retail_vision`, zone types `scan_area` and `queue`,
the `table` link, and `LpActivityReview`. Event types `stock.movement` and `vision.activity`; projection source
`stock_movements`.

Tests:
- New: `LpRetailVisionEngineTest`, `LpRetailResearchIT`, and new cases in `LpEventValidatorTest` and
  `LpInsightsKeysTest`.
- Updated: `LpReconIT` (rule and source counts) and `LpInsightsIT` (route count).
- `fastTest --tests 'com.inventoryerp.lossprevention.*'` (2026-11-18): 125 tests, all pass. They ran on a dedicated
  Postgres (`IT_EXTERNAL_DB`) because the shared reuse container carries other worktrees' migrations. The first run
  found two faults, both fixed: `stock.movement` refused the projection's own quantity (a decimal string), and two
  `LpReconIT` counts were stale.
- `ModularityTests`, `ArchitectureTests`: not run. The first try was killed by the out-of-memory killer (the host is
  shared with the live app and other sessions), and a retry waited 15 minutes for free memory without starting. The
  new routes were checked by hand against each `ArchitectureTests` rule: access declared, no repository, not
  transactional, no entity returned.
- Web: `tsc`, `eslint` and `i18n:check` pass. The new phrases fall back to English.
- `edge/tests`: 174 pass with the pytest stand-in; the OpenCV test is skipped (no numpy).

- [x] LP5 engine `retail_vision`, rules V-R1 and V-R2 (shipped off) and V-S1 (`LpRetailVisionEngine`)
- [x] LP5 `scan_area` zones, `stock.movement`, the `stock_movements` projection
- [x] LP5 edge profile `scan_area`; harness scoring per transaction batch
- [x] LP6b ten camera metrics, 3 routes, summary `metrics.camera` and `coverage.camera`
- [x] LP6b `queue` zones, `dining` linked to a `table`, `tableId` on kitchen tickets; edge profile `queue`
- [x] LP6a fix: an empty day writes no summary rows (`HAVING count(*) > 0`)
- [x] LP7 `vision.activity`, reviews and precision (`LpResearchService`), edge `lp_edge/activities`, harness activity
      scoring
- [x] Web: scanner and queue zones, the table link, the research switch, the camera section in Insights, the Research
      tab
- [ ] Translations of the new phrases; web tests; owner's full build and coverage gate; approval of each brief's open
      items

Nothing measured at a real checkout, door, queue or table.

### Detector evaluation harness (coded 2026-11-18, nothing measured)

[Brief](phases/LP-detector-evaluation.md) · [user guide](../edge/evaluation/README.md). `lp-edge-eval` in
`edge/lp_edge/evaluation/`, licence register `edge/evaluation/licence-register.yaml`. `edge/tests/test_evaluation.py`
(29) passes with the pytest stand-in. No footage, no model, no licence checked yet.

- [x] Dataset format, validation, coverage check
- [x] Pipeline run through the agent's tracker and zone profiles; models or predictions files
- [x] Accuracy against the proposed thresholds, speed, memory, licence eligibility; JSON and Markdown report
- [x] Review requirements 2026-11-18: reproducibility (hashes, tracker and profile versions, fingerprint), accuracy by
      level with V-C1 transaction correlation, sustained multi-camera hardware run, weights cleared per file with a
      five-question legal assessment, COCO images and annotations as separate entries
- [ ] Real pytest/OpenCV/ONNX Runtime run in CI
- [ ] Labelled pilot footage, a run on the edge hardware, a legal check of the register

## Embedded Superset dashboards (ADR-S078, extension: no Nest counterpart)

[Integration notes](integrations.md#embedded-dashboards-apache-superset). Off unless `SUPERSET_URL` is set; compose
profile `bi`.

2 routes: `BiDashboardController` (`GET /bi/dashboards`, `GET /bi/dashboards/{module}/guest-token`). Migrations V570
(`bi` schema, `superset_reader`) and V571 (POS, HR, Manufacturing views). Permissions reused: `analytics:view` + the
module's (`analytics:<module>`, `pos:reports`, `hr:report`, `production_order:read`). Web: Explore view on
`/analytics/<module>`; `/analytics/bi/<module>` for modules without a built-in dashboard. Tests: `SupersetEmbedServiceTest`, `BiDashboardIT`, plus `provision.mjs --check-isolation`
against a live Superset.

- [x] B0 Sales, Procurement, Inventory, Finance dashboards
- [x] B1 POS, HR, Manufacturing
- [ ] B2 remaining modules
- [ ] B3 AI "ask your data" (own ADR)

Not verified yet: the dashboards rendered in a browser through the ERP web app.

## Inventory hardening R2 — branch security and master data (owner-approved 2026-11-23, gate G3)

- [x] R2 branch scope on reversals, transfer source/destination actions, reservations and replenishment transfer
  sources; location delete/deactivate/retype/branch-move guards; transit location protected; system locations via
  `VirtualLocationService` ([spec deviations 31–32](spec/inventory.md#deviations)) — `InventoryBranchScopeIT`

## Guide: in-app guided tours (ADR-S079, extension: no Nest counterpart)

[Spec](spec/guide.md). 3 routes: `GuideController` (`GET /guide/progress`, `PUT|DELETE /guide/progress/{tourKey}`).
Any signed-in user may call them, for their own rows only (listed in `ArchitectureTests.SIGNED_IN_CONTROLLERS`).
Migration V580. Web: Learn button in the header, overlay in `AppShell`. Tests: `GuideProgressIT`,
`web/src/features/guide/*.test.ts`.

- [x] G1 engine, Learn panel, progress API, `sales.overview`, `sales.create-quotation`
- [x] G2 remaining Sales tours (quote → order, deliver, invoice, cash sale, order-to-cash)
- [x] G3 branch cash sale (showroom → head office → report), delivery note in the order tours, reports tour, written-tutorial view
- [ ] G4 AI chat behind `AssistantResolver` (own ADR)

Not verified yet: the tours driven by hand in a browser.

## Inventory hardening R0 (2026-11-22 review, Spring-only)

- [x] R0 `GET /api/v1/inventory/reports/integrity` (`inventory_valuation:read`), daily `InventoryIntegrityMonitor`
  (`integrity_*` exceptions; value kinds hold the period close), read-only data checks
  `docs/audits/2026-11-22-inventory-data-checks.sql` — `InventoryIntegrityIT`, `PeriodCloseChecklistIT`;
  [review](audits/2026-11-22-inventory-review.md)
- [x] IPR Phase 0 (2026-11-27): 12 report-only integrity checks (`reportOnlyChecks`, never block a close),
  `GET /api/v1/inventory/reports/feature-usage` (`inventory_valuation:read`) + daily `integrity_feature_risk`,
  [feature-risk map](spec/inventory-feature-risk-map.md), read-only `docs/audits/2026-11-27-inventory-data-checks.sql`,
  ledger append-only source scan — `InventoryIntegrityP0IT`, `InventoryLedgerImmutabilityTest`
- [x] IPR Phase 4 R5 (2026-11-27, ADR-S090, V715): opening-stock import — `POST /api/v1/inventory/opening-stock/preview`
  (`inventory_valuation:manage`), `POST …/import` and `POST …/runs/{id}/batches/{batchId}/retry`
  (`inventory_valuation:post`, Idempotency-Key), `GET …/runs`, `…/runs/{id}`, `…/runs/{id}/batches/{batchId}`,
  `…/runs/{id}/reconciliation` (`inventory_valuation:read`); web `/inventory/opening-stock` — `OpeningStockImportIT`,
  [evidence](audits/ipr-evidence/4-opening-stock.md)
- [x] IIP J6 E1 (2026-11-30, not in Nest): `GET /api/v1/inventory/items/{productId}/serials`,
  `GET /api/v1/inventory/serials/lookup` (`inventory:read`); web Lots & Serials tab + `/inventory/serial-lookup` —
  `SerialTraceIT`, [evidence](audits/iip-evidence/J6.md)
- [x] IIP J6 E3 (2026-11-30, not in Nest, V753): `POST /api/v1/products/import/preview`, `…/read-xlsx`, `…/apply`
  (`product:create`; updates also `product:update`; Idempotency-Key required), `GET /api/v1/products/import/runs`
  (`product:read`); web `/products/import` — `ProductImportIT`, [evidence](audits/iip-evidence/J6.md)
- [x] IIP J6 E7 (2026-11-30, deviation, V754): optional `serialNumbers` on `POST /api/v1/procurement/purchase-orders/{id}/receive`
  and goods-receipt lines, passed to the stock engine at post; web serial box on the goods-receipt screen —
  `GrnSerialCaptureIT`, [evidence](audits/iip-evidence/J6.md)

## Inventory hardening R1 (corruption blockers, gate G1; owner-approved 2026-11-23)

- [x] Returns restore lot / expiry / serial / location / cost via `returnFromSource`; `InventoryLedger.reversesLedgerId` (V611); rental fee lines never move stock; credit note refuses without issue rows; offline refund drains or holds; offline receipt exactly once (`InventoryReturnsIdentityIT`, `SyncInventoryRecoveryIT`)

## Inventory hardening R5b (engine hardening, gates G3 / G4; owner-approved 2026-11-23)

- [x] Post-merge fix: negative-stock cost corrections write a value-only `cost_adjustment` ledger row (spec deviation
  54, `NegativeStockPolicyIT` (e)); DEMO `SRV-001` repaired once by the owner-approved backfill script in
  `docs/audits/`.

- [x] Engine lock order (count submit, reservations, landed cost, reversals), approval gates before locks, transfer and
  production reversals pin their own lots / serials, count lots by id, serial insert race → 400, serial / STANDARD
  transfer values, AVCO residue sweep at zero, rental variant + serial, ledger detail audit fields, cost fields behind
  `inventory_valuation:read` ([spec deviations 44–53](spec/inventory.md#deviations), recovery runbook
  [OPERATIONS 8a](OPERATIONS.md)) — `InventoryEngineHardeningIT`; no migration

## Inventory hardening R3 (financial integrity, gate G2; owner-approved 2026-11-23)

- [x] STANDARD without a standard receives at `costPrice` with PPV; STANDARD returns at the standard with PPV (COGS at original cost); serial + STANDARD refused; product key on stock journal lines and the `valuation_vs_gl_by_product` integrity check from the V613 cutover (`StandardCostingIntegrityIT`, `InventoryIntegrityIT`); supplier claims, debit notes, lineage-exception voucher releases and branch transfers stamp their stock lines too
- Tests run 2026-11-23 on a private owner-split Postgres (`fastTest`): StandardCostingIntegrityIT, InventoryIntegrityIT,
  InventoryCostPolicyIT, ValuationGapsIT, InventoryValuationReportIT, InventoryAuditConservationIT,
  InventoryReturnsIdentityIT, PeriodCloseChecklistIT, ProcurementIntegrityIT, ValuationIntegrityIT,
  StandardProcessCostingIT, all 11 LandedCost*IT, ProductUnitsIT, AnalyticDimensionIT, QualityLotsIT, CashSaleIT,
  InventoryUnitTest green; InventoryHardeningIT 6/7 (`ledgerGuardBypass` needs the Testcontainers owner URL, unchanged
  by R3); ModularityTests + ArchitectureTests green. Full `./gradlew build` not run.

- [x] R5a operational hardening (owner-approved deviations 33–43 + negative-stock policy in
  [inventory](spec/inventory.md#deviations), repair deviation 6, V615): report day bounds, batched includes,
  tolerance 400, stock-health age, past closing value from the ledger, cost fields behind `inventory_valuation:read`,
  request limits, bounded document lists, keys on approve / dispatch / ship, warehouse move holds / disabled-settings
  finishing / reconcile stale moves / read-only ABC, repair part variant + engine cost + `POST /repair/parts/:id/return`
  — `InventoryReportsHardeningIT`, `WarehouseHardeningIT`, `NegativeStockPolicyIT`, `RepairIT`

## Inventory hardening R4 (workflow integrity, gate G1; owner-approved 2026-11-23)

- [x] Order-level timings deprecated (stored values keep working, with a warning); one POS job per sale (`sale:<orderId>`); order cancel abandons / waits / returns at original cost and lot; voided fired line issued once; pick orders net source reversals and block reversing a live source (`OrderCancelStockIT`, `WarehouseIT.pickOrderAndDocumentReversal`, `SyncInventoryReplayIT` 7)

## Performance and goals (ADR-S104, extension: no Nest counterpart)

[Spec](spec/performance.md). The specification and the ADR are the contract for five pull requests, each with an
acceptance gate. Migrations: V865, V866 and V868 (V867 is not used).
- [x] Contract approved by the owner (2026-12-19); three client questions are open (spec 19.5)
- [x] Existing reports count days in company time (spec SRC-3): ADR-S105, own pull request
- [x] PR 1 foundation (V865): organisation teams, attendance check list, line managers as approvers, strict document
  types, delegation of approvals; corrected sales target reports and salespeople. Tests: `HrTeamsIT`,
  `HrAttendanceFiguresTest`, `HrAttendanceCheckIT`, `StrictApprovalsIT`, `SalesCommissionTargetIT`
- [x] GET /api/v1/hr/teams, GET/PUT/DELETE /api/v1/hr/teams/:id, POST /api/v1/hr/teams — HrTeamController
- [x] POST /api/v1/hr/teams/:id/members, PUT/DELETE /api/v1/hr/teams/:id/members/:memberId — HrTeamController
- [x] GET /api/v1/hr/attendance/performance-summary[/:employeeId], GET/PUT /api/v1/hr/attendance/performance-rules —
  HrTeamController
- [x] GET/POST /api/v1/approvals/delegations, GET /api/v1/approvals/delegations/options,
  POST /api/v1/approvals/delegations/:id/end — ApprovalsController
- [x] PR 2 engine (V866): module `performance` (add-on of HR), KPI library, scorecards with approval and target changes,
  typed-in figures, nightly and on-demand calculation, 13 automatic KPIs for sales and finance (`KpiSource` in `sales`,
  `accounting`, `expenses`, `reporting`). Tests: `PerfScorecardIT`, `PerfSetupIT`, `PerfNightlyIT`, `PerfFiguresIT`,
  `SalesKpiSourceIT`, `FinanceKpiSourceIT`, `KpiMathTest`, `PerfPeriodTest`, `PerformanceModuleAccessTest`
- [x] GET/POST /api/v1/performance/kpis, GET/PATCH /api/v1/performance/kpis/:id — PerfKpiController
- [x] GET/POST /api/v1/performance/scorecards, PATCH/DELETE /api/v1/performance/scorecards/:id, POST
  /api/v1/performance/scorecards/:id/submit, …/withdraw, …/cancel, …/refresh, …/target-changes — PerfScorecardController
- [x] GET /api/v1/performance/scorecards/:id, …/:id/progress — PerfScorecardViewController
- [x] GET/POST /api/v1/performance/goals/:goalId/entries, PATCH/DELETE …/entries/:entryId — PerfEntryController
- [x] GET /api/v1/performance/me, …/company, …/period, …/owners, …/filter-options — PerfController
- [x] GET/PUT /api/v1/performance/settings, …/rating-bands, …/approval-setup — PerfSetupController
- [x] PR 3 screens: `/performance` (company), `/performance/scorecards`, `/performance/me`, `/performance/setup`; the
  previous period, the same period last year and the average of three beside each goal; a chart of every day. Tests:
  `PerfComparisonIT`, `goal-editor.test.ts`
- [x] PR 4 evaluation (V868): reasons and explanations, corrective actions, fixed results with "now X" beside them,
  reopening, next period, leavers, handing down, targets copied from sales targets and budgets, seven notifications,
  goal score of HR appraisals from closed scorecards (`ClosedResults`). Tests: `PerfEvaluationIT`, `PerfPlanningIT`,
  `PerfActionIT`, `PerfAppraisalIT`, `PerfReminderIT`, `SalesLateCreditNoteIT`, `evaluation.test.ts`
- [x] PUT /api/v1/performance/scorecards/:id/evaluation, PUT …/evaluation/comment, POST …/evaluation/submit, …/reopen,
  …/end-early, …/next-period — PerfEvaluationController
- [x] GET/POST /api/v1/performance/goals/:goalId/hand-down, GET /api/v1/performance/existing-targets —
  PerfPlanningController
- [x] GET/POST /api/v1/performance/actions, PATCH /api/v1/performance/actions/:id — PerfActionController
- [x] GET /api/v1/performance/employees — PerfController; GET/PUT /api/v1/performance/reasons — PerfSetupController
- [x] PR 5 rest (no migration): eight KPIs for stock, purchasing, staff and projects (`KpiSource` in `inventory`,
  `procurement`, `hr`, `projects`), trends from closed scorecards, five reports in the report centre (`PerformanceFacts`),
  one scorecard as PDF, demo data (`tools/demo-data/performance`). Tests: `OperationsKpiSourceIT`, `PerfTrendIT`,
  `PerfTrendTest`, `PerfReportsIT`, `PerfWordsTest`, `report-words.test.ts`
- [x] GET /api/v1/performance/trends, …/trends/owner — PerfController; GET /api/v1/performance/scorecards/:id/pdf —
  PerfScorecardViewController
- [x] Permissions a company can change (spec SEC-9, owner 2026-12-20, no migration): Setup → Permissions, approving as a
  permission, administrators start with all of them. Tests: `PerfPermissionsIT`, `StrictApprovalsIT`,
  `CorePermissionSyncIT`, `PermissionCacheIT`, `rights.test.ts`
- [x] GET/PATCH /api/v1/performance/permissions — PerfSetupController

## Quality control (ADR-S087, extension: no Nest counterpart)

[Spec](spec/quality-control.md). Odoo-style operator checks beside ADR-S013 (which is not modified). Migration V660
(13 `Qc*` tables, standard RLS, five `quality_control:*` permissions). Web: `/quality-control/*`.

- [x] QC1 foundation: teams, failure classes, versioned worksheet templates, versioned control points, check engine
  (5 types, samples, execution revisions, waive / reset / correction / cancel, event log), DMS providers. 27 routes.
  Tests: `QualityControlIT`, `WorksheetEvaluatorTest`, `MeasureEvaluationTest`, `TestQuantityCalculatorTest`,
  `QcBlockingPolicyTest`.
- [x] QC2 triggers, blocking (`QcGate`) and quarantine: hooks in production / work orders / goods receipts / PO
  receive / sales deliveries, quantity reconciliation, random + periodic sampling, quarantine on receipt, quarantine
  exceptions + retry route (28 routes). Cash sale + plain invoice post excluded (ADR-S087, owner sign-off pending).
  Tests: `QualityControlFlowIT`, `QcCheckGeneratorTest`.
- [x] QC3 alerts: V661 (7 tables), kanban stages with history, tags, root causes, assignment history, auto alert per
  failed generated check (once), idempotent NCR escalation into ADR-S013, notification routes, `quality_alert_open`
  alert type, `qc_alert` DMS provider (44 routes). Tests: `QualityControlAlertsIT`.
- [x] QC4 statistics and SPC: `SpcCalculator` (I-MR, X̄-R, varying subgroups, baseline / trial limits, Western
  Electric 1–4, capability rules), summary / Pareto / SPC routes (47 routes), Statistics page. Tests:
  `SpcCalculatorTest` (NIST e-Handbook reference data), `QualityControlStatsIT`.


## Sales readiness R6/R7 (2026-11-26)

- [x] SO-9, SO-10 (`sales:order:approve`, V678), SO-13 base-currency totals
- [x] INV-9, INV-10, INV-11 (number at post, gap-free, V681), INV-12 (per-currency dunning, V679), INV-13, INV-14, INV-17
- [x] DEL-8 reservations at issue, DEL-9 delivery losses + quarantine (V680), DEL-10, DEL-11, DEL-12
- [x] X-6 org predicate sweep, X-7 list performance (V682), R5 concurrency ITs. Tests: `SalesReadinessR6IT`.


## POS retail readiness R-series (2026-12-01)

Audit `docs/audits/2026-12-01-pos-retail-readiness.md`; contract `docs/spec/pos-retail.md`; runbook
`docs/runbooks/pos-retail-pilot.md`. V766–V768. Deviations approved by the owner 2026-12-01. Not merged, not deployed.
- [x] P0-1 offline discounts kept + flagged (server) and Android discount reason; P0-2/3/4/5 web scanner, focus,
  offline mid-sale (`replacesOrderId`), line voids (`POST /pos/line-voids`, sync `pos.line_void`)
- [x] P0-6 currency rounding + optional cash rounding (`rounding` line, `ROUNDING` account)
- [x] P0-7 POS invoices on the fiscal outbox, EFRIS adapter (T109/T110/T106; not URA-certified, default `none`)
- [x] P0-8 serial / lot / expiry capture at the till (`retail.serialCapture`, `lotCapture`, `expiredStock`)
- [x] P1/P2: lookup hardening, loyalty earn / reversal / redeem, refund drawer ownership, receipt header + per-rate tax,
  invoice year in org timezone, price override, pricelists, tax-exempt customers, return window, refund to store
  credit, no-sale approval, scale barcodes
- [x] POS fiscal recovery: GET /api/v1/pos/invoices/:id/fiscal, POST /api/v1/pos/invoices/:id/fiscal/retry,
  POST /api/v1/pos/invoices/:id/fiscal/:fiscalId/resolve, GET /api/v1/pos/fiscal/queue — PosFiscalController (new)
- [x] Gift cards: POST /api/v1/pos/gift-cards, GET /api/v1/pos/gift-cards/:code — PosRetailController (new);
  `gift_card` tender
- [x] No-receipt returns: POST /api/v1/pos/returns/no-receipt — PosRetailController (new)
- [x] Promotions: `buy_x_get_y` kind; promotions + default lists on walk-in POS bills; pricelist discount fix
- [x] Android: pack-barcode sales-unit quantities, ESC/POS drawer kick, Bluetooth / USB printing, global HID scanner,
  paged first sync (snapshot routes), Room v16 indexes (device trial pending)
- [ ] EFRIS URA sandbox certification (needs credentials); mix & match / happy hour; gift card void / reload
- Tests: `PosRetailIT` (10), `PosRetailExtrasIT` (5), `PosRetailRoundingIT` (3), `EfrisFiscalAdapterTest` (9);
  regression POS/sync/fiscal ITs, `ModularityTests`, `ArchitectureTests`; web POS vitest (86) incl.
  `retail-extras.test.ts`; Android JVM unit tests (PackUnits, HidScanBuffer, EscPos, SalePayload, SnapshotPull,
  RoomMigration16).

## POS multi-currency tender (ADR-S106, V870–V879 reserved; deviation from Nest)

[ADR](adr/ADR-S106-pos-multi-currency-tender.md). A till takes several currencies in one sale, gives change in any
currency its drawer holds, and counts each currency at shift close. One phase per pull request; a phase starts when
the one before it has been reviewed.
- [x] MC-0: design accepted by the owner (2026-12-21), numbers reserved
- [x] MC-1: till rates (buy and sell, reason, history, approval), till currencies, drawer accounts, denominations,
  refund-policy setting, release switch (V870–V871; 11 routes under `/pos`, listed in `docs/spec/pos.md`). Set-up
  only: no sale, shift or receipt reads it yet, and it is off on an installation until `POS_MULTI_CURRENCY_ENABLED`
- [x] MC-2: tender in a till currency (cash, mobile money, bank), change legs at the sell rate with the exchange
  difference posted, three refund pay-out policies, receipts, offline replay (V872–V873; no new route: optional fields
  on checkout, tab settle, invoice payment, split-bill settle and refund). `PosTillCurrencySaleIT` proves ADR examples
  A, B and C to the unit
- [x] MC-3: shift per currency (V874; no new route: optional fields on shift open, close, force-close, handover,
  movement and banking). Float, movements, count and over/short per drawer, posted at carrying value; banking within
  the currency or as an exchange; reconciliation, X and Z reports carry a block per currency. `PosTillShiftCurrencyIT`
- [x] MC-3.5: reconciliation gate (no migration; route `GET /pos/reports/currency-reconciliation`, integrity check
  I29 `currency_drawers`, the checks as SQL). All seven proofs pass:
  [record](audits/2026-12-22-pos-multi-currency-reconciliation.md). `PosTillCurrencyReconciliationIT`. The owner's
  sign-off of the record is open
- [x] MC-4: web tills (payment screen with change suggestions, refund policy, shift open / close / handover /
  offline close per currency, cash in and out, safe drop and banking per drawer, X and Z report rows, "Till
  currencies" set-up, drawer accounts per register, am and ar, offline keys). No new route: `accountCurrency` on the
  payment modes, `currencies[]` on `drawer-balance` and on `drop-targets`. Screens are listed in `docs/spec/pos.md`
- [x] MC-5: check in the browser as a cashier, a manager and an administrator on the production bundle (cafe and
  retail tills, English, Amharic, Arabic). 19 flows pass; 14 faults found and fixed, each with a test or a screen
  check: [record](audits/2026-12-22-pos-multi-currency-browser-check.md). The close of a shift answers
  `currencies[]`; `GET /pos/payment-accounts` and `GET /returns/invoices/{id}` gained an optional key. The owner's
  approval of the deviations and of the points in the record is open
- [x] Cash rounding next to another currency, split bills included; a new till rate far from the one in force is
  confirmed first, approvers are told (notice and header button), an old rate is marked (no migration, no new route; ADR
  sections 15 and 16).
  `PosTillCurrencyRoundingIT`, `PosTillCurrencySyncIT`, `RefundPayoutTest`; the owner's approval is open
- [x] The report of the money in other currencies (`GET /pos/reports/currency-takings`, tab "Other Currencies"); a bill sold
  on credit paid in another currency and closed in whole steps (no migration; ADR sections 17 and 18).
  `PosCurrencyTakingsIT`, `PosCreditBillCurrencyIT`; the owner's approval is open
- [x] The amount box of cash in another currency starts with whole notes, and what is owed is shown in every currency
  the till takes (2026-12-26; web, no new routes; ADR section 16).
- [x] A payment the till sends again is booked at the rate it was made at, on every payment route, and is never refused for
  good without being seen (no migration, no new route; ADR rule 12). `PosKeptPaymentIT`, `kept-payments.test.ts`; the
  owner's approval is open
- [x] The cash book of a till: every transaction with what came in and went out per currency, a card per drawer, the opening
  balance of each currency, the money of a receipt, and a switch for shops without a bank (2026-12-27; no migration, no
  new route; ADR section 20). `PosTillCashBookIT`, `till-cash-book.test.ts`, `till-banking.test.ts`; approved by the owner
  on 2026-12-27
- [ ] Android till (planned separately)

## Company time zone (ADR-S105, V864; deviation from Nest)

[ADR](adr/ADR-S105-company-time-zone.md). Each company's own time zone cuts its days, weeks, months, quarters and years
in every report, filter, due date and receipt, in Java, SQL and the web.
- [x] One rule in Java and SQL, all period bounds and "today", views, due-date repair, every date and time on the web
  screens, zone-change lock, guard tests (`CompanyDayFunctionsIT`, `CompanyDayBoundariesIT`, `TimeZoneLockIT`,
  `CompanyDayGuardTest`, `company-day-guard.test.ts`)
- [ ] Owner approval of the deviations, then the zone of each company on live
- [ ] The Android app's own lists, which use the phone's zone

## Fixed-asset ledger (ADR-S103, 2026-12-08: readiness review findings F1–F11, owner decisions D1–D4)

[ADR](adr/ADR-S103-fixed-asset-ledger.md) · [spec deviations](spec/fixedasset.md#deviations) · migrations V840–V841

- [x] Asset ledger `AssetBookEntry`. It is append-only and back-filled from the GL and the documents. The register
  value, `fa.register`, `fa.reconciliation` and I10 read it.
- [x] Assets on the books vs register-only. Depreciation continues while idle, under maintenance or in repair (D1).
  Month-end rule (D2). Only ended months post, a run catches up, and drafts never move the book value.
- [x] POST /api/v1/fixed-assets/depreciation/preview, POST /api/v1/fixed-assets/depreciation/run —
  DepreciationRunController (new)
- [x] POST /api/v1/fixed-assets/:assetId/depreciation/:id/reverse — AssetDepreciationController (new)
- [x] POST /api/v1/fixed-assets/:assetId/revaluations/:id/reverse, POST /api/v1/fixed-assets/:assetId/disposal/reverse
  — AssetRecordsController (new)
- [x] POST /api/v1/fixed-assets/import/preview, POST /api/v1/fixed-assets/import, GET
  /api/v1/fixed-assets/import/batches, POST /api/v1/fixed-assets/import/batches/:id/reverse — AssetImportController
  (new)
- [x] Disposal proceeds to bank/cash, or invoice the buyer through the disposal clearing account (D3). Revaluation
  by elimination (D4). Category GL accounts. FX acquisitions. `costAlreadyPosted`.
- [x] Guards: delete, acquisition removal, `PATCH` on the books, records on disposed assets, restore. Typed `PATCH`
  bodies. A cancelled job frees the asset.
- [x] Expenses: with the fixed-asset module on, a capitalised expense on a register cost account debits asset clearing
  ([deviation](spec/expenses.md#deviations)).
- [x] Close checklist `depreciation_posted` counts the assets not depreciated through the period end (still
  advisory, per B5).
- [x] Web:
  - Run Depreciation page (preview, write drafts, run and post);
  - Opening Balances Import (CSV, preview, import, reverse);
  - asset detail tabs: Books, Acquisition with FX, Depreciation with post/reverse/run, Disposal with D3 proceeds and
    reverse, Revaluations with reverse, Repairs, Inspections, Insurance, Check-out;
  - category GL accounts;
  - nav entries.
- [ ] Owner sign-off of the ⚑ items in the ADR. Browser check on DEMO. Read-only reconciliation of live data after
  V841.
- Tests (fastTest, Testcontainers Postgres):
  - `FixedAssetReadinessIT`;
  - `FixedAssetIT` (matrix 68);
  - `FixedAssetReconciliationIT`;
  - `GlAutomationIT`;
  - `Acc0FixedAssetIT`;
  - `AssetAndDrawerIntegrityIT`;
  - `PeriodCloseChecklistIT`;
  - `ExpenseReplayIsolationIT`;
  - `ConstructionControlsIT`;
  - `GenericReversalAllowlistIT`;
  - `CloseProcessIT`;
  - `GetRouteSweepIT`;
  - `GlSchedulesTest`;
  - `DepreciationCalculatorTest`.

  Plus `ModularityTests` and `ArchitectureTests`, and the web typecheck.

### POS terminals readiness W1 (2026-12-08, branch `phase/R-pos-ready-w1`; `docs/audits/2026-12-08-pos-terminals-readiness.md`)
- [x] Invoice line ↔ order line by id (`InvoiceItem.orderItemId`, V850): stock job and restock refund
- [x] Cafe / restaurant till: PIN login keeps a cart whose payment is pending; scan queue (as retail)
- [x] POST /api/v1/cash-sessions/close — browser till with unconfirmed payments: 409 `SYNC_PENDING_OPS`, supervisor
  override (`syncOverrideReason`, `pos:override`), audited; web sends the real `pendingSyncCount`
- [x] POST /api/v1/pos/loyalty/tab/settle — a real payment in the open shift (`PosTabPaymentService`), Idempotency-Key
  required; loyalty money routes honour a key; POST /api/v1/pos/loyalty/credit/redeem posts its journal (4298)
- Tests: `PosLineMatchingIT` (2), `PosCloseUnsyncedIT` (2), `PosTabPaymentIT` (4), web `cart-guard.test.ts` (3)
- [ ] Wave 2b (till screens) and Wave 3 (enhancements, drills): see the audit

### POS terminals readiness W2a (2026-12-14, branch `phase/R-pos-ready-w2a`; `docs/spec/pos.md` "Terminals readiness W2a")
- [x] Block-policy items and a till without a stock location are refused before the bill (`PosInvoiceService`)
- [x] POST /api/v1/cash-sessions/open — refuses a register whose stock location is no longer active; POST / PATCH
  /api/v1/cash-registers — refuse a location of another branch
- [x] Till capture check in the base unit and per variant
- [x] Integrity checks `pos_sold_not_issued`, `pos_stock_abandoned`; GET /api/v1/pos/posting-monitor/counts adds
  `soldNotIssued`
- [x] A sale dated in a closed period posts today and is flagged (`offline_closed_period`)
- [x] Blind close on the server: GET /api/v1/pos/reports/x-report, /cash-sessions/{id}/reconciliation,
  /cash-sessions/{id}/expected
- [x] GET /api/v1/reports/accounting/pos-gl-reconciliation — POS entries only, no-receipt returns, rounding, `tenders`
  (2026-12-23: stock taken back without a receipt and a tax without its own account no longer show as differences)
- [x] GET /api/v1/cash-sessions/tender-settlements/sources — `directToBank`
- Tests: `PosTillStockGuardIT` (4), `PosSoldNotIssuedIT` (2), `PosClosedPeriodSaleIT` (2),
  `PosBlindCloseAndLedgerReportIT` (3)
- [ ] `MenuProduct.variantId` (recipe ingredient as a variant): moved to Wave 3

### POS terminals readiness W2b (2026-12-16, branch `phase/R-pos-ready-w2b`; `docs/spec/pos.md` "Terminals readiness W2b"; web only)
- [x] Retail till recovers when the order changed on another till; receipt opens after a reload mid-payment
- [x] Cafe / restaurant payment dialog: cash rounding, gift cards
- [x] Payment reference required when the method says so; override button follows the configured tier
- [x] Organisation currency on the POS screens; cash-count notes per currency
- [x] Refund refreshes expected cash; kitchen-screen errors shown; server reason shown first
- [x] Blind close on shift close, handover, X report, payment accounts panel
- [x] Unsettled card / mobile-money notice with link to Settlements; `directToBank` warning; `soldNotIssued` on the
  posting monitor; `offline_closed_period` label
- [x] Customer dialog: unpaid sales on account with "Receive payment"
- Tests: web `w2b-till.test.ts` (10)
- [ ] Not exercised in a browser yet: the Playwright pass of both tills is Wave 3

### POS terminals readiness W3 (2026-12-17, branch `phase/R-pos-ready-w3`; `docs/spec/pos.md` "Terminals readiness W3"; V863)
- [x] Recipe ingredient / combo component as a product variant (`MenuProduct.variantId`, `ComboItem.variantId`,
  `InvoiceItemRecipeIngredient.variantId`); variant picker in the recipe and combo editors
- [x] `GET /pos/stock-levels` (new route, 256 POS routes) and the stock badge on the tiles of both tills
- [x] `GET /cash-sessions/{id}/drop-targets` (new route); safe drop and bank deposit on both tills; Cash In, Cash Out
  and No sale on the cafe / restaurant till
- [x] Alerts `pos_print_failed`, `pos_fiscal_failed`; four gauges and Prometheus rules
- Tests: `PosRecipeVariantIT` (3), `PosTillW3IT` (4), `AlertsIT` (catalog 15), `PosSaleIT` route matrix; web
  `w3-till.test.ts` (7)

### POS terminals readiness W4 (2026-12-18, branch `phase/R-pos-ready-w4`; `docs/spec/pos.md` "Terminals readiness W4"; no migration)
- [x] Till read routes for a till role without back-office permissions: `GET /cash-registers/for-till`
  (`cash_session:open`), `GET /pos/catalog/products|categories|resolve-barcode|variants` (`pos:read`),
  `GET /cash-sessions/open-for-till` (`pos:read`); 260 POS routes
- [x] Web tills read those routes; the handover dialog reads `GET /pos/auth/staff`; a waiter who signs in by PIN on a
  till whose shift a cashier opened finds that shift
- [x] Release gates on a non-production copy of live: retail and restaurant drills, browser pass as cashier and waiter
  (audit document, "Wave 4")
- [x] W2a, W2b, W3 and W4 merged (`main` 2f238050, PRs #208, #209, #211, #213) and deployed to the live server
  2026-12-18 (V863). Both tills rehearsed on live DEMO the same day (drills 10/10 and 20/20 run steps, browser
  passes with cashier and waiter PINs); its fixes are #216 and #217, merged and deployed 2026-12-19 (`main`
  cdcf2ead) and checked on live. The owner approved all ⚑ points of W1 to W5 on 2026-12-19; HTTPS is on the live
  test server (IP certificate). Left: on-site hardware drills, a licence
- [x] W5 (2026-12-19, branch `phase/R-pos-ready-w5`; `docs/spec/pos.md` "Terminals readiness W5"; no migration):
  `GET /cash-sessions/open-tills` (`pos:read`) and the "join an open till" list on the locked till screen (a
  waiter's own device); customer form only with `partner:create`; receipt header without empty lines.
  `PosTillCatalogIT` (7), `PosReceiptHeaderTest`, web `w5-join-till.test.ts`
- Tests: `PosTillCatalogIT` (6), `PosSaleIT` route matrix

### Retail day, end to end (2026-12-26, branch `fix/retail-pos-e2e`; `docs/spec/pos.md`, `procurement.md`, `inventory.md`,
`core.md`, `accounting.md`, `kernel.md`; migration V887_6: two read rights for the standard finance roles)
- [x] No new route; the new fields are additive (`barcode`, `cashTendered`, `cashSessionId`, `registerName`, `cashierName`,
  `cashRegisterId`, `totals.unpaidTotal`, `totals.olderDebtsPaid`). Purchase, stock, till, cash, ledger and reports of a
  shop followed through
- [x] GET /api/v1/pos/reports/sales-summary, order-report, cashier-shift-summary, shift-handovers, /cash-sessions/report/daily:
  what a till does after midnight counts on its trading day (06:00 to 06:00), as the sales already did
- [x] GET /api/v1/cash-sessions/report/daily: bank deposits during the shift are not missing cash; top-items after a return;
  /reports/accounting/pos-gl-reconciliation after midnight; a handed-over shift gets its own day
- [x] POST /api/v1/pos/sales/{id}/void, /pos/invoices/{id}/refund: wait for the stock job that is running
- [x] Purchase prices that hold their tax: three-way match and debit notes (both directions)
- [x] Users: one email is one person whatever its capitals, a removed user can be entered again; a locked till PIN shows in
  GET /users and ends with a new PIN
- [x] The first number of a new series (a new year) is given to one request at a time
- [x] Products: an own barcode on the product page; one code names one thing
- [x] Roles: Bookkeeper, Accountant and Finance Manager get `journal:read`, the Bookkeeper `product:read` (V887_6)
- [x] GET /api/v1/procurement/suppliers/options: open to who receives goods
- [x] Web: a page asks only for what the person may read (no red messages for the rest); stock forms offer open places only
  - also the lists of units, branches, staff and currencies on orders, bills, tasks and money accounts (`lists-by-permission.test.ts`)
  - and the departments on the purchase form, the budgets and the approval rules; that list was empty for everybody (`rows`, not `data`)
  - also the registration of the browser for notifications, which runs on every page (`push-bootstrap.test.ts`)
- [x] Web till: "Today" after midnight, names on the sign-in list, a list that could not be loaded is asked for again
- [x] Web till: the list of parked sales is current when it is opened, and says when a sale is parked at the other till; a page
  that is loaded again asks the server again
- Tests: `PosShopEveningIT` (6), `VatInPricePurchaseIT` (5), `UserEmailIT` (3), `PinLockIT`, `ProductBarcodeIT` (3),
  `KernelIT.firstNumbersOfANewSeriesAtOnce`, `AcctC5IT.bookkeeperDraftsAnEntry`,
  `ReadinessBlockersIT.storekeeperPicksTheSupplier`; web `dates`, `staff-name`, `bill-text`, `day-cash`, `locations`,
  `payment-accounts-panel`, `currency-drawers`, `pos-ops`

### The till's More window in rows (2026-12-26, branch `fix/till-more-window`; `docs/spec/pos.md`; web only)

- [x] One row per subject with its cards side by side, wide, never taller than the screen; before, two cards to a line ran
  over the top and the bottom of a till's screen. Both tills, all sizes, right-to-left. `more-actions.test.ts`.

### Retail till rehearsal (2026-12-22, branch `fix/retail-till-rehearsal`; `docs/spec/pos-retail.md` "Till rehearsal"; no migration)
- [x] No new route. Keys added: `GET /pos/settings` `receipt`; `GET /pos/customers/{id}/credit` `allowUnlimited`;
  `GET /cash-sessions/{id}/drop-targets` `expenses`, `wallets`, `owner`, `owed`; `GET /pos/auth/staff` `canSell`,
  `canApproveShift`; `POST /pos/orders/quote` `baseLines[].originalUnitPrice`; the resume and tab views `overridePrice`,
  `priceOverrideReason`, `serialNumbers`, `lotId`; receipts `payments`, `serviceCharge`, `rounding`; reports
  `noReceiptReturns`; `POST /pos/override/verify` takes the kinds `no_sale` and `cash_out`; `POST /pos/receipts/{id}/print`
  and `/reprint` `html`, only when the server did not print
- [x] A receipt counts as printed once it is printed: a till prints the original on its own printer when the server has none
- [x] A saved sale is priced for the customer it is saved with; an explicit `"partnerId": null` takes the customer off
- [x] Shift close in retail mode answers for its own parked sales; signed picture addresses are stable and cacheable
- [x] Web tills: server prices on screen, one approval per sale, returns on the till, scans after a search, offline sales
  sent by themselves, notice when the shift belongs to a colleague, reports in shop words, Z-reports of finished shifts,
  selling goes on after a restart without a connection
- Tests: `PosRetailShopDayIT` (8), `PosSaleIT.printerDoesNotAnswer`, `PosRetailIT.priceOverride`, `ReceiptLayoutTest`, `ReceiptBarcodeTest`, `SignedAddressTest`, `SecurityChecklistIT.picturesMayBeKept`,
  `PosTillW3IT.dropTargets`; web `priced-cart`, `sale-approval`, `till-search`, `offline-sales`, `bill-text`,
  `landing-page`, `w3-till`, `retail-till`, `capabilities`, `currency-drawers`, `print-ticket`, `kept-shift`, `offline-queue`

### Refused offline sales and customers offline (2026-12-23, branch `fix/till-offline-retry`; `docs/spec/pos-retail.md` "Till" 28–29; web only)
- [x] No new route. *Retry* sends a refused sale under a new key when the server said `safeToRetry`; the outcome is shown
- [x] The customers of the till: `GET /partners?type=customer&status=active`, kept on the device and searched there offline
- Tests: web `offline-queue` (6 new), `customer-search`

### Below-cost approval, cash rounding, handover record (2026-12-23, owner decisions; `docs/spec/pos-retail.md`; no migration)
- [x] GET /api/v1/pos/reports/below-cost-sales — PosReportsController.belowCostSales (new, `pos:reports`)
- [x] GET /api/v1/pos/reports/shift-handovers — PosReportsController.shiftHandovers (new, `pos:reports`)
- [x] `retail.belowCostRequiresApproval` (off by default): a line below cost needs a manager and a reason, at every till and
  for a split bill (`belowCostReason`; approval kind `below_cost`); the quote names the lines (`authority.belowCostLines`)
- [x] Cash rounding rounds the part paid in cash only, refunds and returns without a receipt too; a return takes the rounding
  of its bill along (`lines[].lineKind`); the quote says how (`rounding.mode`)
- [x] Web tills: one window for approval and reason, two reports (*Sales Below Cost*, *Shift Handovers*), the handover slip
- [x] The handover window: a manager who opens it on a cashier's shift is its approver; an empty count is refused
- [x] Changes of the till settings are in the audit trail
- Tests: `PosBelowCostIT` (12), `PosCashRoundingIT` (8); web `sale-approval`, `retail-till`, `retail-extras`,
  `offline-queue`, `handover-start`, `handover-slip`

### Sales on account: one limit for the till and the office (2026-12-23, branch `fix/till-credit-limit`; `docs/spec/pos.md`; no migration)
- [x] GET /api/v1/pos/customers/{id}/credit, POST /pos/checkout, /pos/orders/{id}/settle, /pos/invoices/{id}/credit: the limit
  counts everything the customer owes (`CreditService.standing`), extra room and a waived hold granted by the office, and
  a blocked credit risk; an open till cart is no debt, also not in the office; optional `orderId` on the first route
- [x] A sale on account takes the customer's payment term and its due date
- [x] Web till without a connection: an unknown debt is shown as unknown, not as "No limit, owing 0"
- Tests: `PosCreditLimitIT` (7)

### Wholesale and sales on account without a connection (2026-12-24, branch `fix/offline-wholesale-credit`; `docs/spec/pos-retail.md`; no migration)
- [x] Web till: price lists, sizes and quantity prices, and the credit limit, from what the device has synced
- [x] POST /api/v1/sync/push `sale.checkout`, `tab.settle` on account: booked at the server's price and beyond the limit, with a review item
- Tests: `SyncOfflineTillIT` (6); web `offline-quote`, `offline-sales`

## Opening balances and the move from the old books (ADR-S108; no Nest counterpart)

[ADR](adr/ADR-S108-opening-balances-and-migration.md). One step per pull request. Off on an installation until
`OPENING_BALANCE_MIGRATION_ENABLED`, which stays off until step 6a is live.
- [x] Step 1: balance date on opening entries, cut-off date, Opening Balance Equity (3900), entries for old customer debts
  and advances with preview, approval, correction and reversal, duplicate check, integrity check I30 (V877–V879). Permissions
  `opening_balance:create`, `:approve`, `:close`; pair `opening_balance` (off by default); event `opening_balance.posted`
  - [x] GET and PUT /api/v1/opening-balances/migration — OpeningBalanceEntriesController
  - [x] POST /api/v1/opening-balances/preview
  - [x] GET, POST /api/v1/opening-balances/entries; GET, PUT /api/v1/opening-balances/entries/{id}
  - [x] POST /api/v1/opening-balances/entries/{id}/approve, /return, /cancel, /reverse, /lines/{lineId}/vat
  - Existing routes: `POST /opening-balances` answers 409 once a cut-off date is set. Opening count, opening stock import and
    asset import post to 3900 while a migration is open. Unchanged without a cut-off date
- [x] Step 2a: old balances are no sales; the two dates in every report (V879_1, views only). No new route. Optional
  fields `oldBalances`, `oldNumber`, `oldDate` in existing answers, only where a company has old balances. Also corrects
  the sales, tax and purchase figures of companies that used `POST /opening-balances`
- [x] Step 2b: old debts wait until the move is finished: no reminder, fee, statement run or credit refusal over them. No
  new route and no new column. Optional fields `oldDebts` (credit, till, quotation, follow-up card, statement run) and
  `oldDebt` (its lines), only where such debts exist
- [x] Step 3: screens for customers (cut-off date, entries and their approval, section on the customer form, tab on the
  customer page). `POST /opening-balances/preview` takes an optional `newPartner`; `GET /opening-balances/migration` says
  `twoPersonRule`; `GET /opening-balances` leaves the entries of the new way out
  - [x] GET /api/v1/opening-balances/summary
  - [x] GET /api/v1/opening-balances/customers/{partnerId} (`invoice:read`)
- [x] Step 6a: old supplier debts and advances, bank, cash, taxes and other accounts, with their screens (V879_2: `side` and
  `paymentId` on a line; `bi.payments` leaves old advances out). After it is live the first company can start
  - [x] GET /api/v1/opening-balances/accounts
  - [x] GET /api/v1/opening-balances/suppliers/{partnerId} (`expense:read`)
- [ ] Step 4: Excel; steps 5a and 5b: finishing, late balances; step 6b: stock and fixed assets; step 2c: VAT on old advances
- Tests: `OpeningBalanceEntryIT`, `OpeningBalanceApprovalIT`, `OpeningMigrationIT`; nothing changes without a migration:
  `OpeningRegressionIT`, `OpeningRegressionSwitchedOnIT`, `OpeningRegressionNeighbourIT`; reports: `OldBalancesInReportsIT`,
  `OldBalancesAreOpeningIT`, `OldBalancesElsewhereIT`; collection and credit: `OldDebtsWaitIT`; the screens' figures:
  `OpeningBalanceOverviewIT`, web `features/opening-balances/form.test.ts`; suppliers and accounts: `OpeningBalanceAreasIT`

## Approval rules fail closed, appraisal scores (2026-12-19, owner decision; ADR-S061 amendment, ADR-S048 §12)

No new route, no migration. Additive JSON fields: `blocked`, `canSendBack`, assignee `reason`.

- [x] The requester never decides; a stage without a permission list takes holders of `approvals:decide`
- [x] A rule that is incomplete, broken or removed blocks the request: nobody approves, a second rule administrator can
  send it back, and it continues once the rule is repaired
- [x] Documents above the last amount band, and rules without stages, open a blocked request
- [x] Hub, notifications and the rule Test dialog follow the engine; department heads are now notified
- [x] Appraisals only score the goals of their own employee and cycle, and the competencies of that cycle
- Tests: `ApprovalFailClosedIT`, `ApprovalConditionsTest`, `HrAppraisalOwnershipIT`

## QuickBooks migration (ADR-S110)

- [x] Lists: accounts, customers, vendors and items from IIF files, page `/quickbooks-import`, 4 routes under
  `/quickbooks/lists`, V887_4_1 ([spec](spec/quickbooks-migration.md)) — `QuickbooksImportIT`
- [ ] History in the ledger, changeover: wait for a run of `tools/qbd-reader/proof` on a real QuickBooks
## Decision Center (ADR-S107, extension: no Nest counterpart)

[Spec](spec/decision-center.md). Eight phases, DC-0 to DC-7, each with a review gate; migrations V880–V889. Off unless
`ENABLE_DECISION_CENTER=true`.
- [x] Direction approved by the owner (2026-12-22); long-term roadmap LR-1–LR-3 recorded, not authorized
- [x] DC-0 foundation (V880, V881): module `decision`, seven `decision:*` permissions, data quality grade A–D, frozen
  baselines with SHA-256 and verify, cost classes, settings, overview; screens `/decision`, `/decision/setup`.
  Tests: `DecisionCenterIT` (reconciliation to `fs.profit-and-loss` / `fs.cash-flow` over 3 months and 2 branches,
  verify, security and settings, authorization matrix), `DecisionMathTest`, `OverviewMathTest`, `DecisionIsolationTest`.
  Awaiting the owner's gate review
- [x] GET /api/v1/decision/overview, GET /api/v1/decision/data-quality — DecisionController
- [x] GET/PUT /api/v1/decision/settings, GET /api/v1/decision/cost-classes, PUT /api/v1/decision/cost-classes/:accountId —
  DecisionController
- [x] GET/POST /api/v1/decision/baselines, GET /api/v1/decision/baselines/:id, POST /api/v1/decision/baselines/:id/verify —
  BaselineController
- [x] DC-1 scenario engine, pricing and profitability simulator (V882): business scenarios (9 driver types, ramp,
  elasticity, step costs, templates), versions, run/preview/verify, finalize pins the baseline, copy, archive, compare;
  pricing (thresholds, flags, estimated elasticity with fit statistics); nightly retention purge; screens
  `/decision/scenarios`, `/decision/scenarios/:id`, `/decision/scenarios/compare`. Tests: `ScenarioEngineTest`,
  `PricingEngineTest`, `BaselineScopeTest`, `DecisionScenarioIT`, `SalesProductMonthsIT`. Awaiting the owner's gate review
- [x] GET/POST /api/v1/decision/scenarios, GET /api/v1/decision/scenarios/templates, POST /api/v1/decision/scenarios/compare,
  GET/PUT /api/v1/decision/scenarios/:id, POST /api/v1/decision/scenarios/:id/{run,preview,finalize,archive,copy} —
  ScenarioController
- [x] GET /api/v1/decision/runs/:id, POST /api/v1/decision/runs/:id/verify — RunController
- [x] GET /api/v1/decision/pricing/products, GET /api/v1/decision/pricing/products/:productId/elasticity,
  GET /api/v1/decision/pricing/elasticity-rules — PricingController
- [x] DC-2 cash flow, working capital, expansion (no new migration; kinds in V882): cash-flow projection from open items,
  the projected P&L and cash items with late-payer shock; working capital equal to `mgmt.ratios` with targets; expansion
  appraisal (break-even, payback, ROI, NPV, IRR); final business scenario → draft budget via `BudgetService.create`;
  screen `/decision/planning`. Tests: `PlanningEnginesTest`, `DecisionPlanningIT`, `DecisionIsolationTest.draftBudgetsOnly`.
  Awaiting the owner's gate review
- [x] GET /api/v1/decision/planning/position — FinancialPlanningController;
  POST /api/v1/decision/scenarios/:id/adopt-budget — ScenarioController
- [x] DC-3 forecast engine and monitoring (V883 jobs + forecasts): DcJob queue with lease/fencing/recovery; naive,
  seasonal naive, Holt, Holt-Winters chosen by rolling-origin backtest; ranges from backtest errors; MAE/WAPE/MASE/
  coverage stored; withheld/low-reliability labels; nightly run; actuals of ended months; drift alert
  `forecast_drift`; screen `/decision/forecasts`. Tests: `ForecastEngineTest`, `DecisionForecastIT`, `AlertsIT`.
  Gate open: backtest on real DEMO history needs the owner's decision (DEMO has 2 months). Awaiting gate review
- [x] GET /api/v1/decision/forecasts, POST /api/v1/decision/forecasts/runs, GET /api/v1/decision/forecasts/runs/:id,
  POST /api/v1/decision/forecasts/runs/:id/verify, GET /api/v1/decision/forecasts/monitoring,
  GET /api/v1/decision/jobs/:id — DecisionForecastController
- [x] DC-4 demand and customer intelligence (V884): nightly scoring job; per product pace, cover, stock-out date,
  reorder suggestion (inventory's own rule where one exists), not selling / too much / slow, ABC; draft purchase request
  only through `PurchaseRequestsService.create` (ArchUnit); per customer late-payment points, credit in 30 days against
  `CreditService`, buying rhythm, expected profit, RFM segment, evidence documents; `/decision/demand`,
  `/decision/customers`; tests `DemandEngineTest`, `CustomerScoringTest`, `DecisionIntelligenceIT`. Awaiting gate review
- [x] POST /api/v1/decision/intelligence/runs, GET /api/v1/decision/demand, POST /api/v1/decision/demand/requisition,
  GET /api/v1/decision/customers, GET /api/v1/decision/customers/:partnerId — DecisionIntelligenceController
- [x] DC-5 insights and Business Health Scorecard (V885): robust (median/MAD) anomaly test with minimum sample and
  materiality on expenses, discounts, returns, stock losses, supplier prices, manual journals; profit leakage (low
  margin, discount excess, write-offs, loss branches, unprofitable customers); early warnings (cash, budget, stock-out,
  credit) as alert type `decision_warning`; health scorecard of 7 areas with configurable weights, coverage, weakest
  areas, trend; `/decision/insights`, overview panel, weights in setup. Tests `AnomalyEngineTest`,
  `HealthEngineTest`, `DecisionInsightIT`, `AlertsIT`. Awaiting gate review
- [x] GET /api/v1/decision/insights, GET /api/v1/decision/health, GET|PUT /api/v1/decision/health/weights —
  DecisionInsightController
- [x] DC-6 goals, optimization, Action Board and Decision Register (V886): goal seek over scenario levers (grid +
  bisection, all roots, closest result and its bound, combined paths); tornado; seeded Monte Carlo with Gaussian-copula
  correlations (background job); capital allocation by dynamic programming with minimums, P10 floor and cash floor;
  Action Board from each scoring run (effect, confidence, rank, accept / dismiss / register, kept across runs);
  Decision Register (draft → submitted → approved → implemented → reviewed; approvals inbox when a `decision` workflow
  exists; baseline frozen at approval; actuals from the books; review-due alert `decision_review_due`);
  `/decision/actions`, `/decision/analysis`, `/decision/decisions`. Tests `GoalSeekEngineTest`,
  `MonteCarloEngineTest`, `CapitalSplitEngineTest`, `DcActionRulesTest`, `DecisionRegisterIT`, `AlertsIT`. Awaiting gate
  review
- [x] POST /api/v1/decision/analysis/goal-seek, POST /api/v1/decision/analysis/sensitivity, GET|POST
  /api/v1/decision/analysis/monte-carlo, POST /api/v1/decision/analysis/allocation — DecisionAnalysisController
- [x] GET /api/v1/decision/actions, PUT /api/v1/decision/actions/:id/status, GET|POST /api/v1/decision/decisions,
  GET|PUT /api/v1/decision/decisions/:id, POST /api/v1/decision/decisions/:id/{submit,approve,reject,implement,review,
  cancel} — DecisionRegisterController
- [x] DC-7 AI Business Advisor and executive brief (V887): provider layer moved to `kernel.ai` (loss prevention
  unchanged); questions routed by fixed rules to 8 read-only tools; deterministic answer card without any model;
  optional AI narrative (off; company activation with key, provider terms and acknowledgement; category allowlist with
  aliases; figure check against the payload; outbound log with payload SHA-256; daily limit; key bound to its company);
  executive brief as cards and PDF; `/decision/advisor`. Tests `FigureCheckTest`, `DcAdvisorRulesTest`,
  `DecisionAdvisorIT`, `LpAssistantIT`, `LpAssistantProvidersTest`. Awaiting gate review
- [x] POST /api/v1/decision/advisor/ask, GET|PUT /api/v1/decision/advisor/settings, GET
  /api/v1/decision/advisor/outbound, GET /api/v1/decision/brief, GET /api/v1/decision/brief/pdf —
  DecisionAdvisorController
- [x] Browser walkthrough on a copy of live, DEMO, en/am/ar, desktop and phone (no new routes or migrations): scores
  job failed on DEMO vendor bills (fixed), pages now refresh after a run, readable job errors, cash projection leaves
  out non-cash income (`cashflow-2`), advisor amounts and "not worked out yet" cards, layout and caption fixes. Spec
  section "Browser walkthrough". Tests `DecisionInsightIT.supplierPriceRise`, `DecisionAdvisorIT`, `DcJobRunnerTest`,
  `PlanningEnginesTest.bookEntriesWithoutCash`, `DcAdvisorRulesTest`. Awaiting review
- [x] Main merged into the Decision Center stack (ADR-S108 balances from other books, 2026-12-24; no new routes or
  migrations): old invoices and bills are no sale, purchase or payment behaviour, opening entries no movement, an old
  balance without a due date is never overdue (`cashflow-3`); sales facts follow main's report filter and a return lowers a
  customer's sales. Spec DC-RULE-8 and section "Main merged in". Tests `DecisionInsightIT.supplierPriceRise`,
  `DecisionIntelligenceIT.customerScore`, `CustomerScoringTest`, `PlanningEnginesTest`.

## Purchases: payment timing and method (2026-12-24, V887_1; deviation, pending owner review)

Additive: `GET /api/v1/procurement/purchase-orders/payment-accounts`, the list filter `toPay`, the pay field `accountId`
and the pay methods `mobile_money` and `cheque`. See `docs/spec/procurement.md`, "Payment timing and method".

- [x] Receiving never pays: a payment is recorded when it is made, on orders of either payment type
- [x] A payment keeps its method and the account the money left
- [x] Web: the two payment types by name, the payment step after a receipt, "To pay" for every open order
- [x] The list of orders follows the supplier bill (2026-12-25): additive `paymentState` and `toPay` on its rows and the
  filter `paymentState`; "On the supplier bill" without a Pay button instead of "Unpaid"
- [x] A supplier paid with cash of another currency out of the shift's drawer (2026-12-27, V887_8; ADR-S106 section 21):
  additive `GET /api/v1/procurement/purchase-orders/payment-currencies` and the pay fields `tenderCurrency`,
  `tenderAmount`, `changeAmount`
- Tests: `PurchasePaymentTimingIT`, `PosTillSupplierPaymentIT`, `purchase-payment.test.ts`, `cash-in-currency.test.ts`

## Report Center page (2026-12-25; web, no new routes or migrations)

See `docs/spec/accounting.md`, "Report Center page".

- [x] In every tab the cards, the count, the total and the files come from the same rows, read to the end of the list
- [x] The PDF files end with the line of totals, also those of the POS reports (same table)
- [x] Expenses leave out what was voided or never approved; purchases leave out drafts and cancelled orders and take other
  currencies at the rate on the order; the cash flow in detail comes from the books and agrees with its summary
- [x] A refused or failed report says so instead of looking empty
- [x] `GET /expenses` and `GET /procurement/purchase-orders`: rows of the same time keep one order over the pages
- Tests: `PagedListOrderIT`, `report-rows.test.ts`

## Site measurements (ADR-S111, V887_2; no Nest counterpart)

[ADR](adr/ADR-S111-field-measurements.md), contract in `docs/spec/sales.md`, "Site measurements".

- [x] Step 1: 18 routes under `/api/v1/sales/measurements` (SalesMeasurementController), size list behind the quotation PDF,
  web pages `/sales/measurements`. Tests `MeasurementTextParserTest`, `SalesMeasurementIT`, `measurement-math.test.ts`
- [x] Step 2: 12 routes under `/api/v1/sales/field-devices` (SalesFieldDeviceController), sign-in of a phone in
  `/auth/login`, web page `/sales/measurements/phones`, Android app `android/field`. Tests `SalesFieldDeviceIT`,
  `:field:testDebugUnitTest`, and `EncryptionTest` on an emulator in CI
- [x] Step 3 (V887_4): `POST /{id}/send-back`, answers, in-app notifications, time to quote; in the app the question, "Correct the
  measurements" on a sent job, and notices. Tests `SalesMeasurementIT`, `quote-time.test.ts`, `:field:testDebugUnitTest`
- [x] After the trial: `GET /sales/measurements/lists`, stone from the product list, thickness, customers on site
  (`sales:measurement:customers`, V887_7), and an easier app. Tests `SalesMeasurementIT`, `ThemeTest`, `ScreensTest`

## POS reports: profit and loss, new layout (2026-12-27; no migration)

- [x] GET /api/v1/pos/reports/profit-loss — TillProfitController.profitAndLoss (new, `pos:reports` + `sales:cost:read`);
  see `docs/spec/pos-retail.md`, "Profit and loss of the tills"
- [x] POS Reports page: reports in five areas, charts, one card of filters, tables with a fixed heading; `?tab=` as before
- Tests: `TillProfitIT`

## POS reports in another currency (2026-12-28; no migration)

- [x] GET /api/v1/pos/reports/currencies — PosReportsController.currencies (new, `pos:reports`); see `docs/spec/pos-retail.md`,
  "The POS reports in another currency"
- Tests: `PosReportCurrenciesIT`, `report-currency.test.ts`

## Rehearsal on a phone beside the web (2026-12-28; no new routes; V887_9)

See `docs/spec/pos.md`, "Rehearsal on a phone beside the web", and `docs/spec/documents.md`, "Registry seeding".

- [x] "Back to stock" for a line that took nothing out of stock; a voided sale leaves the kitchen screen
- [x] An operation refused after the right manager PIN is refused, not half recorded
- [x] Android till: *Fire* without a kitchen printer says that nothing was sent. AXEN Site Measure keeps *Step* and *Riser*
- [x] Web: the register page of a cashier, the trips of a driver, the follow-ups without a connection
- [x] The rights of the document engine only for roles that administer roles (V887_9)
- Tests: `PosRestaurantWorkflowIT`, `SyncLedgerIT`, `SyncDeviceIntegrityIT`, `DocumentsIT`, `KitchenFireTest`, `ScreensTest`,
  `cash-registers-page.test.ts`, `fleet-ui.test.ts`

## Price lists chosen at the till (ADR-S113, V887_10; 2026-12-29; no Nest counterpart)

[ADR](adr/ADR-S113-till-price-lists.md), contract in `docs/spec/pos-retail.md`, "Price lists" and "Selling below the smallest margin",
and in `docs/spec/sync.md`, "Price lists at the till". Prices are those of before until somebody chooses a list.

- [x] GET /api/v1/pos/catalog/price-lists — PosPriceListsController.priceLists (new, `pos:read`)
- [x] GET /api/v1/pos/customers/:partnerId/price-list — PosPriceListsController.ofCustomer (new, `pos:read`)
- [x] POST /api/v1/pos/orders/:id/approval — PosOrdersController.approve (new, `pos:checkout`)
- [x] GET /api/v1/pos/reports/price-list-sales — PosReportsController.priceListSales (new, `pos:reports`)
- [x] `pricelistId` on quote, order, saved lines and checkout; approval kind `price_list` wherever a bill is made
- [x] `Pricelist.tillSelectable`, set under Sales → Pricelists (*Offer at the till*)
- [x] `retail.minimumMarginRequiresApproval`: the margin floors at the tills, with the approval and the reason of a sale below cost
- [x] Retail till: the lists as buttons, prices on the tiles, one question for all approvals, an approval stays with a parked sale
- [x] Without a connection: the chosen list, and a manager's PIN checked by the till; review kind `till_approval`
- [x] Profit & Loss by price list (`GET /api/v1/pos/reports/profit-loss` → `priceLists`)
- Tests: `PosPriceListIT`, `PosPriceListApprovalIT`, `PosPriceListOfflineIT`, `PosPriceListReportIT`, `PosPriceListDatabaseIT`,
  `PosSmallestMarginIT`, `PosSaleApprovalsTest`, `TillProfitIT`, `SyncOfflineTillIT`; web `till-price-lists`, `cart-price-list`,
  `sale-approval`, `till-approval`, `offline-quote`, `session`, `report-approval`, `till-offer`

## Item check, step 0: the test app (ADR-S114; 2026-12-29; no Nest counterpart)

[ADR](adr/ADR-S114-item-check.md), app in [`android/itemcheck`](../android/itemcheck/README.md). No route, table or permission; the till
and AXEN Site Measure do not change.

- [x] AXEN Item Check: item list, eight photos of each item, scans judged on the phone without a connection, pass marks, sharing the result
- [x] Whether a phone may act as the till's Bluetooth scanner can be tried in it
- [ ] The trial in the shop. Steps 1 to 6 of the ADR start only when it has passed
- Tests: `CoreTest`, `JudgeTest`, `ShopTest`, `ScreensTest`, `ThemeTest`; on an emulator `WholeCheckTest`, `PhoneTest`

## One price system, step 2: full packs (ADR-S115, V887_12; 2026-12-30; no Nest counterpart)

[ADR](adr/ADR-S115-one-price-system.md), contract in `docs/spec/sales.md`, "Central pricing engine". No new route; off in every company.

- [x] `packPricing` on `GET|PUT /api/v1/sales/pricing/policy`; the switch under Pricing Tools → Precedence
- [x] Pack rule on normal prices and pricelists for documents, tills with and without price lists, tills and field sales without a connection
- [x] The price of the unit being sold before one per stock unit
- Tests: `PackPricingIT`, `SyncOfflineTillIT`; web `offline-quote` (the same examples, `till-prices.json`)

## One price system, step 3: the two old systems go (ADR-S115, V887_13; 2026-12-30; no Nest counterpart)

- [x] Removed: `GET|POST /api/v1/price-lists`, `GET|PUT|DELETE /price-lists/{id}`, `/crm/pricing/rules` (4 routes), `/crm/pricing/resolve`,
  `GET /sales/pricing/lists`, the pages `/price-lists` and `/crm/pricing`, permissions `price_list:manage`, `crm:pricing:read|manage`
- [x] Stays: `POST /price-lists/resolve` (`price_list:read`)
- [x] `priceRules` of `GET /crm/customers/{id}` comes from the pricelists
- [x] The same rule twice on a list: 409
- [x] Sales orders and quotations can be saved with full packs (`priceSource` `pack_price`)
- Tests: `OnePriceSystemMigrationIT`, `PriceListIT`, `CentralPricingIT`, `SalesPricingIT`, `SalesPricingToolsIT`, `PackPricingIT`, `CrmSuiteIT`

## One price system, step 4: price history (ADR-S115, V887_14; 2026-12-30; no Nest counterpart)

- [x] `GET /api/v1/sales/pricing/history` (`productId`, `variantId`, `listId`): also the prices of products, variants and packs; adds person, unit,
  variant, currency and list name
- [x] Pricing Tools → History in words, with a choice of the product
- Tests: `PriceHistoryIT`; web `price-history`

## One price system, step 5: the price table of a product (ADR-S115; 2026-12-30; no Nest counterpart, no migration)

- [x] `GET /api/v1/sales/pricing/product-prices`; `listPrices` and `variantPrices` on `POST|PATCH /products`, all or nothing
- [x] `pricelistId` and `madeOf` on `POST /sales/pricing/resolve`; a rule for a unit that does not convert: 400
- [x] Product page, "Pricing & UOM": the table, special rules, "Check a price"; the rule window has a unit
- [ ] Looked at in a browser with DEMO
- Tests: `ProductPricesIT`; web `price-table-model`

## Controls at the till (2026-12-30; no Nest counterpart, no migration)

Contract in `docs/spec/pos-retail.md`, "Controls at the till". Every switch is off until a company turns it on.

- [x] The cash difference that needs a manager is a setting of the company
- [x] `removalsRequireApproval`, `idleLockMinutes`, `registeredTillsOnly` on `GET|PATCH /api/v1/pos/settings`
- [x] `POST /api/v1/pos/override/discard-refused-sale`, `POST /api/v1/sync/dead-letters/:id/book-into-shift`
- [x] Alerts `pos_sales_refused` and `shift_not_reconciled`; separation-of-duties pair `pos_refund_approval`; rules for new PINs
- [x] After the licence ends a shift that is open can still be closed
- [ ] Looked at in a browser as cashier and as manager
- Tests: `PosTillControlsIT`, `PinRulesTest`, `LicenseFinishWorkRoutesIT`, `SyncCashCloseIT`, `PosCreditLimitIT`; web `till-controls`,
  `retry`, `retail-extras`, `offline-queue`, `blind-close`, `tender-accounts`
