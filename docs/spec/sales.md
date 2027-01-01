# Sales / Order-to-Cash (`com.inventoryerp.sales`)

Design: [ADR-S011](../adr/ADR-S011-sales-o2c.md). Postings: [`sales-postings.md`](sales-postings.md). Credit:
[`credit.md`](credit.md). Product map: [`PRODUCT_ARCHITECTURE.md`](../PRODUCT_ARCHITECTURE.md).

Status: **design (Step 0)**. Nothing below is built yet. This is a non-Nest extension: no parity routes are added;
existing parity routes keep their contract (see "Backward compatibility").

> **ADR-S094 (approved 2026-11-28, built in stages C0–C7b).** [ADR-S094](../adr/ADR-S094-centralized-sales.md) makes
> `SalesOrder` the one central Sale document (`saleType` `order` | `cash`), with invoices created from the Sale. It
> separates approval from the commercial status (explicit submit for approval) and defines completion and
> financial-outcome rules. Each shipped stage is listed under Deviations below.
> **Known defect D-VAT-1** (ADR-S094 §3.5): with `depositTaxPoint = receipt`, the final invoice after a taxed
> down-payment invoice charges VAT on the advance again and leaves a receivable equal to that VAT. The fix (stage C1b)
> waits for accountant decisions AD-14, AD-15 and AD-17 ([`sales-postings.md`](sales-postings.md) §5a).

## 1. Scope and ownership

Sales owns commercial commitments and orchestrates the rest of order-to-cash.

| Capability | Owner | Sales does |
|---|---|---|
| Leads, opportunities, activities | crm | links opportunity ↔ quotation |
| Quotations, orders, amendments, pricelists, agreements, teams, targets, commissions, rebates, RMAs, dunning | **sales** | owns |
| Credit limits, exposure, holds | credit | contributes exposure, asks for decisions |
| Stock, reservations, movements, valuation | inventory | requests reserve / release via API |
| Delivery orders, trips, POD, discrepancies, weighing | fleet | creates DOs via API, consumes events |
| Invoices, credit notes, payments, deposits, allocations | invoicing | requests documents via API, consumes events |
| GL | accounting | never posts directly |
| Production supply, make-to-order | manufacturing (later) | ports only (`SupplyProvider`, `MakeToOrderPort`) |

## 2. Supported flows

| Flow | Path | Phase |
|---|---|---|
| Wholesale | Quote → SO → DO → Invoice → Payment | S1, S5, S6 |
| Direct order | SO (no quote) → DO → Invoice | S1 |
| Advance | Quote → Deposit → SO → DO → Final invoice (deposit applied) | S6 |
| Contract | Agreement → release SO → DO → Invoice | S9 |
| Collect at yard | SO → weighbridge (no trip) → Invoice | S5 |
| Make-to-order | SO → production request → DO → Invoice | after manufacturing integration |
| Return | RMA → inspection → credit note / replacement SO / refund | S7 |
| Walk-in / counter | POS (unchanged) or direct invoice (existing) | — |
| Branch cash sale | Showroom CSS (sale + stock + payment) → HO review → invoice ([`cash-sales.md`](cash-sales.md), ADR-S056) | CS-1..CS-4 |

`SalesSettings.flows` enables flows per organization; disabling a flow never disables a control (credit, approvals,
idempotency, stock and GL integrity).

## 3. Documents and states

### 3.1 Quotation (`SalesQuotation`, `QT-YYYY-nnnnn`, numbering continues from CRM)
States: `draft → pending_approval → approved → sent → accepted | rejected | expired | cancelled → converted`.
- Header: customer, contact, branchId (mandatory), opportunityId, pricelistId, currency, paymentTermId,
  validUntil, salespersonId, teamId, invoice / ship-to address or `FleetCustomerSite`, notes / terms, templateId.
- Lines: product, unit snapshot (`uomId`, `uomFactor`), qty, unitPrice, priceSource + ruleId, discount %, taxes,
  optional flag.
- Editing a `sent` / `accepted` quotation creates an immutable `SalesQuotationRevision` (full snapshot, `revision++`).
- `rejected` covers two cases told apart by `declinedAt`: an internal approval rejection (`declinedAt` null) is edited
  in place and resubmitted; a customer decline (`declinedAt` set: staff, portal or online link) is not editable or
  resubmittable in place — **Revise** snapshots the declined terms and reopens a new revision (V675).
- Expiry job (ShedLock, daily) moves past-`validUntil` **open offers** (`approved` / `sent`) to `expired` and alerts the
  owner. Opening the list does the same (expire + alert): whichever runs first expires and alerts a quote exactly once.
  Drafts never expire; a draft past its date cannot be submitted ("The expiration date has passed; set a new one before
  submitting"). An expired-but-not-yet-swept offer refuses send / accept / convert / email.
- Expiry follow-up (V676): `validityDaysLeft` on list rows and detail; list filter `expiringWithin=N` (open offers due
  within N days); the job also reminds the owner once, `quoteExpiryReminderDays` (default 3, 0 = off) before the date
  (`expiryRemindedAt`; a new `validUntil` or a revision re-arms it).
- Conversion to a proforma keeps each line's variant and unit (the unit factor is resolved again, as for orders).
- Submit checks: discount bands, margin floor, amount bands (S2), credit (S3) → approval when a rule triggers.
- Convert → `SalesOrder` (or proforma through `DocumentBuilderService`). The proforma keeps the payment term, delivery
  date / address, currency and rate; the counter order keeps branch and payment term, and its notes carry the delivery
  address and date.

#### Quotations production readiness (2026-11-26, V676)
- **Optional products** (`isOptional` per line): priced and shown (PDF prefix "Optional:"), not counted in the header
  totals. Approval amount and credit checks use the total with every option. Accept takes `optionalLineIds` (staff:
  `POST /{id}/accept`; customer: public accept) — those lines become regular and the totals are recomputed; untaken
  options never reach the order or proforma. A quotation needs at least one non-optional priced line to submit.
- **Stable line ids**: a saved line sent back with its `id` keeps it; unknown ids get a new one.
- **Order discount** (% or amount), **exchange rate**, **contact**, **customer site** and **agreement** are editable
  on the quotation form.
- **Preview pricing**: `POST /sales/quotations/resolve-prices` and `/crm/quotations/resolve-prices` (quotation write)
  price lines exactly as saving does (customer, date, branch, site, currency, agreement, variant, unit, quantity).
  Submit-time pricing memoizes identical resolutions.
- **Email compose**: `POST /{id}/email` takes `to`, `cc` (≤ 10, validated), `subject`, `body`; defaults from the sales
  settings `quoteEmailSubject` / `quoteEmailBody` (placeholders `{number} {customer} {validUntil} {total} {company}
  {link}`, filled by the client). The PDF is rendered in a read-only transaction, the mail sent outside any
  transaction, then the quotation is marked sent; the answer says whether SMTP delivered it.
- **Mark as sent** needs `sales:quotation:send` (CRM family: `crm:quotation:write`) in the UI too, and leaves a done
  timeline activity "Quotation N sent" on the opportunity / customer.
- **CRM decline** passes `lostReasonId` through, as the sales route does.
- **List totals** carry `totals.byCurrency` (`currencyCode`, `count`, `total`); the screen shows one total per currency.
- **Duplicate**: `POST /{id}/duplicate` (201) → a new draft with the same header and lines (rule prices re-resolved).
- **Templates** (`SalesQuotationTemplate`, RLS): `GET/POST /sales/quotation-templates`, `GET/DELETE
  /sales/quotation-templates/{id}`; saved from a quotation (lines, notes, terms), name unique per organization
  (case-insensitive, 409), soft delete. The editor starts a new quotation from `?templateId=`.
- **Revision history**: `GET /crm/quotations/{id}/revisions` (the sales route already existed); the editor compares any
  two revisions (or one with the current) field by field and line by line.
- **After online acceptance** (`quoteOnlineAcceptAction`: `none` | `sales_order` | `proforma`): the acceptance commits
  first; the conversion runs in its own transaction. On success the owner is notified
  (`sales.quote_link.converted`) and the public page shows the order number, or for a proforma the advance to pay with
  the bank / mobile money details. On failure the acceptance stands and the owner is told to convert by hand
  (`sales.quote_link.convert_failed`).

### 3.2 Sales order (`SalesOrder`, `SO-YYYY-nnnnn`)
States: `draft → pending_approval → confirmed → in_fulfilment → done | cancelled`; overlays `on_hold` (credit / manual);
line or order `closed_short` (approval).
Derived: `deliveryStatus` none / partial / full; `invoiceStatus` nothing / to_invoice / partial / invoiced.
- Header: quotationId, agreementId, customer, invoice address, ship-to site, branchId (mandatory), source
  locationId, pricelistId, currency + rate (locked at confirm), paymentTermId, salespersonId, teamId, customer PO
  number, requestedDate, commitmentDate, deliveryMethod (`delivery` | `collect`), incoterm, policy overrides,
  `@Version`.
- Line: product / variant, `uomId` + `uomFactor` snapshot (ADR-S003 `UomConversionService`), unitPrice, priceSource +
  ruleId, discount %, taxes, lineTotal, promisedDate, sourceLocationId, costSnapshot, tolerancePct.
- Transitions registered in `WorkflowRegistry`, one permission per transition, audited.

### 3.3 Amendments (`SalesOrderChangeRequest` → `SalesOrderRevision`)
Draft orders edit freely. From `confirmed` on, every change is a change request:
1. Requested changes: qty, dates, site, product / grade, price, payment terms; reason, requestedBy, effectiveDate.
2. Impact preview: reservations to add / release, open DOs / trips affected, credit exposure delta, invoiced lines
   affected, approval rules triggered.
3. Approval through `ApprovalsService` when a rule triggers.
4. Apply: immutable `SalesOrderRevision` (rev n+1, field-level diff); reservations, DOs and exposure recalculated;
   event `sales.order.amended`.

Constraints: qty never below billable or net invoiced; product / grade change on a partly delivered line = close
short the old line + add a new line; price change applies only to not-yet-invoiced quantity; invoices and delivered
history are never rewritten.

## 4. Quantity model

| Quantity | Authoritative source | Event / trigger |
|---|---|---|
| ordered | sales line (revision) | confirm / amendment |
| cancelled (closed short) | sales line | close-short approval |
| reserved | inventory `StockReservation` (sourceType `sales_order_line`) | reserve / release / consume |
| loaded | fleet `FleetLoadLine` | `fleet.trip.dispatched` |
| weighed dispatch | weighbridge ticket net | `weighbridge.ticket.completed` |
| received | fleet POD | `fleet.trip.delivered` |
| accepted | POD − approved discrepancy | `fleet.delivery.discrepancy_decided` |
| billable | `SalesFulfilmentDecision` (basis, qty, reason, user, time; superseded, never edited) | billing policy / manual decision |
| gross invoiced | invoicing invoice lines, posted, not cancelled | `invoice.posted` / `invoice.cancelled` |
| credited | invoicing credit-note lines linked to the SO line | `credit_note.posted` |
| net invoiced | gross invoiced − credited | derived |
| returned (physical) | inventory return receipt via RMA | `sales.return.received` |
| outstanding billable | billable − net invoiced (+ re-billable after replacement) | derived |

Rules:
- Returns never reduce gross invoiced; credit notes reverse value without editing the invoice or the order.
- Guard at invoice post, checked against source documents (not only the read model):
  `gross invoiced − credited ≤ billable`.
- `Product.billingBasis` default: aggregates / sand = weighed; blocks = accepted pieces; manual override needs
  `sales:billing:override` and writes a decision record.

### 4.1 Read model reliability (`SalesOrderLineQty`)
- Producers use the existing transactional outbox (`EventOutbox` / `OutboxWorker`); every event has a unique id, a
  payload version `v` and the source aggregate version.
- Consumer inbox `SalesProcessedEvent(eventId, sourceType, sourceId, sourceVersion)` is written in the same
  transaction as the projection update; duplicate id → no-op.
- Projections store **absolute values per source document**, not increments. An event with an older or gapped source
  version triggers a recompute of that source document from its owning API.
- Bounded retries with backoff → dead-letter row + alert; admin replay route.
- `rebuild(salesOrderId)` recomputes from source APIs. Nightly ShedLock job compares projection vs rebuild for open
  orders, reports drift and missing events; admin repair route.

## 5. Fulfilment and recognition policies

Five independent policies; per organization / branch; effective-dated; audited; incoterm-driven defaults; order
override needs `sales:policy:override`. Validation rejects unsupported combinations (matrix in
`sales-postings.md` §3).

| Policy | Values | Executed by |
|---|---|---|
| Physical movement | `direct` (gate-out issues to customer) / `via_transit` (gate-out moves stock to seller-owned customer-transit location, `LocationType.transit`) | inventory, triggered by fleet / collect |
| Ownership transfer | `at_dispatch` / `at_delivery` (POD) / `at_acceptance` | inventory issue from transit |
| COGS recognition | `at_ownership_transfer` (default) / `at_revenue_recognition` | accounting rule |
| Revenue recognition | `at_ownership_transfer` (unbilled-receivable accrual if before invoice) / `at_invoice` (allowed only when invoice ≥ transfer) | accounting rule |
| Billing | `ordered` / `delivered` (basis per `billingBasis`) / `milestone` (agreements, S9) | sales |

S0 / S1 only store these fields. Behaviour arrives in S5 / S6 after client delivery terms and the Uganda VAT tax point
are reviewed.

## 6. Pricing (S2)

- `Pricelist`: type (retail / wholesale / contractor / distributor / contract), currency, validity, branch, optional
  base pricelist + formula. `tillSelectable` (ADR-S113): a cashier may choose it for a sale at the retail till
  (`docs/spec/pos-retail.md`, "Price lists"); not for a list of one customer site.
- `PricelistItem`: product / category / all × min qty × unit × site zone × branch × date range; compute fixed /
  discount % / surcharge on base / cost + margin; priority.
- `MarginFloor`: product / category × branch × customer category × effective dates.
- `PricingPolicy.resolve(customer, product, unit, qty, site, branch, date, agreement)` priority: agreement →
  customer-specific item → customer pricelist → customer-category pricelist → branch default → product list price.
  Returns price, source, rule id, floor.
- Documents snapshot price + source + rule id; history is never repriced; authorised manual override records a reason.
- There is no other kind of price list or rule (ADR-S115). The same rule cannot stand twice on a list: 409.

## 7. Approvals

Kernel `ApprovalsService` workflows, entity types `sales_quotation`, `sales_order`, `sales_order_change`,
`sales_credit_override` (credit module), `sales_close_short`. Default bands (configurable, not code): discount ≤ 5 %
none, 5–10 % sales manager, > 10 % general manager; below margin floor → director; amount bands per organization.
Approval delegation (out of office) is a kernel enhancement in SX.

## 8. Credit (S3)
See [`credit.md`](credit.md). Check points: quotation submit, SO confirm, amendment, DO release / trip dispatch,
POS credit sale.

## 9. ATP, reservations, backorders (S4)

- `AtpService.check(product, qty, unit, locations | all, fromDate, horizon)` → per location × day: on hand, reserved,
  unreserved committed demand, incoming supply by source type, cumulative ATP; split proposal (location × date).
- Supply providers (SPI): purchase (open PO remainder by expected date + receiving location), transfer (in transit,
  counted at destination once dispatched), production (later).
- No double count: reservations are netted from on hand, so demand counts only the unreserved remainder; supply counts
  until receipt, then it is on hand; a peg against future supply nets that supply, not on hand.
- Reservation at confirm when `inventory.reservationMode = order`; inside the `StockItem` row lock, same transaction
  as confirm → concurrent confirms cannot oversell. Release on cancel / close short / amendment / expiry; consume on
  issue. Priority, optional expiry, audited reallocation.
- Future supply = soft peg (`SupplyPeg`), never a firm reservation; PO late / cancelled / short → re-run ATP, flag
  lines, notify salesperson, re-peg by priority.
- Production supply shows "not connected"; make-to-order action hidden until a live adapter exists.

## 10. Fulfilment (S5)

- Confirm → `FulfilmentOrchestrator` → `FleetDeliveryOrderService.fromSalesOrder` (reads `SalesOrderQuery`); several
  DOs per order keyed by schedule.
- Collect at yard: weighbridge ticket `sale_delivery` with `salesOrderId` (foreign key) → issue + delivery note.
- Tolerance ± % per product auto-closes a line; close short needs approval.
- Depends on Track C 1.4b (weighbridge ticket ↔ trip).

## 11. Billing, deposits, payments (S6)
See [`sales-postings.md`](sales-postings.md). Modes: regular (per policy), down payment % / fixed, batch (per
customer / period). Deposits through `DepositApplication`. Mobile money via a generic `PaymentGateway` SPI owned by
invoicing (MTN MoMo, Airtel, mock).

Web: `/sales/deposits` (Customer Deposits) lists deposits by status with an open-balance total. From that page a user can
record an advance with or without a sales order, apply a deposit to a posted invoice (partial or full), refund it, void
an unused receipt, and reverse an application from the detail view (needs `payment:void`). The same list appears as a
"Deposits" tab on the CRM customer page. On the sales-order `BillingPanel`, the deposit rows also offer Refund and
Void. Cash-sale deposits stay with their cash sale and get no refund/void/reverse actions here.
Deposit receipt: `GET /customer-deposits/:id/pdf` (`payment:read`) returns an A5 PDF with the business header
(`Organization.receiptHeader`: name, address, phone, TIN), the customer (code and TIN), the linked sales order, the
method and reference, the amount received, the applied / refunded / available balance, the history (applications,
refunds, reversals struck through), who received it, and a "not a tax invoice" note. A void deposit prints as
"DEPOSIT RECEIPT — VOID". There is a Print button on the deposits list, the deposit detail and the sales-order billing panel.
Deposit receipt header (Sales settings → Deposit receipt, `SalesSettings.depositReceiptLayout`, JSONB, V582): title,
business name (blank = company settings name, not the POS receipt header), detail lines (blank = company settings
address / phone / e-mail / TIN), logo on/off, detail lines on/off, received-by/signature line on/off, footer note
(blank = none; default is the "not a tax invoice" note). `PUT /sales/settings` validates it (unknown keys, booleans,
lengths) and merges partial updates. `POST /sales/settings/deposit-receipt/preview` (`sales:configure`) renders the
unsaved layout on the latest deposit, or on a sample. Invoicing renders the receipt through the `DepositReceiptBranding`
interface, which the sales module implements, so invoicing does not depend on sales.
Customer statement (`StatementService`, AR side): deposits sit on the customer-deposit liability, not on AR, so the AR
lines and closing balance are unchanged. The statement adds a `deposits` section built from the deposit subledger:
`openingBalance`, `lines` (each with `date`, `reference` = deposit number, `description`, `received`, `used` and
running `balance`), `totalReceived`, `totalUsed` and `closingBalance`. A receipt adds to the amount held. An
application to an invoice and a refund each use it. A reversed application gives the amount back on its reversal
date. Void deposits are left out. It also adds `netBalance` = AR closing − deposits held (negative = the customer has
money on account). The statement PDF (sales, AR report, portal, e-mailed) prints the section with "Deposits held"
and "Net amount due after deposits" whenever there is anything to show. A filtered sales statement (branch / currency /
type) omits both fields, because deposits are not split that way.
Foreign-currency deposits (ADR-S080): `currencyCode` / `exchangeRate` on receipt, received into a designated account held
in that currency, never revalued, applied only to invoices in the same currency (realised FX at application and
refund). Statement, credit and report totals are in functional value at each deposit's own rate.
Known gaps: no deposit tender at POS/Android; cash-sale and mobile-money deposits are functional only.

## 12. Returns (S7), collections (S8), agreements / rebates / commissions / targets (S9), analytics / portal / AI (S10)
As in the approved plan; detailed here when each phase is authorised.

## 13. API (planned, S1–S2)

| Path | Notes |
|---|---|
| `/sales/quotations` | list (filters: status, customer, salesperson, branch, expiry), create |
| `/sales/quotations/{id}` | get, update (draft) |
| `/sales/quotations/{id}/{submit,approve,send,accept,reject,cancel,convert,revise}` | transitions |
| `/sales/quotations/{id}/{pdf,email,revisions}` | |
| `/sales/orders` | list, create |
| `/sales/orders/{id}` | get, update (draft only) |
| `/sales/orders/{id}/{confirm,hold,release,cancel,close-short,duplicate}` | transitions |
| `/sales/orders/{id}/change-requests` | create, preview, apply |
| `/sales/orders/{id}/{revisions,relations,quantities,pdf,email}` | smart buttons via `DocumentRelationsService` |
| `/sales/pricelists`, `/sales/pricelists/{id}/items`, `/sales/pricing/resolve`, `/sales/margin-floors` | S2 |
| `/sales/teams`, `/sales/settings` | |
| `/sales/reports/{quotations,orders-open,orders-to-fulfil,conversion,pending-approvals}` | R1 ops reports |

Lists use the standard list envelope; errors via `ApiException`; transitions that move money are `@Idempotent`.

## 14. Permissions (planned)
`sales:quotation:{read,write,approve,send,convert}`, `sales:order:{read,read_all,write,confirm,cancel,close_short,hold_release,amend,amend_approve}`,
`sales:pricing:{read,manage}`, `sales:billing:override`, `sales:policy:override`, `sales:report:read`,
`sales:configure`. Visibility without `read_all`: own, unassigned and led-team records, filtered by the user's
branch scope.

## 15. Events (planned, payload `v: 1`)
`sales.quotation.{submitted,approved,sent,accepted,rejected,expired,converted}`,
`sales.order.{confirmed,held,released,amended,cancelled,closed_short,done}`, `sales.fulfilment.decided`,
`sales.return.received` (S7).

## 16. Backward compatibility (checked every phase)
- `/crm/quotations*`, `/crm/pricing*` — same JSON, delegate to sales.
- `/orders` — unchanged for POS / back office.
- Fleet `from-sales-order` legacy path for POS-order sources.
- POS e2e (`reference/e2e`) and Android sync unaffected.

## 17. Migration of CRM quotations (S0)
- Copy `CrmQuotation`, `CrmQuotationLine`, `CrmTeam` into sales tables **keeping ids**; quotation numbering continues.
- Revisions, approvals (`entityType` alias `crm_quotation` → `sales_quotation` through a mapping, originals untouched),
  attachments (owner-type alias), activities, communications, converted POS order references preserved.
- CRM tables write-blocked by trigger for one release; dropped by a later migration after owner verification.
- Verification queries and rollback in `docs/runbooks/sales-quote-migration.md`.

## Deviations

- **Company time zone ([ADR-S105](../adr/ADR-S105-company-time-zone.md), awaiting owner approval).** Report periods,
  targets, commissions, agreements, quotation expiry and "overdue" use the company's day; an invoice is overdue from
  the day after its due date.

### INV-prod — direct sales, warehouses and branch access (2026-12-19)

Spring-only. No route, path or JSON field changes.

- A direct sale whose lines name different source warehouses makes one delivery per warehouse; services go with the
  first one. Before, every line left the header warehouse.
  Deliveries hold three decimals, so a quantity typed with more leaves that rest open on the sale, as before.
- The warehouse of an order header or line must be inside the user's data access: 403 "This warehouse is outside your
  data access". A warehouse already used on the order, or the default one, is not refused. Change requests and the
  warehouse of a delivery follow the same rule. A duplicated order and the replacement order of a return leave a
  warehouse outside the user's access empty instead of failing. An order sent by a field device with such a warehouse
  is refused like any other and shows among the device's failed records.

### IIP J2 — sales returns and stock (2026-11-30, inventory integration program)

Spring-only (the sales module has no Nest counterpart); no route, path or JSON field changes.

- **Inspection moves what came back.** Quarantine / damaged transfers and scrap move exactly the return line's
  `sales_return` receipt rows: their lots (pinned) and the serial units captured at receive; AVCO goods without lots
  move at the cost they came back at. Inspection works under `inventory.serialPolicy = required`.
- **Rejected quantity** is issued back as a linked reversal of the receipt rows (`reversesLedgerId`, the receipt's lot,
  serial and cost; on-hand required), so the delivery's returnable quantity counts it again. Optional input
  `lines[].rejectedSerialNumbers` names the rejected units (each must have come back on the line; one per base unit);
  without it the receipt rows are taken in order. New 400s: "Serial number X did not come back on RMA-…", "Name the N
  rejected serial numbers of …".
- **Credit note lines carry the order line's variant** (and its name), so a return of a multi-variant product credits.
- **Location scope:** receive (receiving location) and inspect (receiving location and the quarantine / damaged
  target) are refused for a user whose sales data scope does not reach the location: 403 "This location is outside
  your data access" (`sales:branch_override` holders are unrestricted, as elsewhere in sales).
- **Lock order:** inspect locks the return, the sales order and its lines before any stock move (as receive). Fleet
  dispatch, proof of delivery and load return of a sales-order trip lock the order and its lines before the delivery
  order, the trip and the stock (`DeliverySourcePort.lockForStock`).
- **Revenue deferral (owner decision 2026-11-30, S5):** `T = max(N − (D − R − W), 0)` with R = goods received back on
  returns (`qtyReturned`), no longer only the credited part, so revenue is held again as soon as the receipt reverses
  COGS; closing the return with a credit lowers N by the same quantity. The unbilled accrual already used this R.
  IIP R1 (P2-2 of the review, P2-1 there): R counts a return while it is open (received / inspected) and once closed
  with `credit_note` or `refund`; a return closed as `replacement` or `none` settles nothing on the sale and drops out
  of R, in the deferral and the unbilled accrual alike (`qtyReturned` itself is unchanged).
- **R1 (P3-7) reservation follow-up:** when re-planning a sales order's reservations after a fulfilment rebuild fails
  (after commit, its own transaction), the order is flagged (`SalesOrder.reservationFollowPending`, V756) and the
  nightly sales reconcile re-plans it and clears the flag.
  Close-short and credit-undelivered still count returns once credited, so goods on an open return are credited
  through the return, never twice. A return closed with outcome `none` / `replacement` keeps its quantity deferred
  (same R as the accrual).
- Tests: `SalesReturnStockIT`, `SalesRevenueDeferralIT` (IIP S4, S5).

### Cash sales retired (ADR-S095, 2026-11-29, V741, owner request)

Spring-only; no parity impact. Branch cash sales (`/sales/cash-sales`, `/sales/branch-profiles`) and the cash Sale
(`saleType = 'cash'`, `/sales/orders/:id/{payments,events,reverse}`) are removed; users sell through sales orders
(`paymentMode = cash` for immediate payment). `saleType` other than `order` is refused (400 "saleType must be one of:
order"). The fiscal provider is `SalesSettings.fiscalProvider` (organization), deviating from ADR-S094 AD-5 (approved by the owner 2026-11-29); fiscal
reconcile needs `sales:invoice:create`. `GET /sales/orders/payment-modes` stays (`sales:order:read` or
`partner:read`). The report-center channel `cash` / alias `branch_cash` and the Branch Cash Sales reports are gone;
`showroomTaxPoint` is dropped. `CashSaleRetiredIT`.

- **Sale status and approval are separate dimensions** (ADR-S094 C1, V732; OD-7 and OD-8 approved 2026-11-28).
  - `status` is `draft | confirmed | done | cancelled`. The former `pending_approval` is a `draft` with
    `approvalStatus = pending`; `in_fulfilment` is `confirmed`, with progress in `deliveryStatus` / `invoiceStatus`.
    Responses carry the old value as `stage` for one release, and list and report filters on the old values still
    match.
  - `confirm` no longer sends an order to approval. It refuses with "This sale needs approval: submit it for approval
    first" until `POST /sales/orders/:id/submit-approval` is approved; `withdraw-approval` takes a submission back.
  - An approval is bound to the order's commercial content and reasons (ADR-S094 §4.2). The approver cannot be the
    creator, the submitter or the last editor of that content; `allowSelfApproval` (default off) lets `sales:configure`
    holders do it, audited. `confirmOnApproval` (default on) keeps the old approve-then-confirm behaviour for orders.
- **Returns, credits and the outcome of a sale** (ADR-S094 C2, V733; AD-9, AD-19 and AD-20 approved 2026-11-28).
  - The order carries its financial outcome: `paymentStatus` (no_charge, not_invoiced, unpaid, partially_paid, paid,
    credit_balance, refunded, credited, written_off), `creditStatus`, `settlementStatus` and the amounts invoiced,
    credited, written off, received, refunded, kept as credit, outstanding and advance held. The list filters on
    `paymentStatus` and `settlementStatus`.
  - `POST /sales/orders/:id/keep-credit` (`sales:credit_note:write`, `{reason}`, audited) keeps the sale's open credit
    on the customer's account, so the sale is settled.
  - An order is done only when no load awaits its proof of delivery, no return is open and no advance is held. An
    `ordered`-policy order invoiced at confirm turns done at the POD, not at dispatch. A zero-value line is never
    invoiced (delivery note only).
  - A return line names the delivery it comes back from (`loadLineId`; the only one by default) and comes back at that
    delivery's cost, lot and serials. `GET /sales/returns/returnable?orderId=` lists what can come back per delivery.
    Serial-tracked goods are received by serial. Inspection records the condition; damaged or defective goods cannot
    be restocked. A refund defaults to the tender of the original receipt.
  - A claim without goods (write-off) needs `sales:return:write_off` and an approver other than the requester.
  - `POST /sales/credit-notes` refuses type `return` against a sale invoice: returned goods go through a sales return.
- **The branch cash sale is a Sale of type `cash`** (ADR-S094 C3a, V735; AD-1, AD-5, AD-6, AD-7, AD-8, OD-1, OD-6,
  OD-8 and OD-9 approved 2026-11-28). The flow is in ADR-S094 §5, under "As built (C3a)".
  - `POST /sales/orders` with `saleType: cash` drafts at the branch's profile. Tenders go through
    `POST /sales/orders/:id/payments` (verify, delete). `POST /sales/orders/:id/confirm` with `{handover}` runs the
    whole sale in one transaction: counter pickup, invoice, one receipt per tender, fiscal outbox. The sale ends
    `done`.
  - Each generic order route accepts the order permission or the cash-sale one; the sale's type decides (403
    otherwise). A user without `sales:cash_sale:read` does not see cash sales, and one without `sales:order:read`
    does not see orders.
  - New routes, not in Nest:
    - `/sales/orders/:id/payments`, `/payments/:paymentId`, `/payments/:paymentId/verify`;
    - `/sales/orders/:id/events`, `/fiscal`, `/fiscal/retry`;
    - `/sales/orders/payment-modes`.
  - Postings: P4 + P8 + P11 only, with no 1215 / 2216 / deposit entries.
  - The invoice is posted as a system step: the confirm runs that one workflow call with `invoice:post` added to the
    caller's own context.
  - Limitations:
    - The prepaid credit decision is `pass` with a prepaid reason.
    - The weighbridge rule still applies at the counter.
    - The sale date is the day of the confirm.
    - Receipts carry no cash session.
    - Mobile money is verified by hand.
    - Negative stock follows the inventory policy.
    - Order-type invoices and credit notes are fiscalised from C4b (built, V738; see the C4b item below).
    - The cash Reverse: see the next item (C3b).
    - The legacy `/sales/cash-sales` flow is unchanged until it is retired.
- **A cash sale is reversed in two phases** (ADR-S094 C3b, V736; owner instruction 2026-11-28). The flow is in ADR-S094
  §7.4, under "As built (C3b)".
  - `POST /sales/orders/:id/reverse` (new): `sales:cash_sale:void`, an Idempotency-Key, `{reason, settlement, lines,
    ...}`.
  - It takes every line back in full, credits the invoice and pays each tender back, or keeps the money as customer
    credit. The sale ends `cancelled` with `reversedAt`; its outcome amounts are kept.
  - Order of the steps:
    1. credit-note approval, if required (409 until approved);
    2. the fiscal cancel (409 until cancelled);
    3. one transaction for the return, the credit note, the settlement and the cancel.
  - The detail shows the `reverse` action and `reversalStage`.
  - `POST /sales/orders/:id/fiscal/:fiscalId/resolve` (new, `sales:cash_sale:review`) settles by hand a fiscal
    operation in `review` or `unknown`.
  - Fiscal outbox:
    - the provider is called outside any transaction;
    - an unknown outcome is looked up before anything is sent again;
    - a resend keeps its request reference;
    - a provider without lookup or deduplication goes to `review`;
    - an operation stuck for 30 minutes raises one alert.
  - Limits:
    - Full reversal only, while the sale has no returns or credit notes; partial returns use the return flow.
    - The refund goes back over the original tenders and must equal what was paid.
    - The approval is asked for before the fiscal cancel, on a prepared draft credit note.
    - No new event: `sales.order.cancelled` carries `reversed: true`.
    - The reversal's fiscal counterpart is the cancel of the sale's fiscal document.
    - New `FiscalDocument` statuses `sent` and `review`.
    - "Fiscal pending" on printed invoices comes in C6.
- **Every customer document names its source** (ADR-S094 C4, V737; AD-13 and OD-3, owner instruction 2026-11-28).
  Details in ADR-S094 §8, under "As built (C4)".
  - Sales creates its documents with a typed `SourceRef`, stored in `Document.sourceKind`:
    - sale invoices: `sale`, `sale_down_payment` or `sale_milestone`;
    - proformas: `sale` (from an order) or `quotation`;
    - sales credit notes (returns, credit flow, disputes, rebates, the cash Reverse): `credit`;
    - the dunning fee: `collections_fee`; legacy cash-sale invoices: `cash_sale`.
  - A database check requires a kind on every sales invoice and credit note.
  - `sourceType` / `sourceId` keep their values and no response changes.
- **Cash sales are recorded on the Sale screens** (ADR-S094 C6, no migration; owner instruction 2026-11-28). Details in
  ADR-S094 §13, under "As built (C6)".
  - Sales → Cash Sales (`/sales/cash`) lists cash Sales; `/sales/cash/new` drafts one; the detail is
    `/sales/orders/:id`. `/sales/orders` and `/sales/orders/:id` accept `sales:order:read` or `sales:cash_sale:read`,
    and the list shows each reader only the types they may read.
  - The cash screen has tender lines, the handover block with serial numbers, the fiscal operations, the Reverse wizard
    and the timeline. Sale lines now carry `serialTracking`.
  - The sale list search also matches a cash sale's buyer name (`customerName`).
  - The web no longer creates legacy cash sales. A legacy draft can only be discarded; a confirmed legacy sale still
    finishes its head-office processing. The legacy routes are unchanged until C8.
  - Limits: no browser end-to-end test; printed invoices do not show "fiscal pending"; the Branch Cash Sales report
    read legacy sales only until C7.
- **Every invoice of a Sale is registered with the fiscal authority** (ADR-S094 C4b, V738; AD-5, owner instruction
  2026-11-28). Details in ADR-S094 §5.5, under "As built (C4b)".
  - A posted invoice of an order-type Sale queues a fiscal `issue` in its posting transaction. A posted credit note on
    a registered sale invoice queues a `credit_note`, sent once the invoice is registered, with its fiscal number.
  - The provider is the sale's branch profile, else `none` (completed at once). A cash Sale keeps its one sale-level
    document (C3a); its Reverse credit note is not registered (C3b).
  - A registered invoice is credited, not cancelled. Cancel is refused while the registration is open (409) and once
    an outside authority registered it (400).
  - The fiscal routes of a sale follow its type: `sales:order:read` (view, retry) and `sales:invoice:create`
    (reconcile) for an order; the cash-sale permissions for a cash sale.
  - Limits:
    - Invoices that do not come from a Sale are not fiscalised.
    - A rejected registration is final (no re-issue).
    - A credit note that names no invoice, or credits an unregistered invoice, is not fiscalised.
    - The EFRIS adapter is still to be written.
- **Sales reports are central, with POS and a ledger reconciliation** (ADR-S094 C7, V739; owner instruction
  2026-11-28). Details in ADR-S094 §9.4.
  - Every billed sale has a channel (12 keys, from the document's source kind). A credit note takes the channel of
    the invoice it credits. The old filter keys `sales_order` and `branch_cash` still filter.
  - POS sales and refunds are part of the report center's sales.
  - Amounts in the functional currency use each document's carrying rate (the rate its journal posted at). Before
    C7, a foreign-currency document created through the API without a rate was reported at rate 1.
  - Branch Cash Sales covers cash Sales and legacy submissions together.
  - New category "Ledger Reconciliation" (`report:accounting`): R5a–R5g per document, the billing-to-revenue bridge,
    and the documents that differ.
  - New views `reporting.sales_orders`, `reporting.sales_register` and `bi.sales_orders`; `channel` and
    `functionalSubtotal` added to `bi.sales_lines`; BI datasets `sales-orders` and `sales-register`.
- **Revenue of goods delivered but not invoiced is accrued at a period end** (ADR-S094 C7b, V740; AD-3 = period-end
  accrual, owner instruction 2026-11-28). Details in ADR-S094 §3.8.
  - New routes `GET /sales/unbilled-accruals`, `GET /sales/unbilled-accruals/preview?periodEnd=`,
    `GET /sales/unbilled-accruals/:id` (`report:accounting`), `POST /sales/unbilled-accruals`
    (`journal_entry:post`) and `POST /sales/unbilled-accruals/:id/cancel` (`journal_entry:reverse`). Both commands
    need an Idempotency-Key.
  - Per sale line, A = max(D − R − W − N, 0) as of the end of the period-end day, valued at the net unit price and
    the sale's rate. Dr `unbilled_receivable` / Cr the invoice's revenue account, no VAT, dated the period end; the
    mirror entry is dated the next day. One posted accrual per organization and day; cancelling reverses both.
  - Not accrued: services and lines without a product; deliveries billed by a historical Fleet goods invoice; and, since
    2026-12-22, what can never be invoiced (damaged, missing or refused on delivery, or decided not to be billed).
    Refused while the revenue policy is `at_ownership_transfer` (cannot be switched on today).
  - No automatic month-end job: the accountant posts it from Sales → Reporting → Unbilled Revenue Accruals.
- **Revenue invoiced before the goods leave is deferred** (ADR-S094 C2b, V734; AD-2 = contract liability, AD-16 =
  release at dispatch, approved 2026-11-28).
  - A posted invoice that bills more than has been dispatched moves the revenue of the difference to the contract
    liability (`unearned_revenue`): Dr revenue / Cr contract liability, source `sales_revenue_deferral`. Dispatch
    releases it (source `sales_revenue_release`). A POD with goods brought back, or a returned load, holds it again. A
    cancelled invoice drops it.
  - Each invoice line keeps its own functional amount per unit, so the liability is never revalued.
  - The sale detail shows `qtyDeferred` / `amountDeferred` per line and `revenueDeferred` on the sale.
  - `POST /sales/orders/:id/lines/:lineId/credit-undelivered` (new): needs `sales:order:close_short` +
    `sales:credit_note:write`, `{reason}`, and an Idempotency-Key. It posts quantity credit notes for what was invoiced
    but not delivered, then closes the line short.
  - `close-short` is refused while a line has invoiced goods not delivered.
  - Limitation: a value credit note on goods still deferred reduces revenue at once and leaves the deferral as it is.
    Revenue and the liability are right again once the goods leave.
- **Taxed down payments are deducted on the final invoice** (ADR-S094 C1b, V731, fixes D-VAT-1; AD-14 pro-rata, AD-15,
  AD-17). With `depositTaxPoint = receipt` a regular invoice of `POST /sales/orders/:id/invoices` carries one negative
  deduction line per posted taxed down payment and consumes its deposit when posted. A regular invoice is refused while
  a taxed down-payment invoice of the order is still a draft. See `sales-postings.md` §5a and the
  [invoicing deviation](invoicing.md#deviations).
- **IPR Phase 1a (2026-11-27; owner sign-off required).**
  - **F2: restock only what left stock.** A return line with no recorded stock issue (for example an order-policy
    line invoiced but never delivered) is a financial credit only. Receive and inspect move no stock. A line with an
    issue is capped by what that issue still has out, net of every return already linked to it (credit-note restocks
    included), less what returns not yet received have claimed. Over the cap, `POST /sales/returns` answers 400 with
    the existing "more than returnable" refusal. Before, a return restocked goods that never left, at the current
    cost.
  - **M-27.** `POST /sales/orders/:id/reserve` runs in one transaction. It locks the sales order first, then each
    line's cell, so two concurrent reserves cannot both take the same free stock.
  - **LK-3.** The fulfilment rebuild, `recomputeInvoiced` and return receive/close lock the `SalesOrder` row before
    its `SalesOrderLine` rows, the order every other sales path uses. Posting or cancelling an invoice of the order, and
    posting a credit note on it, lock the `SalesOrder` row before the document, its number and the ledger (2026-12-23).
  - **F5.** A cash-sale confirm, an invoice auto-issue or collection, and a fleet delivery that is not the sales
    order's own are refused when they would take stock reserved for sales orders ("Only X of P is free in L; Y is
    reserved for sales orders. Release or deliver those reservations first."). POS, stock documents, transfers,
    production and quarry issues are not covered (see the IPR 1a evidence file).

- **R6 accounting policy settings (2026-11-26, V683, owner-approved 2026-11-27).** New `SalesSettings` keys, each defaulting to
  the shipped behaviour: `showroomTaxPoint` (`at_confirm` | `at_invoice`), `overOrderExcess` (`bill` | `absorb`),
  `rebateTaxId` (tax or null). `depositTaxPoint = receipt` now also refuses a plain advance on a taxed order at
  `POST /sales/orders/{id}/deposits`, `POST /customer-deposits` (with `salesOrderId`) and the mobile-money deposit
  initiation, pointing to the down-payment invoice. The accountant's choices are recorded in `sales-postings.md`,
  "Sales Accounting Go-Live Sign-off".
No parity routes are involved. Behaviour changes of the 2026-11-26 readiness fixes (R2–R5, owner-approved 2026-11-27):

- Money routes of orders, cash sales, deliveries and returns require an Idempotency-Key (400 without one).
- Credit approval of a draft re-runs the full confirm checks in a savepoint; when they fail the order stays a draft and
  the requester is told why. A `pending_approval` order is no longer confirmed by a credit approval. Pending credit
  requests close when the order is deleted or cancelled. Sales events go out after commit only.
- Down payments of an order together may not exceed the order total.
- Close short and approved change requests resync the delivery order; a change that leaves less than is already planned
  on deliveries is refused. A trip may not dispatch more than the order line (plus its tolerance) allows.
- Serial-tracked lines name their serial numbers before dispatch (`POST /sales/deliveries/:id/issue` takes an optional
  `{lines:[{loadLineId, serialNumbers}]}`; column `FleetLoadLine.serialNumbers`, V677). Returns name the serials that
  came back.
- A material delivery edit (lines, date, warehouse) clears its approval; neither the creator nor the last editor may
  approve; only a delivery that has not left can be approved. Approval and blocking QC run from every dispatch route,
  fleet trip routes included (`DispatchGate`).
- The handover may not mark an order with stocked goods, or with deliveries, dispatched/delivered.
- Order status refresh runs under the order lock; an order closed short on every line before anything left becomes
  done. Re-planning reservations after a change respects `reservationTrigger = none`.
- A draft save carrying an older `version` answers 409. Header references (warehouse, site, payment term, team, branch)
  must belong to the organisation (404).
- Business dates (issue, deposit, planned delivery, numbering year) use the organisation's business zone.
- The backorder and reconcile jobs run one transaction per order.

Behaviour changes of the 2026-11-26 R6/R7 round (owner decisions 2026-11-26 for DEL-9 and INV-11; the rest owner to
approve):

- **SO-10** Order approval needs the new permission `sales:order:approve` (V678 grants it to every role holding
  `sales:quotation:approve`). Approve and reject decide the kernel approval request; a multi-step policy keeps the order
  pending until its last step.
- **DEL-9a** Damaged and short quantities at delivery move their issue cost out of cost of goods sold into a
  "Delivery losses" expense account (setting `deliveryLossAccountId`, else 5190 created on first use; switch
  `deliveryLossPosting`, default on). A proof-of-delivery correction posts only the difference
  (`FleetLoadLine.lossValue`, V680). No carrier claims. Since accounting Wave D (D5) the entry is dated the day the
  goods were delivered (`receivedAt`), or today when that day's period is closed; before, the moment it was entered.
- **DEL-9b** Goods the customer rejects (proof of delivery, or a whole-load return for customer_rejected /
  wrong_product / damaged) go into a quarantine location (setting `rejectedQuarantineLocationId`, else the virtual
  location SALES-QUARANTINE; switch `rejectedToQuarantine`, default on), not back into saleable stock. A failed attempt
  (site closed, etc.) still returns to the yard.
- **DEL-8** Issuing a delivery refuses stock that is firmly reserved for another order (400 "Only X of P is free at this
  location; Y is reserved for other orders").
- **DEL-10** What can be returned is the accepted quantity for delivered goods (not rejected, damaged or short).
- **DEL-11** An issued gate pass whose source quantities fell below the pass is flagged `source_quantity_changed` and
  cannot gate out.
- **DEL-12** `GET /sales/deliveries/:id/note` views without counting a print; `?print=true` counts. One live delivery
  order per sales order is enforced under an advisory lock.
- **SO-9** Duplicating an order keeps variant, source location, tolerance, discount amount, dimensions and a future
  promised date. **SO-13** The order list total is in base currency (`total`) with a `byCurrency` breakdown; credit
  checks convert foreign-currency orders to base.
- **INV-12** Dunning works per customer and currency, net of open credit notes and unallocated receipts; fees and holds
  apply once per customer per run; emails go after commit (`DunningEntry.currencyCode`, V679). A document without a
  currency counts as the organisation's base currency, and every entry stores the code (2026-11-27: a base-currency
  entry stored as NULL read as a pre-V679 all-currency reminder and suppressed the same run's other currencies).
- **X-7** `GET /sales/deliveries` pages on the server (`limit`, default 500, max 1000; `offset`; `search`) and returns
  the filter's total in `X-Total-Count`; reconciliation is scoped to open orders and orders done in the last 90 days
  unless `orderId` or `all=true` is given (`limit`/`offset` too). The backorder report shows at most 1000 lines and the
  backorder job takes 500 orders per run. Index V682.
- **X-6** Reads and writes by id in sales, invoicing and fleet services also filter by the organisation.


### IPR review 1 (2026-11-27, awaiting owner approval)

- **Returns of goods not issued by fleet (review 2, N2).** Receiving a sales return finds the order line's stock issue
  on every path: its fleet load lines (also a delivery of the line's invoice), a legacy load line without its code
  (the trip's `fleet_trip` issue rows of the product), and the line's invoice issue (`sales_invoice` rows of the linked
  invoice line). The goods come back against those rows, never more than they still have out. When none exists, the
  line restocks nothing and an open `InventoryException` of kind `sales_return_unmatched` (payload `returnId`,
  `orderLineId`, `receivedQty`) asks staff to check and restock by hand. Like other open stock exceptions it holds a
  period close until resolved.

- **IIP LK-4: reservations follow a fulfilment rebuild after its commit** (branch `phase/IIP-j4`; evidence [J4](../audits/iip-evidence/J4.md)).
  `SalesFulfilmentService.rebuild` re-plans the order's reservations (`followOrder`) once its transaction committed, in
  a transaction of its own (sales order → cells in the engine's order), not while a dispatch still holds the quant
  locks of the cells it issued. Reservations are soft state: a failure there is logged and the rebuild stays committed.


## Central pricing engine (ADR-S022)

**Price table of a product (ADR-S115).** `GET /sales/pricing/product-prices?productId=&variantId=` (`sales:pricing:read`): the units of the product
and, per pricelist (`levels`), a cell for each: `own`, `price` with `source`, `inherited` with `inheritedSource` (what holds without the product's own prices), and
`special`, the other rules for it. Without `productId`: the lists alone. Saved by `POST|PATCH /products` (`docs/spec/core.md`). `POST /sales/pricing/resolve` takes
`pricelistId`, the list chosen for the sale, and answers `madeOf`: the full packs and single ones of a price. `GET /sales/pricing/history`: every change of a
selling price, with person, unit, variant and currency. A rule for a unit the product does not convert to is refused: 400.

**Full packs (ADR-S115).** `GET|PUT /sales/pricing/policy` carries `packPricing` (default false). On: as many pieces of a line as fill a pack have
the pack's price, the rest the single one, on the normal prices and on every pricelist; a line in a pack unit is priced by the pieces it holds. The
normal price is then answered with the source `pack_price`. `PUT` takes `precedence`, `packPricing` or both; what is not sent stays. On or off,
a pricelist rule for the unit being sold goes before one per stock unit of the same priority, item and customer. Tests: `PackPricingIT`, `SyncOfflineTillIT`.

`SalesPricingEngine` prices every channel (sales directly; POS orders, invoices, manual delivery orders and CRM through
`core.PricingEngine` / `PriceListService.resolve`). Tiers in `PricingPolicy.precedence` (default: agreement,
customer_rule, crm_rule, customer_pricelist, category_pricelist, price_list, branch_default, org_default,
standing_discount; catalogue list last). Every result carries `breakdown` (base, discount, net, tax, final, line totals).
`PriceSnapshot` (insert-only) records each line at sales order confirmation, invoice posting, POS billing and manual
delivery order creation. Routes added: `GET|PUT /sales/pricing/policy`. Tests: `CentralPricingIT`, `PriceListIT`.

Site price lists (ADR-S075): a price list with `customerSiteId` (a `FleetCustomerSite` of the customer; never a default
list) prices only quotes / orders / invoices for that delivery site. Tier `site_pricelist` sits after `promotion`; an
org policy saved before it existed gets it inserted ahead of the first tier that is not agreement / promotion. The
site is passed as `siteId` to `POST /sales/pricing/resolve`. Invoices raised from a delivery order or a site-tagged
sales order store `customerSiteId` / `projectId` in `Document.data`.

## Delivery & fulfilment handover (orders and invoices)

Same model as the branch cash sale delivery tab (`docs/spec/cash-sales.md`), stored in `SalesHandover` (V350, one
row per `sourceType` + `sourceId`, created on first update; until then defaults come from the source document).

| Route | Permission |
|---|---|
| `GET/PATCH /sales/orders/:id/handover` | `sales:order:read` / `sales:order:write` |
| `GET/PATCH /sales/invoices/:id/handover` | `invoice:read` / `invoice:update` |

- Method `pickup` (customer collect from a store / warehouse `locationId`) or `delivery` (to site, `address`).
- Status `pending → scheduled → dispatched → delivered`, or `failed`. Dispatched / delivered need the order
  confirmed (or in fulfilment / done) or the invoice posted / paid. Scheduled needs `scheduledDate`; non-pending
  delivery needs `address`, non-pending pickup needs `locationId`. Delivered stamps `deliveredAt` / `deliveredById`
  and then only `receivedBy` and `notes` stay editable. A cancelled source is read-only.
- On a sales order, method / address write through to `SalesOrder.deliveryMethod` (`collect` ↔ `pickup`) and
  `deliveryAddress`. Logistics only: stock still moves through fleet delivery orders / invoice posting.
- Site details (V365, 2026-11-05 owner request): `landmark` (GPS / landmark), `loadingSite`, `deliveryScope`
  (`full|partial`, 400 `deliveryScope must be one of: full, partial`) and `offloadingEquipment` (`yes|no`, 400
  `offloadingEquipment must be one of: yes, no`). All optional; web drops landmark / offloading for customer collect.

## SG-1 to SG-12 (2026-11-06)

Decisions and behaviour changes: [ADR-S059](../adr/ADR-S059-sales-gap-closure.md). Migrations V401-V409.

| Phase | Routes and settings | Tests |
|---|---|---|
| SG-1 access | `sales:cost:read`, `sales:branch:override`; scope on orders, quotes, collections, report center | `SalesAccessIT` |
| SG-2 orders | `stockCheckPolicy`, `orderApprovalAlways`, `notifyOnHold`, `notifyOnShortage`; `POST /sales/orders/{id}/lines/{lineId}/source-location` | `SalesOrderPolicyIT` |
| SG-3 quotes | `/sales/quotations/{id}/pdf`, `/email`; `/sales/lost-reasons`; daily expiry job; TRIP and LOAD units | `SalesQuoteProformaIT` |
| SG-4 proforma | `/sales/proformas`, `/{id}/pdf`, `/{id}/email`; `POST /sales/orders/{id}/proforma` | `SalesQuoteProformaIT` |
| SG-5 customers | `/sales/customers/duplicates`, `/import`, `/export`, `/{id}/profile`, `/suspend`, `/reinstate`, `/merge` | `SalesCustomerIT` |
| SG-9 delivery | `/sales/deliveries`, `/reconciliation`, `/{id}/issue`, `/approve`, `/confirm`, `/photos`, `/note`; `/sales/orders/{id}/milestones`, `/recurring` | `SalesDeliveryIT` |
| SG-6 pricing | `/sales/promotions`, `/sales/price-limits`, `/sales/pricing/grid`, `/lists`, `/history` | `SalesPricingToolsIT` |
| SG-7 returns | `damaged` disposition, `rejectedQty`; `/sales/credit-notes`, `/allocate`, `/refund`, `/pdf`; `/sales/invoices/{id}/write-off` | `SalesReturnFlowIT` |
| SG-8 credit | `overLimitPolicy`, `cashBypassesCredit`; `/sales/credit-requests`; `/sales/customers/{id}/credit-by-branch`; policy `enforcePeriodAndReview` | `SalesCreditPolicyIT` |
| SG-10 statements | `/sales/statements/{id}`, `/outstanding`, `/send-bulk`, `/log/{id}/confirm`, `/disputes` | `SalesStatementIT` |
| SG-11 commissions | rule tiers, splits, product and customer scope; statement adjustments, disputes, paid, carry-forward, PDF | `SalesCommissionTargetIT` |
| SG-12 targets | target `metric`, `periodType`, alerts job; `/sales/analytics/kpis`; since 2026-12-22 each target carries `dueAmount` (its part to date) and `status` (`achieved`, `on_track`, `behind`, `missed`, `no_target`) | `SalesCommissionTargetIT` |

Known limits:

- `Pricelist` and `PriceList` are not merged (ADR-S059 §4).
- A merged customer's balance rolls up in Sales KPIs and Sales statements only.
- Numbering per branch covers sales orders. The organization is the legal entity.
- Agreement on a quotation has an API field and project auto-pick, no picker on the quotation screen.
- Commission `paid` basis costs lines at current product cost; only `invoiced` uses actual cost.
- Customer deposits in reports are still not converted (no rate stored).

## SG-0 stabilization (2026-11-06)

Defects fixed from the Sales gap audit; `SalesStabilizationIT` and `SalesReturnIT` pin them.

- `priceSource` accepts `price_list` on quotation and order lines (V400).
- A return closed with a refund pays only the credit left after the invoice's open balance (`takeOpenCredit`). When the
  credit clears the balance entirely, no payment is made and `refundPaymentId` stays null.
- A sales order's invoice carries the order's currency and rate. Sales reports convert documents, order totals and
  payments to base currency at the stored rate.
- Quotations save `branchId`, `paymentTermId`, `siteId`, `deliveryAddress` and line `uomId`, and price with the header's
  site, branch and currency. Orders price with theirs too.
- New quotations and orders, and confirming a draft order, answer 400 `This customer is not active`.

Known limits, left for later phases:

- Quotation reports stay in document currency. Quotations gained `exchangeRate` and pass it to the order in SG-3.
- Customer deposits in reports are not converted (no rate stored).
- Invoices already billed at rate 1 from foreign orders are not changed; check production before relying on old totals.

## Quotation form layout (2026-11-09, V431)

Odoo-style quotation form (`/sales/quotations/new`, `/sales/quotations/:id`; reference `references/invoice-reference/quotation-ui.png`).

- **Section and note rows.** A quotation line may carry `displayType` = `line_section` or `line_note` with only a
  `description`. These rows keep their place (`sortOrder`), carry no amounts, and are left out of submit
  ("Add at least one line before submitting"), the discount and margin checks, conversion (sales order, counter
  order, proforma), the PDF and print templates. An unknown value is refused with
  `displayType must be one of: line_section, line_note`.
- **Delivery date.** `SalesQuotation.commitmentDate` (optional) becomes the sales order's `commitmentDate` on conversion
  unless the convert request sets one.
- **Lead time.** `SalesQuotationLine.leadTimeDays` (optional, ≥ 0; `leadTimeDays must not be less than 0`).
- **Web.** Header: Customer, Delivery address | Expiration, Quotation date, Payment terms, Delivery date. Tabs:
  *Order Lines* (Description · Quantity · Unit Price · Amount; optional columns Product, Product Variant, Unit of
  Measure, Lead Time, Disc.%, Taxes, Unit Cost, Margin, Margin (%), Tax Excl., Tax Incl., remembered per browser;
  Add a line / section / note, Catalog, drag to reorder, section subtotals; terms below the lines; totals with one
  row per tax) and *Other Info* (salesperson, branch, currency, dates, customer credit, notes). The
  **Tax Excl. / Tax Incl.** toggle sets whether the unit prices on an editable quotation include tax (sent as
  `taxInclusive` on every line) and switches the Amount column; on a locked quotation it only switches the display.

## Product images on quotations (2026-11-12, V483)

Some customers want product pictures on their quotations, others do not, so the feature is a setting.

- **Setting.** `SalesSettings.quoteLineImages` (boolean, default `false`), edited in Sales settings → Quotations and in
  CRM settings → Quotation approval (`PUT /sales/settings` or `PUT /crm/config/settings`; also returned in
  `GET /crm/config/lookups` → `settings`).
- **Detail.** `GET /sales/quotations/{id}` returns `lineImages` (the setting) and, per line, `productImage`: a fresh
  signed URL of the product's image, or `null` (setting off, no product, no image).
- **Web.** While the setting is on, the lines table offers an optional **Image** column (thumbnail, opens full size).
  Each user shows or hides it; the choice is remembered per browser apart from the other optional columns, so it
  starts shown when the setting is turned on.
- **Print and PDF.** *Print* and *Download PDF* add an Image column exactly when the user sees it
  (`GET /sales/quotations/{id}/pdf?images=true|false`). Without `images` (e.g. the emailed PDF) the PDF follows the
  setting. While the setting is off no image prints, whatever `images` says. A picture that is missing, too large
  (> 5 MB) or in a format the PDF library cannot read (e.g. WebP) leaves its cell blank.
- Tests: `SalesQuoteProformaIT.productImages`, `SalesDocumentPdfTest`.

## Quotation layout (2026-11-19, V579, owner request)

Extension (no Nest counterpart). Users choose how quotations print without editing HTML (the HTML designer in
Settings → Print templates stays separate and is not used by quotations).

- **Setting.** `SalesSettings.quoteLayout` (JSONB, default `{}`). `GET /sales/settings` returns it with every key
  filled in (`QuoteLayout.DEFAULT`); `PUT /sales/settings` `{quoteLayout: {...}}` takes a partial object merged onto the
  saved one. Keys: `title` (≤ 60, blank = `QUOTATION`), `companyName` (≤ 120, blank = company settings name),
  `showLogo`, `showCompanyDetails`, `accentColor` (`#RGB` / `#RRGGBB`), `paperSize` (`A4|A5|Letter`), `orientation`
  (`portrait|landscape`), `showUnit`, `showDiscount`, `showTax` (default off), `showSize`, `showSections`,
  `showSalesperson`, `showNotes`, `showTerms`, `showSignature` (default off), `headerText` (≤ 2000), `footerText`
  (≤ 500, every page). Errors (400): `quoteLayout.<key> should not exist`, `quoteLayout.<key> must be a boolean value`,
  `quoteLayout.<key> must be at most <n> characters`, `quoteLayout.accentColor must be a hex colour like #1F2937`,
  `quoteLayout.paperSize must be one of: A4, A5, Letter`, `quoteLayout.orientation must be one of: landscape, portrait`,
  `quoteLayout must be an object`.
- **Letterhead style (2026-12-25, owner request; no migration).** `template` (`classic` default, `letterhead`),
  `bannerFileId` (an uploaded PNG / JPEG, blank = logo and company details) and `titleColor` (`#632423`). `letterhead`
  renders `SalesQuotationFormPdf`: banner across the page, centred title, *Bill to* block (customer, company, TIN,
  address, phone, email, agent, project = the agreement's project name, delivery location) beside number and dates, a
  ruled table (S/N, description, type = variant, UOM, qty, unit price, total price; Disc % only when a line is
  discounted) and subtotal / VAT / total. Prices print before tax, tax-inclusive ones converted, so the lines add up to
  the subtotal; optional lines stay outside it. Errors: `quoteLayout.template must be one of: classic, letterhead`,
  `quoteLayout.bannerFileId must be the id of an uploaded file`. Sales orders and proformas keep their own layout.
- **Company name.** Quotations print the company settings name (`Organization.name`, Settings → Developer company
  settings) unless the layout's `companyName` overrides it. Before, they printed the POS receipt header's business name.
  Contact lines: organization settings `address` / `phone` / `email` / `taxNumber`, falling back to the receipt header;
  logo: the company settings logo.
- **PDF.** `GET /sales/quotations/{id}/pdf` (and the emailed PDF) renders `SalesQuotationPdf` with the layout: logo and
  company on the left, title, number, customer, dates and salesperson on the right; an accent-coloured lines table with
  optional Image / Unit / Disc % / Tax columns; section and note rows; the size under the description; totals; notes,
  terms, signature block; footer text and page number on every page. Proformas keep `SalesDocumentPdf`.
- **Preview.** `POST /sales/settings/quote-layout/preview` `{layout}` (`sales:configure`) returns the PDF inline for an
  unsaved layout, on the latest quotation the user can see, or on sample lines. Nothing is saved.
- **Web.** Sales settings → *Quotation layout* card (options, live preview, own Save). The quotation's *Print* now prints
  the same server PDF through a hidden frame (the browser-built print page is gone), so Print, Download PDF and email
  look the same.
- Tests: `SalesQuotationPdfTest` (defaults, validation, rendering), `SalesQuoteProformaIT.quoteLayout`.

## Delivery & fulfilment management (2026-11-13, V484, owner request)

Post-parity enhancement (not in the Nest reference). One sales order → many deliveries; a delivery is the existing
manual-carrier `FleetLoad` (SG-9), so stock, costing, billing and discrepancies keep their single path. The order's
Delivery & fulfilment tab (`web/src/pages/sales/delivery/`) manages everything inline.

| Route | Permission |
|---|---|
| `GET /sales/orders/:id/delivery-summary` | `sales:delivery:read` |
| `POST /sales/orders/:id/deliveries` (extended) | `sales:delivery:write` |
| `PATCH /sales/deliveries/:id` | `sales:delivery:write` |
| `GET /sales/deliveries/:id/history` | `sales:delivery:read` |
| `POST /sales/deliveries/:id/issue` (was `write`) · `/depart` | `sales:delivery:dispatch` |
| `POST /sales/deliveries/:id/confirm` (was `write`) · `/fail` · `/return` | `sales:delivery:confirm` |
| `POST /sales/deliveries/:id/cancel` | `sales:delivery:cancel` |

V484 grants the three new permissions to every role holding `sales:delivery:write` (no access lost).

- **Per delivery** (FleetLoad columns): `deliveryMethod` (`customer_collect|site_delivery|warehouse_transfer|courier`),
  `scheduledTime` (HH:mm), dispatch warehouse (`locationId`), `destinationLocationId` (required for a transfer),
  `deliveryAddress`, site contact, driver + phone, vehicle + type, `transportCompany` (required for courier),
  `trackingNumber`, `route`, `offloadingEquipment`, `expectedArrivalAt`, `arrivedAt`, `transportCost`, `tripExpenses`,
  `attemptFailed`, `rescheduledFromId`. A plate is optional for customer collect and courier only.
- **Stage** (derived): planned/loading/weighed → `scheduled`; `dispatched`; `in_transit`; delivered/closed →
  `delivered`, or `partially_delivered` when any line delivered less than dispatched; returned → `failed`
  (`attemptFailed`) or `returned`; `cancelled`.
- **Order stage** (summary, independent of each delivery): `delivered` when every line's delivered ≥ ordered (ordered =
  quantity − closed short), else `partially_delivered` if anything delivered, else `dispatched` if anything on the
  road, else `scheduled` if anything planned, else `pending`. `SalesOrder.deliveryStatus` is unchanged.
- **Quantities per line, one bucket each**: scheduled (planned on open trips), dispatched (on the road), delivered
  (accepted at POD), rejected, damaged, shortage (= dispatched − accepted − rejected − damaged), returned (whole-load
  returns / failed attempts). Outstanding = ordered − delivered. To schedule = ordered − scheduled − dispatched −
  delivered − damaged − shortage (rejected and returned goods can go again). Percent delivered is weighted by line
  value (falls back to the line average with no prices).
- **Rules**: over-planning is refused under the delivery-order lock (no override); concurrent first deliveries on one
  order are serialised by a transaction advisory lock; quantities change only while `planned` (`FleetDispatchService
  .replan`); after dispatch only tracking, contact and costs change, after delivery only costs. Stock is issued once
  at dispatch; confirmation only returns rejected goods; fail / return bring the whole load back at issue cost. POD
  quantities cannot exceed what was dispatched.
- **Documents**: per-delivery note PDF (existing), POD photos and signature, and DMS attachments on record type
  `sales_delivery`. History = `AuditLog` rows of the `FleetLoad`.
- **Order plan** (`SalesHandover`): methods `transfer` and `courier` added; new fields `gpsCoordinates`,
  `offloadingSite`, `destinationLocationId`, `courierName`. The sales order tab no longer offers the manual handover
  status buttons (Mark dispatched / delivered without stock movement); the status comes from the deliveries. The
  invoice handover tab is unchanged.
- Tests: `SalesDeliveryManagementIT` (multi-product partials, edit / re-plan / cancel / history, fail and reschedule,
  shortage / damage / rejection, whole-load return, methods, concurrency, permissions).

Invoices and branch cash sales (new and saved) use the same delivery tab layout (`HandoverDeliveryView`): status
stepper with actions, overview tiles, the delivery plan panel, transport & schedule, receipt & notes and line
fulfilment. They keep their single-handover model (`/sales/invoices/:id/handover`, `/sales/cash-sales/:id/delivery`):
no trips and no stock movement from the tab. Cash sales offer customer collect / delivery only (their column CHECK);
invoices offer all four methods. Invoice handover lines now return `uomCode`.

### Delivery columns, delivery note and returns (2026-11-13, V485, owner request)

Post-parity enhancement on the delivery tabs of sales orders, invoices and branch cash sales.

| Route | Permission |
|---|---|
| `GET /sales/invoices/:id/handover/note` (PDF) | `invoice:read` |
| `GET /sales/cash-sales/:id/delivery-note` (PDF) | `sales:cash_sale:read` |

- **Deadline** (V485): `SalesHandover.deadline` and `SalesSubmission.deliveryDeadline` (DATE), the date the goods must
  reach the customer by (the scheduled date is when they are planned to leave). Editable like the other plan fields
  (`deadline` / `deliveryDeadline` on the existing PATCH routes, `<field> must be a valid ISO 8601 date string`); locked
  once delivered. A sales order without one falls back to its commitment date, then its requested date
  (`delivery-summary.deadline`).
- **Line columns** (optional, chosen per user with the sliders button; remembered in browser storage):
  date scheduled, deadline (red when past with quantity outstanding), demand, picked (tick when the whole line is
  picked), issued / dispatched, delivered, invoiced, returned, outstanding, progress. Sources: sales order —
  `delivery-summary.lines[].picked` (loaded, else dispatched, on loading → closed trips), `invoiced` (`qtyInvoiced −
  qtyCredited`), `customerReturned` (`qtyReturned`, received RMAs) + `returned` (whole-load returns),
  `scheduledDate` (earliest planned date of a trip not yet dispatched); invoice handover lines — `pickedQty` (full once
  dispatched / delivered), `invoicedQty` (= quantity), `returnedQty`; cash sale lines — `returnedQty`. The deliveries
  table gains optional Delivery note, Deadline, Returned / rejected and Delivered-on columns.
- **Returns**: sales order — `delivery-summary.returns` (its `SalesReturn`s with lines); invoice — `handover.returns`,
  the credit notes whose `reversedDocumentId` is the invoice; cash sale — `returns`, a void after confirm (all lines
  back) plus credit notes against any of its head-office invoices. Only posted / paid credit notes count towards a
  line's returned quantity (spread by product in line order, capped at the line quantity); drafts are listed with
  `counted: false`.
- **Delivery note**: invoice and cash sale notes are numbered `DN/<document number>` (derived, no sequence) and print
  from `SalesDeliveryNotePdf` (company, delivery address, source document, shipping / scheduled / deadline dates,
  ordered / delivered / returned per product, receipt or signature lines). Sales order deliveries keep the trip note
  (numbered at dispatch); the delivery dialog and the order tab show an on-screen preview and list the notes.
- Tests: `SalesHandoverIT.invoiceColumnsReturnsAndNote`, `SalesHandoverIT.orderDeadlineDefault`,
  `CashSaleIT.deliveryAndFulfilment`, `CashSaleIT.voidSale`.

### Delivery documents (2026-11-14, owner request)

- The delivery details of branch cash sales, sales orders and invoices gain a **Delivery documents** section: the
  printable delivery note(s) — preview, print, PDF (orders list one note per dispatched delivery) — and an upload area
  for delivery documents (signed delivery note, proof of delivery, waybill, photos).
- Uploads use their own DMS record types (built-ins, "sales" workspace), kept apart from the record's other files:
  `cash_sale_delivery` (SalesSubmission; read `sales:cash_sale:read`, write `sales:cash_sale:create`),
  `invoice_delivery` (Document; `invoice:read` / `invoice:update`), `sales_order_delivery` (SalesOrder;
  `sales:order:read` / `sales:delivery:write`). Per-trip files stay on `sales_delivery`.
- `SalesDeliveryNotePdf` prints a letterhead (`SalesLetterhead`): the company logo (Developer settings) and the
  receipt-header business name, address lines, phone and TIN, falling back to the organization name.
- Tests: `SalesHandoverIT.deliveryDocumentRecordTypes`, `CashSaleIT.deliveryAndFulfilment`.

### Weighbridge tickets on Sales deliveries (Phase A1, 2026-11-14, no migration)

Read-only visibility of the Fleet weighbridge. Fleet stays the only place that weighs, voids and reissues tickets;
Sales stores no ticket data. Plan: Phase A (A1 → A4), owner-approved 2026-11-14.

- `GET /sales/deliveries/{id}` adds:
  - `weighbridgeTickets`: every ticket of the truck, oldest first, including the void / reissue chain. Each ticket has
    the number, status, plate, trailer, driver, both weighings (kg, time, source, operator), gross / tare / net,
    `isManual`, `usedStoredTare`, tolerance and variance, the latest exception status, `voidReason`, `replacedById`,
    `reissuedFromId`, the trip-feed status, `feedsTrip`, and a derived `verification`.
  - `weighbridge {required, feedingTicketId}`.
- `verification` is derived; there is no column. Values: `verified` (completed within tolerance),
  `approved_exception` (completed after an approved tolerance exception), `pending_exception`, `in_progress`,
  `cancelled`, `voided`.
- `GET /sales/deliveries` (and the detail) add `weighTicketId`, `weighTicketNumber`, `weighNetKg`,
  `weighTicketStatus`, `weighWithinTolerance` and `weighVerification`, all taken from the ticket that fed the truck.
- New route `GET /sales/deliveries/{id}/weigh-tickets/{ticketId}/pdf` (`sales:delivery:read`):
  - returns the ticket PDF stamped "COPY (view)";
  - does not count as a print (`printCount` unchanged), and is audited as `reprint` with `copy: "view"`;
  - returns 404 for a ticket of another delivery, 400 unless the ticket is completed or void.

  No `weighbridge:*` permission is needed. The Fleet print route still needs `weighbridge:weigh`.
- The delivery note shows "Weighbridge ticket: WBT-… / Gross · Tare · Net kg" (flagged when manual) instead of the
  raw source id.
- Web:
  - a Weighbridge tab and a summary line in the delivery dialog;
  - a ticket column and section on `/sales/deliveries`;
  - the link to the weighing screen shows only with `weighbridge:read`.
- No behaviour change: weighing, dispatch, stock issue and billing are unchanged. The weighed basis still bills at
  dispatch; A4 moves invoiceability to after POD (D1).
- Fix included: registering a ticket from a Sales delivery failed with "Sales order not found". The trip pre-fill put
  the `SalesOrder` id into `salesOrderId`, but the check looked in the POS `"Order"` table. The check now accepts a
  `SalesOrder` or, as before, a POS `Order`.
- Tests: `SalesWeighbridgeIT` and `FleetDeliveryNoteWeighLineTest`.

### Customer weight evidence on the proof of delivery (Phase A2, 2026-11-16, V496)

The customer's own weighing of a delivered truck is **reconciliation evidence only**. It never changes the quarry
ticket, stock, the delivered quantity or any document. It can raise **weight claims** (discrepancy kind `weight`)
that go through the approval engine. Plan: Phase A §7 / §11.

- Routes (`sales:delivery:confirm`):
  - `POST /sales/deliveries/{id}/customer-weight`, Idempotency-Key honoured. Body `{grossKg?, tareKg?, netKg?,
    ticketRef?, weighedAt?, notes?, allocations?: [{loadLineId, quantity, kg?}]}`. Only after the proof of delivery
    (400 before). Returns the delivery plus `customerWeightResult` (outcome, Q, C, V, allowed variance, proposed /
    applied split per line).
  - `POST /sales/deliveries/{id}/customer-weight/evidence` `{dataUrl}`: an image or PDF of the customer's ticket.
  - `POST /sales/deliveries/{id}/confirm` accepts the same object as `customerWeight`. It is recorded after the
    damaged / rejected quantities, so the ceiling already excludes them.
  - Fleet mirror: `POST /fleet/trips/{id}/customer-weight` (`fleet_trip:deliver`, Idempotency-Key required) and
    multipart `POST /fleet/trips/{id}/customer-weight-evidence`.
- `GET /sales/deliveries/{id}` adds `customerWeight` (null before any evidence): the evidence, the frozen comparison,
  `evidenceUrls` and `claims` (`code, loadLineId, quantity, claimKg, status, decidedAt, decisionNotes, withdrawnAt`).
- Comparison, frozen on `FleetProofOfDelivery` when recorded:
  - Q = the net of the ticket that fed the trip (`quarryWeightSource = ticket`), else the trip's manual gross − tare
    (`manual`); no Q → `no_comparison`.
  - C = customer gross − tare (gross must exceed tare; a net that disagrees is refused), or the net alone.
  - V = Q − C. T (allowed variance) = max(Q × pct, kg) of the ticket's station, overridden by the product's own
    weighbridge setting on a single-product truck. On the manual path there is no station: the product's setting on a
    single-product truck, else 0.
- **Tolerance policy:** the tolerance is an **investigation trigger, not a deduction allowance.**
  - |V| ≤ T → `within_tolerance`: no claim.
  - Customer heavier beyond T → `heavier`: flagged only; never an excess claim, never stock.
  - Customer lighter beyond T → `disputed`: a pending claim for the **full** V (not V − T).
- Split of a disputed V over the lines (`WeightAllocation`, pure):
  - E (eligible) = max(0, min(accepted, dispatched − returned − damaged)); cap = E − the line's other pending or
    confirmed weight claims.
  - Shares are proportional to E × kg per unit, capped, with the overflow redistributed over the other lines. They are
    floored to 0.001 of the line unit (load-line columns are NUMERIC(14,3); the plan said 0.000001) and the remainder
    goes by largest remainder, ties by line number.
  - What fits no cap, or sits on a unit without a weight conversion, is `unallocatedVarianceKg`.
  - One weighable line → applied automatically. Several lines, or a line without a weight factor → `awaiting_split`
    with a proposal and **no claim**, until the user sends `allocations`. Allocations are refused when a line exceeds
    its cap, when the total kg exceeds V, or when a line without a weight factor has no `kg`.
- Claims and resubmission:
  - A new submission makes the pending claims match the applied split: it raises, updates (same claim, audited) or
    withdraws. A withdrawn claim is closed as rejected with `withdrawnAt` set and its approval request cancelled; it
    is not a decision and does not block later corrections.
  - Once any weight claim is confirmed or dismissed: 409 "Weight claim DSC-… is already confirmed/dismissed; the
    customer weight can no longer change it".
  - Weight claims never auto-approve, even when the discrepancy workflow is switched off.
  - Deciding a claim uses the discrepancy flow. Since A3 (below) the billable quantity is the accepted bucket:
    confirming a weight claim keeps it out, dismissing returns it. Invoiceability is A4.
- Delivery note (PDF and on-screen preview): "Customer weight N kg (ticket …) · quarry Q kg · variance V kg —
  outcome" under the receipt line.
- Web: an optional "The customer weighed the truck" section in Confirm delivery, and a customer-weight panel on the
  proof-of-delivery tab (comparison, outcome, claims, evidence). The panel's dialog records or corrects the weight
  and confirms a split.
- Migration `V496__pod_customer_weight.sql`: nullable POD columns plus CHECKs, discrepancy kind `weight`, `claimKg`,
  `withdrawnAt`. V490–V495 are taken on other branches, so renumber at merge if needed. The entities caught up on 24
  `FleetLoad` and 2 `FleetLoadLine` columns that were missing from the JPA model (G10).
- Tests: `SalesCustomerWeightIT` (within tolerance on confirm; full-variance claim; update, withdraw and re-raise;
  decided → 409; heavier via the Fleet route; cap and unallocated; multi-product awaiting split, refusals and
  confirmed split; 403; before POD → 400; ticket, stock and delivered quantity unchanged) and `WeightAllocationTest`.

### Quantity buckets, POD correction and line history (Phase A3, 2026-11-16, V497)

Every dispatched quantity of a delivery line sits in exactly one bucket, so that we know what left the quarry, what
the customer accepted and what is still argued about. Plan: Phase A §2, §3, §8, §9, §10. Fleet owns the facts and the
calculation (`LoadLineQuantities`, pure; `LoadLineQuantityService`); Sales only reads them.

- **Invariant** (per line, once the trip is delivered): dispatched D = accepted + returned R + damaged G + confirmed
  shortage + pending dispute; excess X is reported beside it. With Δ = delivered at the POD:
  - eligible E = max(0, min(Δ, D − R − G)); X = max(0, Δ − (D − R − G)); POD shortage S = max(0, D − R − G − Δ).
  - Weight claims sit inside E (pending Wp, confirmed Wc; confirmed first, clamped at E).
  - Shortage claims sit in S: confirmed (capped at S) → confirmed shortage; the rest of S stays **pending dispute**,
    including a *dismissed* shortage claim. A dismissal says "we do not accept the shortfall", not "it arrived", so
    only a POD correction moves it into accepted.
  - accepted = E − Wp − Wc. `billableQty` is kept equal to accepted, written in the same transaction as every change.
- **Claim model.** Claims raised before A3 keep `resolutionModel = 1` and their old meaning (a rejected shortage was
  billed), so historic lines are not reclassified. New claims are model 2. Claim states for the API, via
  `claimDecision`: pending, confirmed, dismissed, reconciled, withdrawn. A bare "rejected" is never shown.
- **Damaged** is its own fact. The POD records it (`damagedQty` on the Fleet POD line; Sales `confirm` now passes it
  through instead of folding it into the shortage) and raises a `damaged` claim. R + G may not exceed D: 400
  "Returned and damaged quantities exceed what was dispatched on trip …".
- **POD correction** `POST /sales/deliveries/{id}/pod-correction` (new permission `sales:delivery:pod_correct`,
  granted by V497 to Administrator and to roles holding `fleet_dispatch:approve_discrepancy`; Idempotency-Key
  honoured):
  - Body `{lines: [{loadLineId, deliveredQty}], reason, evidence: [dataUrl image / PDF]}`. A reason and at least one
    evidence file are required.
  - The person who recorded the POD cannot correct it (403).
  - It can only raise Δ (never above D − R − G), and only by as much as the line's open shortage claims. Those claims
    are reconciled oldest first (`reconciledQty`; fully covered → status `reconciled`, approval request withdrawn).
  - It updates the delivered quantity, the delivery-order line, the order fulfilment and the line history.
- **Line history** `GET /sales/deliveries/{id}/lines/{lineId}/history` (`sales:delivery:read`): Fleet's immutable
  `FleetLoadLineQuantityEvent` rows (dispatched, POD, returned, damaged, excess, POD corrected, customer weight, claim
  opened / changed / confirmed / dismissed / reconciled / withdrawn), with who, when, reason and evidence. Lines from
  before A3 get a reconstruction marked `reconstructed: true`. A4 adds invoice allocations.
- **Reads.** `GET /sales/deliveries` and `/{id}` add `acceptedQty, pendingDisputedQty, confirmedShortageQty,
  excessQty`. The detail also has these per line, plus `claims` (all kinds, with `claimDecision` and `openQty`).
  `GET /sales/orders/{id}/delivery-summary` adds `accepted, pendingDisputed, confirmedShortage, excess` per line.
- **Fleet routes:**
  - `POST /fleet/delivery-discrepancies/{id}/reduce` lowers a pending weight claim, reason required; 0 withdraws it.
  - `GET /fleet/reconciliation/findings` and `POST /fleet/reconciliation/run` (`fleet:report`).
- **Operational reconciliation** (`FleetQuantityReconciliation`; nightly 03:40, ShedLock `fleet-quantity-reconcile`)
  checks every delivered line for:
  - the invariant, negative buckets and the weight ceiling;
  - shortage, damaged and excess not covered by a claim;
  - a missing stock issue or return receipt;
  - history totals that differ from the line.

  It repairs a drifted `billableQty` (a projection) and records each problem as an open `FleetReconciliationFinding`.
  A run that no longer detects a finding resolves it. Tickets, POD rows, stock, journals and invoices are never
  changed.
- **Lock order** (plan §8): sales order → delivery order → trip → claims → order lines. Sales issue / confirm /
  cancel / fail / return and the POD correction now take the sales-order row lock first.
- **M-6 (Phase I2) closed here.** Dispatch issues the base quantity of a non-base-unit line cumulatively per
  delivery-order line: round(issued before + this load) − round(issued before). Two loads of 10.37 t of 50-kg bags
  issue 415 bags, not 2 × 207.
- Late-dispute credits: confirming a shortage or weight claim on a Fleet-owned delivery order keeps the existing
  draft credit note. Sales-order deliveries get theirs from the A4 invoicing owner.
- Web: the proof-of-delivery tab shows a Quantities panel (buckets per line, claims with their decision, a history
  dialog per line) and a "Correct proof of delivery" dialog (lines, reason, evidence files).
- Migration `V497__delivery_quantity_buckets.sql`:
  - claim kind `damaged` and status `reconciled`;
  - claim columns `reconciledQty`, `resolutionModel` (existing rows 1, new rows 2; no UPDATE), `dismissReason`,
    `evidenceFileIds`;
  - tables `FleetLoadLineQuantityEvent` (immutable trigger) and `FleetReconciliationFinding`, with the V214
    tenant-or-no-tenant RLS policy;
  - the permission row.
- Tests:
  - `LoadLineQuantitiesTest`: the reviewer's example; weight claims refused above the ceiling (30 / 30 / 5 / 5);
    partial reconciliation; dismissed shortage stays pending; legacy claims; 5 000 random cases for the invariant
    and non-negativity.
  - `SalesQuantityBucketsIT`: 30 = 25 + 2 + 1 + 1 + 1 through the API and the summary; reduce a weight claim; dismissed
    → partial correction → full correction → reconciled, with 403 / SoD / evidence / ceiling refusals and the history
    kinds; partial correction then confirm; reconciliation repair and resolve.

### Invoiceability, invoice ownership and legacy Fleet invoices (Phase A4, 2026-11-16, V500)

Plan: Phase A §5, §6, §10, §13 and decisions A-1, A-2, A-7. No GL posting rule and no accounting policy changes. A4 is
built on its branch and **waits for the owner's financial review** (below) before it merges.

*Owner review 2026-11-16 — returned for two corrections, both made:* (1) ordered-quantity billing is preserved for the
`ordered` billing basis and the `ordered` invoice policy; (2) the legacy Fleet invoice review is approved through the
kernel approval engine, not a direct check. A4 now has **no deviations**.

**Financial / architectural review (the plan required one before code)**

- *Double invoicing.* Before A4, the goods of a Sales-module order could be invoiced twice: by Sales
  (`SalesInvoiceLink`) and by the order's Fleet delivery order (`FleetDeliveryInvoiceService`, when `goodsInvoiceId`
  was still null, e.g. Fleet invoiced first). Fix: one owner per delivery-order source.
  - A Sales-module order → Sales invoices the goods; its delivery order invoices transport charges only.
  - Any other source → Fleet invoices the goods, through the new immutable ledger `FleetDeliveryInvoiceLine`.
  - **Clarification of the plan:** source type `sales_order` also covers back-office orders of the orders module
    (`/orders`). Those keep the Nest behaviour (Fleet invoices their goods, now through the ledger).
    `DeliveryInvoicing.salesOwned` tells the two apart through `DeliverySourcePort`.
- *Invoiceable quantity.* Invoiceable = billable − live allocations on both paths. Billable by billing basis:

  | Billing basis / invoice policy | Billable (Sales) | Change in A4 |
  |---|---|---|
  | `accepted` basis | A3 accepted bucket: dispatched − returned − damaged − confirmed shortage, **pending disputes excluded** | none |
  | `weighed` basis | the same accepted, undisputed quantity — only after the POD (A-2: the ticket proves what left the quarry) | was ticket net at dispatch |
  | `ordered` basis | dispatched, capped at ordered − cancelled (ordered-quantity billing, owner decision 2026-11-16) | none |
  | `ordered` invoice policy | ordered − cancelled, before delivery (commercial choice) | none |

  - A draft reserves quantity; a cancelled or rejected document releases it; credit notes never restore it.
  - Fleet-owned delivery orders invoice accepted − live ledger allocations (Fleet's accepted excludes pending disputes).
- *Guards.*
  - Service layer: `fleet/application/DeliveryInvoicing` is the only allocator. `allocateFleetGoods` locks the delivery
    order and rechecks the quantity; `assertSalesGoods` locks the Sales order's delivery orders (lock order: sales
    order → delivery orders) and refuses when Fleet holds goods on them.
  - Post time: an `InvoicePostGuard` SPI in invoicing, implemented by Fleet and Sales, runs for drafts issued by a
    delivery. A draft that now bills more than is invoiceable gets 409 "… can be invoiced; cancel this draft and
    invoice the order again".
  - `InvoiceLedgerWritersTest` (ArchUnit plus a source scan) limits who may call the allocator and who may insert into
    `FleetDeliveryInvoiceLine` / `SalesInvoiceLink`.
- *Creation paths audited* (plan §5 table):
  - Sales regular and batch invoicing: guarded; batch skips blocked orders.
  - Down payments: no goods.
  - `FleetDeliveryInvoiceService`: guarded.
  - Cash sales, opening balances, contracts: not delivery-sourced; unchanged.
  - Manual `/invoices`: cannot link to a sales order.
  - `SalesCollectionsService`: write-offs and interest only; no goods.
- *Late customer evidence* (§13): a shortage or weight claim confirmed after invoicing produces a **draft** credit note
  for min(confirmed, gross invoiced − credited − invoiceable). An `ordered`-policy line invoices its ordered quantity, so
  a delivery claim never auto-credits it (returns and credit notes stay the route there).
  - Sales owner: against the latest posted invoice of the line, linked as `credit_note`. The line carries no product,
    so posting never moves stock, and the product category's income account is used, as on the existing Fleet path.
  - Fleet owner: the existing Fleet credit-note path, capped by the ledger.
  - A replayed event credits nothing more, because the live credit link already counts.

**Legacy Fleet goods invoices on Sales orders (§6, A-7)**

- *Detection is inline.* A live goods invoice on an order's delivery order is a historical Fleet invoice when it has
  no `origin = sales` link to the order and no reconciled review. Such an order gets 409 "Sales order {n} has
  historical Fleet invoices awaiting reconciliation" on regular invoicing. `GET /sales/orders/{id}/billing` shows
  `blocked` and `legacyFleetInvoices`.
- *Routes* (all `sales:billing:override`):
  - `GET /sales/legacy-invoice-reviews`: the exception queue, and also the pre-flight report.
  - `GET /sales/orders/{id}/legacy-invoices`: proposed matches (Fleet invoice line → order line, by product through
    the delivery-order lines).
  - `POST /sales/orders/{id}/legacy-invoices/{documentId}/review`: `{matches: [{documentLineId, orderLineId,
    quantity}], notes}`. Each invoice line is matched once. A match above the order line's ordered quantity is refused
    with "record an exception instead". The review becomes `submitted` and raises a **kernel approval-engine request**
    (entity type `sales_legacy_invoice_review`; the default workflow "Legacy Fleet invoice review", step "Sales manager"
    with `sales:billing:override` and distinct approvers, is created when the organisation has none). Re-submitting
    withdraws the pending request and raises a new one. A switched-off workflow refuses the submission with 409 "The
    approval workflow for legacy Fleet invoice reviews is switched off; …" — nothing is approved without a request.
  - `POST /sales/legacy-invoice-reviews/{id}/approve` and `/reject` (Idempotency-Key honoured) decide that request
    through the engine: permission, approval limits, distinct approvers and the self-approval refusal are the engine's
    (the reviewer, as requester, gets 400 "You cannot approve a request you created"). An approved request writes one
    `legacy_fleet` regular link per order line, carrying `legacyReviewId`, in the same transaction, recomputes the
    invoiced quantities and unblocks the order; a rejected one returns the review to `open`. A decision taken in the
    generic approvals inbox (`POST /approvals/{id}/decide`) is applied by `SalesLegacyInvoiceApprovalSubscriber`
    (`approval.decided`, idempotent).
  - `POST /sales/legacy-invoice-reviews/{id}/exception` `{notes}` withdraws a pending request, keeps the order blocked
    and logs a warning; `/reopen` reopens it once the cause is resolved.
- *Pre-flight query* (run read-only before deploying A4):

  ```sql
  SELECT o.number, f.code, d."documentNumber", d.status, dl.description, dl.quantity
    FROM "FleetDeliveryOrder" f JOIN "SalesOrder" o ON o.id = f."sourceId"
    JOIN "Document" d ON d.id = f."goodsInvoiceId" JOIN "DocumentLine" dl ON dl."documentId" = d.id
   WHERE f."sourceType" = 'sales_order' AND d.status::text NOT IN ('cancelled', 'rejected')
     AND NOT EXISTS (SELECT 1 FROM "SalesInvoiceLink" k WHERE k."orderId" = o.id AND k."documentId" = d.id)
   ORDER BY o.number, f.code, dl."lineNumber";
  ```

**Financial reconciliation (§10).** Neither run changes invoices, journals or stock.

- Sales (`POST /sales/billing/reconcile`, `sales:billing:override`, and nightly with the fulfilment run) records a
  `SalesReconciliation` row with kind `financial`. It checks:
  - over-invoiced lines: gross invoiced − credited above billable;
  - credit above gross invoiced;
  - duplicate regular links;
  - unreconciled legacy invoices.
- Fleet (`POST /fleet/reconciliation/run`) adds scope `financial` findings:
  - `over_invoiced`: ledger allocations above accepted;
  - `fleet_goods_on_sales_order`.

**Migration `V500__delivery_invoiceability.sql`:**

- `FleetDeliveryInvoiceLine`: immutable, with unique keys on the document line and on (document, delivery-order line).
- `SalesLegacyInvoiceReview` (status open | submitted | reconciled | exception, `approvalRequestId`).
- `SalesInvoiceLink` gains `documentLineId`, `origin` and `legacyReviewId`.
- The partial unique index (documentId, orderLineId) WHERE kind = 'regular' is created only when no duplicates exist.
  Otherwise a warning is raised and reconciliation reports them.
- `SalesReconciliation.kind`.

**Web:** the order's billing panel shows the block and hides "Create invoice" while blocked.

**Tests:**

- `SalesInvoiceabilityIT` (9):
  - accepted only, with Fleet charges only on a Sales delivery order;
  - weighed basis invoiceable only after the POD;
  - ordered basis keeps ordered-quantity billing (dispatched, before and after a disputed POD);
  - the post guard refuses until the claim is dismissed;
  - late credit after posting, with the over-invoiced finding;
  - legacy block → review → engine request → requester refused (400) → rejected → re-submitted → approved →
    unblocked;
  - legacy review approved from the generic approvals inbox (subscriber);
  - a switched-off workflow refuses the submission;
  - an exception withdraws the request and stays blocked; the routes need the permission.
- `InvoiceLedgerWritersTest`.
- `SalesWeighbridgeIT` now expects billable 0 before the POD.


## Sales order detail: actions menu and customer copies (2026-11-29, owner request, no migration)

- The order's **Actions** menu offers **Create invoice** (confirmed or done orders not fully invoiced, with
  `sales:invoice:create`; the same `POST /sales/orders/{id}/invoices {mode: regular}` call as the Billing tab),
  **Download PDF**, **Download Excel** and **Send to WhatsApp**. *New delivery* left the menu; deliveries are added from
  the Delivery & fulfilment tab.
- `GET /sales/orders/{id}/pdf` (`sales:order:read`): the customer PDF in the quotation layout from Sales settings,
  titled "SALES ORDER" (customer, date, customer ref, quotation, delivery address, salesperson when the layout shows it;
  lines, totals, terms; internal notes never print). `GET /sales/orders/{id}/xlsx` (`sales:order:read`): the
  "SALES ORDER FORM" in the layout of the former cash sales form (`reference/excel-file/cash-sale.xlsx`): logo and
  company, date band, A. customer details (customer, branch, order number, customer PO, salesperson, currency),
  C. order items (product, specification / grade, unit, quantity, unit price, Q. in meters, line total as a live
  formula), ORDER TOTAL, order discount when the lines do not carry it, TAX and TOTAL. Both cover only orders the caller can see (404 otherwise); the file is named after the
  order number. Spring-only routes (the sales module has no Nest counterpart).
- **Send to WhatsApp** opens a wa.me click-to-chat link prefilled in the same form layout (company, SALES ORDER FORM,
  date, A. customer details, C. order items, order total, tax, total), addressed to
  the customer's phone (local numbers get the org's calling code) when the user can read partners; WhatsApp cannot
  carry the PDF through a link, so the user attaches the downloaded PDF there if needed. Nothing goes through our server.
- Order detail layout: the inline *Add delivery* card and the *Requested date* field left the Delivery & fulfilment tab
  (the deliveries table's *Add delivery* button opens the full form); *Priority* left the header; *Salesperson* moved to
  the Other info tab. Stored priority / requested-date values are kept.
- Tests: `SalesOrderDocumentIT` (PDF + workbook content, 403 without `sales:order:read`, 404 for an unknown order).
- Later the same day: *Warehouse* moved from the header to the Delivery & fulfilment tab; the header fields split
  evenly over its two columns; the Billing tab is named *Billing and Payments*; the *Confirmed* date left the header.

## Sales flow readiness fixes (2026-12-01, V790–V791, owner request "fix & enhance")

Fixes from the order-to-cash readiness review of 2026-12-01. Each is covered by `SalesFlowReadinessIT` unless noted.

Deviations (behaviour changes):

- **One INV series (SF-02, V790).** POS invoices take their number from the same gap-free counter `invoice:<year>` as
  sales invoices (before: a separate PostgreSQL sequence with the same `INV-YYYY-` prefix, so a number could repeat).
  V790 starts each counter after the highest INV number already issued in `Invoice` or `Document`.
- **Partial invoices in a 0-decimal currency (SF-01).** The invoice link stores the invoice line's own total; the post
  guard allows one minor unit of the invoice currency for links written before.
- **Price source decided by the server (SF-03).** `priceSource` and `listPrice` from a request are ignored; a line is
  `quotation`-priced only when its quotation line exists for the same product, at the same price, with no more discount.
  An order discount on top makes an agreement-priced line `manual`.
- **Change requests and the commercial rules (SF-04).** Approving a change request evaluates the approval reasons on the
  amended order; a reason the confirmed order did not have needs `sales:order:approve` too ("This change needs a sales
  order approver: …").
- **Done orders reopen (SF-05).** A done order billed through Sales whose net invoiced quantity no longer equals what it
  may bill (an invoice cancelled, a credit reversed) goes back to confirmed.
- **Order outcome after voids and reversals (SF-06).** `payment.voided` carries `documentIds`; a credit-note reversal
  publishes `creditnote.reversed`; the nightly job also revisits settled orders whose documents changed and recomputes
  invoiced quantities first.
- **Gate pass limited to issued goods (SF-07).** A pass for a sales order (or its invoices and deliveries) goes out only
  while it and the used passes of the order stay within what the order's deliveries dispatched, per stock-tracked
  product (`exceeds_issued`). Passes can still be prepared in advance. Covered by `GatePassIT`.
- **Return receive location (SF-08).** Without a location the goods come back to the warehouse their last delivery
  left from; the return screen has a location picker.
- **Return credit per invoice (SF-09).** A return is credited with one credit note per invoice the quantity was billed
  on (newest first); refunds are paid per note. `SalesReturn.creditNoteId` keeps the first note.
- **Free-text lines (SF-10).** Lines without a product (transport, installation and other charges) are fulfilled on
  the ordered quantity when the order is confirmed (delivered and billable) and do not block a cancel. Service
  *products* keep the delivery flow, because aggregates delivered by truck are set up as service products.
- **Down-payment deposits (SF-11).** Only what the customer paid on the down-payment invoice can be refunded in money;
  a deposit applied before its invoice was paid keeps that much outstanding on the sale.
- **Role templates (SF-13, V791).** Salesperson, Sales Manager, Dispatcher, AR Clerk, Credit Controller in every
  organization (editable, not system roles; new organizations get them too). Covered by `RoleTemplatesTest`.
- **Operations role templates (owner request 2026-12-14, V854).** **Sales Cashier** registers direct sales and records
  customer receipts and deposits; **Warehouse** receives, issues, transfers and counts stock, dispatches deliveries and
  receives returns. Neither approves, voids, refunds or overrides anything, and Warehouse has no `inventory:move`
  (direct stock in / out and the warehouse tablet). The cashier sees only their own sales, but every customer invoice,
  so they can take payment for any of them; `invoice:post` is there because registering a direct sale posts its
  invoice. The name is "Sales Cashier" because "Cashier" is the POS till role.
  Covered by `RoleTemplatesTest` and `OperationsRolesIT`.
- **Invoice PDF (SF-15).** `/exports/invoice` prints a tax invoice: seller and buyer TIN, currency, unit, discount,
  net / tax / total per line, tax breakdown, amounts in the currency's decimals, due date on its own calendar day
  (it printed a day early). Differs from the Nest layout.
- **Billable override capped (SF-23)** at ordered less cancelled (or accepted, for an accepted over-delivery).
- **Cancel takes untouched delivery orders (SF-25)** with it instead of asking to cancel them in Fleet first.
- **No future receipts (SF-31).** Receipts and deposits dated after today (organization zone) are refused.
- **Customer and size checks (SF-32).** A supplier that is not a customer cannot be sold to; quantity above 10^9 or a
  line above 10^13 is a 400 instead of a 500.
- **Screens.** The order form sends a discount only when one was typed (SF-12: it sent 0 and overrode customer,
  pricelist, promotion and agreement discounts), prices a picked product at once through the price engine, hides the
  currency field unless the order already has one (SF-14, until foreign-currency orders work end to end) and no longer
  offers the sales quarantine as an order warehouse.

Second round (same request, V792):

- **Stock check per product (SF-33).** With stock policy "block", lines of the same product and warehouse draw on the
  same free stock (two lines of 60 against 100 free are short by 20). The ATP lines carry `variantId` and `locationId`.
- **Holds and drafts (SF-33).** A manual hold on an order already on credit / customer hold is refused ("Order is already
  on credit hold"), so releasing it can no longer skip the credit override. A draft with an open advance cannot be
  deleted ("Refund or apply the deposits of this order first").
- **Discount precision (SF-29).** Derived discount percents (amount → percent, line and order discount combined) are
  rounded to the stored 4 decimals before they price the line (7.5 % + 2.25 % = 9.5813 %).
- **Invoice header (SF-30).** An invoice of an order without a payment term is due on its issue date; the invoice takes
  the order's branch; order lines are taxed through the customer's default fiscal position, as the invoice is.
- **Return attachments (SF-27).** `sales_return` is a DMS record type.
- **Credit-note refunds (SF-28, V792).** Each refund of a credit note is recorded in `CreditNoteRefund`; voiding the
  refund payment gives the credit back to the note and refreshes its sale.
- **Line warehouse at dispatch (SF-24).** A trip whose lines all name one warehouse on the sales order line leaves (and
  issues stock) from it; mixed lines keep the delivery order's location.
- **Jobs (SF-35).** Each recurring schedule runs in its own transaction (a failing one is retried next run and its owner
  alerted); dunning runs of one organization are serialised.
- **Screens (SF-34).** The order form keeps unsaved edits across background refetches and warns before leaving; a
  rejected order with new edits is saved before it is resubmitted; credit-note Post / Allocate keep one idempotency key
  per action and cannot be clicked twice; the order product picker reads the whole catalogue.

Third round (same programme, V793–V797, owner request "fix all of the above and make it production ready"):

- **Events that survive a crash (SF-18, V793).** `invoice.posted` / `invoice.cancelled`, `creditnote.issued` /
  `creditnote.reversed` and `payment.allocated` / `payment.voided` are written to the outbox in the posting transaction
  (`EventBus.publishFact`), not after commit. A sales projection that fails is logged `failed` in
  `SalesProcessedEvent`; `SalesEventRetryJob` (every `SALES_EVENT_RETRY_MS`, default 5 min, ShedLock) re-runs it up to 8
  times within 7 days (`attempts`, `retriedAt`), then leaves it for the nightly reconciliation.
- **Audit in the transaction (SF-19, V794).** Sales and invoicing services write their audit row in the command's
  transaction (`AuditService.recordWithCommand`), so a committed change always has its audit row. `AuditLog` is
  append-only (trigger `AuditLog_append_only`; only the evidence-purge escape hatch may delete).
  `GET /sales/orders/{id}/timeline` (order read) lists the audited changes of the order, its invoices / credit notes,
  returns and advances, and the events the order received; the order's "Other" tab shows it as "Activity".
- **Cash before dispatch (SF-20, V795).** Sales setting `cashPaidBeforeDelivery` (default off = previous behaviour). On:
  a trip carrying a cash order cannot be dispatched until the order is paid ("Sales order N is a cash sale and must be
  paid before its goods leave (x of y received)").
- **Second person on returns and credits (SF-21/22).** New SoD pair `sales_return` (off until activated): the requester
  of a return cannot approve it, and whoever raised or posted a credit note cannot refund it. Approval workflow types
  `credit_note` (band on the functional amount) and `sales_credit_refund`: a covered sales credit note is saved as a
  draft with `needsApproval` / `approvalRequestId` and posted later with `POST /sales/credit-notes/{id}/post`; a covered
  refund is refused 403 "Credit refund requires approval. Request ID: …" until approved. No workflow = previous behaviour.
- **Send again and rejected goods (SF-26, V796).** `GET /sales/orders/{id}/redeliverable` and
  `POST /sales/orders/{id}/redeliver` put units lost on finished trips (damaged, short) and not credited back on the
  order's delivery plan (`SalesOrderLine.qtyRedeliver`). `GET /sales/quarantine`, `POST /sales/quarantine/release` (back to
  a stock location) and `POST /sales/quarantine/scrap` (waste issue, reason required) clear goods rejected at delivery;
  screen Sales → Rejected goods. Lock order (inventory readiness check, 2026-12-08): both take the quant's locks through
  the stock engine (costing lock, then quant advisory lock, then the `StockItem` row) before they check the quarantined
  quantity. They used to lock the row first, the reverse of every engine move, and could deadlock with a concurrent
  mover of the same quant (`SalesQuarantineLockOrderRaceIT`, 5 forced rounds each, deadlocked before the fix). Fix: re-syncing a delivery order after a rejection no longer plans the rejected units
  twice (`FleetDeliveryOrderService.resyncFromSource` counts dispatched − returned).
- **Reversed credit on the return (SF-28).** `GET /sales/returns/{id}` carries `creditNoteNumber`, `creditNoteStatus`,
  `creditNoteResidual`, `creditReversed` and `creditReversedAt`; the return page shows "Credit note reversed".
- **Foreign currency (SF-14, V797).** Customer documents store the ISO currency code in `Document.currencyId` (V797
  converts rows that held the Currency id; reports join on either). A foreign order takes its rate from the rate table
  (sales policy) when none is entered, and is refused without one ("There is no exchange rate for X to Y: enter the rate
  on the order"); an order in the company currency is always at rate 1; list prices are converted into the order currency. Credit exposure and collection aging are in the
  company currency. Quotations follow the same rule: priced at the quotation's rate (the stated one, else the rate table's; a stored 1 means
  "not stated"), refused without one ("… enter the rate on the quotation"), and their discount, approval amount, credit
  limit, price limits and margin floors are judged in one currency. `POST /sales/quotations/resolve-prices` takes and
  answers `exchangeRate`. A foreign quotation converts into a sales order, a direct sale or a proforma, not into a counter
  order, which has no currency (400). The invoice page shows and receives in the invoice currency. Journal lines posted before V797
  keep the Currency id as their label (posted lines are immutable; amounts and rates are right); FX revaluation reads
  that label as its code, so those lines are revalued instead of refusing the run.

Operations (SF-17): `docs/runbooks/sales-go-live.md`.

## Sales Order settings (2026-12-07, owner decision, V833)

The deviations of the Sales Order screens and decision D1 became settings (Sales → Settings → "Sales order screen" and
"Discount limits by role"). Flow: [sales-order-flow.md](sales-order-flow.md).

| Setting | Default | Effect |
|---|---|---|
| `orderDeliveryProgressBasis` | `lines` | Delivery %: mean of line ratios (`lines`) or weighted by net line value (`value`). One server formula (`SalesDeliveryProgress`), order GET `deliveryProgress`; the Overview and the Deliveries tab show the same figure. |
| `orderLineNoTaxOption` | off | "No tax (exempt)" on order lines = the organization's `EXEMPT` 0 % tax (created on switch-on by `TaxService.ensureExemptTax`, shared with retail). An empty tax still means the product's tax. |
| `orderFleetDeliveryButton` | off | The fleet "Create delivery order" button on the Deliveries tab (Fleet available, `sales:order:confirm`). |
| `orderUnsavedGuard` | on | Ask before leaving an order with unsaved changes, including Duplicate, Create proforma and the Quotation button. |
| `roleDiscountLimits` (table `SalesRoleDiscountLimit`) | none | D1: discount above which an order needs approval, per role. |

**D1 rules (owner, 2026-12-07):**
- The limit is that of the person who last saved the lines or order discount: the highest over their roles. It is
  stored on `SalesOrder.discountLimitPercent`; NULL (every existing order, or a user whose roles have no limit) means
  the company-wide `orderMaxDiscountPercent`.
- A role limit replaces the company-wide limit, higher or lower.
- Approvers are not limited by their role's limit.
- `PUT /sales/settings` `roleDiscountLimits` replaces the whole set: role of another organization or unknown 404
  "Role not found", percent outside 0–100 400 "maxDiscountPercent is out of range". Needs `sales:configure`.

**Changed meaning:** the Deliveries tab's order-level "Total delivered %" now shows the order's `deliveryProgress`
(it was the fleet summary's `percentDelivered`, by list value before discount and without tolerance). The
delivery-summary route itself is unchanged.

**Tests:** `SalesOrderSettingsIT`, `SalesDeliveryProgressTest`.

**Demo seed (2026-12-08, owner request):** `SalesDemoSeedContributor` (order 500) gives DEMO's Administrator role a
5 % and Manager a 25 % limit; other roles keep the company-wide 10 %. On by default with the `seed` profile;
`SEED_SALES_DISCOUNT_LIMITS=false` leaves them out. A missing role is skipped and an existing limit is kept. The
integration suite sets the flag to false (it was written against the 10 % company limit); `SalesDemoSeedIT` runs the
seed step itself.

## Sales Order New and Detail screens (2026-12-05, owner request, no migration)

Full screen and data-entry flow: [sales-order-flow.md](sales-order-flow.md).

- **New screen:**
  - Every header field the server accepts: Customer PO, salesperson (`ownerId`), warehouse moved from the Delivery tab into the header, requested and commitment dates, priority.
  - Customer panel from the credit exposure.
  - Customer-only picker.
  - SKU / Variant / Available (`POST /sales/atp`) line columns.
  - Same-product merge prompt; line validation that blocks the save instead of dropping the line.
  - Duplicate line; Enter adds a line.
  - Totals in the typed currency; line subtotal refreshed on edit.
  - Unsaved-changes guard for in-app links and Back / Forward.
- **Detail screen:**
  - Progress for approval, delivery, invoicing and collection (formulas in the flow doc); the ribbon is removed.
    *2026-12-08, owner request:* the four progress cards were removed from the order page; the outstanding /
    deposits / settlement line stays (confirmed orders only). The formulas still drive the financial summary.
  - Overview, Invoices (paid and balance per document), Payments, Approvals and Activity tabs.
  - One primary action per state.
  - One entry point each for creating a delivery and an invoice (the menu's "Create invoice" and the fulfilment panel's fleet "Create delivery order" are removed from this page; fleet still creates delivery orders from a sales order on its own screens).
- **Routes:**
  - New `GET /sales/orders/{id}/payments` (`sales:order:read`): receipts allocated to the order's documents and the order's deposits.
  - `relations.invoices` gains `issueDate`, `dueDate`, `paid`, `residual`.
- **Not done:** an explicit "no tax" line. `taxIds: []` falls back to the product's tax in `DocumentBuilderService`, so this needs a backend change (follow-up).
- **Tests:** `SalesOrderPaymentsIT`, `order-progress.test.ts`.

### PR 2: server preview and idempotent create (2026-12-05, no migration)

- **Preview routes:** new `POST /sales/orders/preview` and `POST /sales/orders/{id}/preview` (`sales:order:write`).
  They run the real save in a transaction that is always rolled back, with no number drawn and no audit row, and
  return the order as the save would.
- **Screen:** the New / Detail screens show the server totals, line subtotals, price source and the approval-needed
  hint before saving.
- **Idempotent create:** `POST /sales/orders` accepts an optional `Idempotency-Key`
  (`@Idempotent(keepStatus = true)`, a new opt-in kernel flag that keeps the route's 201 instead of the Nest-style
  200), and the form keeps one key across retries.
- **Tests:** `SalesOrderPreviewIT` (preview = save with engine price, product tax, discounts, foreign currency and
  fiscal position; nothing kept; edit preview; 403; tenancy), `SalesOrderCreateIdempotencyIT`.

### Browser checks on live DEMO (2026-12-05, after the deploy of main 1de710d2)

All passed:
- the duplicate-product prompt (merge, and Back to keep a second line);
- an incomplete line blocks the save with a line message;
- a variant line (GR-TIL-VIS) is priced by the preview;
- the stock popover (on hand / reserved / available);
- the unsaved-changes guard on an in-app link, Back, and reload;
- preview total = saved total (UGX 46,020);
- the Approvals tab shows the submission and the manager's rejection.

The test draft (SO-2026-00032) was deleted afterwards.

Found and fixed: picking a product that has variants sent the preview before a variant was chosen. The server refused
it ("Choose a variant for …", 400), so the totals panel showed "Preview unavailable". A line whose product has
variants and none chosen is now incomplete on screen: no preview, and the save stops with "Choose a variant". This is
the same rule as `ProductVariantService.resolve`.

## Walk-in customer default and "Sales" label (2026-12-08, owner decision, no migration)

- **Walk-in customer.** `POST /sales/orders/walk-in-customer` (`sales:order:write`, 200) returns `{id, code, name}` of
  the organization's walk-in customer: the `Partner` with code `WALKIN`, the same row the POS uses, created on first
  use (`ON CONFLICT` on the unique `(organizationId, code)` index). A soft-deleted one answers 400 "The walk-in
  customer was deleted; restore it in Customers first". The New Sales Order screen lists it first in the customer
  picker and preselects it (the default is not an unsaved change).
- **Cash only.** Nobody in particular can owe a walk-in order: a create without `paymentMode` for the walk-in is a
  cash order; a credit walk-in order is refused on create, edit (also when the customer changes to the walk-in) and
  confirm with 400 "The walk-in customer cannot buy on credit; set the payment mode to Cash or select a named
  customer". The screen switches Payment to Cash and disables "On credit" while the walk-in is selected.
- **Label.** The sidebar, list title and breadcrumb say "Sales Orders", and one order is a "Sales Order" (owner
  2026-12-14; the 2026-12-08 label "Sales" is gone). Direct sales are "Direct Sales" (`sales-direct.md`).
- **Menu order.** Under Sales the sub-headings are Selling, Billing & Receipts, Delivery & Returns, Reporting,
  Configuration (owner 2026-12-24; billing used to follow delivery).

**Tests:** `SalesWalkInCustomerIT`.

## Sales targets by measure, and the salesperson on invoices (2026-12-20, ADR-S104 PR 1, V865)

Corrections of figures that were wrong. Approved with ADR-S104 (2026-12-19).

| Where | Was | Is |
|---|---|---|
| Report centre: Sales Target vs Actual, Sales Target Achievement, Achievement by Salesperson, the target tile of the overview | Every target was compared with revenue, also "30 new customers". A target of a quarter or a year was compared with its first month | Each target is compared with its own measure over its own period, as on Commissions & Targets. New column "Measure" |
| The same reports, totals | Money and numbers of customers were added up | Totals and chart cover one measure; with several, the revenue targets, and the report says so |
| Sales Target Plan, Sales Budget vs Actual, forecast and monthly overviews | A target of any measure or period counted as the month's budget | Only monthly revenue targets are the month's budget; the plan shows every measure on its own line |
| Gross-profit targets | Shown to everybody | Hidden from users who may not see cost |
| Salesperson on an invoice and on a customer | The forms listed nobody (the list was read from the wrong field), and an employee sent through the API was stored with their employee id, which no sales report knows | The forms list logins, as on sales orders. An employee with a login is stored as that login; one without a login keeps the employee id and is shown by name |
| Sales Analysis (AR), "by salesperson" | Found employees by their employee id only, so sales orders' salespeople were "No salesperson" | Finds the employee by login or id, else the user |

V865 changes the salesperson of existing invoices and customers from an employee id to the employee's login. Commission
and target figures of such a person go up by those sales. Check the number before deploying:

```sql
SELECT 'invoices' AS what, count(*) FROM "Document" d JOIN "HrEmployee" e ON e.id = d."salespersonId" AND e."userId" IS NOT NULL
UNION ALL
SELECT 'customers', count(*) FROM "Partner" p JOIN "HrEmployee" e ON e.id = p."salespersonId" AND e."userId" IS NOT NULL;
```

Tests: `SalesCommissionTargetIT` (`targetReportByMeasure`, `employeeAsSalesperson`), `SalesReportCenterIT`.

## Delivery & Returns fixes (2026-12-20, no sales migration)

- **Returns.** A replacement order keeps the returned variant. A return that holds one order line twice (two deliveries,
  billed on two invoices) credits each invoice for its own part; `creditAmount` is the total of those credit notes
  (`creditNoteId` stays the first one).
- **Send again (SF-26).** `qtyRedeliver` counts as open quantity in availability, reservations, backorders and the open
  order reports, and the order's reservations are re-planned at once.
- **Data scope.** Complaints follow the branch of their order (one without an order: who recorded or handles it). Rejected
  goods are released only into a location of the user's scope; the default quarantine belongs to no branch and stays
  visible to all. Backorders show a branch user their own branch (it was 403). An unknown `assignedToId` is 404.
- **Cost.** `unitCost` and `value` of rejected goods are sent only with `sales:cost:read`. `serialTracking` is added.
- **Deliveries list.** `failed=true` ("Failed or short") includes deliveries where less arrived than was sent.
- **Screens.** The delivery's own page uses the full confirmation dialog (reason, shortage, signature), can issue a
  loading or weighed delivery, and a part rejection of serial-tracked goods asks which units came back. Closing a return
  shows what is posted and how a refund is paid; approve, receive and inspect ask for confirmation. Complaints can be
  recorded on their page. Pages that fail to load say so and offer a retry.
- **Confirmation time.** The dialog's times are whole minutes. A default left unchanged is not sent and the server uses
  its own clock; a delivery confirmed in the minute it was dispatched was refused ("before the dispatch time").

## Site measurements (ADR-S111; no Nest counterpart, V887_2)

[ADR](../adr/ADR-S111-field-measurements.md). Permissions `sales:measurement:read`, `:write`, `:assign`, `:quote`. Without
`assign` or `quote` a user sees only the jobs assigned to them and their own unassigned ones, without quotations, and cannot
set the customer, site or opportunity (403).

| Route under `/sales/measurements` | Permission | Notes |
|---|---|---|
| GET list, `/{id}`, `/{id}/versions` | read | filters `status`, `technicianId`, `salespersonId`, `partnerId`, `unassigned`, `quoted`, `q` |
| GET `/people` | write | technicians and salespeople to choose from |
| GET `/lists` | write | `stones` (`id`, `name`: active products sold by m²) and `customers` (`id`, `name`, `phone`; null without `sales:measurement:customers`) for the field app |
| POST `/parse` | write | `{text, unit?}`: groups, rows and `unread` lines; stores nothing |
| POST, PUT `/{id}` | write | the client may send the `id`; PUT sends `revision` |
| POST `/{id}/skirting-preview` | write | `{rowIds, width}`; stores nothing |
| POST `/{id}/submit`, `/correct`, `/discard-correction`, `/cancel` | write | `correct` and `cancel` need a `reason` |
| POST `/{id}/send-back` | quote | `{revision, question, rowIds?}`: a new draft version with `askedByName`, `askedRows`; the question is its `correctionReason` |
| POST `/{id}/photos`, DELETE `/{id}/photos/{photoId}` | write | multipart `file` |
| POST `/{id}/assign` | assign | `technicianId`, `salespersonId` |
| POST `/{id}/customer`, GET `/{id}/customer-matches` | quote | possible matches by phone and name; nothing is linked by itself |
| POST `/{id}/quotation` | quote | `Idempotency-Key`; every group has a product and `billBy` (`area`, `length`), or `skip` |

- **Text.** `1.87 * 0.44 5pcs` with `*`, `x`, `×` or `by`, decimal point or comma; a line without a size starts a group. No
  number of pieces is `inferred` 1 and must be confirmed.
- **Stone and thickness (V887_7).** `thickness` is `20`, `30`, `unsure` or null; `stoneProductId` is null when the product is not
  sold by m² or is gone, and when `stone` changes without it. Someone who only measures may send `partnerId` with a new job
  when they have `sales:measurement:customers`; it must be an active customer.
- **Checks.** `unusual_width` (1.5 times off the middle width of its group, rows with a note left out), `very_long` (over
  3.5 m), `very_narrow` (under 5 cm), `repeated`. Each is accepted by a person before submitting.
- **Questions (V887_4).** `sentBack` on a sheet: a question is open. `submit` then takes `answer`; without an answer, a changed row
  or a new photo it is a 400. `/discard-correction` of a question is a 403 for whoever only measures.
- **Notifications.** In-app, category `sales_measurement`, `payload.href` to the sheet; ADR points 20 and 21.
- **Time to quote.** `firstSubmittedAt` and `firstQuotedAt` on the list and the sheet.
- **409 answers.** An old `revision`; `code: ALREADY_QUOTED` with `quotations` when a live quotation exists and
  `alternative` and `alternativeName` are missing; `code: MEASUREMENTS_REMOVED` when a quotation is saved with another
  customer or site and without `removeMeasurements`.
- **Quotation.** `measurement` is on the JSON only when it was made from a sheet: sheet and version, a newer version,
  differences between measured and quoted, other offers for the same sheet. It warns and does not block. PUT also takes
  `measurementName` and `measurementPrintSizes`; `duplicate` takes `measurementName` and answers `measurementLink`.
- **Quantity.** The line has the full group total. The quotation PDF (both styles, every quotation) and the size list print up
  to four decimals, so quantity times price is the amount beside it; it was three.
- **Saved lines without a size.** A saved quotation or order line of a product sold by size that has a plain quantity keeps it.
  The editors used to fill in the product's default size on opening, which replaced the quantity.

Tests: `MeasurementTextParserTest`, `SalesMeasurementIT`, `measurement-math.test.ts`, `quote-time.test.ts`.

### Phones of field operators (V887_3)

A phone sends `X-Field-Device` (a UUID it made) and `X-Field-Device-Secret` (32 characters or more), with `X-Device-Label` and
`X-App-Version`, on `POST /auth/login` and `/auth/mfa-login`. The person needs `sales:measurement:write` (else 403). A phone of
another person is a 409, a blocked one a 401 with `code: "FIELD_DEVICE_BLOCKED"`. The session only opens
`/sales/measurements/**` and `/auth/me` (else 403).

| Route under `/sales/field-devices` | Who | Notes |
|---|---|---|
| GET `` | `sales:field_device:manage` | Phones with person, last contact, unsent jobs, state |
| POST `/{id}/revoke` | same | `reason`. Refused at the next call and refresh; final |
| POST `/{id}/decide` | same | `decision` recover or wipe; wiping needs `confirm: true` |
| GET `/recovered?all` | same | Jobs handed in by blocked phones, with photo links |
| POST `/recovered/{id}/accept`, `/dismiss` | same | Accept makes a new draft sheet, never changes an old one |
| POST `/self/check-in` | the phone (id and secret) | `unsentJobs` → `state`, `action` (recover, wipe or null), `offlineDays`, `serverTime` |
| PUT `/self/recovery/{jobId}`, POST `/self/recovery/{jobId}/photos`, `/self/recovery-done` | the phone | Only after the office chose recover. Repeats are harmless; `recovery-done` names the number of jobs and is refused if some are missing |
| POST `/self/wiped`, `/self/signed-out` | the phone | Last word after emptying; the number of lost jobs goes to the audit log |
