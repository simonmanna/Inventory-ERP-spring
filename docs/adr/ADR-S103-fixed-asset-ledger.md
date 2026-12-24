# ADR-S103 — Fixed-asset ledger: the register always equals the GL

- Status: **accepted** (owner decisions 2026-12-08, after the fixed-asset readiness review of main 256d6c4c found the
  module not production-ready: 11 defects reproduced on Testcontainers, F1–F11).
- Extends: ACC-5 (fixed-asset GL lifecycle), ADR-S073 (impairment), ADR-S074 (CIP capitalisation), R14 (depreciation
  methods). Replaces several Nest-parity behaviours (see *Deviations*).
- Migrations: **V840** (ledger, columns, guards) and **V841** (back-fill from the GL and the documents).

## Context

The register (`Asset.currentValue`, the depreciation rows) and the general ledger were written by separate code
paths, and nothing kept them equal. Normal actions made them drift: a revaluation was erased from the register by
the next depreciation run (F1); scheduling maintenance stopped depreciation (F2); an asset entered at its net book
value was reset to cost (F3); a free-text period posted a month twice (F4); disposing of, or deleting the acquisition
of, an asset credited cost that was never (or no longer) in the GL (F5, F6); a deleted asset kept its GL cost (F7);
capitalised freight was never depreciated (F8); a disposed asset could be revalued or revived (F9, F11); unposted
depreciation made the register and GL disagree at disposal (F10). There was no way to run depreciation from the app,
no go-live path for existing assets, and no correction path.

## Owner decisions (sign-off)

| # | Question | Decision | Approved treatment | Approver | Date |
|---|---|---|---|---|---|
| D1 | Depreciate while idle, under maintenance or in repair? | Yes | IAS 16.55: depreciation stops only on disposal (derecognition). `under_maintenance`, `in_repair`, `reserved`, `lost_stolen` are operational statuses with no accounting effect. | Owner | 2026-12-08 |
| D2 | Month convention | Month-end rule | A month is charged if the asset is held at its end: the in-service month is charged in full, the disposal month is not. | Owner | 2026-12-08 |
| D3 | Disposal proceeds | Bank/cash or invoice the buyer | Cash sale: the bank / cash account picked on the disposal. Credit sale: proceeds to the *asset disposal clearing* account; a draft customer invoice for the buyer, with its line on that account, clears it. | Owner | 2026-12-08 |
| D4 | Revaluation method | Elimination | IAS 16.35(b): accumulated depreciation (and impairment) is eliminated against cost; the asset is carried at the revalued amount and depreciated over its remaining life; the remaining surplus moves to retained earnings on disposal (IAS 16.41). | Owner | 2026-12-08 |

## Decision

1. **Asset ledger (`AssetBookEntry`, V840).** Every movement that changes an asset's book value writes one row in the
   same transaction as its journal entry. Kinds: `capitalisation`, `cost_adjustment`, `opening` (go-live import),
   `depreciation`, `impairment`, `impairment_reversal`, `revaluation`, `disposal`, and `reversal` (the reversing row
   of any of them: `reversalOfId` links it, the reversed row gets `reversedAt`). A row holds the deltas of the gross
   carrying amount (`gross`), accumulated depreciation (`depreciation`), accumulated impairment (`impairment`),
   revaluation surplus (`surplus`) and the revaluation loss taken to profit that a later increase reverses first
   (`lossInProfit`). It also holds the months and units charged, its date and month, the journal entry, the accounts
   used, and `seq`, which orders rows written at the same instant. The table is append-only, enforced by a trigger:
   an update may only stamp `reversedAt` once, and rows are never deleted. Book value = gross − depreciation −
   impairment. Every movement rewrites `Asset.currentValue` from the ledger. The register report, the reconciliation
   and integrity check I10 sum the ledger per account as of a date.
2. **Capitalised or register-only.** `Asset.capitalised` says whether the asset is in the GL.
   - What capitalises it: an acquisition record, a CIP capitalisation or the go-live import.
   - A register-only asset is for custody tracking. It never depreciates and never posts, its disposal is a status
     change with no journal, and revaluation and impairment refuse it.
   - With the fixed-asset module on, a capitalised expense on an account the register carries (the
     `fixed_asset_valuation` mapping or a category's cost account) debits *asset clearing* (`suspense`). The asset's
     acquisition record (Dr cost / Cr asset clearing) then moves it to cost, so the GL never holds cost with no asset
     behind it.
   - `costAlreadyPosted` on an acquisition records an asset whose cost another document already debited to its cost
     account. It writes the ledger row with no journal entry.
3. **Depreciation engine (`DepreciationCalculator`).** The monthly charge comes from the ledger: book value, residual,
   and the months and units used.
   - Straight line: `(book value − residual) / months left`.
   - Declining balance: `book value × factor / years / 12`, switching to straight line once straight line charges
     more, so the asset reaches its residual at the end of its life. `double_declining` uses factor 2.
   - Units of production: `(book value − residual) × units of the month / units still to come`.
   - Manual: no charge.

   The last month of the life takes whatever is left above the residual. Charges are rounded to the base currency's
   decimals and never take the book value below the residual. Revaluations, impairments, cost adjustments and
   changes of estimate (life, residual) apply prospectively, because every charge starts from the current ledger. The
   base is the capitalised cost, which includes freight, installation and other costs (F8).
4. **Months.**
   - `period` is `YYYY-MM` and never a future month.
   - A run catches each asset up month by month, from its next due month through the period. It never starts before
     the in-service month: `inServiceDate`, else the capitalisation date (D2). Units of production stops at the first
     month without usage.
   - Only months that have ended are posted; the current month stays a draft. Drafts (`postEntries` false) never move
     the book value. The next run refreshes them, and they are posted month by month in order.
   - A posted month's journal is dated at the month end, or today when that period is closed.
   - A month with a zero charge still writes its ledger row, so it counts as depreciated.
   - An asset is depreciated through the latest month of its live `depreciation`, `opening` and `revaluation` rows.
   - `POST /fixed-assets/depreciation/preview` shows what a run would charge and writes nothing.
     `POST /fixed-assets/depreciation/run` runs every capitalised asset (or one), one transaction per asset. A failed
     asset is listed under `skipped` and the run continues.
5. **Lifecycle guards.** Every money operation locks the asset row and checks its state again.
   - Only a disposal makes an asset `disposed`. An asset cannot be created as disposed, and `PATCH` cannot set or
     clear the status; reversing the disposal brings the asset back.
   - A disposed asset cannot be revalued, impaired, depreciated, assigned, checked out, maintained, repaired or
     transferred. Its cost, residual, life, category, total units and in-service date cannot change. Completing or
     cancelling a maintenance job or repair never revives it (F11).
   - A disposal first posts the depreciation due through the month before the disposal month (D2). A revaluation
     first posts it through the month of its date when that date is a month end, else through the month before. An
     impairment or its reversal needs that depreciation already posted, because posting it needs the run's own
     permission and approval. All three are refused when a later month is already posted.
   - Deleting an asset on the books is refused: dispose of it instead (F7).
   - Removing an acquisition is allowed only while its capitalisation and cost adjustments are the asset's only
     movements.
   - Once the asset is on the books, `PATCH` cannot:
     - change the cost or current value;
     - move the asset to a category with other GL accounts;
     - change `inServiceDate` once depreciation is posted.

     An edit to the acquisition cost posts a cost adjustment.
   - A CIP or imported asset cannot be capitalised again by an acquisition.
   - A cancelled maintenance job or repair, like a completed one, returns the asset to `active` when no other job is
     open.
6. **Corrections.** Each correction reverses the journal entry and writes reversing ledger rows. It is refused when a
   later movement depends on what it would undo.
   - The latest posted depreciation month: `POST /fixed-assets/:assetId/depreciation/:id/reverse`. Later drafts are
     dropped.
   - The latest revaluation: `POST /fixed-assets/:assetId/revaluations/:id/reverse`.
   - A disposal: `POST /fixed-assets/:assetId/disposal/reverse`. It cancels the buyer's invoice while that is still a
     draft (a posted invoice must be credited first) and gives the asset back its earlier status.
   - A go-live import batch: `POST /fixed-assets/import/batches/:id/reverse`, while none of its assets has moved.
   - A CIP capitalisation (projects module): refused once one of its assets has depreciation or another movement.

   For `asset_depreciation`, `asset_revaluation`, `asset_disposal` and `asset_import` entries, the generic reversal
   (`SubledgerSources`) names these routes instead of offering a free journal correction.
7. **Controls.**
   - `Idempotency-Key` is required on every money route:
     - acquisition `POST` and `DELETE`;
     - revaluations and their reversal;
     - disposal and its reversal;
     - impairments;
     - depreciation runs, posts and reversals;
     - the import and its reversal.
   - The `depreciation_run` approval covers runs that post, not only single posts: one request per month and scope,
     for the amount posted.
   - The import passes the `asset_acquisition` gate.
   - The period-close check `depreciation_posted` counts the depreciable assets whose depreciation through the period
     end is not posted. Before, it counted only unposted draft rows, so a month that was never run passed. It stays
     advisory, as B5 made it (owner-approved 2026-11-24): closing is not blocked.
8. **Accounts.**
   - An asset category may name its cost, accumulated-depreciation and depreciation-expense accounts; without them
     the account mappings apply. Each must be an active, postable account of the organization.
   - The accounts cannot change while the category has capitalised assets on the books, and an asset on the books
     cannot move to a category with other accounts.
   - A CIP capitalisation debits the category's cost account.
   - Depreciation, disposal and revaluation journals carry the asset's branch.
   - Disposal proceeds follow D3. The clearing account is `ASSET-DISPOSAL-CLEARING` (mapping
     `asset_disposal_clearing`), created on first use.
9. **Go-live import.**
   - `POST /fixed-assets/import/preview` validates the file. The file gives the balance date (`openingDate`), the
     last month the accumulated depreciation covers (`depreciatedThrough`), `costAlreadyPosted` and at most 500 rows.
     Each row holds the asset code, name, category, cost, accumulated depreciation, in-service date, useful life in
     months, residual, months used, total and used units, serial number, location, branch and description. The
     preview returns the rows with their errors, the totals, the journal it would post, and a `previewToken`: a
     SHA-256 hash of the organization, the file and the categories and accounts it resolves.
   - `POST /fixed-assets/import` needs that token and `approve: true`, and validates the file again. A file already
     imported is refused (400), and so is one whose file, categories or accounts changed since the preview (409).
   - The import creates the assets (on the books, in service) with one `opening` ledger row each. Unless
     `costAlreadyPosted` is set, it also posts one journal at the balance date: Dr cost and Cr accumulated
     depreciation per account and branch, and Cr retained earnings for the net book value. In a company that has set a
     cut-off date ([ADR-S108](ADR-S108-opening-balances-and-migration.md)) the credit goes to Opening Balance Equity
     instead, the entry carries the balance date, and the opening date cannot lie before the cut-off date.
   - `GET /fixed-assets/import/batches` lists the imports.
10. **Foreign currency.** An acquisition may be in a foreign currency, with `currencyId` and `exchangeRate` (base
    units per unit). Its costs are converted at that rate; the ledger and depreciation are in the base currency.
11. **Reports.** `fa.register` and `fa.reconciliation` read the ledger as of the report date.
    - The register shows each asset's in-service date (its purchase date when it has none), whether it is on the
      books, its cost, accumulated depreciation and impairment, and net book value. Disposed assets are shown on
      request (`includeDisposed=yes`).
    - The reconciliation compares the register with the GL for each cost and accumulated-depreciation account, and
      keeps the overall `COST` / `ACC` / `NBV` rows and their ties.

## API changes

New routes (9; the authorization matrix of the module goes from 59 to 68):

| Route | Permission | Status | Idempotency-Key |
|---|---|---|---|
| `POST /fixed-assets/depreciation/preview` | `asset_depreciation:read` or `:run` | 200 | — |
| `POST /fixed-assets/depreciation/run` | `asset_depreciation:run` | 201 | required |
| `POST /fixed-assets/:assetId/depreciation/:id/reverse` | `asset_depreciation:approve` | 201 | required |
| `POST /fixed-assets/:assetId/revaluations/:id/reverse` | `fixed_asset:update` | 201 | required |
| `POST /fixed-assets/:assetId/disposal/reverse` | `fixed_asset:dispose` | 201 | required |
| `POST /fixed-assets/import/preview` | `fixed_asset:create` | 200 | — |
| `POST /fixed-assets/import` | `fixed_asset:create` | 201 | required |
| `GET /fixed-assets/import/batches` | `fixed_asset:read` | 200 | — |
| `POST /fixed-assets/import/batches/:id/reverse` | `fixed_asset:delete` | 201 | required |

Changed requests and responses:
- `POST /fixed-assets`, `PATCH /fixed-assets/:id`: `inServiceDate`.
- `POST /asset-categories`, `PATCH /asset-categories/:id`: `assetAccountId`, `accumulatedDepreciationAccountId` and
  `depreciationExpenseAccountId`.
- Acquisition: `currencyId`, `exchangeRate` and `costAlreadyPosted`.
- Disposal: `proceedsMode` (`cash` | `invoice`), `proceedsAccountId`, `buyerId` and `taxId`; `disposalValue` ≥ 0.
- Revaluation: `newValue` is required and ≥ 0. `previousValue` is ignored: the ledger's carrying amount is used.
- Depreciation run: `period` must be `YYYY-MM`.
- `PATCH` of insurance, maintenance, repairs and warranties: typed and validated. A maintenance `status` is one of
  `scheduled`, `in_progress`, `completed`, `cancelled`; a repair `status` is one of `pending`, `in_progress`,
  `completed`, `cancelled`.
- `GET /fixed-assets/:id` adds `book`: the balances, where depreciation stands, and the ledger movements.

## Deviations from Nest

Owner-approved 2026-12-08: D1–D4 and the fixes of findings F1–F11 ("fix all the above"). Each item below is recorded
in [spec/fixedasset.md § Deviations](../spec/fixedasset.md#deviations).

1. Depreciation follows D1 and D2. Only capitalised assets depreciate, from their in-service month. Drafts never move
   the book value. Only ended months post, never a future month, and a run catches up month by month.
2. The register is the ledger. `currentValue`, `fa.register`, `fa.reconciliation` and I10 come from it.
3. Disposal: D3 proceeds and the catch-up of depreciation. A register-only asset's disposal posts nothing.
4. Revaluation: D4. A disposed or register-only asset cannot be revalued.
5. Lifecycle refusals: delete, acquisition removal, `PATCH` of an asset on the books, and a disposed asset's records.
6. The correction routes and the go-live import.
7. `Idempotency-Key` is required on the money routes. Each route keeps its status.
8. `PATCH /fixed-assets/:id/restore` restores a deleted asset. Nest matched live rows only, so it always answered 404.
9. Category accounts, validated. The categories tree lists only live children of the organization.
10. Maintenance alerts and the upcoming-maintenance list leave out disposed and deleted assets.
11. The `depreciation_posted` close check counts the assets whose depreciation is not posted (still advisory).

**Awaiting owner sign-off.** These are choices made while fixing the findings; the owner has not yet reviewed them.
- ⚑ Declining balance switches to straight line once straight line charges more. Without the switch, the last month
  of the life would take a large catch-up charge.
- ⚑ With the fixed-asset module on, a capitalised expense on a register cost account debits asset clearing, and the
  acquisition moves it to cost. Before, it debited the cost account directly. Recording the acquisition afterwards
  then posted the cost a second time, and the reconciliation showed cost with no asset behind it.
- ⚑ The typed `PATCH` bodies limit maintenance and repair `status` to the four listed values. Nest accepted any
  string.
- ⚑ Cancelling the last open maintenance job or repair returns the asset to `active`. Nest did this only on
  `completed`, so a cancelled job left the asset stuck.
- ⚑ `fa.register` now has these columns: In service, Status, On the books, Cost, Accumulated depreciation and
  impairment, Net book value, Disposed. Disposed assets are shown only with `includeDisposed=yes`.

## Migration and existing data

V841 back-fills the ledger from what the GL and the documents already hold: posted acquisition, revaluation,
disposal and impairment journals (their lines on the mapped accounts), posted depreciation rows, CIP capitalisations
and, for an asset with posted depreciation but no capitalisation journal (an opening-balance asset), an `opening` row
at its cost without a journal. An asset is `capitalised` when it has any of those. **No register value is repaired
by the migration**: where `Asset.currentValue` differs from the ledger's book value, integrity check I10 and the
reconciliation show it, and the next movement of that asset writes the ledger value. Unposted legacy depreciation rows
become drafts.

## Rollback

Before activation (deploy of the jar with V840–V841): restore the pre-deploy dump. After activation: forward fix only
(the ledger is append-only; reversals are ledger rows).
