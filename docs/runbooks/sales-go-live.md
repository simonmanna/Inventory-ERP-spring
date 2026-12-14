# Sales go-live checklist (order to cash)

Operational steps before real customers and real money go through `/sales/orders`. Each step is done once per
server by the operator; none of them is applied by a deployment.

## 1. Database safety

Run as the database owner role on the production database (replace `erp_app` with the application role):

```sql
-- a session left "idle in transaction" (a crashed request, a hung job) releases its locks after 5 minutes
ALTER ROLE erp_app SET idle_in_transaction_session_timeout = '5min';
-- a request waits at most 30 s for a row lock instead of queueing forever behind a stuck one
ALTER ROLE erp_app SET lock_timeout = '30s';
-- no single statement of the web application runs longer than 2 minutes (reports included)
ALTER ROLE erp_app SET statement_timeout = '120s';
```

New sessions pick the settings up; restart the API so the connection pool reconnects. Check with
`SHOW lock_timeout;` from a session of `erp_app`. Do not set them on the migration or backup roles.

## 2. Point-in-time recovery (WAL archiving)

The nightly dump alone loses up to a day of sales after a disk failure. Turn on continuous archiving:

```ini
# postgresql.conf
wal_level = replica
archive_mode = on
archive_command = 'test ! -f /var/backups/pg-wal/%f && cp %p /var/backups/pg-wal/%f'
archive_timeout = 300
```

Restart PostgreSQL, take a base backup (`pg_basebackup -D /var/backups/pg-base/$(date +%F) -Ft -z -X stream`), and copy
`/var/backups/pg-wal` and the base backups off the server every hour. **Test a restore** to a scratch server before
go-live: restore the base backup, set `restore_command`, recover to a chosen time, and check that the last sales invoice
and receipt are there.

## 3. Alerts reach a person

`infra/monitoring/alerts.yml` defines the alert rules; Alertmanager needs a receiver (e-mail, SMS or chat) for them to
reach anyone. Add a route for at least: API down, database down, backup older than 26 hours, outbox backlog, and the
nightly sales reconciliation reporting findings. Fire a test alert and confirm it arrives.

## 4. Roles and separation of duties

Migration V791 created five editable role templates in every organization: **Salesperson**, **Sales Manager**,
**Dispatcher**, **AR Clerk** and **Credit Controller**. V854 added **Sales Cashier** (direct sales and customer
receipts) and **Warehouse** (receiving, stock documents and dispatch). Assign each user one of them (Settings → Staff); keep
Administrator for the owner only. Leave "allow self-approval" off in Sales Settings so an order above the discount limit
is approved by a second person.

Second-person controls on credits (off until you turn them on):

- Settings → Approvals → Separation of duties: activate **Sales return and customer credit** (`sales_return`). The
  person who requested a return cannot approve it; whoever raised or posted a credit note cannot refund it.
- Approval workflows: add one for **Credit Note** (`credit_note`) with the amount above which a second person must
  approve (company currency), and one for **Customer Credit Refund** (`sales_credit_refund`). Covered credit notes wait
  as drafts marked "Awaiting approval" and are posted from Sales → Credit notes once approved.

## 5. Sales settings

- Discount limit, margin check and approval amount (Sales Settings).
- Company TIN, address and phone (Company settings) — printed on every tax invoice.
- Fiscal provider (EFRIS) when the business is VAT registered; `none` is for testing only.
- Payment terms on every credit customer, so invoices carry a due date and enter dunning.
- "Cash orders must be paid before dispatch" if goods of cash orders must never leave unpaid.
- Exchange rates for every foreign currency you sell in (Accounting → Currencies → rates); a foreign order without a
  rate on the order or in the table is refused.

## 6. Daily checks after go-live

- Sales → Reports → Ledger reconciliation: no differences.
- Unbilled deliveries and "to invoice" queue are worked down each day.
- Receipts voided or credit notes reversed that day are reviewed by the credit controller.
- Sales → Rejected goods is empty or each row has a decision (release to stock or scrap).
- No sales event stays "update failed" on an order's Activity list for more than an hour (the retry job runs every 5
  minutes; after 8 tries it waits for the nightly reconciliation and support).
