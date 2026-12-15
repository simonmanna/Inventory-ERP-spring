# Direct sales (V852)

Owner request 2026-12-13: next to the Sales Order flow, clients register a sale in one step — customer, lines, cash or
credit — without a separate order, delivery and invoice step.

## Model

A direct sale is a `SalesOrder` row with `saleType = 'direct'` (numbered `DS-YYYY-#####`, or `DS-<branch>-YYYY-#####`
with branch numbering). It is **not** a second sale engine (ADR-S095 retired those): registering it runs the sales
order's own services in one transaction, sales order locked first, and every later action (print, return, credit
note, cancel, deliver later) is the sales order's.

| Column | Meaning |
|---|---|
| `saleType` | `order` (sales order) or `direct` (CHECK widened by V852) |
| `deliverLater` | the goods leave later through the normal deliveries (default: at registration) |
| `plannedTenders` | V855: the payment given with a sale that still waits for an approval (`{tenders: [{paymentModeId, label, amount, reference}], takenById, takenAt}`); cleared when it becomes the receipts |
| `billingPolicy` | `ordered` for a direct sale, so it is invoiced before or without its delivery |

## Routes

| Route | Permissions | Notes |
|---|---|---|
| `POST /sales/direct-sales` | `sales:order:write` + `sales:order:confirm` + `sales:invoice:create`; tenders also `payment:create` | `@Idempotent(required)`, 201. Body = sales order body + `deliverLater` + `tenders: [{paymentModeId, amount, reference}]` + `handover` |
| `POST /sales/direct-sales/preview` | `sales:order:write` | the order preview with `saleType = direct`, plus `directSale: {outcome, reasons}`: `complete`, `approval`, `credit_approval` or `refused`, counting the `tenders` sent. `orderId` previews a saved draft (with `lines`: its unsaved edits). Nothing kept, no credit decision recorded |
| `POST /sales/direct-sales/{id}/complete` | `sales:order:confirm` + `sales:invoice:create`; a draft, `deliverLater` or `handover` also `sales:order:write` | `@Idempotent(required)`; a draft (from a quotation) or approved direct sale. Body = `tenders`, `deliverLater`, `handover` |
| `POST /sales/quotations/{id}/convert` `{target: "direct_sale"}` | `sales:quotation:convert` | a draft direct sale at the quoted prices |
| `GET /sales/orders?saleType=direct\|order` | `sales:order:read` | list filter |

`POST /sales/orders` refuses `saleType = direct` ("Register a direct sale through /sales/direct-sales").

The response is the sale (as `GET /sales/orders/{id}`) plus `directSale: {stage, invoiceId, invoiceNumber, receipts,
change}`; `stage` ∈ `awaiting_approval`, `approval_rejected`, `awaiting_credit_approval`, `ready_to_complete`,
`to_deliver`, `done`, `cancelled`, `draft`.

## Register, step by step (`DirectSaleService.register`)

1. Create the draft (`SalesOrderService.create`, all order validation, pricing, taxes, walk-in = cash only).
2. Check the tenders against the saved total: a **cash** sale is paid in full (several tenders; change only from
   cash tenders); a **credit** sale may be part-paid, never overpaid. Tenders are in the base currency only.
3. Approval (discount over the limit, approval amount, margin, "every order needs approval") per
   `directSaleApproval`: `wait` → submitted, stage `awaiting_approval`; `refuse` → 400 "This sale needs approval and
   cannot be registered: …", nothing kept; `skip` → no such approval on direct sales.
4. Confirm (`SalesOrderService.confirm`). Credit over the limit per `directSaleCreditLimit`: `wait` → credit request,
   stage `awaiting_credit_approval`; `refuse` → 400 "This sale exceeds the customer's credit: …"; `allow` → confirmed
   without a hold (audited as `overCreditAllowed`). A customer on credit hold is refused ("This sale cannot be
   registered: …"): a held direct sale could never complete. `cashBypassesCredit` still applies. The check counts
   only what stays on credit: the total less the tenders given (owner decision 2026-12-14); a credit request asks for
   that amount too.
5. Invoice everything ordered (`SalesBillingService.createInvoice`, mode `regular`) and post it
   (`InvoiceService.postChecked`: AR / revenue / tax, fiscal outbox, payment-term due date).
6. One receipt per tender (`PaymentService.createReceipt`), allocated to the invoice; change is taken off the cash.
7. Unless `deliverLater`: one delivery of everything open (`customer_collect`), issued (stock out + COGS) and received in
   full with the customer as receiver (`SalesDeliveryService.create / issue / confirm`). Services-only sales skip it.
8. `recomputeInvoiced` + `refreshStatus` → `done` (or `confirmed`, to deliver).

A sale that has to wait keeps its tenders in `plannedTenders`; nothing is received yet. After an approval (commercial or
credit) the sale confirms as usual; a **credit** direct sale then finishes by itself with the kept part payment (the
receipt is dated and recorded by the approval; the audit's `paymentTakenById` names who took the money; a refusal leaves it confirmed and is returned as `completeError`); a **cash** one waits at `ready_to_complete` for
`POST …/complete` with its tenders; without `tenders` in the body the kept ones are used. Completing a confirmed credit
sale with less payment than its credit was checked with is checked again.

While a draft waits for credit, `GET /sales/orders/{id}` returns `creditRequest` (also after a rejection) and the list and
detail `creditRequestPending`. The web page shows both and asks again every 10 seconds while a decision is pending.

## Payment and delivery details (the Confirm sale form)

Owner request 2026-12-14. **Confirm sale** on a new, draft or approved direct sale opens one form
(`DirectSaleConfirmDialog`): paid now or on credit, the payments (the exact total is offered on one line; several
modes, references and change as before), and the delivery — *customer takes the goods now* (received by, notes) or
*deliver later* (the delivery plan of a sales order: method, address, contact, date …).

`handover` takes the fields of `PATCH /sales/orders/{id}/handover` and is saved in the same transaction; its `status` is
ignored, since the status follows the deliveries. `receivedBy` becomes the receiver of the counter hand-over (default:
the customer's name).

## From a quotation

`target = direct_sale` creates a **draft** direct sale (`DS-…`) with the quoted lines, terms and delivery address. It is a
draft because a cash sale needs its payment before it can be confirmed; the web app opens the Confirm sale form on it at
once. Payment mode: `cash` for the walk-in customer, `credit` for a foreign-currency quotation (tenders are in the base
currency only), else `directSaleDefaultMode`. `POST …/{id}/complete` re-evaluates the approval rules, then confirms and
finishes the sale as at registration. The quotation stores `convertedType = sales_order` (a direct sale is one, and the
column's CHECK allows no other value); the reply's `converted.type` is `direct_sale`.

## Settings (`/sales/settings`, group "Direct sales")

`directSaleApproval` (`wait` | `refuse` | `skip`), `directSaleCreditLimit` (`wait` | `refuse` | `allow`),
`directSaleDefaultMode` (`cash` | `credit`), `directSaleDeliverLater` (offer the tick; default on).

## Reports (V853 for the views)

The report channel `direct_sale` ("Direct sale"; also in `reporting.sales_register` and `bi.sales_lines`, V853) separates direct-sale invoices from sales-order invoices in every
report with a channel filter or column (Cash Sales, Credit Sales, invoice register, revenue by channel …).

## Deviations (approved by the owner 2026-12-13)

1. The counter hand-over of a direct sale is not subject to `deliveryPostingApproval` (the sale itself carries the
   approval); a "deliver later" delivery follows the setting as usual.
2. Sidebar: "Sales Orders" → `/sales/orders`, "Direct Sales" → `/sales/direct` (owner 2026-12-14; replaces "Sales Order"
   and "Sales" of 2026-12-13). List titles and breadcrumbs match; one document is still a "Sales Order" or a "Sale".

## Tests

`DirectSaleIT` (cash split tenders + change + GL, short / over tenders, credit with terms + part payment, deliver
later, approval settings, complete after approval, credit-limit settings, walk-in, idempotent replay, list filter,
preview, permissions, authorization matrix, quotation → draft → complete, approval rules changed since the draft,
delivery details, part payment kept over an approval or credit request, credit limit net of the payment, preview
outcome); `CashSaleRetiredIT` (message).
