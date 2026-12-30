# Core master data — `core`

| | |
|---|---|
| Phase | P2 |
| Nest source | `reference/nest-api/src/modules/core` |
| Routes | 81 — full table: [generated/core.md](generated/core.md) |
| Feature flag | always on |
| Java package | `com.inventoryerp.core` |

## Purpose

Organizations, branches, partners (customers/suppliers/employees) with contacts and addresses, products (variants, packaging, UoM conversions, barcodes), product categories, taxes, units of measure, fiscal periods/positions, payment terms.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| organizations | bootstrap (create org + admin), accept-invite, me, me/settings, me/branch, users, invite, deactivate |
| branches | CRUD; user default branch |
| partners | CRUD + categories, contacts, addresses; flags isCustomer/isSupplier/isEmployee; credit limit/hold; opening balance; receivable/payable account overrides; membership tiers |
| products | CRUD, `search`, `resolve-barcode`, restore; variants, packaging, UoM conversions, brand, costing method, tax, reorder levels |
| uom | `/uoms` CRUD + `POST convert`; `/uom-categories` CRUD; conversion factors exact (BigDecimal) |
| taxes | CRUD; inclusive/exclusive, rate, accounts |
| fiscal | `/fiscal-periods` CRUD (core wins over accounting duplicate, see CONTRACT.md §1); `/fiscal-positions` CRUD + deleted + restore; `/payment-terms` CRUD + deleted + restore |

## Business rules to reproduce exactly

1. Codes (partner/product) unique per organization; error messages verbatim from services.
2. Product delete is soft and blocked when stock or open documents reference it (check service).
3. Barcode resolution order: product barcode → variant barcode → packaging barcode (`resolve-barcode`).
4. Partner credit: `creditHold` blocks credit sales in POS (fail closed); `creditLimit` checked against open AR.
5. Emits `partner.created/updated/deleted`, `product.created/updated/deleted`.

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

`partner.*`, `product.*` (consumed by sync pull watermarks, CRM, search).

## Scheduled jobs

—

## Notes and pitfalls

- `organizations/bootstrap` is public in some flows — check `@Public()` in the route table.
- UoM conversion rounding uses 6 dp (`qtyMul`).

## Porting checklist

- [ ] Read every file under "Source files to port" in the generated spec
- [ ] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [ ] DTO records with Bean Validation mirroring class-validator rules
- [ ] Services: rules above + verbatim errors + same transaction/locking boundaries
- [ ] Controllers: same paths/verbs/status/permissions/response shapes
- [ ] Events published/consumed as in Nest
- [ ] Jest specs ported; integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/core-*.json` — zero unexplained diffs
- [ ] Web screens for this module work against Spring (no console errors)
- [ ] `docs/PORT_STATUS.md` updated

## Implementation notes

- Generic CRUD (`BaseCrudService`) lives in `kernel/crud`: Hibernate tenant + soft-delete filters stand in
  for the Prisma tenancy extension; `EntityPatch` applies request records like Prisma `data: dto` (an
  explicit JSON `null` clears a column, an absent key leaves it); `QueryParams.page` reproduces
  `PaginationDto` validation (whitelist + class-validator messages). Prisma `include`s are rendered by
  each service (`render`), nested to-one includes ignore soft delete like Prisma.
- Events are published after commit; product audit is fire-and-forget after commit (Nest order).
- `CorePermissionSync` ports the boot-time permission catalog + Administrator role sync. One difference: a `performance:*`
  permission is given to the Administrator roles only at the start that adds it to the catalog, so one that a company took
  away stays away (owner 2026-12-20, [performance SEC-9](performance.md)). Creating a company therefore leaves these keys
  to the sync. Every other permission comes back at each start, like in Nest. Test `CorePermissionSyncIT`.

## Deviations

**A product's own barcode on the product page** (2026-12-26, for the shops that scan):

- `POST /products` and `PATCH /products/:id` accept `barcode` (at most 64 characters; blanks around it go, an empty one
  or `null` clears it, left out it stays). Before, a single piece could get its code only from the CSV / Excel import or
  an engineering change; the page had codes for packs only.
- One code names one thing: a code that another product (also an inactive or deleted one), a size or a pack carries is
  refused with 409 `Barcode <code> is already used by product <code> <name>`, plus `, which is inactive` for one that is
  switched off.
  This holds for the page. The CSV / Excel import and the sync go on as before: in one file a new product may take over
  the code of a size or pack whose product a later row switches off.
- The page keeps the Enter that a scanner sends after the code from saving the half-filled form.
- Test `ProductBarcodeIT`.

Approved by the owner 2026-11-17 (inventory and procurement readiness blockers,
[audit](../audits/2026-11-17-inventory-procurement-readiness.md)):

- **B4: `PATCH /products/:id` keeps batch, expiry and serial tracking while the product has stock on hand.**
  - A change is refused with 400 `The <batch / expiry / serial> tracking of <name> cannot be changed while it has
    stock on hand; …`.
  - The comparison uses the normalized flags, so expiry ⇒ batch and FIFO ⇒ batch count as changes.
  - Re-sending the current value is accepted.
  - Why: the stock on hand would lack the batches or serials the engine then requires, or its batch and serial rows
    would be stranded.
  - Mirrors the costing-method guard. Test `ReadinessBlockersIT`.

Owner-approved 2026-11-27:

1. **`GET /organizations/users`** omits `passwordHash`, `mfaSecret*` and `pinHash` (Nest returned full
   `User` rows including credential hashes).
2. **`PATCH /organizations/me/branch`, `PATCH /organizations/users/:id/deactivate`** answer
   `404 No record was found for an update.` for an unknown user (Nest: unhandled Prisma P2025 → 500).
3. **Bootstrap** runs the organization seed in one transaction (Nest wrote row by row; a mid-way failure
   left a partial org).
4. **Date-only strings** (`2026-01-01`) for `DateTime` fields are stored as UTC midnight (Prisma rejected
   them → 500).
5. **`PATCH /fiscal-positions/:id`, `/payment-terms/:id`** (unvalidated `Partial<>` bodies) ignore unknown
   keys (Nest passed them to Prisma → 500 for fiscal positions).
6. **Per-product units (ADR-S003, V5).** `POST/PATCH /products` accept `units[]` (`uomId`, `factor`,
   `isPurchase`, `isSales`, `salePrice`, `purchasePrice`, `isActive`); a sent list replaces the product's
   `ProductUom` rows. Product responses gain `units[]` (each with its `uom`). A product's own unit factor
   wins over the category factor in `UomConversionService`. `uomConversion` from older clients becomes
   the purchase unit's row. New errors (400): `Unit of measure <id> not found`,
   `Unit <code> is the base unit of <name>; extra units must differ from the base unit`,
   `Unit <code> is listed more than once`, `Conversion for unit <code> must be greater than 0`,
   `The base unit of <name> cannot be changed after stock has moved. Add the new unit as an extra unit with
   its conversion instead.`

Approved by the owner (`phase/inv-hardening`, see [inventory deviations](inventory.md#deviations) 17–18):

7. **`PATCH /products/:id` with stock on hand.** A different `costingMethod` is refused (400) while any quant is
   non-zero; a changed `costPrice` of a STANDARD product revalues the stock on hand in the same transaction (posting
   source `product_cost_price`), and is refused (400) for a product governed by an active standard cost. Implemented
   through the `ProductStockGuard` port (inventory module).
8. **Standard payment terms (owner request 2026-12-13, V851).** The built-in list adds Cash Before Delivery (CBD),
   Cash on Delivery (COD), 60 Days and 90 Days, and spells the last one "10 Days After End of Next Month" (Nest: 7
   terms). V851 gives existing organisations the four new terms, gives case variants the standard spelling, and merges live
   duplicates (same name ignoring case/spacing and same calculation): references move to the kept term, the duplicate
   is archived. CBD and COD fall due on the invoice day; delivery is not yet blocked until payment. The sales order
   picker groups terms (immediate, short-term ≤ 45 days, long-term, calendar-based) and previews the due date.
   Currency UGX is stored and shown as "UGX" (was "USh"); the web formats every amount with the ISO code.

## Status

P2: 81/81 routes. `CoreIT` (CRUD contract, partners, products, UoM, payment terms, fiscal positions,
bootstrap/invite, authorization matrix, tenant isolation) + `UomConversionServiceTest` (port of
`uom-conversion.service.spec.ts`). The listed `test/integration/audit/*` specs exercise inventory/POS flows
and are ported with P3–P5. DEMO seed UoM/products follow with the accounting seed.

## Density and construction units (UOM-1, ADR-S003 extension)

Status: built, not compiled or run. `GET|PUT /products/:id/unit-profile`, `GET /products/:id/unit-equivalents`
(`ProductUnitProfileController`, `product:read` / `product:update`). `ProductUnitProfileService` writes
`ProductUomConversion` and `ProductUom`; `UomConversionService.conversionRate` is the non-throwing read. Seeds M3, BAG,
TRUCK. Test: `ProductDensityIT`, `OrdersUnitsIT`.

## User data scope (BR-1, ADR-S017)

Status: built, not compiled or run. `GET|PUT /user-data-scopes/:userId` (`user:read` / `user:update`), table
`UserDataScope` (V62). `BranchScopeService.scope()` returns the grant; `assertBranch`, `documentBranch` and
`assertUnrestricted` are the helpers. Inventory uses it through `LocationScope`. Test: `UserDataScopeIT`.

## Price of a line

`POST /price-lists/resolve` (`price_list:read`) answers the price of one line for the forms of invoices and orders.
`PriceListService.resolve` is called by `InvoiceService`, `OrdersService`, `FleetDeliveryOrderService` and the tills for lines with no
price; it asks the sales pricing engine. Price lists are kept under `/sales/pricelists` (`docs/spec/sales.md`). The named price lists of
SALES-3 (`/price-lists` CRUD, V63) are gone since [ADR-S115](../adr/ADR-S115-one-price-system.md). Test: `PriceListIT`.

**Saved with a product** (ADR-S115): `POST|PATCH /products` take `listPrices` (`pricelistId`, `variantId`, `uomId`, `price`, `was`; also needs
`sales:pricing:manage`) and `variantPrices` (`variantId`, `uomId`, `price`, `was`). `price` null takes the price away; `was` is the one the user saw: 409 when it is
another by now. Product, units and prices are saved in one transaction or not at all. Port `ProductListPrices`, implemented by `sales`. Test: `ProductPricesIT`.

## INV-2 product attributes, specifications and grades (built, unverified)

`ProductSpecController` (11 routes on `/product-grades`, `/product-attributes`, `/product-specifications`), `ProductSpecService`,
migration V96 (`ProductGrade`, `ProductAttribute`, `ProductSpecification`, `ProductAttributeValue`), permissions
`product:read` / `product:update`. `Product` itself is not changed. Screen: `/products/specifications`.

## Customer detail page: contacts, profile, follow-up (2026-11-05, extension — not in Nest)

Additive routes for the redesigned customer / supplier detail page and the new full-page
`/customers/new` · `/suppliers/new` form. Migration `V360__partner_profile_followup.sql`.

| Route | Permission | Notes |
|---|---|---|
| `POST /partners/:id/contacts` | `partner:update` | 201; `firstName` required; `isPrimary` demotes the others |
| `PATCH /partners/:id/contacts/:contactId` | `partner:update` | PATCH semantics (explicit `null` clears); a primary contact cannot be deactivated (400) |
| `DELETE /partners/:id/contacts/:contactId` | `partner:update` | 204, soft delete |
| `GET /partners/:id/profile` | `partner:read` | salesperson, payment term, payment mode, incoterm (+location), AR/AP accounts, `autoPostBills` (`ask`/`always`/`never`), `bankAccounts[]` |
| `PATCH /partners/:id/profile` | `partner:update` | only keys present are written; unknown keys 400 |
| `GET /sales/collections/partners/:id/followup` | `sales:collections:read` | status, plan level (stated or suggested), next reminder, responsible, amount due/overdue, oldest due, open promise, open receivable lines |
| `PUT /sales/collections/partners/:id/followup` | `sales:collections:manage` | a changed promise date/note replaces the open `PromiseToPay` (amount = amount due); `null` date cancels it |

- `Contact.isActive` (default true) — `Contact.java` is now hand-owned (generator marker removed).
- `Partner.followupExcluded` = dunning runs skip the customer (counted as `skipped`).
- Old debts that wait for the end of the move from other books (ADR-S108, section 12) are in the amounts of the card, come
  in `oldDebts` as well and are marked `oldDebt` in the lines. They ask for no action and suggest no level, and a promise to pay
  is for the rest (for the old debt when that is all they owe).
- `autoPostBills`, `paymentModeId`, `incoterm*` are stored preferences; no posting/document defaulting reads them yet.
- Tests: `core/PartnerProfileIT`.

### Customers production readiness (2026-11-30)

Additive routes and guards for the `/customers` screens (not in the Nest reference; deliberate improvements):

| Route | Permission | Notes |
|---|---|---|
| `GET /partners?type=&status=` | `partner:read` | optional `type` (`customer`/`supplier`/`employee`) and `status` (`active`/`inactive`/`archived`) filters run in the query, so `meta.total` counts only matches (the web used to filter one page in the browser). `sortBy` is limited to `code, name, email, phone, status, createdAt, updatedAt`; anything else is 400 instead of a 500 |
| `POST /partners/:id/addresses` | `partner:update` | 201; `line1` required; `type` one of `billing, shipping, office, branch, home` (default `billing`); `isPrimary` demotes the others |
| `PATCH /partners/:id/addresses/:addressId` | `partner:update` | PATCH semantics; 404 for another partner / org |
| `DELETE /partners/:id/addresses/:addressId` | `partner:update` | 204, soft delete |
| `DELETE /partners/:id` | `partner:delete` | **deviation:** 409 `This partner has transactions and cannot be deleted. Set it to inactive or archived instead.` when any `Document`, `JournalLine`, `Payment`, `SalesOrder`, `SalesQuotation`, `PurchaseOrder`, `GoodsReceiptNote`, `Order`, `CustomerDeposit` or `Invoice` row points at it (Nest soft-deleted regardless) |
| `GET /sales/customers/stats` | `sales:customer:read` | customers total / active / inactive / suspended / on credit hold / new this month; receivable outstanding, overdue, customers with a balance / overdue (posted documents, base currency) |
| `GET /sales/customers/balances?ids=a,b` | `sales:customer:read` | per customer (≤ 200 ids, other-org ids dropped): outstanding, overdue, last invoice date, credit limit / hold, suspended, merged-into |

- Web: the customers list and the list's Edit action no longer send `contacts`/`addresses` on update (the PATCH
  replaces the whole set with a hard delete); existing partners edit contacts and addresses one at a time on their page.
- Tests: `core/PartnerProfileIT` (`listFilters`, `addresses`, `deleteGuard`), `sales/SalesCustomerIT` (`balancesAndStats`, authz matrix).

### Suppliers production readiness (2026-12-01, SUPP-1)

Same treatment for the `/suppliers` screens (additive, not in the Nest reference):

| Route | Permission | Notes |
|---|---|---|
| `GET /procurement/suppliers/stats` | `supplier:read` | suppliers total / active / inactive / new this month; qualification counts (approved, blocked = suspended + blacklisted, unqualified = no profile, prospect or provisional); suppliers with a certificate expiring within 30 days; payable, overdue, due in 7 days, unapplied, suppliers with a balance / overdue; open purchase orders (count, value in base currency) |
| `GET /procurement/suppliers/balances?ids=a,b` | `supplier:read` | per supplier (≤ 200 ids, other-org ids dropped): payable, overdue, dueSoon, unapplied, lastBillDate, lastOrderDate, openOrders, lifecycleStatus, riskClass, certificatesExpiring |
| `DELETE /partners/:id` | `partner:delete` | the CUST-1 409 guard now also counts `DebitNote`, `SupplierQuotation`, `SupplierClaim` and `Expense.supplierId` |

- Payables use the single AP measure (`accounting.ApOpenItemsSql`: open vendor bills at their carrying rate + open
  receipt-voucher payables, less unapplied supplier payments, base currency), so a supplier's `payable` equals its row
  of `GET /reports/ap/aging` and the stats total equals the aging total. `overdue` = due at least one full day ago, i.e.
  every aging bucket except `current`. "Open" purchase orders: `submitted, approved, sent, acknowledged,
  partially_received, active`.
- Web: new `SuppliersList` (KPIs linking to AP aging and purchase orders, status tabs, server sort, payable / overdue /
  unapplied, qualification + expiring certificate, last bill / open orders, row actions). The supplier page gets a
  payables strip, a suspended / blacklisted banner, and a "Bills & expenses" tab that lists the supplier's vendor bills
  with what is still open (it used to repeat the purchase-orders table); status colours work in dark mode and failed
  loads show a retry instead of an empty table. Creating a supplier warns about a possible duplicate (same name, email or
  TIN). The generic partner list opens a both-ways partner on the page of the list it was clicked from.
- Tests: `invoicing/VendorBillListIT.supplierBalancesAndStats` (ties to the AP aging, tenant isolation, 200-id cap),
  `procurement/ProcurementSupplierPolicyIT` (authz matrix 28), `core/PartnerProfileIT.deleteGuard` (supplier bill /
  expense → 409).

## Product view order (2026-12-25)

`Product."viewOrder"` (V887_5, nullable, 0–999999): the place of a product in lists and pickers. Accepted by create and
update (null clears it, an absent key leaves it) and returned with the product.

- `GET /products?sortBy=viewOrder&sortOrder=asc|desc`: numbered products first, products without a number after them by
  name, whichever way it is sorted. The default order of `GET /products` is unchanged.
- `GET /products/search`, `GET /inventory/product-stock-levels` and the count sheets: by `viewOrder`, then by name.
- The web pickers of quotations, sales orders, direct sales, invoices and credit notes ask for this order.
- POS tiles and the Android app are unchanged; the Android app ignores the new field.
- Test: `CoreIT.productViewOrder`.
