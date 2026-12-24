# Fixed assets — `fixedasset`

| | |
|---|---|
| Phase | P7 |
| Nest source | `reference/nest-api/src/modules/fixed-asset` |
| Routes | 54 — full table: [generated/fixedasset.md](generated/fixedasset.md) |
| Feature flag | `ENABLE_ASSETS` |
| Java package | `com.inventoryerp.fixedasset` |

## Purpose

Asset register with categories, acquisition, assignment, check-in/out, depreciation runs and posting, disposal, inspections, insurance, maintenance, repairs, revaluations, transfers, warranties, dashboard.

Side menu: section **Assets & Maintenance**, next to Repair & Maintenance (2026-12-24; before, under Finance and
Accounting).

## Functional areas

| Area | Endpoints / scope |
|---|---|
| assets | CRUD, search, by-code, by-barcode, restore |
| sub-resources | `/fixed-assets/:assetId/*` (12 kinds) |
| dashboard | `/fixed-assets-dashboard/*` |
| categories | `/asset-categories` |

## Business rules to reproduce exactly

1. Depreciation methods and GL posting must match the Nest depreciation service exactly. A run posts
   `Dr depreciation_expense / Cr accumulated_depreciation` on the first day of the period, and only when
   `postEntries` is true. An entry that is already posted is never posted again.
2. Disposal **records** `gainLoss = disposalValue − currentValue` and `bookValueAtDisposal`. It then sets the asset
   to `disposed` with `currentValue = 0`. Nest posts **no** GL entry for a disposal, a revaluation or an
   acquisition. (This doc used to say "Disposal posts gain/loss"; the Nest code wins.)

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

—

## Scheduled jobs

—

## Notes and pitfalls

- No Nest specs — write tests from the service logic.

## Porting checklist

- [ ] Read every file under "Source files to port" in the generated spec
- [ ] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [ ] DTO records with Bean Validation mirroring class-validator rules
- [ ] Services: rules above + verbatim errors + same transaction/locking boundaries
- [ ] Controllers: same paths/verbs/status/permissions/response shapes
- [ ] Events published/consumed as in Nest
- [ ] Jest specs ported; integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/fixedasset-*.json` — zero unexplained diffs
- [ ] Web screens for this module work against Spring (no console errors)
- [ ] `docs/PORT_STATUS.md` updated

## Deviations

- **Company time zone ([ADR-S105](../adr/ADR-S105-company-time-zone.md), awaiting owner approval).** Depreciation
  months, the age analysis and the lists of what is coming use the company's day. Maintenance due today and a warranty
  ending today stay listed today; Nest compared them with the current minute and dropped them.

1. `GET /fixed-assets?sortBy=<x>` with a field that does not exist answers **400** `Invalid sortBy field: x`. Nest's
   answer comes from a Prisma validation error (500). Spring builds JPQL from the field name, so it has to reject
   unknown fields.
2. Depreciation maths runs on `BigDecimal` at 20 significant digits instead of JS doubles. The values stored in the
   `Decimal(18,6)` columns are the same apart from last-digit rounding edge cases.

3. ADR-S074 (extension): assets created by a CIP capitalisation (`AssetCapitalisationService`, called by the projects
   module) are `active`, acquisition method `constructed`, with no acquisition record and no `asset_acquisition`
   approval gate (the projects capitalisation is the control). Their new `Asset.inServiceDate` column (V506) makes a
   depreciation run skip periods before the in-service month. Assets without an in-service date are unaffected.
   Reversing a capitalisation soft-deletes its assets. It is refused once depreciation, or any other movement of the
   asset ledger, is posted. Since ADR-S103 (item 5) the asset JSON carries `inServiceDate`, `POST/PATCH
   /fixed-assets` accept it, and the capitalisation debits the category's cost account.

4. R14 (deviation from Nest): depreciation methods do what they say, and a run cannot leave the register ahead of
   the ledger. ADR-S103 (item 5) replaced the formulas below: each charge now starts from the ledger's book value,
   and usage locks once the month's depreciation is posted (drafts do not lock it).
   - `units_of_production` charges `(cost − residual) × units used in the month / Asset.totalUnits`, stopping at the
     residual value (after an impairment: carrying amount less residual over the units still to come). Nest fell
     back to straight line. Usage is recorded per month with `POST /fixed-assets/:assetId/depreciation/usage
     {period: YYYY-MM, units ≥ 0, notes?}` (`asset_depreciation:run`; upsert, refused with 400 once that month is
     depreciated) and listed by `GET .../depreciation/usage` (`asset_depreciation:read`). An asset without
     `totalUnits` or without usage for the month is skipped, logged and listed under `skipped` in the
     `fixed_asset.depreciation_run` event; it is never depreciated on straight line. `totalUnits` (> 0) is accepted
     on `POST/PATCH /fixed-assets` and rendered on the asset.
   - `declining_balance` uses `AssetCategory.decliningFactor` (annual rate = factor / years; default 2.0, so
     existing schedules are unchanged; must be > 0, typically 1.5). `double_declining` is always 2×.
   - Each asset of a run is one transaction: its entry, its new book value and, with `postEntries`, its journal
     entry commit together. A failed GL post rolls the asset back (no entry, book value unchanged) and is logged and
     reported under `skipped`; the run continues with the next asset. Nest committed each step separately and left
     the entry unposted. The run response stays the list of entries created; a posted entry now shows
     `isPosted: true` and its `journalEntryId`.
   - Migration `V517__depreciation_methods_usage.sql` (`AssetCategory.decliningFactor`, `Asset.totalUnits`,
     `AssetUsage`).

5. **ADR-S103 (owner decisions D1–D4, 2026-12-08): the register always equals the GL.** This fixes the eleven
   findings F1–F11 of the 2026-12-08 readiness review. The full rules are in
   [ADR-S103](../adr/ADR-S103-fixed-asset-ledger.md). In short:
   - **Ledger.** `AssetBookEntry` (V840, back-filled by V841) holds every movement of an asset's book value. It is
     append-only. `Asset.currentValue`, `fa.register`, `fa.reconciliation` and integrity check I10 come from it. The
     asset JSON adds `capitalised` and `inServiceDate`; `GET /fixed-assets/:id` adds `book`.
   - **On the books or register-only.** Only an asset on the books depreciates and posts. An acquisition, a CIP
     capitalisation or the go-live import puts it there. A register-only asset's disposal is a status change with no
     journal, and it cannot be revalued or impaired.
   - **Depreciation.** It continues while the asset is idle, under maintenance or in repair; only disposal stops it
     (D1). The in-service month is charged in full and the disposal month is not (D2).
     - Drafts never move the book value, and only months that have ended are posted.
     - A future month is refused.
     - A run catches up month by month.
     - A posted month's journal is dated at the month end, or today when that period is closed.
     - Declining balance switches to straight line once straight line charges more.
   - **Disposal (D3).** It first posts the depreciation due before the disposal month. Proceeds follow `proceedsMode`:
     - `cash` (the default): to `proceedsAccountId`, or the default cash account when none is given;
     - `invoice`: to the asset disposal clearing account, with a draft customer invoice for `buyerId` (and `taxId`,
       optional).
   - **Revaluation (D4).** By elimination. The surplus moves to retained earnings on disposal.
   - **Refused:**
     - deleting an asset on the books (dispose of it instead);
     - removing an acquisition once the asset has other movements;
     - creating an asset as disposed;
     - `PATCH` of the status to or from `disposed`;
     - on the books, `PATCH` of the cost or current value, a move to a category with other GL accounts, or a new
       `inServiceDate` after depreciation is posted;
     - every record on a disposed asset (assignment, check-out, maintenance, repair, transfer, revaluation,
       impairment).
   - **New routes (9).**
     - `POST /fixed-assets/depreciation/preview` and `/run`;
     - `POST /fixed-assets/:assetId/depreciation/:id/reverse`;
     - `POST /fixed-assets/:assetId/revaluations/:id/reverse`;
     - `POST /fixed-assets/:assetId/disposal/reverse`;
     - `POST /fixed-assets/import/preview` and `POST /fixed-assets/import`;
     - `GET /fixed-assets/import/batches` and `POST /fixed-assets/import/batches/:id/reverse`.

     Permissions and status codes are in the ADR.
   - **Idempotency.** `Idempotency-Key` is required on every money route. Each route keeps its status code.
   - **Category GL accounts.** `assetAccountId`, `accumulatedDepreciationAccountId` and
     `depreciationExpenseAccountId` must each be an active, postable account. They cannot change while assets of the
     category are on the books. The categories tree lists only the organization's live children.
   - **Acquisition.** It may carry `currencyId` and `exchangeRate`. With `costAlreadyPosted`, it records cost that
     another document already posted and writes no journal.
   - **Typed `PATCH` bodies** for insurance, maintenance, repairs and warranties. A maintenance `status` is one of
     `scheduled`, `in_progress`, `completed`, `cancelled`; a repair `status` is one of `pending`, `in_progress`,
     `completed`, `cancelled`. Nest accepted any value.
   - **Maintenance and repair status.** Cancelling the last open maintenance job or repair returns the asset to
     `active`, as completing it does. Nest did this only on completion.
   - **Restore.** `PATCH /fixed-assets/:id/restore` restores a soft-deleted asset; Nest always answered 404.
   - **Maintenance lists.** Maintenance alerts and the upcoming-maintenance list leave out disposed and deleted
     assets.
   - **Close checklist.** `depreciation_posted` counts the assets whose depreciation through the period end is not
     posted. It stays advisory.
   - **Tests:**
     - `FixedAssetReadinessIT`: F1–F11, D1–D4, the import, the corrections, and cancelled jobs;
     - `FixedAssetIT`: authorization matrix 68;
     - `FixedAssetReconciliationIT`;
     - `GlAutomationIT.impairmentLifecycle`;
     - `Acc0FixedAssetIT`;
     - `AssetAndDrawerIntegrityIT` (I10);
     - `DepreciationCalculatorTest`.

## Same as Nest, kept on purpose

- `period/:period` and `run` ignore the `:assetId` path segment. A run targets one asset only through `body.assetId`.
- `DELETE /asset-categories/:id` with live assets answers **404** `Cannot delete category with N assigned assets`.
- The approval gates (`asset_acquisition`, `asset_transfer`, `asset_revaluation`, `asset_disposal`,
  `depreciation_run`) commit their request row before the 403 / 400. This matches Nest, which runs without a
  transaction.

## Status

54/54 Nest routes, plus 14 Spring-native routes:
- 3 for impairment (ADR-S073);
- 2 for usage (R14);
- 9 from ADR-S103.

The controllers are `AssetController`, `AssetCategoryController`, `AssetRecordsController`,
`AssetDepreciationController`, `AssetDashboardController`, `AssetImpairmentController`, `DepreciationRunController`
and `AssetImportController`. Tests:
- `DepreciationCalculatorTest`: every method, salvage floor, short lives, declining factor and its switch to straight
  line, units of production.
- `FixedAssetIT`: categories and tree, register CRUD, lookups and restore, depreciation run and catch-up, idempotent
  period, balanced GL post, lifecycle sub-records and status transitions, disposal gain/loss, dashboards,
  validation, tenant isolation, and the authorization matrix (68).
- `FixedAssetReadinessIT` (ADR-S103): one test per finding F1–F11 and decision D1–D4, the go-live import, the
  corrections, the reconciliation tie, and the close check.

**Production readiness (2026-12-08).** The review of main 256d6c4c found the module not ready. The fixes are in
ADR-S103. Left before go-live:
- owner sign-off of the ⚑ items in the ADR;
- a browser check of the new screens on DEMO;
- a read-only run of the reconciliation on the live data after V841.

Parity scenarios have not yet been run against Nest.

## ADR-S073 impairment (extension)

`GET /fixed-assets/:assetId/impairments` (`fixed_asset:read`) returns the carrying amount, the accumulated impairment,
the reversal headroom and the history. Two routes post, both with an Idempotency-Key and `fixed_asset:impair`:
- `POST /fixed-assets/:assetId/impairments {recoverableAmount, date?, reason?}`;
- `POST .../impairments/reversal`.

Table: `AssetImpairment` (V503).

- Straight-line depreciation after an impairment spreads the new carrying amount over the remaining life.
- A reversal is capped at the carrying amount the asset would have had without impairment.
- Disposal clears the accumulated impairment.

Details: [accounting.md § ADR-S073](accounting.md#adr-s073-gl-automation) and
[ADR-S073](../adr/ADR-S073-recurring-deferrals-bank-rules-impairment.md). Test: `GlAutomationIT.impairmentLifecycle`.

