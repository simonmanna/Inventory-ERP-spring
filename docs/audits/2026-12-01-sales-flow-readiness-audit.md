# Sales flow production readiness — 2026-12-01

Scope: the sales order from a new draft to its final stage (approval, confirm, delivery, invoice, payment, return /
credit, done), as deployed on the live test server (`main` fe8b499c, V756). Organization DEMO only.

Method:
1. Walked one order through the live screens (new → confirm → two deliveries → two invoices → payments → done), then
   exception paths through the API (hold, cancel, close short, return, void, gate pass, validation probes).
2. Seven read-only code reviews, one per stage (capture / approval, delivery, invoicing, payments, returns, web
   screens, cross-cutting controls). Every blocker below was then re-checked by a live reproduction or by reading the
   code path again.
3. Read-only data checks on live after the tests.

Evidence column: **L** = reproduced on live DEMO · **C** = code path read again for this report · **R** = traced by a
stage reviewer with file and line, not re-read. Paths are under `backend/src/main/java/com/inventoryerp/` unless they
start with `web/`.

## Verdict

**Not ready for real customers and real money yet.** The happy path works and the books are right; the exception
paths, the controls and several day-one configuration items are not ready.

What works (L unless noted):
- New order → confirm → partial deliveries → proof of delivery with damaged / rejected units → invoices → part and
  full payment → done. Journals were exact for every step: COGS at issue cost, delivery loss moved out of COGS,
  revenue, VAT, receivable to zero, stock back at original cost on return. After all tests: ledger checks R5A–R5G ok,
  revenue bridge difference 0, AR/AP tie-out 0, stock integrity 10/10, accounting integrity ok.
- Approval state machine: confirm refused while approval is needed, edits refused while pending, self-approval
  refused, withdraw works.
- Money and stock routes require an Idempotency-Key; a replay returns the same result; a second request with another
  key is stopped by a business guard (second invoice "Nothing to invoice", second dispatch "already dispatched",
  second proof of delivery refused). A concurrent double dispatch moved stock once.
- Hold blocks scheduling and dispatch; over-scheduling, over-delivery, over-return and over-payment are refused;
  cancel is refused once anything was delivered or invoiced; reservations are released on cancel and close short.
- 31 sales screens load with no console or API error (the return detail page is the exception, SF-27).

## Blockers (fix before go-live)

| ID | Stage | Finding | Ev. | Where | Fix |
|---|---|---|---|---|---|
| SF-01 | Invoice | A partial invoice cannot be posted when its VAT does not round to a whole shilling. 3 × 2,575 + 18 %: invoice for 1 delivered unit is 3,039, the order share is 3,038.67, post answers 409 "differs from the invoice line (amount)", every time. Hits discounts, weighed and sized quantities. A line delivered in part and then closed short can never be invoiced. | L | `sales/application/SalesBillingService.java:121-124, 700-702`; `invoicing/application/TaxCalculationService.java:67` | Compare in the currency's precision (one minor unit per line) or take the link amount from the invoice line; last invoice takes the remainder. |
| SF-02 | Invoice | POS invoices and sales invoices share the format `INV-YYYY-NNNNNN` but use two counters. Live now holds two invoices numbered INV-2026-000017 (POS 11,180 and sales 44,250, the latter cancelled). | L | `pos/application/PosInvoiceService.java:497`; `invoicing/application/DocumentBuilderService.java:618`; `kernel/sequence/GaplessSequenceService.java` | One series per organization, or a distinct POS prefix. |
| SF-03 | Approval | A client-sent `priceSource: "quotation"` (or `agreement`) switches the approval rules off. 100 units at 1 instead of 2,500: `approvalStatus not_required`, action `confirm`. Same through quotation conversion with an order discount in the body. | L | `sales/application/SalesOrderService.java:779, 1205-1208` | Never read `priceSource`, `quotationLineId`, `listPrice` from a request; keep the exemption only while the line equals its quotation / agreement line. |
| SF-04 | Amend | Change requests on a confirmed order skip every commercial rule (discount limit, margin floor, amount). A `sales:configure` holder approves their own. | C | `sales/application/SalesOrderChangeService.java:119-124` (no rule evaluation in the class) | Evaluate the approval reasons on the amended content; same separation of duties as drafts. |
| SF-05 | Done | Cancelling the invoice of a done order leaves it Done and "Fully invoiced" while 15 delivered units were unbilled. It is in no work queue. | L | `sales/application/SalesOrderService.java:1576-1612` | Recompute and reopen a done order when billable ≠ net invoiced; add an "under-invoiced" check. |
| SF-06 | Payment | Voiding a receipt does not refresh the order: the order page shows "Partially paid, 44,250 outstanding", the list, its filters and BI keep "Paid / settled". The nightly job skips settled orders. Reversing a credit note raises no event at all (R). | L | `invoicing/application/PaymentService.java:1091-1095`; `sales/application/SalesOutcomeService.java:147-153`; `sales/application/SalesReconcileJob.java:117-125` | Put the document ids in `payment.voided`; publish on credit-note reversal; nightly job revisits sales whose documents changed. |
| SF-07 | Delivery | Gate pass: a pass for 10 units was refused while nothing was issued, then let out after a 2-unit delivery was dispatched. An invoice pass treats "posted" as issued although order invoices never issue stock (R). | L | `gatepass/application/GatePassSources.java:141-149, 159-162, 232-236` | Cap the pass per product at issued − already passed. |
| SF-08 | Return | "Receive goods" fails for every order created with the default warehouse "Best available": 400 "Choose the location the goods are received into", and the screen has no location field. | L | `web/src/pages/sales/ReturnsPages.tsx:107-110`; `sales/application/SalesReturnService.java:205, 351-354` | Location picker on receive; default from the delivery's dispatch warehouse. |
| SF-09 | Return | A return is credited with one credit note against the newest invoice of its first line. A line billed over two invoices (the normal partial-delivery case) is refused "credits 8 of a product the invoice sold 6 of"; the return stays `inspected`. | C | `sales/application/SalesReturnService.java:806-832`; `invoicing/application/CreditNoteService.java:470-476` | One credit note per invoice, as `creditUndelivered` does. |
| SF-10 | Order | A line without a product (for example "Transport charge 50,000") can not be delivered ("Order line not found"), is never billable, and keeps the order confirmed / partial for good. Only exits: close it short unbilled, or the billing-override permission. | L | `sales/application/SalesDeliverySource.java:151-152`; `sales/application/SalesOrderService.java:1581-1582` | Treat product-less and service lines as fulfilled and billable on the ordered quantity. |
| SF-11 | Payment | The deposit of a down-payment invoice exists from posting, not from payment. It can be refunded in cash before the customer paid; the sale reads paid while the down-payment invoice is open. | C | `invoicing/application/CustomerDepositService.java:257-291, 382-399` | Available = what the invoice collected; include its residual in the sale's outstanding. |
| SF-12 | Order | The web order form always sends `discountPercent: 0`, which overrides the price engine's discount (customer standing discount, pricelist "discount %" rule, promotion, agreement). The line is saved at list price as "manual". | C | `web/src/pages/sales/SalesOrderPage.tsx:60, 158-160`; `sales/application/SalesOrderService.java:770-779` | Send the discount only when typed; price lines through the pricing route on product / quantity change. |
| SF-13 | Roles | Only Administrator holds any `sales:*` permission. Manager, Supervisor and Cashier hold none. DEMO has one Administrator and self-approval is off, so an order above the 10 % discount limit can not be approved by anyone today. No role templates exist. | L | seed and migrations grant `Administrator` only | Role templates: salesperson, sales manager / approver, dispatcher, AR clerk, credit controller. |
| SF-14 | Currency | Foreign-currency orders do not work end to end: the order invoice stores the Currency row id where payments expect the ISO code, so it cannot be paid (C); the invoice screen has no currency for a receipt (C); credit exposure adds foreign amounts unconverted (C); the rate defaults to 1 (R); the approval rule compares a USD price with the UGX list price ("Discount 99.8 %", L); statement aging mixes currencies (R). | C/L | `sales/application/SalesBillingService.java:336-344`; `invoicing/application/DocumentFxRates.java:62-65`; `invoicing/application/InvoicingCreditContributor.java:34-56` | Hide the currency field on orders until fixed, or fix the chain as one work item. |
| SF-15 | Document | The invoice PDF is not a tax invoice: no seller or buyer TIN, no address, no tax breakdown, no currency, no unit or discount column; line amounts are printed with tax next to tax-exclusive prices ("qty 10 × 38000.00 = 425980.00"); due date printed one day early (2026-12-30 for 30 days from 2026-12-01). No EFRIS adapter exists (outbox with `none` / `mock` only). | L | `accounting/application/ReportExportService.java:142-201`; `sales/application/FiscalAdapters.java` | Branded tax-invoice layout; date in the business zone; EFRIS adapter if the business is VAT registered. |
| SF-16 | Governance | Accountant sign-off rows 1–6, 8, 9 are still `pending`; rows 8–9 describe settings removed with cash sales. | C | `docs/spec/sales-postings.md:49-62` | Accountant decisions with approver and date. |
| SF-17 | Operations | WAL archiving is off (recovery point = last nightly dump); `lock_timeout`, `statement_timeout`, `idle_in_transaction_session_timeout` are 0; alert rules notify nobody; no sales runbook or go-live checklist. | L | live `pg_settings`; `infra/monitoring/alerts.yml` | WAL archiving with a tested restore; timeouts; an alert route to a person. |

## High (fix before or right after go-live)

| ID | Stage | Finding | Ev. | Where |
|---|---|---|---|---|
| SF-18 | Reliability | The events that keep an order's invoiced / paid / delivered state right are written after the commit; a crash loses them. A failed reaction is logged and marked done, never retried. The nightly job repairs neither invoiced quantities nor settled sales. | R | `kernel/events/EventBus.java:56-64`; `sales/application/SalesBillingSubscriber.java:43-50` |
| SF-19 | Audit | 109 of 113 audit writes in sales are fire-and-forget: outside the transaction, kept when the command rolls back, lost on failure. `AuditLog` has no append-only trigger. No single timeline of an order. | R | `kernel/audit/AuditService.java:70-88` |
| SF-20 | Control | Payment mode "Cash" skips the credit check and nothing requires payment before delivery; any order writer can choose it. | C | `sales/application/SalesOrderService.java:1335-1338` |
| SF-21 | Control | One permission (`sales:credit_note:write`) posts a goodwill credit of any amount with no invoice and refunds it in cash. No approval on credit refunds or write-offs. A physical return can be requested, approved and closed by one user (seen live: requester = approver). | R/L | `sales/application/SalesCreditFlowService.java:98-175`; `sales/application/SalesReturnService.java:307` |
| SF-22 | Control | The `credit_note` approval gate cannot work with sales credits (the request is committed for a credit note that rolls back) and ignores the amount. Latent: no workflow is active on live. | R | `invoicing/application/CreditNoteService.java:541-546` |
| SF-23 | Delivery | A manual billable override freezes the billable quantity for later deliveries and has no upper bound. | C | `sales/application/SalesFulfilmentService.java:114-121, 296-314` |
| SF-24 | Delivery | Stock is issued from the order header's warehouse; the line's reserved / chosen warehouse is ignored. | C | `fleet/application/FleetDispatchService.java:518, 1144` |
| SF-25 | Delivery | An order whose only delivery was planned and cancelled cannot be cancelled from Sales ("Cancel the delivery orders of this order first"); only the Fleet screen can. | L | `sales/application/SalesOrderService.java:1468-1471` |
| SF-26 | Delivery | Goods rejected at delivery go to SALES-QUARANTINE; no screen releases or scraps them (1 test unit sits there now). Damaged or short units cannot be re-delivered on the same order (40 ordered, 39 good, 0 schedulable). | C/L | `inventory/application/StockService.java:2515-2533` |
| SF-27 | Return | Return page: attachments fail with 400 "Unknown record type: sales_return". Returned goods are sellable from receipt, before inspection. | L | DMS record types; `sales/application/SalesReturnService.java:205` |
| SF-28 | Return | Voiding the refund of a credit note does not give the credit back; reversing a return's credit note is invisible to the return and the order. | R | `sales/application/SalesCreditFlowService.java:163-189`; `invoicing/application/CreditNoteService.java:757-843` |
| SF-29 | Invoice | Line + order discount combinations that need more than 4 decimals (7.5 % with 2.25 %) give an invoice that cannot be posted. | C | `sales/application/SalesDiscounts.java:20-41`; `V201__sales_orders.sql:82` |
| SF-30 | Invoice | A customer fiscal position is ignored on the order and applied on the invoice, so the post is refused. The invoice does not inherit the order's branch. An order without a payment term gives an invoice without a due date, which dunning never picks up. | R | `invoicing/application/DocumentBuilderService.java:729-730`; `invoicing/application/InvoiceService.java:461, 481-499` |
| SF-31 | Payment | A receipt dated a year ahead was accepted and posted as PAY-2027-000001. Deposits likewise. | L | `invoicing/web/PaymentController.java:43` |
| SF-32 | Order | A supplier-only partner is accepted as the customer, and the customer picker lists suppliers. A quantity of 10¹² answers 500. Unknown body fields are ignored. Failed creates burn order numbers. | L | `sales/application/SalesDb.java:127-143`; `web/src/pages/crm/crm-dialogs.tsx:28` |
| SF-33 | Order | A manual hold overwrites a credit hold, which is then released without the credit override. A draft with a received advance can be deleted. Stock policy "block" is checked per line, not per product. | R | `sales/application/SalesOrderService.java:1417-1448, 515-527, 979-984` |
| SF-34 | Screens | Unsaved order edits are lost silently (no leave guard; the form resets on any refetch; resubmitting a rejected order skips the save). Credit Notes "Post" and "Allocate" use a new key per click. The product picker loads only the first 500 products. | R | `web/src/pages/sales/SalesOrderPage.tsx:104-119, 223-229`; `web/src/pages/sales/CreditNotesPage.tsx:20-100` |
| SF-35 | Jobs | One failing recurring schedule rolls back every schedule of the organization each day; "Repeat this order" creates schedules no screen lists or stops. The dunning run has no lock or key. | R | `sales/application/SalesRecurringOrderService.java:73-105` |

## Medium (seen while walking the screens, L unless noted)

- Confirming a delivery in the same minute it was dispatched is refused "The delivery time is before the dispatch
  time": the dialog pre-fills the time rounded down to the minute.
- Between dispatch and proof of delivery the order reads "Delivered / Fully invoiced". An order closed short in full
  reads "Done / Delivered / No charge" and still counts its full value in the list total.
- Picking a product without variants leaves the unit price at 0 until Save. "No tax" cannot be saved for a product
  with a default tax (R).
- No input for requested date, salesperson or customer PO; the list's "Requested" column is always empty.
- Warehouse pickers offer "Sales rejections quarantine".
- Invoice screen and order PDF show "Discount −19,000" under an untaxed amount that is already net of it.
- Delivery note prints "Truck:" and "Driver: ()" empty for a typed vehicle and driver, and the delivery-order code
  instead of the sales order number.
- Raw codes on screen: `in_progress`, `posted`, `requested`, "1 trips". UGX printed with ".00".
- Sidebar: two entries named "Deliveries"; "Branch Cash Sales" leads nowhere.
- Order list: no order date column, no sorting, no export, unlabeled date filters, no "To invoice" or "Unpaid" tab.
- After login from a deep link the user lands on the dashboard.
- Payment dialog enables Save for 0 and for more than the amount due (the server refuses both).
- Fiscal panel says "Registered" with provider `none`.
- Confirm order, Receive goods, Record inspection and Close return act on one click.
- `GET /sales/orders/{id}/billing` returns the raw database row as `_row`.

## Enhancements by stage

| Stage | Missing today |
|---|---|
| New order | Live price / discount / tax / total and stock while typing; customer-only picker; requested date, salesperson, customer PO with duplicate warning; pay-first customer flag; order import. |
| Approval | Notification to approvers and back to the submitter; approver role; amount-based approval set up; reason required on reject. |
| Confirm | A visible next step on the order ("Deliver", "Invoice", "Collect"); "Paid" step on the ribbon; activity timeline of the order. |
| Delivery | Picking / loading slip before dispatch; "deliver what is available"; customer SMS / WhatsApp at dispatch and delivery; signature or photo required by policy; barcode scan at dispatch; delivery fee on the order; replacement delivery for damaged goods; release screen for rejected goods; on-time-in-full report. |
| Invoice | Choose lines and quantities; one invoice for several orders or per delivery note; automatic invoice after proof of delivery; branded tax invoice with TIN and payment details; send log; EFRIS; cash rounding. |
| Payment | Register payment from the order; payment date; one receipt across several invoices; receipt PDF / SMS; cheque handling; refund of an overpayment; cash-on-delivery by the driver; mobile-money gateway (only a mock exists). |
| After-sale | Return reasons per line; RMA document; return window; exchange for another item; restocking fee; warranty; reopen a closed return; customer-initiated return in the portal. |
| Control | Role templates; separation-of-duties defaults on; sales integrity monitor with findings and alerts; browser end-to-end test of the flow. |

## Decisions needed

1. Accountant: sign-off rows 1–6 in `docs/spec/sales-postings.md`.
2. Owner: is the business VAT registered (EFRIS adapter and tax-invoice layout become blockers)?
3. Owner: keep "Cash" as a free choice that skips the credit check, or require payment before delivery?
4. Owner: sell in foreign currency at go-live, or hide the currency field until SF-14 is fixed?
5. Owner: which roles do the sales steps (SF-13), and which actions need a second person (SF-21)?

## Test data left on live DEMO

Backup before the tests: `/opt/inventory-erp/backups/pre-sales-audit-20261201-101715.dump`. All for customer Mukono
Builders Ltd, notes start with "AUDIT 2026-12-01".

- Orders: SO-2026-00007, 00022, 00023, 00027, 00029 (done, paid) and 00028 (cancelled). Order numbers 00008–00021 and
  00024–00026 were used by deleted drafts and refused requests.
- Invoices: INV-2026-000016, 018, 019, 020, 021, 022 (paid); INV-2026-000017 (cancelled; same number as the POS
  invoice of that morning); two discarded drafts. Credit note CN-2026-000002. Return RMA-2026-00001.
- Receipts: PAY-2026-000016, 018–023; PAY-2027-000001 (voided).
- Gate pass GP-2026-00003 (used). Deliveries DN-000004 onward.
- Stock: BLK-H6 −60 at Main Warehouse (59 sold net, 1 rejected unit moved to SALES-QUARANTINE): 4,800 → 4,740 + 1.
