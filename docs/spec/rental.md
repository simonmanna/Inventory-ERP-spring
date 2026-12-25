# Rental — `rental`

| | |
|---|---|
| Phase | P7 (roadmap 0.3) |
| Nest source | `reference/nest-api/src/modules/rental` |
| Routes | 47 — full table: [generated/rental.md](generated/rental.md) |
| Feature flag | `ENABLE_RENTAL` → `app.modules.rental` (controller, cron worker, lifecycles + module manifest) |
| Java package | `com.inventoryerp.rental` |

## Purpose

Hire-out of serialized and pooled assets. Renting is a second fulfilment verb: possession moves for a while, the
asset stays owned and comes back on a known date. Checkout is an internal stock transfer (RENT-STOCK → RENT-OUT,
no COGS); fees ride the POS Order → Invoice spine; the deposit is a liability sub-ledger, never an invoice line.

Side menu: parent **Rentals** in the section **Sales**, after Point of Sale (2026-12-24; before, under Manufacturing &
Production).

## Functional areas

| Area | Routes | Service |
|---|---|---|
| Catalog | `GET /rental/catalog`, `POST/PATCH/DELETE /rental/rates[/:id]`, `POST/PATCH/DELETE /rental/packages[/:id]` | `RentalCatalogService` |
| Units | `GET /rental/units`, `POST /rental/units/generate`, `PATCH /rental/units/:id`, `POST /rental/units/:id/retire` | `RentalUnitService` |
| Availability | `GET /rental/availability`, `GET /rental/availability/units` | `RentalAvailabilityService` |
| Reservations | `GET/POST /rental/reservations`, `POST /rental/reservations/:id/confirm|cancel` | `RentalReservationService` |
| Scores | `GET /rental/scores/:partnerId`, `PATCH /rental/scores/:partnerId/hold` | `RentalScoreService` |
| Agreements | `GET/POST /rental/agreements`, `GET /rental/agreements/:id`, `POST .../confirm|checkout|cancel` | `RentalAgreementService` |
| Deposits | `GET /rental/agreements/:id/deposit`, `POST .../deposit/collect|refund|forfeit` | `RentalDepositService` |
| Extensions, swaps | `GET/POST /rental/extensions`, `GET/POST /rental/swaps` | `RentalExtensionService`, `RentalSwapService` |
| Returns | `GET/POST /rental/returns`, `GET /rental/returns/:id`, `POST .../inspect|settle`, `POST /rental/damages/:id/waive` | `RentalReturnService` |
| Service orders | `GET/POST /rental/service-orders`, `POST .../complete|cancel` | `RentalServiceOrderService` |
| Reports | `GET /rental/reports/utilization|revenue|fleet` | `RentalReportsService` |
| Locations | `POST /rental/locations/bootstrap` | `RentalLocationConfigService` |

Stock + invoice mechanics live in `RentalPostingService`; JS-number arithmetic (rate bands, period units, late
fees, deposit requirement / status, trust score) in `RentalMath`.

## Business rules (as implemented by Nest, reproduced here)

1. **Availability** = candidate units − overlapping bookings. Candidates: units of the product in `available`,
   `cleaning`, `repair` (`available`, `repair` when the product has `rentalRequiresCleaning`); pooled products have
   no units, so their count is 0. Overlap: bookings `held|confirmed|active` with `startAt < endAt + rentalBufferDays`
   and `endAt > startAt` (half-open windows). `excludeSourceId` drops one agreement's own bookings.
2. **Reservations** create count-level `held` bookings (no unit) that expire after `holdMinutes`
   (`rental.autoHoldMinutes`, 60); the cron cancels them. Converting one (agreement `reservationId`) re-points its
   bookings to the agreement as `confirmed`.
3. **Agreements** freeze `termsSnapshot = {lateFeePerDay, holdMinutes, depositPolicy}`. A line's `unitRate` is the
   given one, else the highest-priority active rate band containing `rateUnits`, else 0; `lineTotal = unitRate ×
   rateUnits × quantity`. One `held` booking per line. Confirm is approval-gated (`rental_agreement`) and promotes
   bookings to `confirmed`.
4. **Checkout** (one transaction): score gate (`manualHold` or score < 50 blocks unless `overrideById`, recorded as a
   synchronous approval *before* the transaction) → RENT-STOCK → RENT-OUT transfer per line → deposit ledger +
   collection (`depositAmount` or `rental.depositPolicy`: fixed amount or `ceil(Σ lineTotal × percent / 100)`) →
   fee order + invoice (product `RENT-FEE`, else the rented product; one line per agreement line) → units
   `checked_out` (+1 `rentalCount`), bookings `active`, agreement `checked_out`.
5. **Deposits** are movements `collected|applied|refunded|forfeited` under a `FOR UPDATE` lock on the deposit row;
   available = collected − applied − refunded − forfeited; status derived by `RentalMath.depositStatus`.
6. **Extension**: `newDueAt` must be after the line's due date and the window `(dueAt, newDueAt]` free of other
   agreements' bookings; units = `ceil(span / period)` (month = 30 days), charge = `unitRate × units × quantity`
   billed through `RENT-EXTEND` when that product exists.
7. **Swap**: target unit of the same product, `available`; old unit RENT-OUT → RENT-CLEAN and `cleaning`, new unit
   RENT-STOCK → RENT-OUT and `checked_out`; a positive `priceDelta` is billed through `RENT-EXTEND`.
8. **Return**: late days `max(0, ceil((now − dueAt) / 1 day))`, late fee `lateDays × termsSnapshot.lateFeePerDay ×
   quantity`; agreement → `returned` when the return covers every line, else `partially_returned`.
9. **Inspection**: damages recorded per line; damaged lines RENT-OUT → RENT-DAMAGED and unit `damaged`, clean lines
   RENT-CLEAN → RENT-STOCK and unit `available`.
10. **Settlement**: late fees + damage charges (minus `waiveDamageIds`); deposit applied up to
    `min(available, total, depositApplied)`; when anything is left a fee invoice (`RENT-LATE` / `RENT-DAMAGE`) is
    raised; the leftover deposit is refunded (cash); agreement `closed` with its totals; bookings `completed`;
    customer score recomputed.
11. **Score** (0–100): late returns −5 (max −30), damage events −15 (max −30), lost items −20 each, cancelled
    reservations −2 (max −10), unpaid balance −2 per started 100,000 (max −10). 80+ good, 50–79 caution, < 50 blocked.

Error messages are copied verbatim from the generated spec.

## GL postings

- Every fee (checkout, extension, swap delta, settlement) is an Order (`transactionKind = rental`,
  `rentalAgreementId`) billed by `PosInvoiceService.generateInvoice` inside the rental transaction: the standard
  SALES posting (Dr receivable / Cr revenue + tax) through the posting engine. `RentalIT` asserts every one of
  these journals is balanced.
- Stock moves are `StockService.transfer` between the five virtual rental locations (source types
  `rental_checkout`, `rental_return`, `rental_inspect`).
- Deposits post **nothing** to the GL in Nest (`RentalDepositMovement.journalEntryId` is never set although the COA
  template maps `customer_deposit` 2175). **Since Wave C C7 they do** — see Deviations, "Rental deposits on the GL".

## Events

None (Nest publishes no domain events from this module).

## Scheduled jobs

`rental-housekeeping` every minute (`RentalCronWorker`, ShedLock `rental-housekeeping`, `lockAtMostFor` 5 min, on
when `app.jobs.enabled` and `app.modules.rental`). Per org in its tenant scope: cancel held reservations past
`expiresAt`; auto-forfeit the remaining deposit of agreements `returned` with `returnedAt` older than 14 days.

## Permissions

`rental:read`, `rental:manage`, `rental:reserve`, `rental:sign`, `rental:checkout`, `rental:return`,
`rental:settle`, `rental:waive` — per route exactly as in Nest.

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — none needed: services are JdbcClient SQL
- [x] DTO records with Bean Validation mirroring class-validator rules — Nest bodies and queries are untyped (`any`),
      so they are taken as maps and coerced like JavaScript (no validation, like Nest)
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes (money routes: see Deviations 1)
- [x] Events published/consumed as in Nest (none)
- [x] Jest specs ported (none exist); integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/rental-lifecycle.json` — written; not yet run against a live Nest
      (expected diffs listed below)
- [x] Web screens for this module call only served routes with the expected shapes (code review of
      `web/src/pages/rental/*.tsx` + `web/src/features/rental/api.ts`; no browser walkthrough yet)
- [ ] `docs/PORT_STATUS.md` updated (coordinator)

## Deviations (autonomous decisions, pending owner review)

1. **Idempotency on the money routes.** `POST /rental/agreements/:id/checkout`, `.../deposit/collect`,
   `.../deposit/refund`, `.../deposit/forfeit`, `POST /rental/extensions`, `POST /rental/swaps` and
   `POST /rental/returns/:id/settle` are `@Idempotent(required = true)` (AGENTS.md §7/§8: money routes reject a
   missing `Idempotency-Key` and replay). Nest has no `@Idempotent` there, so these answer **200** instead of 201 and
   **400** `An Idempotency-Key header is required for this operation so a retry can never charge twice.` without the
   header. The web client sends a key on every write, so the screens are unaffected.
2. **Customer score.** Nest sums `invoice` rows with `status: 'open'`, a value `InvoiceStatus` does not have; Prisma
   rejects the query, so in Nest `GET /rental/scores/:partnerId` and `POST /rental/returns/:id/settle` always fail
   with 500 (settlement rolls back entirely). The filter can match no invoice, so Spring uses an unpaid balance of 0
   and both routes work.
3. **Checkout of a line without a unit.** Nest runs `rentalUnit.updateMany({where: {organizationId, id: line.unitId
   ?? undefined}})`; for a line without `unitId` (every line the web creates) the id filter disappears and **every
   unit of the organization** becomes `checked_out` with `rentalCount + 1`. Spring updates only the line's unit.
4. **List paging.** Nest passes the raw query string to Prisma (`take: "50"`), so every list called with
   `pageSize` (every web screen sends it) fails with 500. Spring parses `page` / `pageSize` as numbers; both are
   echoed back as received (`"2"`), like Nest echoes `page`.
5. **Per-organization location roles** (`V11__rental_location_role_per_org.sql`): the Nest schema also has a global
   unique index on `RentalLocationConfig.role`, so only the first organization could ever bootstrap its rental
   locations. V11 drops it; the `(organizationId, role)` unique index stays.
6. **Missing ids in a body.** Prisma drops `undefined` filters, so Nest's `findFirst({where: {id: undefined, ...}})`
   matches an arbitrary row of the organization (e.g. `POST /rental/extensions` without `lineId`, `/rental/swaps`
   without `toUnitId`, `/rental/returns` without `agreementId`, rates / packages / units without `productId`). Spring
   binds SQL `NULL`, so these answer the route's not-found error (404 / 400) instead of acting on a random row.
7. **Partial returns and double inspection** (INV-prod A8, 2026-12-19, approved with the plan). An agreement becomes
   `returned` when nothing of it is still out, or when one return names every line and reports what is still out on
   it as missing. Otherwise it stays `partially_returned`: units reported missing stay in RENT-OUT, so a later return can
   still bring them back, and settling closes the agreement from either status. Nest looked only at whether the return
   named every line, so returning 3 of 5 closed the agreement and left 2 in RENT-OUT, and lines returned on different
   days never closed it. An inspection naming one return line twice is refused with the existing "has already been
   inspected" message; Nest moved its stock twice.

- **Swap returns the line's quantity (Phase I5, audit S-6).** `POST /rental/swaps` moves the line's quantity back from
  the rented-out location, as checkout moved it out; Nest returned 1 whatever the line quantity, so swapping a line of
  2 left 3 out. Test `RentalIT.swapMovesTheLineQuantity`.

- **Fee lines never re-issue the rented item (R1, P0-1, owner-approved 2026-11-23).** Nest (and the port) billed a
  checkout / late / damage fee on the rented product when the `RENT-FEE` / `RENT-LATE` / `RENT-DAMAGE` product was
  missing, so the POS stock issue took the rented item out a second time. Now:
  - a missing (deleted or deactivated) fee product is refused with 400 `Rental fee product <CODE> is not configured`
    — checkout, settlement, extension and swap alike (extension / swap used to skip the invoice silently);
  - the four fee products (`RENT-FEE`, `RENT-EXTEND`, `RENT-LATE`, `RENT-DAMAGE`) are created as non-stock `service`
    products (`trackInventory = false`) when the rental locations are bootstrapped
    (`RentalLocationConfigService.ensureForOrg`, idempotent; an existing product with the code is left alone). Not by a
    migration, not at startup. There is no rental demo seed to extend.
  - **Permanent rule:** a fee or charge line never moves stock unless it names a physical product line — the POS
    stock issue (and its reservation, variant and ATP checks) skips every order item with `rentalFeeType` set.
  Tests `InventoryReturnsIdentityIT.feeLineNeverMovesStock`, `.feeProductsAreServicesAndMissingIsRefused`.

- **Returns leave RENT-OUT exactly once (IPR M-7, P1, owner decision P15-3, 2026-11-27).** Nest never moved
  stock at the counter return and moved clean lines RENT-CLEAN → RENT-STOCK at inspection, so RENT-OUT kept every
  returned unit (and the clean move either failed `No stock found at source location` or took the stock of another
  unit waiting in cleaning). Now:
  - `POST /rental/returns` moves what physically came back (`quantity − quantityMissing`, nothing for a missing line)
    RENT-OUT → RENT-CLEAN at once (`referenceType = rental_return`, the return line as `sourceLineId`); missing units
    stay in RENT-OUT;
  - `POST /rental/returns/:id/inspect` moves a clean line RENT-CLEAN → RENT-STOCK and a damaged line RENT-CLEAN →
    RENT-DAMAGED. A line returned before this change (no counter-return move on the ledger) moves from RENT-OUT
    instead (clean → RENT-STOCK, damaged → RENT-DAMAGED), so RENT-OUT is decremented once either way. A **missing**
    line moves no stock at inspection, even with damages (Nest moved it RENT-OUT → RENT-DAMAGED): it stays in RENT-OUT
    until a later return finds it. The damage rows and charges are still recorded. No historical row is changed;
  - the agreement row is locked for the return and the return row for the inspection (L1). New refusals (400):
    `Cannot return <n> on agreement line <id>: only <m> still out` (a line cannot come back beyond what is out, M-8)
    and `Return line <id> has already been inspected` (a second inspection would move stock again, M-8);
  - the swap is unchanged (its old unit already went RENT-OUT → RENT-CLEAN).
  Tests `RentalStockLifecycleIT` (clean, damaged, partial and missing, with integrity and GL tie-out),
  `RentalIT.lifecycle` (expects RENT-OUT 0 and the swapped unit still in cleaning after inspection).

- **IIP X-7: the unit's serial is pinned on its moves** (branch `phase/IIP-j4`; evidence [J4](../audits/iip-evidence/J4.md)). A rental move
  of a unit with an inventory serial names that serial; when it is not at the source location the move is refused
  (400 "Serial number(s) not available at the source location: <serial>") instead of moving another unit's serial.


- **Rental deposits on the GL** (Wave C C7, accounting readiness 2026-12-03; owner approved "Post to GL" the same
  day). Nest kept deposits as a sub-ledger only, so a cash deposit sat in the drawer with no entry, a forfeit was never
  income, and a damage fee covered by the deposit was never invoiced. Each movement now posts and links its entry
  (`RentalDepositMovement.journalEntryId`, source type `rental_deposit`, key `rental_deposit:<movementId>`):

  | Movement | Entry |
  |---|---|
  | collect (checkout or `POST …/deposit/collect`) | Dr tender (`TenderAccount`: cash → the cash mapping, card → card clearing, …) / Cr **Rental Deposits Held** (2178, mapping `rental_deposit`, created on first use) |
  | refund (route, or the settlement remainder) | Dr Rental Deposits Held / Cr tender |
  | forfeit (route, or the 14-day auto-forfeit) | Dr Rental Deposits Held / Cr **Forfeited Deposit Income** (4296, `deposit_forfeit_income`, other income) |
  | apply (settlement) | the late and damage charges are invoiced **in full** through the POS invoice spine (on account when the deposit covers them; before C7 a fully covered settlement issued no invoice), then the deposit pays that invoice as a deposit application (`Payment.paymentMethod = customer_deposit`, Dr Rental Deposits Held / Cr receivable) |

  A deposit whose collection has no journal entry was collected before C7. Its cash never reached the GL, so it stays
  sub-ledger only and keeps the Nest behaviour. No repair entry is made without the owner's OK. A card deposit now
  needs a card clearing account mapped, like a card sale; the 400 says which. Integrity check I20 `rental_deposits`
  ties Rental Deposits Held to the open balance of the deposits on the GL. A rental deposit entry cannot be reversed
  through the generic journal reversal: refund or forfeit the deposit instead. Test: `RentalIT.depositsPostToTheGl`
  (the lifecycle test now expects every movement to carry its entry).

- **Rental amounts and quantities are exact decimals** (accounting Wave D11, 2026-12-15; the plan item approved
  with Wave D, decided for D5 and built on its own). Nest computes them as JavaScript numbers, and so did the port:
  binary floating point. One figure was wrong in a way a customer sees: the deposit requirement
  `ceil(sum(lineTotal) × percent / 100)`. At 7 %, 100,000 × 0.07 is 7000.000000000001 as a double and rounded
  up to **7,001**; of the 10,000 round totals from 100 to 1,000,000, 7,804 came out one unit too high. The default
  10 % and 5, 12.5, 15, 20, 25, 30 and 50 % show no such case. Other sums could differ in the last stored place
  (three days of a late fee of 0.145 a day stored 0.43 for 0.435).

  | What | Now |
  |---|---|
  | Agreement line total (`unitRate × rateUnits × quantity`) | exact decimal product |
  | Late fee (`lateDays × lateFeePerDay × quantity`) | exact decimal product |
  | Deposit requirement | exact, then rounded up to the unit |
  | Extension charge, swap rate delta | exact decimals to the fee invoice line |
  | Settlement (late fees + damages, deposit applied, deposit refunded) | exact decimals from the rows to the invoice, the deposit ledger and the agreement |
  | Fee invoice lines (`quantity`, `unitPrice`) | decimals; they went through a `double` |
  | Returned, missing and still-out quantities; stock transfers | exact decimals; the `1e-9` tolerance of the "still out" check is gone |
  | Revenue report | summed exactly; the answer is still a JSON number |

  A number in a request is still read the JavaScript way, so the same inputs are refused with the same answers: a
  value that is not a number fails as before (`Invalid value for argument: Expected decimal, provided NaN.`), a
  stated deposit amount is passed on as it was read, and a deposit cap that is not a number fails the settlement.
  Left as they are, on purpose: durations and unit counts (time, not money), the customer score, list paging, and
  catalogue values that are read and stored without arithmetic (rate price, service cost).
  Tests: `RentalMathTest.exactDecimals` (red before: `expected 7000 but was 7001.0`), `RentalIT`,
  `RentalLifecycleIT`, `RentalStockLifecycleIT`.

## Same as Nest, kept on purpose (owner may want these fixed after parity)

- Settlement bills the **full** late + damage charges whenever the deposit did not cover everything, although the
  applied deposit already covered part of them. (Since C7 this is correct for a deposit on the GL: the applied part
  pays that invoice. A deposit collected before C7 keeps the Nest behaviour.) Damages waived with `POST /rental/damages/:id/waive` still count;
  only `waiveDamageIds` in the settle body exclude a damage. The score counts waived damages too.
- `createReturn` never sets `RentalAgreement.returnedAt`, so the 14-day auto-forfeit only sees agreements whose
  `returnedAt` was set by other means. (Its stock move changed: Deviations, IPR M-7.)
- A return only checks its own items for "all back": an agreement returned line by line stays `partially_returned`.
  Settling one return closes the agreement, so later returns cannot be settled.
- `POST /rental/returns/:id/inspect` answers with the return as it was **before** the inspection (Nest reads it on
  the non-transactional client from inside its transaction).
- Pooled products (`rentalIsPooled`) have no units, so their availability is always 0 and they cannot be reserved or
  rented.
- Reservation holds carry no unit: `GET /rental/availability/units` ignores them, and creating an agreement from a
  reservation re-checks availability counting the reservation's own hold, then keeps both sets of bookings.
- `PATCH /rental/rates/:id` with a new `minUnits` upserts a different band; re-posting a soft-deleted band's key
  updates it but leaves it deleted.
- The agreement line fallback price reads `product.salePrice` (the column is `salesPrice`), so it is always 0.
- Checkout falls back to the rented product when `RENT-FEE` is missing (the invoice spine then relieves its stock);
  extension and swap fees are silently skipped when `RENT-EXTEND` is missing.
- `POST /rental/reservations/:id/confirm` only returns the hold; the cron expires holds as `cancelled`.
- Unknown enum values in list filters (`status=broken`) answer 500.
- The web calls `GET /rental/rates` (no such route in Nest → 404) and reads `utilization.rate` (Nest returns
  `utilization`); both degrade gracefully in the UI.

## Parity

Scenario `contract-tests/scenarios/rental-lifecycle.json` (fresh seed, `ENABLE_RENTAL=true` on both sides). Expected
diffs, all explained above:

| Step(s) | Nest | Spring | Why |
|---|---|---|---|
| checkout, deposit collect / refund / forfeit, extension, swap, settle (success and 4xx) | 201 | 200 | Deviation 1 |
| `units: page 2` | 500 | 200 | Deviation 4 |
| `score` | 500 | 200 | Deviation 2 |
| `settle`, `agreement after settle` | 500 / `returned` | 200 / `closed` | Deviation 2 |

## Tests

- `RentalMathTest` (unit): rate bands, period units, late days / fees, deposit requirement and status, score/bands,
  exact decimals (Wave D11).
- `RentalIT` (Postgres): catalog; units; availability (overlap per window, half-open windows, buffer days, cleaning
  units, pooled); reservations; extension overlap; full lifecycle (score gate + override, checkout stock / deposit /
  invoice, deposit ledger, extension, swap, return, inspection, waive, settlement, score, reports) with balanced
  journals and idempotency (missing key, replay, key reuse 409) on every money route; housekeeping cron (hold expiry,
  14-day auto-forfeit, partial returns, low-score gate); service orders; tenant isolation (incl. per-org location
  bootstrap); 401/403 matrix over all 47 routes. JaCoCo line coverage of `rental.application`: 95.9 %.

## Status

47/47 routes implemented and verified by `RentalIT` (2026-10-28). Open: parity run against a live Nest, browser
walkthrough of the rental screens, owner review of the deviations above.
