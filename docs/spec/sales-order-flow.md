# Sales Order: New and Detail screens, end-to-end flow

Reference for people and AI agents working on the Sales Order screens (`/sales/orders/new`, `/sales/orders/:id`) and
their backend (`com.inventoryerp.sales`). It describes what the code does today; when this file and the code disagree,
the code wins: fix this file in the same PR. Design background: [ADR-S094](../adr/ADR-S094-centralized-sales.md),
[sales.md](sales.md).

## A. Where an order comes from

- `/sales/orders/new` (permission `sales:order:write`).
- Converting a quotation: `POST /sales/quotations/{id}/convert` (Idempotency-Key required). It copies lines,
  `pricelistId` and `quotationId`.
- Duplicate, or "Repeat this order" (recurring copy).

There is one page, `web/src/pages/sales/SalesOrderPage.tsx`, for New and Detail. It is editable while the order is new,
or a draft that is not pending approval and the user has `sales:order:write`.

## B. New Sales Order: data entry

### Header

| Field | Rule |
|---|---|
| Customer | Required. The picker lists customers only (`GET /partners?type=customer`); the server also refuses an inactive partner or one that is not a customer. Picking one opens the customer panel (below). |
| Customer PO | `customerRef`. Always editable on a new or draft order; searchable in lists. |
| Salesperson | `ownerId`, a user of the organization; empty means the person saving. |
| Payment mode | `cash` or `credit`, default credit. Cash skips the credit check when `cashBypassesCredit` is on. Copied onto the order's invoices (Cash / Credit Sales reports). |
| Branch | Empty means the user's scope. Sets the number series. |
| Warehouse | `locationId`, the default source warehouse. A line may override it with `sourceLocationId`. The delivery plan's dispatch warehouse follows it while that is empty or the same. |
| Payment terms | Empty means the customer's (or agreement's) default, filled in on save. |
| Currency + rate | A foreign currency needs a rate (the rate table's when not typed). Engine prices are converted at that rate. Totals on screen use the currency being typed. |
| Agreement | Active agreements of the customer. Agreement prices skip discount approval. |
| Requested date, commitment date | `requestedDate`, `commitmentDate`. Each line also has a `promisedDate`. |
| Priority | 0 normal, 1 high, 2 urgent. |

### Customer panel

It reads `GET /credit/partners/{id}/exposure`, the same calculation the confirm credit check uses, so the panel and
the server cannot disagree. Amounts are in the organization's currency.

**On the form** (new order, new direct sale, draft being edited) it is one line of `label: value` under the customer
field (owner, 2026-12-24: short in height): active or inactive, credit hold, risk category, **credit limit**
(effective), **overdue** amount and days, receivables. Large amounts wrap to a second line. Total exposure, available
credit and open orders are left out there, and the payment terms are in the Payment terms field below. A customer over
the limit still gets the red "Over the credit limit" note, also when open orders are what takes them over it.

**On the Overview tab** of a saved order it is the full list:
- active or inactive, credit hold, risk category, payment terms;
- credit limit (effective);
- **receivables** (the accounting balance) and **open orders** (undelivered + delivered-not-invoiced), kept apart;
- total exposure, **available credit** (headroom), overdue amount and days.

A customer with small receivables but large unbilled orders shows there as close to the limit.

### Lines

Columns: Product, SKU, Variant, Available, Qty, Unit, Unit price, Discount %, Tax, Subtotal. SKU, Description,
Available, Unit, Discount and Tax are optional columns (remembered per browser).

- **Product:** search by name or code. Picking one fills the description, the default sales unit, an estimated
  price and the product's tax. The price engine's price, discount and tax follow when the user may preview prices
  (`POST /sales/quotations/resolve-prices`). Quantity, unit and variant changes ask again.
- **Same product twice:** picking a product already on another line asks whether to merge the quantities.
- **Available:** `POST /sales/atp` at the header warehouse (all warehouses when none). The popover splits on hand,
  reserved and available per warehouse, and shows incoming supply by date and the earliest full-quantity date. Red
  means short.
- **Price rule:** when the client sends no `unitPrice` / `discountPercent`, the server engine prices the line
  (`priceSource` = tier: agreement → promotion → site → customer rule → customer / category pricelist → default). A
  typed value makes it `manual`. The client cannot fake the source.
- **Tax rule:** an empty tax means the product's tax (`DocumentBuilderService`, product fallback), then mapped by the
  customer's fiscal position. `taxIds: []` also falls back to the product's tax, so an empty tax can never mean
  "untaxed".
- **"No tax (exempt)"** (setting `orderLineNoTaxOption`, off by default): the tax select offers it first. It is the
  organization's `EXEMPT` tax (0 %, VAT category exempt), created when the setting is switched on
  (`TaxService.ensureExemptTax`, shared with retail tax-exempt customers). The line keeps that tax on the order, the
  invoice and any change request, so it stays untaxed, satisfies `requireLineTax`, and shows under exempt sales in
  the VAT return. A tax-inclusive price is not reduced.
- **Validation before save:** quantity > 0, price ≥ 0, discount 0–100, and a line with data must have a product or a
  description. A wrong line is marked and blocks the save. Only the untouched empty starter row is skipped.
- **Keyboard:** Tab moves across cells; Enter in the last row adds a line. Each row can be duplicated or deleted.
- **Order discount %** applies on top of the line discounts.

### Delivery plan (new order)

Choose a method (pickup, delivery, transfer or courier), the address or warehouses, whether multiple deliveries are
allowed, and the details. It is saved right after create with `PATCH /sales/orders/{id}/handover`.

### Live totals (server preview)

While a new or edited draft has a customer and only valid lines (a product with variants needs its variant), the screen sends the save body to
`POST /sales/orders/preview` (a draft: `POST /sales/orders/{id}/preview`, with `version`), debounced 500 ms.
- **Same code as the save:** the server runs the real create / update (validation, pricing engine, fiscal position,
  tax engine, totals, approval rules, stock check) in a transaction that is always rolled back.
- **Nothing is kept:** no number is drawn, no audit row is written, and no row or event survives. The response is the
  order as the save would return it, with `id` / `number` null for a new order and `preview: true`.
- **Permission:** `sales:order:write`, as for the save.
- **What the screen shows:** untaxed, taxes, total, the line subtotals and the price source tag from the server. The
  empty tax cell names the tax that will apply. "Approval will be required: …" lists the reasons before saving.
- **Stale or failed replies:** each request is numbered; a reply older than the latest request is dropped. While a
  request runs the panel says "calculating…". On failure it shows the error and Retry, and no figures.
- **Before the preview can run** (no customer, or a line with errors), the panel shows the client estimate, labelled
  as such.

### Saving and leaving

- **Save as draft:** `POST /sales/orders` creates; `PUT /sales/orders/{id}` updates and carries `version` (409 when
  stale).
- **Idempotent create:** the form keeps one `Idempotency-Key` for all its create attempts (timeouts, retries).
  - The same key and body return the first order; the route answers 201 on the first call and on replays
    (`@Idempotent(keepStatus = true)`).
  - The same key with another body gives 409.
  - Concurrent calls with one key create one order.
  - A definite 4xx refusal frees the key, because the next attempt is a different request.
  - The key is optional for other callers.
- All actions are disabled while a save or action is running.
- Unsaved edits are protected on reload or close, on in-app links, on Back / Forward, and on the buttons that
  navigate in code (Duplicate, Create proforma, the Quotation button), which call `confirmLeave()` first. The app
  uses `<BrowserRouter>`, so this is `use-unsaved-guard.ts`, not React Router's `useBlocker`. Setting
  `orderUnsavedGuard` (on by default) switches all of it off.

## C. What the server does on save

1. Checks that every reference belongs to the organization.
2. Prices each line with `SalesPricingEngine`.
3. Taxes the lines with `DocumentBuilderService.prepareLines`, rounded HALF_UP.
4. Totals the order.
5. Assigns the number SO-YYYY-NNNNN.
6. Sets status `draft`.
7. Computes the approval need.
8. Writes the audit row `create`.

A draft GET also returns `stockWarnings` and the `actions[]` this user may take.

## D. Approval (only when needed)

**Approval reasons:**
- extra discount above the limit, beyond what the engine authorised. The limit is that of the person who last saved
  the order's lines or order discount: the highest `SalesRoleDiscountLimit` over their roles (it replaces the
  company-wide limit and may be higher or lower), else `orderMaxDiscountPercent` (default 10%). It is stored on the
  order (`discountLimitPercent`) at that save, so a later confirm or approval by someone else uses it; a header-only
  save does not change it. Approvers are not limited by their own role's limit. The reason reads "Discount 20%
  exceeds the 5% limit", so a lower limit after a re-save asks for a new approval;
- min/max price limits broken;
- price below the margin floor;
- agreement release rules;
- `orderApprovalAlways`;
- total above `orderApprovalAmount`.

An order in another currency: list prices, price limits, margin floors and `orderApprovalAmount` are in the company's
currency. The first three are turned into the order's currency at the order's rate, as the line prices are (a pricelist in
the order's own currency is used as it stands); the total is turned into the company's currency. Until 2027-01-01 the
numbers were compared as they stood, so nearly every USD order showed a discount of 98 % and a large one stayed under
the approval amount.

**Process:**
1. **Submit:** the order becomes `pending` and is locked. The approval is bound to a content hash.
2. **Approve or reject:** the creator, submitter and last editor cannot approve unless `allowSelfApproval` is set and
   they hold `sales:configure`. Multi-step approvals use the kernel approvals engine.
3. **Approved:** with `confirmOnApproval` on, the order confirms immediately.

## E. Confirm (`POST /sales/orders/{id}/confirm`, Idempotency-Key required)

1. **Checks:** draft, valid customer, at least one line, approval satisfied.
2. **Stock policy:**
   - `none`;
   - `warn` returns `stockWarnings`;
   - `block` gives 400 on the first shortage.
3. **Credit check:** exposure = open orders + delivered-not-invoiced + receivables − deposits − credits, with the
   customer row locked. Then `overLimitPolicy` decides:
   - `flag`: confirmed and put on hold;
   - `approve`: a credit request is opened and the order stays a draft;
   - `block`: 400.
   - A customer on hold, or with risk category blocked, always ends on hold.
4. **Reservation** when `reservationTrigger=confirm`. Unmet quantity becomes a backorder.
5. Status becomes `confirmed`, with an audit row.

## F. Sales Order Detail screen

The Detail screen is an operational view: it monitors the order rather than being another form. Fields are editable
only on a draft.

### Overview strip (above the tabs)

Four indicators, each measured on its own. Amounts come from the server outcome (`SalesOutcomeService`: gross, order
currency, posted documents only); the screen only divides them (`order-progress.ts`, unit-tested).

| Indicator | Formula |
|---|---|
| Approval | `approvalStatus`: not required, needs approval, pending, approved or rejected. |
| Delivery | Per product line: min(delivered − returned, deliverable) ÷ deliverable, where deliverable = ordered − closed short; a line inside its `tolerancePct` counts as complete. Setting `orderDeliveryProgressBasis`: **lines** (default) = the mean of the line ratios (never adds quantities in different units); **value** = the line ratios weighted by net line value (`lineSubtotal`, after discounts; value 0 counts by lines). Computed once on the server (`SalesDeliveryProgress`, order GET `deliveryProgress`) and shown the same on the Overview and the Deliveries tab. Shows "n of m lines complete · by lines / by value". |
| Invoicing | (amountInvoiced − amountCredited − amountWrittenOff) ÷ current order total. Down-payment deductions are already added back. Capped at 100%. |
| Collection | amountReceived ÷ net invoiced. Shown once something is invoiced. Refunds and deposits are not mixed in. |

Next to them, three figures stay separate: **Outstanding** (`amountOutstanding`; negative means the customer is owed),
**Deposits held** (`advanceHeld`), **Settlement** (`settlementStatus`) with the payment status pill.

### Tabs

| Tab | Content |
|---|---|
| Overview | Customer panel; financial summary; keep-as-credit when offered. |
| Order lines | Ordered / delivered / invoiced / remaining per line; close short and credit undelivered. |
| Deliveries | One overview bar (stage, ordered, delivered %, outstanding, deliveries); the delivery plan (open until the first delivery, then one line with Edit); the deliveries, each with its next step as a button; fulfilment per line (open a line for picked, invoiced, exceptions, returns); expandable rows for instructions, tracking, proof of delivery, documents, ATP (only while something is to plan or dispatch), exceptions with send-again of lost units, and returns. "Add delivery" here creates a delivery, prefilled from the plan on screen. `deliveryScope` (allow multiple deliveries) is recorded, not enforced. A courier tracking reference belongs to each delivery, not to the plan. With setting `orderFleetDeliveryButton` (off by default) and the Fleet module available, a "Create delivery order (fleet)" button also shows here (confirmed, not on hold, no live delivery order, `sales:order:confirm`). |
| Invoices | Every document of the order (`relations.invoices`): number, type, date, due date, status, total, paid, balance, with posted totals. Below are the billing actions (create invoice, down payment, deposits), billable-quantity overrides, milestones and the fiscal status. This is the only place this page creates an invoice. |
| Payments | `GET /sales/orders/{id}/payments`: receipts allocated to the order's documents (voided ones left out) and the order's deposits (amount, applied, refunded, held). |
| Approvals | Reasons, justification, and every step from the audit trail: submitted, withdrawn, approved, rejected, confirmed, with who and when. |
| Activity & audit | Change requests, revisions, attachments, the full timeline. |

The Invoices smart button opens the invoice when there is one, otherwise the Invoices tab.

### Financial summary (order currency)

- Original order total (revision 0 total, when the order was changed).
- Untaxed amount, discounts, taxes.
- Current order total.
- Invoiced, credited, written off, received, deposits held, outstanding.
- Remaining to invoice: current total − net invoiced, floored at 0.

### Actions (state, permission and server `actions[]` decide)

There is one primary button; the rest are in the Actions menu.

| State | Primary | Secondary |
|---|---|---|
| New / draft | Save as draft, then Confirm (or Submit for approval when needed) | Duplicate, Delete draft, Cancel |
| Pending approval | Approve / Reject for approvers; others see "Awaiting approval" | Withdraw (submitter) |
| Confirmed, not fully delivered | Create delivery (opens Deliveries) | Request change, Hold, Cancel, Return, PDF / Excel / WhatsApp |
| Delivered, not fully invoiced | Create invoice (opens Invoices) | Return, documents |
| Fully invoiced | View invoices | Return, documents |
| On hold | Release (with `sales:order:hold_release`) | — |
| Done / cancelled | — | PDF / Excel, Duplicate |

## G. After confirm

- **Changes** go only through a change request, one pending at a time. Rules:
  - only whitelisted fields change;
  - qty cannot drop below delivered, billable or invoiced;
  - the request needs approval;
  - each applied change writes an immutable revision (snapshot + diff).
- **Hold / release:** release is refused while the customer is on credit hold.
- **Deliveries:**
  - Stock moves at dispatch.
  - `qtyDelivered`, `qtyBillable` and `qtyReserved` are recomputed projections.
  - `deliveryStatus` is none, partial or full, with a tolerance %.
- **Invoices:**
  - `POST /sales/orders/{id}/invoices` (Idempotency-Key). Many partial invoices are allowed.
  - Billing policy: the order override, else the product's, else "delivered".
  - Down payments are deducted, with their VAT, on later invoices.
  - The invoice is a draft document in invoicing and is posted there.
- **Payments:** recorded on the invoice in invoicing. Deposits can be recorded on the order.
- **Returns and credits:**
  - A return goes requested → approved → received → inspected → closed, and closing issues a credit note.
  - `credit-undelivered` credits what was invoiced but not delivered.
  - `keep-credit` leaves the credit on the customer's account.
- **Done** is automatic (`refreshStatus`). It needs:
  - everything delivered within tolerance;
  - billable equal to net invoiced;
  - no open return;
  - no load awaiting proof of delivery;
  - no advance held.

  An order that becomes unbalanced reopens.
- **Cancel** is refused when any of these apply:
  - goods were delivered or invoiced;
  - there are live deliveries, posted invoices, open deposits or a pending change request.
  - A confirmed order also needs a reason.
  - Cancelling releases reservations and credit requests. A partly delivered order is closed short instead.

## H. State dimensions (stored on `SalesOrder`)

| Dimension | Values |
|---|---|
| `status` | draft · confirmed · done · cancelled |
| `approvalStatus` | not_required · required · pending · approved · rejected |
| `deliveryStatus` | none · partial · full |
| `invoiceStatus` | nothing · to_invoice · partial · invoiced |
| `paymentStatus` | no_charge · not_invoiced · unpaid · partially_paid · paid · credit_balance · refunded · credited · written_off |
| `settlementStatus` | open · settled |
| `onHold` + `holdKind` | manual · credit · customer |

## I. Settings that change the flow (Sales → Settings)

- `stockCheckPolicy`
- `reservationTrigger`
- `overLimitPolicy`
- `cashBypassesCredit`
- `orderMaxDiscountPercent`
- `marginCheck`
- `orderApprovalAlways`
- `orderApprovalAmount`
- `allowSelfApproval`
- `confirmOnApproval`
- `requireLineTax`
- `requireTaxNumberAbove` (enforced at invoice)
- Sales order screen (V833): `orderDeliveryProgressBasis` (lines / value), `orderLineNoTaxOption`,
  `orderFleetDeliveryButton`, `orderUnsavedGuard`, and **Discount limits by role** (`roleDiscountLimits` on
  `GET/PUT /sales/settings`: the full set is replaced on PUT; a role of another organization is 404; 0–100)

## J. Key files

- **Web:**
  - `web/src/pages/sales/SalesOrderPage.tsx` (page)
  - `OrderOverview.tsx` (outstanding / settlement line, financial summary, customer panel)
  - `OrderDocumentsTabs.tsx` (Invoices, Payments, Approvals)
  - `order-progress.ts` (formulas)
  - `line-availability.tsx` / `use-lines-availability.ts` (Available column)
  - `use-unsaved-guard.ts`
  - `use-order-preview.ts` (server preview: debounce, sequence numbers, error state)
  - `OrderHeaderFields.tsx`
  - `BillingPanel.tsx`, `FulfilmentPanel.tsx`, `delivery/*`
  - `features/sales/api.ts`
- **Backend:**
  - `sales/web/SalesController.java` (all routes)
  - `sales/application/`: `SalesOrderService` (CRUD, confirm, cancel, `relations`, `payments`), `SalesOrderChangeService`, `SalesPricingEngine`, `SalesBillingService`, `SalesFulfilmentService`, `SalesAtpService`, `SalesOutcomeService`, `SalesTimelineService`
  - `credit/application/CreditService`
  - `invoicing/application/DocumentBuilderService`
- **Tests:** `SalesOrderPaymentsIT`, `SalesOrderPreviewIT`, `SalesOrderCreateIdempotencyIT`, `SalesAtpIT` (concurrent
  confirms), `web/src/pages/sales/order-progress.test.ts`, plus the existing sales ITs.
