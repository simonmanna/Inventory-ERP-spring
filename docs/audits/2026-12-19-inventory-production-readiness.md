# Inventory: production readiness, 2026-12-19

Branch `phase/INV-prod`, from `origin/main` 12ae46d2 (the version that runs on the demo server).
Setting up the server: [runbook](../runbooks/inventory-production-server.md).

## Verdict

**The software is ready for a first production site, once this branch is merged.** Going live is a separate decision:
the new server does not exist yet, and the items under [Before go-live](#before-go-live) belong to the owner.

| Question | Answer | Proof |
|---|---|---|
| Can stock, cost or accounts come out wrong? | None found after the fixes | Rehearsal on a copy of the live data: integrity green and stock equal to the accounts after every flow |
| Can a person do their work on the screens? | Yes | B1 to B10, and the opening import (C1) |
| Can people see or do what they should not? | The gaps found are closed | A1, A3, A10, with a test for each |
| Is there a server, backup and recovery? | **Not yet** | Steps in the runbook |

Chosen scope: a new production server; retail and liquor, restaurant, wholesale, manufacturing; up to about 2,000
products and a few hundred movements a day.

## What was found and fixed

P1 = blocks go-live. P2 = wrong result in a real case. P3 = smaller. Every backend fix has a test that failed first,
unless the row says otherwise.

### Found by the rehearsal

| # | Sev. | Problem | Fix | Proof |
|---|---|---|---|---|
| C1 | P1 | In a new company nobody could load opening stock from the screen. Separation of duties is on from the start and refused everyone who had previewed the file, but the screen previews before every import | Only the first person to preview counts as the maker. A second person opens the same file, checks it and imports it | `IprReview1IT` R1-5; rehearsal |

### Backend

| # | Sev. | Problem | Fix | Proof |
|---|---|---|---|---|
| A1 | P1 | Cost visibility on stock documents | Creating, approving or cancelling a stock document answers costs only to users with the cost permission | `IprBranchScopeCostIT` |
| A2 | P2 | A direct sale with a warehouse on a line took the goods from the header warehouse | One delivery per warehouse | `DirectSaleIT`; rehearsal |
| A3 | P2 | Branch limits on a sales line's warehouse | A line, change request or delivery accepts only warehouses inside the user's data access. A copied order leaves any other warehouse empty | `DirectSaleIT` |
| A4 | P2 | The till refused to bill goods that were already issued | Lines already issued are not checked again; lines added later are | `OrderCancelStockIT` |
| A5 | P2 | Suspected deadlock between a direct sale and an invoice | **Not reproduced** in 10 forced rounds. No code change; the test stays | `IipLockOrderRaceIT` |
| A6 | P2 | A recipe or combo could be saved without its variant: the sale was paid but stock was not issued | Refused on save. Old ones are listed on the integrity page (`recipe_variant_missing`) | `PosRecipeVariantIT` |
| A7 | P2 | A reorder alert could stay "requested" forever and silence its rule | It can be closed with a reason, and opens again when its order, production or transfer brings no more goods | `IprStockControlsIT`, `ReplenishmentIT`, `ReplenishmentMrpIT` |
| A8 | P1 (rental) | Returning 3 of 5 units closed the rental; one inspection could move a line twice | The rental stays open until all units are back; a repeated line is refused. The return screen offers what is still out | `RentalStockLifecycleIT`, `still-out.test.ts` |
| A9 | P2 | Goods-in-transit accounting could be switched while goods were on the road | Refused until the transfers are received, for the setting and its account | `IprStockControlsIT`; rehearsal |
| A10 | P3 | Ledger pages could repeat rows; the count list hid counts; branch limits on approvals and reversals; a repeated pick, task or wave | Fixed | `IprBranchScopeCostIT`, `IprStockControlsIT` |

### Screens

| # | Sev. | Problem | Fix |
|---|---|---|---|
| B1 | P1 | A lost answer followed by a retry could post direct stock twice (also counts, opening stock, product import, credit notes) | The retry keeps its key, so it posts once |
| B2 | P1 | Location lists stopped at 25 in ten places | Every location is listed |
| B3 | P1 | A count with a serial-number difference could not be submitted | The count line asks for the missing or found serial numbers |
| B4 | P2 | Typed counts were lost without a question | Asks first, also when leaving the page |
| B5 | P2 | Reservations and pick orders had no variant; a pick order took one line | Variant picker, several lines |
| B6 | P2 | No serial numbers on direct stock; no lot on transfers and adjustments | Added |
| B7 | P2 | Stock-out documents had no screen | **Stock Issues** (`/inventory/stock-outs`) |
| B8 | P2 | Bins could not be edited, adjusted or moved; picks could not be cancelled or partly completed | Added to the Warehouse page |
| B9 | P2 | Supervisors could not tell that an approval was needed | The approver fields show; categories are readable |
| B10 | P3 | Count search, pack barcodes on transfers, rounding, blank errors, dates | Fixed |

### Left as they are

- **A retry after an edit.** If an answer is lost and the user changes the form before sending again, it is a new
  request. The screen warns first. The whole application works this way.
- **More than three decimals.** Deliveries hold three, so a sale of 2.3454 leaves 0.0004 open. Not new.
- **An offline order for a warehouse outside the seller's branches** is refused when the device syncs and shows among
  its failed records.
- **Size.** Reports are not paged, and some lists are built for a few thousand products. Look again before about 10,000.
- **Languages.** Most inventory phrases have no Amharic or Arabic text; users see English.

## Checks

Run on 2026-12-19 on this branch. The full Gradle build did **not** run locally; CI runs it on the pull request.

| Check | Result |
|---|---|
| Wide regression: inventory, sales, till, fleet, rental, manufacturing, procurement, costing, sync | 351 classes, 2,304 tests, 9 failed. All nine explained and green on the rerun (below) |
| Architecture and module rules | 8 of 8 |
| Web: type check, lint, phrases, unit tests | No errors; 533 tests |
| Data checks on a restored copy of the demo server's data | Only known demo leftovers |
| Wholesale rehearsal: new company, 26 warehouses, lots, serials, transfers, reservations, sales, counts | 18 of 18 |
| Manufacturing rehearsal: issue, partial output, scrap, shortage | 9 of 9 |
| Retail and restaurant drills on the copy | 10 of 10; 20 of 22 (two skipped: they need two servers or kill the API) |
| Integrity and stock against the accounts, after every flow | Green, difference 0. The largest company: 813,431,896.36 on both sides |
| A lost answer, then a retry, in the browser | Posted once, same key |
| Opening stock by two people, in the browser | First person refused; second person imported; run *Reconciled* |
| Serial count and Stock Issues, in the browser, with a supervisor's role | Pass. The maker is refused; a second person posts |
| Backup, then restore into an empty database | 941 tables and 69,979 rows identical; trial balance and stock value identical |
| Independent review of the changes | Two reviews; every finding fixed or listed above |

The nine failures of the long run:

| Class | Failed | Cause | Rerun |
|---|---|---|---|
| `AccountingIT` | 1 | Accounts left in the shared test database by other classes | Green on a fresh database |
| `SyncBranchRelayIT` | 4 | The same: a crowded shared database. Sync is not changed here | Green on a fresh database |
| `ManufacturingReadyIT` | 1 | The local test run used a database login that may not create triggers | Green with the right login |
| `ReplenishmentMrpIT` | 1 | A new test took requests left by other classes | Test fixed, green |
| `InventoryIT` | 1 | Expected direct stock to refuse serial numbers, which B6 adds | Test updated, green |
| `RentalIT` | 1 | Expected a fully returned rental to stay "partially returned", which A8 changes | Test updated, green |

Not tried: scanners, scales and printers, two API servers, and real staff (items 6 and 7 below).

## Before go-live

| # | Item | Who |
|---|---|---|
| 1 | Merge this branch | Owner |
| 2 | The new server, its domain name, and a place for backups outside it | Owner |
| 3 | Settings per company: costing method, negative stock, approval rules, who receives alerts | Owner and finance |
| 4 | Till roles (Cashier, Waiter, Supervisor, Kitchen): a new company does not get them (runbook, step 5) | Owner |
| 5 | Sign-off of the 20 open items of the inventory register, and the reviewer step | Owner and reviewer |
| 6 | A trial with real staff, scanners, scales and printers | Owner |
| 7 | One restore from the outside backup on the new server, before the first sale | Operations |

**Go** when all seven are done and the integrity page is green after the opening stock. **No-go** if any check on that
page fails, stock and accounts differ, or the restore has not been done.
