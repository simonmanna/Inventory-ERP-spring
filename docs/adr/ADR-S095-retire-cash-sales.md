# ADR-S095 — Retire cash sales: users sell through sales orders

- Status: **accepted** (owner, 2026-11-29: "remove cash sales feature, let users use sales order"; scope "full code
  removal", old data "clear them"). Deployment to live is a separate owner decision.
- Extension: Spring-only. Both removed flows were extensions with no NestJS counterpart, so no parity route changes.
- Migration: V741 (`V741__retire_cash_sales.sql`; the highest number in use on any ref was V740).
- Supersedes: ADR-S056 (branch cash sales with head-office invoicing) entirely; ADR-S094 §5 (cash Sale), §7.4 (cash
  Reverse), the cash parts of C3a, C3b, C4b and C6, the cash channel of C7, and AD-5 as far as it sets the fiscal
  provider per branch.

## Context

Two cash-sale implementations existed side by side:

1. **Legacy branch cash sale** (ADR-S056): `/sales/cash-sales`, `/sales/branch-profiles`, tables `SalesSubmission*`
   and `BranchSalesProfile`, head-office review, invoice of source `cash_sale`, branch recognition postings
   (1215 / 2216), cash-sale deposits, the Branch Cash Sales reports.
2. **Cash Sale on the sales order** (ADR-S094 C3a–C6): `saleType = 'cash'` on `/sales/orders`, tender lines
   (`SalesOrderPayment`), a timeline (`SalesOrderEvent`), walk-in buyer fields, counter pickup, a prepaid credit pass,
   one-transaction confirm with invoice and receipts, the Reverse wizard, and a sale-level fiscal document.

A sales order already covers the counter sale: confirm, deliver (or collect), invoice and take payment, with
`paymentMode = cash` for immediate payment. Keeping two extra flows doubled the posting, fiscal, reporting and
permission surface. Live held no cash-sale transactions (checked read-only on 2026-11-29: 0 submissions, 0 cash
Sales, 0 cash-sale deposits, invoices, gate passes or fiscal documents). What remained was 6 branch profiles (all
fiscal provider `none`), 11 permissions and their role grants.

## Decision

Remove both flows completely: code, routes, permissions, events, reports, web screens, tables and columns.

**Kept, because sales orders and invoices use them:**

- The fiscal outbox (`FiscalDocument`, now `SaleFiscalService` / `SaleFiscalJob`, `FiscalAdapters`): order invoices
  and credit notes are registered as before (C4b), `ownerKind = 'document'` only. Lookup-before-resend, review and
  manual reconcile (`POST /sales/orders/:id/fiscal/:fiscalId/resolve`, now `sales:invoice:create`), and the stuck
  alert stay. The sale timeline lines are now log lines.
- **The fiscal provider moves to the organization**: `SalesSettings.fiscalProvider` (default `none`, copied from any
  branch profile with another value). `GET /sales/settings` also returns the read-only `fiscalProviders` list.
  **Deviation from ADR-S094 AD-5** (per-branch provider; **approved by the owner 2026-11-29**): with branch profiles gone there is no per-branch record to
  hold it. A per-branch provider can come back as a branch setting if an organization needs one.
- `SalesHandover` (delivery tab), `paymentMode = cash`, `cashBypassesCredit`, POS cash figures.
- `SalesOrder.saleType`, constrained to `'order'`, so the reporting views keep their columns. `POST /sales/orders`
  with `saleType` other than `order` returns 400 "saleType must be one of: order".
- `GET /sales/orders/payment-modes` (customer payment-method choices), now `sales:order:read` or `partner:read`.

**Removed:** the routes `/sales/cash-sales/**`, `/sales/branch-profiles/**`, `/sales/invoices/:id/cash-sale`,
`/sales/orders/:id/{payments,events,reverse}`; permissions `sales:cash_sale:*` (10) and `sales:branch_profile:manage`;
events `sales.cash_sale.*`; source type / kind `cash_sale` (documents, gate passes, stock and journal labels,
subledger sources); the report-center channel `cash` and alias `branch_cash`; the Branch Cash Sales reports; the
legacy accrual lines of the revenue bridge; `SalesSettings.showroomTaxPoint`; the DMS resource
`cash_sale_delivery`; the counter-pickup and prepaid hooks of delivery, dispatch and credit; the prepared credit note
of the return close.

## Migration V741

1. Refuse to run while any cash-sale transaction remains (submissions, cash Sales, cash-sale deposits, invoices or gate
   passes of source `cash_sale`): their journals and stock moves would be orphaned.
2. Add `SalesSettings.fiscalProvider` and copy it; drop `showroomTaxPoint`.
3. Fiscal outbox: delete rows not owned by a document; drop `submissionId` and its indexes; owner check `document`
   only; operations `issue`, `cancel`, `credit_note`.
4. `CustomerDeposit`: drop `cashSaleId`; sources `receipt`, `down_payment_invoice`.
5. Rewrite `Document_source_kind_value_check` and `GatePass_sourceType_check` without `cash_sale`.
6. Recreate `reporting.sales_orders` and `bi.sales_orders` (same output columns: `saleDate` from the confirm date,
   `customerName` from the customer, `reversedAt` null) around dropping the cash-only `SalesOrder` columns, constraints,
   foreign keys and index; `saleType` checked to `'order'`.
7. Drop `SalesSubmission*`, `SalesOrderPayment`, `SalesOrderEvent`, `BranchSalesProfile`.
8. Strip the removed permissions from roles, approval policies and steps and conversations; delete them from the
   catalog; delete notification routes of `sales.cash_sale.*`.

Verified on a copy of the live database (2026-11-29): applies cleanly; no role keeps a removed permission; both views
answer.

## Consequences

- Rollback is not a recovery: V741 drops tables. Restore the pre-deploy dump to go back.
- Bookmarked `/sales/cash`, `/sales/cash/*`, `/sales/cash-sales*` and `/sales/branch-profiles` links redirect to
  `/sales/orders` in the web.
- Report-center links with `channel=branch_cash` now match nothing (they used to filter cash sales).
