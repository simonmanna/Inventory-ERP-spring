# Branch cash sales → head-office invoicing (`com.inventoryerp.sales`, CSS)

> **RETIRED by [ADR-S095](../adr/ADR-S095-retire-cash-sales.md) (2026-11-29, V741).** Cash sales were removed:
> users sell through sales orders. The code, routes, permissions and tables described below no longer exist; this
> page is kept as history.

Design: [ADR-S056](../adr/ADR-S056-branch-cash-sales-central-invoicing.md). Related: [`sales.md`](sales.md),
[`sales-postings.md`](sales-postings.md) (P2 / P9 / P10 reused). Phases: [`sales-phases.md`](sales-phases.md) § CS.

Status: **CS-0 design frozen (2026-11-04)**. This is a Spring-native extension with no parity routes.

> **ADR-S094 C3a (built, V735).** The cash sale now also exists as a Sale of type `cash` on `/sales/orders`
> ([ADR-S094](../adr/ADR-S094-centralized-sales.md) §5, "As built (C3a)"). Handover, invoice and full payment happen
> at the counter in one confirm, with no head-office review queue and no 1215 / 2216 / deposit postings.
> - The flow below (`/sales/cash-sales`, `SalesSubmission`) is unchanged and stays readable.
> - C5 (migration) was dropped. Legacy cash sales are demo data, cleared at deploy only after the owner confirms.
> - The web moves to the new flow in C6.
>
> **ADR-S094 C3b (built, V736).** A cash Sale is reversed with `POST /sales/orders/:id/reverse`: credit-note approval
> if required, the fiscal cancel, then the return, the credit note and the refund (or credit) in one transaction
> (ADR-S094 §7.4, "As built (C3b)"). The legacy void and invoice-cancel routes are unchanged.

> **ADR-S094 C4 (built, V737).** A legacy cash-sale invoice is created with source kind `cash_sale`; a cash Sale's
> invoice with `sale` (ADR-S094 §8, "As built (C4)").

> **ADR-S094 C4b (built, V738).** A legacy cash sale's fiscal operations are `FiscalDocument` rows with
> `ownerKind = submission`; their behaviour is unchanged (ADR-S094 §5.5, "As built (C4b)").

> **ADR-S094 C6 (built, no migration).** The web records cash sales as Sales: Sales → Cash Sales (`/sales/cash`,
> `/sales/cash/new`, detail `/sales/orders/:id`); see ADR-S094 §13, "As built (C6)".
> - The screens below are now "Legacy cash sales". They no longer create a sale: `/sales/cash-sales/new` leads to the
>   new screen.
> - A legacy draft can only be discarded. A confirmed legacy sale still finishes its head-office processing, so its
>   1215 / 2216 postings are closed.
> - The routes in this document are unchanged until C8 removes them.

**Production gate.** Before go-live, the accountant must sign off three things:

- the VAT tax point for showroom sales;
- EFRIS fiscal-document timing (`fiscalTrigger`);
- the walk-in partner policy.

Until then, the defaults below ship and the fiscal trigger stays unset. The decisions are recorded in the "Sales Accounting Go-Live Sign-off" table in `sales-postings.md` (rows 7–9).

## 1. Flow

1. **Showroom:**
   1. A draft is created and edited freely.
   2. Payments are captured and verified.
   3. **Confirm** marks the sale complete and the goods handed over.
   4. **Submit** sends it to HO.
2. **HO:**
   1. **Start review**.
   2. Then **return** (for correction), **reject**, or **approve**.
   3. **Approve & invoice** in one step (deviation 10): approve, then generate, post and settle the invoice and copy
      the delivery, in one transaction. Or **approve only** and **generate invoice** later (always the case on a
      branch with segregation of duties).
3. **Showroom:** sees the status, the timeline, and the invoice and its PDF.

## 2. States

```
execution:   draft ──confirm──▶ confirmed ──void──▶ voided
             draft ──discard──▶ cancelled
processing:  not_submitted ──submit──▶ submitted ──start-review──▶ under_review
             under_review ──return──▶ returned_for_correction ──resubmit──▶ submitted
             under_review ──approve──▶ approved ──generate-invoice──▶ invoiced
             submitted | under_review ──approve-and-invoice──▶ invoiced      (start-review + approve + generate-invoice)
             invoiced ──cancel-invoice──▶ approved            (attempt kept, replacement allowed)
             under_review ──reject──▶ rejected ──reopen──▶ under_review
```

| Transition | Requires | GL / stock |
|---|---|---|
| confirm | execution `draft`; every payment line `verified`; Σ payments = grandTotal; ATP at profile location; profile valid; `Idempotency-Key` | P1 + P2 + P3 (one tx) |
| submit / resubmit | execution `confirmed` | none |
| start-review | `submitted` | none |
| return | `under_review`; reason | none |
| amend | `returned_for_correction`; non-financial fields only; fiscal identity lock (§ 7) | none (amendment row) |
| approve | `under_review`; segregation | none |
| reject | `under_review`; reason; sets `ownerUserId` | none (exception queue) |
| reopen | `rejected`; `sales:cash_sale:approve` | none |
| generate-invoice | `approved`; no active invoice; `Idempotency-Key` | P4 + P5 (one tx); delivery copied to the invoice |
| approve-and-invoice | `submitted` (also needs `review`) or `under_review`; no segregation on the branch; `Idempotency-Key` | P4 + P5 (one tx); delivery copied to the invoice |
| cancel-invoice | `invoiced`; fiscal gate | P7 (one tx) |
| void | execution `confirmed`, processing ≠ `invoiced`; reason + goods-returned attestation; fiscal gate; `Idempotency-Key` | P6 (one tx) |
| discard | execution `draft` | none |

**Fields frozen after confirm:** product, qty, unit (uomId / uomFactor), unitPrice, discount, taxIds and tax amounts,
currency and rate, payment lines, locationId, and cost snapshot. A wrong figure is handled by **void** followed by a
new CSS.

**Amendable fields** (audited as `SalesSubmissionEvent` kind `amendment`, recording field, old, new, who and when):
customer name, phone, TIN, address, remarks, and attachments.

## 3. Postings

`N` = net, `T` = VAT, `C` = issue cost. Every entry carries the CSS `branchId`, the CSS currency + rate, and
`postingKey = css:<id>:<step>[:<n>]`. Duplicate keys are blocked by the DB unique index
`JournalEntry_organizationId_postingKey_key`.

| # | Trigger | Owner path | Dr | Cr |
|---|---|---|---|---|
| P1 | confirm | `StockService.issue` (source `cash_sale_line`, location = profile) | `cogs` C | `stock_valuation` C |
| P2 | confirm, per verified payment | `CustomerDepositService.receiveForCashSale` (source `cash_sale`, `cashSaleId`) | profile tender account | `customer_deposit` |
| P3 | confirm | `BranchSaleRecognitionService.accrue` (`DocumentBuilderService.groupForPosting`) | `unbilled_receivable` N+T | revenue N (category / `sales_revenue`), output VAT T (tax account / `tax_payable`) |
| P4 | generate-invoice | `postInvoice` with `data.revenueAccruedBy` + `stockIssuedBy` | `accounts_receivable` N+T | `unbilled_receivable` N+T |
| P5 | generate-invoice | `CustomerDepositService.apply` (linked invoice only) | `customer_deposit` | `accounts_receivable` |
| P6 | void | reverse P3; `StockService.receiveReturn` at P1 cost; refund P10 or re-tag deposit as plain advance | reversal | reversal |
| P7 | cancel-invoice | unapply P5 (void deposit-application payment), then `cancelDocument` reverses P4 | reversal | reversal |

**Worked example.** N 1,000,000, T 180,000, C 700,000, paid in cash.

| Step | Entries |
|---|---|
| Confirm | Dr unbilled 1,180,000 / Cr revenue 1,000,000, Cr VAT 180,000 · Dr branch cash 1,180,000 / Cr deposit 1,180,000 · Dr COGS 700,000 / Cr stock 700,000 |
| Invoice | Dr AR 1,180,000 / Cr unbilled 1,180,000 · Dr deposit 1,180,000 / Cr AR 1,180,000 |
| Balances | AR 0, deposit 0, unbilled 0, revenue −1,000,000, VAT −180,000, COGS 700,000, branch cash 1,180,000 |

**Guards:**

- **Invoice total.** At generate-invoice, the invoice total must equal the P3 total, in both transaction and
  functional amounts. Otherwise 400 `Invoice total does not match the accrued sale`.
- **Replacement invoice.** A replacement after cancel-invoice reuses the P3 accrual. It never reposts P1, P2 or P3.
- **Credit exposure.** For each CSS, the unapplied `cash_sale` deposit and the unbilled accrual net to zero. Credit
  exposure therefore excludes both.

## 4. Account validation (profile save and every confirm)

| Account | Expected `ReportSection` |
|---|---|
| tender: cash, MTN, Airtel, bank clearing | `current_assets` |
| `unbilled_receivable` (new key, code 1215 "Unbilled Receivables", created on first use) | `current_assets` |
| `stock_valuation` | `current_assets` |
| `customer_deposit` | `current_liabilities` |
| output VAT (`tax_payable` / tax account) | `current_liabilities` |
| revenue (`sales_revenue` / category income) | `revenue` |
| `cogs` | `cogs` |

Each account must also be active, postable (not a group account), and in the same organization. The profile
location must be an active `InventoryLocation` with the profile's `branchId`.

## 5. Payments

- **Methods** (first release): `cash`, `mobile_money` (`mtn` | `airtel`), `bank`. Any other method, or a method whose
  profile account is null, returns 400.
- **Tender account.** Always taken from the profile. The client cannot set it.
- **Verification status:** `pending` → `verified` | `failed`. Each verification records `verifiedById`, `verifiedAt`
  and `verificationSource`:
  - cash: `confirmer_cash`;
  - MoMo: `momo_gateway` (`MobileMoneyService` success);
  - MoMo or bank: `verifier`, which needs `sales:cash_sale:verify_payment`;
  - any method, branch without `requireSegregation`: `collector` — the line is verified at capture (V445; the UI has
    no Verify step). With segregation on, the line stays `pending` and the rules above apply.
- **Payment details** (V445, all optional): `paymentDate`, `payerName`, `payerAccount` (phone for MoMo, account no.
  for bank), `notes`, `attachmentIds` (DMS documents uploaded to the sale's `sales_submission` record; unknown ids →
  400 `Attachment not found`). `GET /{id}` returns `attachments` (`id`, `name`, `contentType`) per payment.
- **Segregation.** With `requireSegregation` on:
  - cash verifier ≠ collector, and verifier ≠ confirmer;
  - confirmer ≠ approver ≠ invoicer.
  A violation returns 403.
- **Capture guards (2026-11-22).** A payment that would take Σ payments above the sale total → 400 `Payments (x)
  would exceed the sale total (y); the balance due is z`. A `paymentDate` after today (business time zone) → 400
  `paymentDate must not be in the future`. A payment mode with `requiresReference` needs a reference for cash too.
  Removing a payment writes `payment_removed` to the timeline. `GET /payment-modes` leaves out modes whose receiving
  account cannot take a cash sale (e.g. a foreign-currency bank), instead of offering them and refusing on capture.
  The web dialog shows the balance due, keeps what was typed when the server refuses, and a verifier can mark a
  pending line **Not received** (`failed`); it must then be removed before confirm.
- **Settlement.** `settlementStatus` (`unsettled` | `settled` | `remitted`) is stored now and driven by CS-5.
- **References.** Unique (org, provider, reference) when the reference is not null.

## 6. Data (migration `V3xx__sales_cash_sales.sql`; number picked above other sessions)

- `BranchSalesProfile`:
  - keys: `organizationId`; `branchId` (unique per org).
  - mode: `invoicingMode` (check `= 'head_office'`).
  - accounts: `locationId`, `cashAccountId`, `momoMtnAccountId`, `momoAirtelAccountId`, `bankClearingAccountId`.
  - defaults: `walkInPartnerId`, `numberPrefix`, `requireSegregation`, `fiscalTrigger` (null | `at_confirm` |
    `at_invoice`), `rejectedAlertDays` (default 7).
- `SalesSubmission`:
  - identity: `number` (unique per org; `SequenceService` key `css:<branchId>:<year>`), `branchId`, `locationId`.
  - customer: `partnerId` plus the snapshot `customerName`, `customerPhone`, `customerTin`, `customerAddress`.
  - sale: `salespersonId`, `saleDate`, `currencyId`, `exchangeRate`, `subtotal`, `discountTotal`, `taxTotal`,
    `grandTotal`, `paidTotal`.
  - status: `executionStatus`, `processingStatus`.
  - actors: `{confirmed,submitted,reviewStarted,approved,rejected,voided}{At,ById}`, `ownerUserId`.
  - links: `accrualJournalEntryId`, `currentInvoiceId`.
  - other: `remarks`, `version`.
- `SalesSubmissionLine`: `productId`, `uomId`, `uomFactor`, `quantity`, `unitPrice`, `discountPct`, `taxIds`,
  `lineSubtotal`, `lineTax`, `lineTotal`, `costSnapshot`, `stockMoveId`.
- `SalesSubmissionPayment`: `method`, `provider`, `amount`, `reference`, `accountId`, `customerDepositId`,
  `collectedById`, `collectedAt`, `verificationStatus`, `verifiedById`, `verifiedAt`, `verificationSource`,
  `settlementStatus`, `paymentDate`, `payerName`, `payerAccount`, `notes`, `attachmentIds` (V445).
- `SalesSubmissionInvoice`: `attempt`, `invoiceId`, `status` (`active` | `cancelled`), `cancelledAt`,
  `cancelledById`, `cancelReason`, `fiscalDocumentId`. Partial unique index on (`submissionId`) WHERE
  `status = 'active'`.
- `SalesSubmissionEvent`: timeline and audit. Columns: `action`, `fromExecution`, `toExecution`, `fromProcessing`,
  `toProcessing`, `reason`, `field`, `oldValue`, `newValue`, `userId`, `at`, `snapshot` jsonb.
- `FiscalDocument`: `submissionId`, `invoiceId`, `operation` (`issue` | `cancel` | `correct`), `requestRef`
  (unique), `status` (`pending` | `issued` | `unknown` | `failed` | `cancellation_pending` | `cancelled`),
  `attempts`, `lastError`, `externalRef`, `fiscalNumber`, `requestPayload`, `responsePayload`, `reason`, `userId`.
  Unique (`organizationId`, `submissionId`, `operation`) WHERE status is not `failed` / `cancelled`.
- `CustomerDeposit`: adds `cashSaleId`, `branchId`, and the source value `cash_sale`.
- Mapping key `unbilled_receivable`.
- RLS on every new table, permissions and grants (Administrator gets all).
- DMS resource type `sales_submission`.

## 7. Fiscal (EFRIS) lifecycle

- The `FiscalDocumentPort` SPI has three operations: `issue`, `cancel`, `correct`, plus `lookup(requestRef)`. The
  default adapter is `none`, which records `issued` with no external call when `fiscalTrigger` is null.
- Calls go through the transactional outbox, never inside the business transaction.
  `requestRef = css:<id>:<operation>:<attempt>`.
- **Timeout or unknown response:** status becomes `unknown`. Recovery first calls `lookup`. It re-sends only when the
  provider confirms the request was not received. A retry never creates a second fiscal document.
- **Gates:**
  - Void or cancel-invoice with an `issued` fiscal document first requests `cancel`. The internal reversal runs only
    after `cancelled`.
  - If the cancel fails, the status is `cancellation_pending`. Retries are bounded and raise an alert. Nothing is
    reversed internally.
  - Amending customer name, TIN or address after `issued` returns 409 `Fiscal document issued — correct it first`.
    It is allowed again after `correct` succeeds. The original snapshot is always kept.

## 8. Rejected sales

A rejected sale stays fully posted: revenue, VAT, COGS and deposit stand.

- **Ownership.** `ownerUserId` is the rejecting user. It can be reassigned with `sales:cash_sale:approve`.
- **Exception queue.** The HO dashboard has a queue of rejected and uninvoiced sales showing age, reason and owner.
- **Alert.** Raised after `rejectedAlertDays` days, via the alerts module.
- **Resolution.** `reopen` now; RMA and credit note later.

## 9. API (`/sales/cash-sales`)

| Verb | Path | Permission | Notes |
|---|---|---|---|
| GET | `/sales/cash-sales` | `read` (own branch scope) / `read_all` | filters `branchId`, `executionStatus`, `processingStatus`, `from`, `to`, `salespersonId`, `q`; page envelope as other sales lists |
| POST | `/sales/cash-sales` | `create` | draft; branch from scope |
| GET / PATCH | `/sales/cash-sales/{id}` | `read` / `create` | PATCH draft only |
| POST | `/{id}/payments`, `/{id}/payments/{pid}` (DELETE) | `create` | draft only |
| POST | `/{id}/payments/{pid}/verify` | `confirm` (cash) / `verify_payment` | |
| POST | `/{id}/confirm` | `confirm` | Idempotency-Key |
| POST | `/{id}/submit`, `/{id}/resubmit` | `submit` | |
| POST | `/{id}/amend` | `submit` | non-financial fields |
| POST | `/{id}/start-review`, `/{id}/return` | `review` | |
| POST | `/{id}/approve`, `/{id}/reject`, `/{id}/reopen` | `approve` | |
| POST | `/{id}/generate-invoice` | `invoice` | Idempotency-Key |
| POST | `/{id}/approve-and-invoice` | `approve` + `invoice` | Idempotency-Key; deviation 10 |
| GET | `/sales/invoices/{invoiceId}/cash-sale` | `invoice:read` | the sale behind an invoice: header + payment lines (tender, reference, payer, verification, deposit, receipts); 404 for other invoices |
| POST | `/{id}/cancel-invoice` | `invoice` | Idempotency-Key; reason |
| POST | `/{id}/void` | `void` | Idempotency-Key; reason + attestation |
| POST | `/{id}/discard` | `create` | draft only |
| GET | `/{id}/timeline` | `read` | |
| GET | `/{id}/excel`, `/{id}/pdf` | `read` | printable "CASH SALES FORM" as XLSX (live total formulas) or A4 PDF (same sections, columns and totals); detail page ⋯ menu → Download Excel / Download PDF |
| GET | `/sales/cash-sales/dashboard?scope=branch\|head_office` | `read` / `read_all` | tiles + exception queue |
| CRUD | `/sales/branch-profiles` | `sales:branch_profile:manage` | validation § 4 |

Permissions are `sales:cash_sale:{read,read_all,create,confirm,submit,review,approve,invoice,void,verify_payment}`
and `sales:branch_profile:manage`.

Events (payload `v: 1`): `sales.cash_sale.confirmed|submitted|returned|approved|rejected|invoiced|voided|invoice_cancelled`.

## 10. Required tests (written before CS-2 code; `CashSaleIT` and friends, `ApiTestSupport`)

Each ledger test asserts the following with `SalesLedgerAssertions`:

- the trial balance is 0;
- AR, deposit and unbilled are 0 after a fully paid invoice;
- revenue, VAT and COGS each appear exactly once per CSS;
- the branch tender account equals the amount collected.

| # | Scenario | Expect |
|---|---|---|
| T1 | Full cash sale end to end | worked example balances |
| T2 | Full MoMo (gateway verified) | as T1, MTN clearing debited |
| T3 | Mixed cash + MoMo + bank | one P2 per line |
| T4 | Discount + multi-line rounding | totals HALF_UP; equality guard passes |
| T5 | Several tax categories | VAT per tax account |
| T6 | Foreign currency; rate changes before invoice | invoice inherits rate; unbilled 0; no FX difference |
| T7 | Insufficient stock at profile location | 400, no rows posted |
| T8 | Unverified MoMo / unverified bank (segregation on) | confirm 400, no GL rows |
| T9 | Card method | 400 |
| T10 | Client sends tender accountId | ignored; profile account used |
| T11 | Profile: income account as tender; deposit mapping to an asset; location in another branch; missing mapping | profile save 400 |
| T12 | Mapping drifts after profile save | confirm 400 |
| T13 | Confirm replay (same Idempotency-Key) / same postingKey | one set of entries |
| T14 | HO return → amend TIN → resubmit | no GL / stock change; amendment rows |
| T15 | Reject after delivery | stock and GL unchanged; exception queue lists it with owner and age |
| T16 | Reopen → approve → invoice | normal invoice path |
| T17 | Concurrent generate-invoice ×2 | exactly one active invoice |
| T18 | Invoice amount mismatch (tampered line) | 400 |
| T19 | Cancel invoice → replacement invoice | attempt 1 cancelled + attempt 2 active; one P3, P1 and P2 total; balances 0 |
| T20 | Cancel invoice atomic (forced failure after unapply) | full rollback |
| T21 | Void before invoice, refund / keep as advance | P3 reversed, stock back at P1 cost, deposit refunded or re-tagged |
| T22 | Cash-sale deposit applied to another invoice of walk-in partner (all paths) | 400 |
| T23 | Cash-sale deposit refund / void via `/customer-deposits` | 400 |
| T24 | Fiscal issue timeout, then provider accepted | `unknown` → lookup → `issued`, one document |
| T25 | Fiscal cancel fails on cancel-invoice | `cancellation_pending`, no internal reversal; retry → one reversal |
| T26 | TIN amend after fiscal issue | 409 until `correct` succeeds |
| T27 | Segregation on: collector verifies own cash / confirmer approves | 403 |
| T28 | Cross-branch user; branchId override in body | 403 / 404 |
| T29 | Tenant isolation (org A vs org B) | 404 |
| T30 | 403 per route without permission; missing Idempotency-Key | 403 / 400 |
| T31 | Partial deposit apply + refund (deposit service regression) | subledger = GL |

## As built (CS-1 … CS-4, 2026-11-04)

- **Migration** `V340__sales_cash_sales.sql` creates:
  - the tables in § 6, plus RLS (unset `app.org_id` allowed for jobs) and permissions;
  - the `CustomerDeposit` source `cash_sale` and the `cashSaleId` / `branchId` columns.
- **Backend:**
  - `sales/application`: `BranchSalesProfileService`, `CashSaleService`, `CashSaleFiscalService`, `FiscalDocumentPort` with the `FiscalAdapters.None` / `Mock` adapters, `CashSaleFiscalJob` (outbox every minute, hourly rejected-sale alerts) and `CashSaleResourceProvider` (DMS `sales_submission`).
  - `sales/web/CashSaleController`.
  - Invoicing:
    - `BranchSaleRecognitionService` (P3 accrual and account checks);
    - `CustomerDepositService.receiveForCashSale` / `unapplyCashSale` / `refundCashSale` / `releaseCashSale`, plus guards on `apply` / `refund` / `voidDeposit`;
    - `InvoiceService.createForCashSale`;
    - `postInvoice` reclass path, which posts only when `data.revenueAccruedBy` is set.
- **Web:**
  - `/sales/cash-sales`: showroom list and tiles.
  - `/sales/cash-sales/processing`: head-office queues, by-branch totals, exception queue, processing time.
  - `/sales/cash-sales/new|:id`: form, payments with verification, review panel with checklist, deposits, invoice history, fiscal documents, timeline, attachments.
  - `/sales/branch-profiles`.
  - Menu entries under Sales.
- **Tests** in `CashSaleIT` (12 scenarios, all green), covering T1–T4, T7–T9, T11–T17, T19, T21–T30. T13 is covered as an idempotent confirm replay.
- **Moved to CS-5:** T5 (several tax categories) and T31.
- **T6:** see deviation 1.

## Reports (2026-11-10)

Report center category `branch-cash` (`BranchCashSaleReports`, `GET /sales/report-center/run/<key>`, permission
`sales:report:read`, branch scope applied), web page **Sales → Reporting → Branch Cash Sales**
(`/sales/reports/branch-cash`). Takings are **confirmed** sales (stock issued, money verified, revenue accrued) whether or
not head office has invoiced them; drafts, cancelled and voided sales never count. Amounts are `amount × exchangeRate`.

| Key | Report |
|---|---|
| `branch-cash-summary` | takings per branch: gross, discount, net, VAT, total, tender split, share, voided |
| `branch-cash-daily` | takings per day / week / month (`groupBy`), one column per branch |
| `branch-cash-tenders` | verified money per branch × tender and the account banked to |
| `branch-cash-register` | every sale with stage and invoice; `status` = execution or processing stage |
| `branch-cash-products` | quantity, net, average price, issue cost and gross profit per product × branch |
| `branch-cash-salespeople` | sales, customers, takings per salesperson × branch |
| `branch-cash-processing` | head-office stage counts, value awaiting invoice, age since sale, days sale → invoice |
| `branch-cash-exceptions` | voided, rejected, returned sales with the reason |

The Report Library (`reporting/catalogue.json`) links summary and daily under Multi-Branch & Consolidation, tenders
and register under Cash & Banking. Tested in `CashSaleIT.branchCashSalesReports` and `SalesReportCenterIT`.

## Deviations (owner-approved 2026-11-27)

1. **Base currency only.**
   - Cash sales are recorded in the organization currency; another `currencyCode` returns 400.
   - Reason (original): `PaymentService` refused foreign deposit applications and `CustomerDeposit` had no currency column.
     ADR-S080 now supports foreign receipt deposits; cash-sale deposits are still functional only.
   - Result: the FX freeze holds trivially (rate 1). Foreign-currency showroom sales need a currency-aware deposit first (CS-5 or later).
2. **MoMo verification.**
   - Verification goes through a verifier user (`verify_payment`) only.
   - `MobileMoneyService` books its own deposit on success, so using it here would post the money twice.
   - Gateway-confirmed verification (`momo_gateway`) comes with CS-5 settlement.
3. **Fiscal status model.**
   - The submission carries `fiscalStatus` (`none|pending|issued|failed|cancellation_pending|cancelled`).
   - Each `FiscalDocument` row (one per operation attempt) carries `pending|unknown|succeeded|failed`.
   - A failed cancellation keeps the submission `cancellation_pending`; the next void / cancel-invoice requests a new attempt.
   - A successful `correct` applies the identity fields as audited amendments.
4. **Invoicing permissions.**
   - Generating / cancelling the invoice runs the existing invoicing workflow transitions, so the head-office invoicer also needs `invoice:post`.
   - Cancelling also needs `invoice:cancel` and `payment:void`, and `invoice:cancel` passes the existing `invoice_cancel` approval gate.
   - Existing controls are kept rather than bypassed.
5. **Rejected-sale alert.**
   - Published as `sales.cash_sale.rejected_overdue` plus an in-app notification to the owner, once per rejection.
   - Not an alert-engine rule.
6. **Profile tender categories.**
   - Tender accounts must also be of the payment method's account category (cash / bank / mobile money), using the existing `TenderAccount` rule.
   - An income account as tender is refused.
7. **Basic branch profile + payment modes (2026-11-05, owner request).**
   - A profile needs only `branchId` + `locationId`. `numberPrefix` defaults from the branch code (or name), 2-8 `[A-Z0-9]`, else `BR`.
   - Tender accounts on the profile are optional ("at least one tender account" rule dropped).
   - `POST /sales/cash-sales/{id}/payments` accepts `paymentModeId`: an active cash / mobile-money / bank mode from
     `/accounts/pos-payment-methods` decides method, provider and receiving account (validated by `TenderAccount`).
     A cash mode without an account uses the profile cash account, else the `default_cash` mapping.
   - `GET /sales/cash-sales/payment-modes` (`sales:cash_sale:read`) lists them. The old `method`/`provider` body still works.
   - V341 drops the `provider IN ('mtn','airtel')` check and adds `paymentModeId`, `paymentModeLabel` to `SalesSubmissionPayment`.
   - Web: profile dialog shows branch name + branch location only; the cash sale tab is "Billing & payments details" with a payment-mode picker.
8. **Delivery & fulfilment (2026-11-05, owner request).**
   - V342 adds `deliveryMethod` (`pickup|delivery`), `deliveryStatus` (`pending|scheduled|dispatched|delivered|failed`),
     address, contact, scheduled date, driver, vehicle, received-by, notes, `deliveredAt`/`deliveredById` to `SalesSubmission`.
   - `PATCH /sales/cash-sales/{id}/delivery` (`sales:cash_sale:create`): logistics only, stock still issues at confirm.
     Draft or confirmed only; dispatched/delivered need confirm; delivery needs an address once past pending; scheduled needs a date;
     delivered is final (only received-by and notes stay editable). Each change → timeline (`delivery_update`, `delivery_<status>`).
   - Web: "Delivery and Fulfilment" tab (status steps, issued vs ordered per line, delivery form) + Delivery smart button.
   - V365 (owner request) adds site details: `deliveryLandmark` (GPS / landmark), `deliveryLoadingSite`, `deliveryScope`
     (`full|partial`) and `deliveryOffloadingEquipment` (`yes|no`), same rules as the order / invoice handover. A new
     (unsaved) cash sale now plans the delivery in the tab; it is PATCHed to `/delivery` right after the draft is created.
9. **Negative stock follows the org setting (2026-11-05, owner request).**
   - Confirm no longer forces `requireAvailable(true)`; the issue obeys `inventory.allowNegativeStock` (default on) and,
     when that is off, the product `stockPolicy` (`block` refuses, `warn` logs) — same as POS / invoices.
   - T7 now covers both: strict org + `block` → 400 nothing posted; default → confirm succeeds, location goes negative.
10. **Approve & invoice in one step; payment and delivery carried onto the invoice (2026-11-22, owner request).**
   - Replaces "generate invoice is a separate action, not automatic" (§ 1). `POST /{id}/approve-and-invoice`
     (`approve` + `invoice`, plus `review` from `submitted`) starts the review if needed, approves, then generates,
     posts and settles the invoice — one transaction, so a failure (e.g. missing `invoice:post`) leaves the sale where
     it was. Refused with 403 on a branch with `requireSegregation` (approver ≠ invoicer stays). "Approve only" and
     "Generate invoice" keep working; the `actions` list offers `approve_and_invoice` when allowed.
   - **Payment.** Each P5 application payment (one per verified payment line) now carries the cash sale's branch and
     the reference `<tender> · ref <reference> · <payer> · <CSS number> · <DEP number>` (was `Deposit DEP-…`, no
     branch). Method stays `customer_deposit`: the money was received and posted at confirm (P2), so nothing posts
     twice. The invoice screen lists the sale's payment lines (`GET /sales/invoices/{id}/cash-sale`).
   - **Delivery.** At invoicing the sale's delivery (method, status, address, contact, dates, driver, vehicle, site
     details, receiver, delivered-at / by, location) is written to the invoice handover, and the invoice
     `deliveryAddress` / `deliveryDate` come from it. Later delivery updates on the sale follow onto the active
     invoice. The invoice handover of a cash-sale invoice is read-only: `PATCH /sales/invoices/{id}/handover` → 400
     `The delivery of this invoice is managed on cash sale <number>`. A replacement invoice gets a fresh copy.
     The invoice's own `deliveryAddress` / `deliveryDate` follow later changes on the sale as well (2026-11-22), so
     the printed invoice never shows an old address. The web delivery buttons say what is missing (address, scheduled
     date, confirm) instead of sending a save the server refuses.
