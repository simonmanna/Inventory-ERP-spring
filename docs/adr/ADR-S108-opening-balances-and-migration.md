# ADR-S108 — Opening balances and the move from the old books

- Status: **accepted as a design** (owner, 2026-12-23, plan version 4; order of the steps changed on 2026-12-24, version 5).
  **Built so far: step 1**, the ledger rule and the backend for old customer debts and advances, **step 2a**, the reports
  (section 11), **step 2b**, no reminders and credit blocks (section 12), **step 3**, the screens for customers (section
  13), and **step 6a**, suppliers, bank, cash, taxes and other accounts (section 14). Each step below is its own pull
  request, and the step that builds a rule updates this file. The feature is off until the installation switches it on
  (section 9)
- Builds on: [ADR-S005](ADR-S005-accounting-completion.md) (the Opening Balances page, `OpeningBalanceService`),
  [ADR-S080](ADR-S080-foreign-currency-deposits.md) (customer deposits), [ADR-S090](ADR-S090-opening-stock-import.md)
  (opening stock import), [ADR-S103](ADR-S103-fixed-asset-ledger.md) (asset import),
  [ADR-S105](ADR-S105-company-time-zone.md) (the days of a company)
- Changes, only for a company that has set a cut-off date: the other side of opening entries (ADR-S005, S090 and S103 say
  Retained Earnings), and `POST /opening-balances`, which is then refused
- Migrations ([registry](migration-registry.md)): step 1 uses **V877–V879**, step 2a **V879_1** (views only), step 6a
  **V879_2**; V890–V899 are reserved for the later steps
- Extension: no NestJS counterpart. New routes only. A company without a cut-off date gets today's behaviour, byte for
  byte in its ledger (section 10)

## Context

A business that moves to this system already has customers who owe it money or have paid in advance. Later the same applies
to suppliers, bank, cash, stock, fixed assets and other accounts. Since ADR-S005 there is a page for accountants that
posts such balances through the central `PostingService`. It has no approval, no check for the same balance entered twice,
no advances and no preview, its other side goes to Retained Earnings, and nothing compares the result with the old books.

## Decision

### 1. One cut-off date per company

The cut-off date is the first day the company works in this system. The boundary is 00:00 on that day in the company's
time zone. Everything before it belongs to the old books, everything from then on to this ledger.

- It is refused while ordinary entries exist before the boundary, whether the system wrote them, somebody wrote them by
  hand, or they are still drafts; `GET /opening-balances/migration` lists them. A pair of an entry and its reversal before
  the boundary cancels out and is allowed. If the reversal is reversed before the boundary too, the entry counts again;
  what happens to it from the boundary on changes nothing before.
- Before the first balance is posted, the system looks once more that nothing ordinary lies before the boundary. Something
  may have come in after the date was set, and somebody may have locked the books by hand since.
- The first posted balance then locks the books through the day before, with the existing books lock. The lock only moves
  forward here, and as long as a balance stands nobody can move it back behind that day. So nothing can come in later. What
  got there by other means, such as a change in the database, is reported by check I30 and does not hold up the balances
  that follow.
- An entry whose transaction is still running escapes that look, and it has read the books lock already. So in a company
  with a cut-off date every other entry dated before it is held against the books lock once more when its transaction ends
  (constraint trigger `journal_entry_opening_lock`, V878). Either the first balance finds the entry, or the entry finds the
  books locked. The work of the day goes on while the first balance is being posted.
- It can change only while no opening entry stands; `fixedBecause` and `fixedBy` say why it cannot. An entry that was
  saved for another date has to be saved again. Opening stock cannot be reversed (neither a submitted count nor an
  import), so once it is posted the date is final.
- It can lie in the future: entries are prepared before, and posted from that day on.
- The company's time zone cannot change in a way that moves the boundary or a posted entry to another day. The database
  has to know the zone for certain, so a company with a cut-off date uses UTC or a name with region and city
  (`Africa/Kampala`), not a short name such as `Egypt`. Without one no cut-off date can be set.

### 2. The two dates

Every journal entry has a posting date. An opening entry has a balance date as well.

| | Posting date (`postingDate`) | Balance date (`balanceDate`) |
|---|---|---|
| Meaning | Day of the entry in this ledger: the cut-off date, or now when that day is closed | The position the entry describes: 00:00 on the cut-off date |
| On other entries | as always | empty |
| Decides | Period, locks, ledger balance, balance sheet, tie-out of customers and suppliers | Opening or movement in every report, comparison with the old books |

1. Only `PostingService` writes the balance date, through `postOpening`, and only on opening entries. The database guard on
   posted entries protects both dates. A reversal takes over the balance date of what it reverses.
2. Opening + movement = closing, and closing is always the ledger balance by posting date.
3. An opening entry is never a movement: no receipt, no sale, no VAT of the month, no owner's contribution.
4. The opening figure of a period is the closing figure of the period before, plus old balances posted in this period.
   Reports show that second part on its own.
5. Opening entries use balance sheet accounts only. The result of the old year goes into equity.
6. A closed period never changes.

Reports decide by the balance date, never by the type of the journal. Rules 1, 5 and 6 are enforced since step 1 (code,
database, nightly check I30), rules 2 to 4 since step 2a (section 11).

### 3. Opening Balance Equity

While a migration is open, the other side of every opening entry is account 3900 Opening Balance Equity (mapping
`opening_balance_equity`), in a journal of type `opening`. The account is temporary: finishing the migration empties it
into the equity accounts of the old books (step 5a).

- `OpeningEntries.target` answers "which account and which journal" for the four services that open balances: customer and
  supplier balances, opening counts, the opening stock import and the asset import. Without a migration it answers the
  `retained_earnings` mapping, as before. The mapping itself is not touched, so month-end close and asset revaluation, which
  read it too, cannot be affected.
- `PostingService` refuses the account in every entry that is not an opening entry or the reversal of one, whoever posts.
  Closing it to manual journals would not have been enough: other modules let the user choose an account.
- The account is created when the cut-off date is set. A company that uses number 3900 for something else maps another
  equity account first; Retained Earnings is refused there, because the two would become one figure.

### 4. Entries

An entry (`OpeningBalanceBatch`, number `OB-2026-00007`) holds up to 100 lines. Each line is one old invoice, one old total
or one advance.

- **Nothing is posted before the approval.** The approval posts the whole entry in one transaction, or nothing. All its
  journal entries carry the same posting time. An account that cannot take a line (closed, or outside the balance sheet) is
  named when the entry is saved, not when somebody approves it.
- **A debt** becomes an open item in the receivables with the number of its line (`OB-2026-00007-1`), never an `INV-`
  number: Dr receivable / Cr 3900. The old number is its reference, the old due date its due date. Its document date is the
  posting date, because the tie-out reads that date; the old date is kept on the line.
- **An advance** becomes a customer deposit: Dr 3900 / Cr customer deposits. It then pays invoices like any deposit.
- An old invoice is no new sale. Neither `invoice.created` nor `invoice.posted` is published, because their listeners would
  act on it (for example, write a bill in a sister company). One `opening_balance.posted` is published per entry. The
  workflow engine leaves its usual trace per document (`invoice.post_opening`); nothing listens to it.
- A credit note on an old invoice belongs to its own day and goes to revenue, never to 3900.
- An exchange rate is settled when the entry is saved, under the rules for the context `opening_balance` (ADR-S082). It is
  not judged again at the approval, so a rule that changes in between does not stop an entry that was right.

**The same balance twice.** An old invoice number is accepted once per customer while its line stands, however it is typed:
capitals, spaces, unseen marks from a spreadsheet and the kind of dash do not matter, other characters do ("1/23" is not
"12/3"). An old total next to another old balance of the customer needs `addToExisting`. Balances that were posted through
`POST /opening-balances` before the cut-off date was set count too, and so do those of a customer record that was merged
into this one. A unique index settles two people who enter the same invoice at the same moment.

**Correcting.** A posted line is never edited. The entry, or some of its lines, are reversed with a reason and entered
again. That is refused while something is settled against a line: a payment, a credit note, a used advance. Cancelling one
old invoice as an invoice (`POST /invoices/{id}/cancel`) reverses its line too and gives its number free. Both ways lock the
entry before the invoice, so two people who use both at the same moment come one after the other.

### 5. Who may do what

| Permission | Allows | By default |
|---|---|---|
| `opening_balance:create` | Enter, correct and cancel an old balance that is not posted: of customers; of suppliers with `expense:read` as well, of the company's own accounts with `account:read` as well (section 14) | Bookkeeper, Sales Manager, Accountant, Finance Manager |
| `opening_balance:approve` | Approve and post, send back, reverse (with `journal_entry:reverse`), decide the VAT status of an advance. Only while the migration is open | Accountant, Finance Manager |
| `opening_balance:close` | The cut-off date; finishing (step 5a) | Finance Manager |
| `opening_balance:approve_adjustment` | Late adjustments and differences, only after finishing (step 5b) | Finance Manager |
| `opening_balance:reopen` | Reopen a finished migration (step 5b) | Administrators only |
| `opening_balance:post`, `:read` (exist) | As before | Nobody new |

- No permission includes another. Administrators hold all.
- One person may enter and approve (owner decision). A company can switch on the two-person rule `opening_balance`: then
  nobody who entered or corrected an entry can approve it. It is off at first.
- A company can set up an approval workflow for the type `opening_balance`. The decisions are then taken on the entry or in
  the approvals inbox, and the last approver posts it. A corrected entry needs a new decision.
- A decision on the entry comes after the checks that can refuse the posting: an earlier entry, a closed day, an account or
  a line that is no longer right. It is announced to whoever asked together with the posting. If anything else stops that,
  nobody hears of an approval that posted nothing. In the inbox the decision comes first: an entry that cannot be posted
  then keeps waiting with its approval, and whoever may approve posts it later.
- Where a company has reversals approved (workflow type `invoice_cancel`), a request is for what was asked for. Named lines
  are a request of their own, and what was approved for one line does not cover the next. Without naming lines it is for the
  entry, and covers what is left of it.
- Posting does not need `invoice:post`: a Finance Manager does not hold it. The documents move through transitions of their
  own (`post_opening`, `cancel_opening`), which exist only for opening documents.
- `opening_balance:approve` is a new permission instead of `opening_balance:post`, because `post` opens the direct route in
  every company, including those that never start a migration.

### 6. VAT on old advances

Whoever enters an advance says where its VAT stands.

| Status | Meaning |
|---|---|
| `not_declared` | Used like a payment; the final invoice carries the full VAT |
| `not_applicable` | The same, without VAT |
| `unknown` | Cannot be used or refunded until somebody with `opening_balance:approve` decides |
| `declared` | VAT was declared before the cut-off date. Refused while `OPENING_BALANCE_DECLARED_VAT_ENABLED` is off |

`declared` needs the written approval of a tax accountant first. It takes the tax, the VAT amount, the number of the old
tax invoice and the month. Only the net amount is posted (1,000,000 with 18 % VAT: 847,458), because the VAT is no debt to
the customer any more. Such an advance is never used like a payment; step 2c deducts it on the final invoice together with
its VAT. It is refused in a foreign currency until the tax accountant has also chosen how the VAT is converted.

### 7. Routes of step 1

All writes need an `Idempotency-Key`.

| Route | Permission |
|---|---|
| `GET /opening-balances/migration?candidate=` | any of `read`, `create`, `approve`, `close` |
| `PUT /opening-balances/migration` | `close` |
| `POST /opening-balances/preview` (writes nothing) | `create` or `approve` |
| `GET /opening-balances/entries`, `GET …/{id}` | any of `read`, `create`, `approve`, `close` |
| `POST /opening-balances/entries`, `PUT …/{id}`, `POST …/{id}/cancel` | `create` |
| `POST …/{id}/approve`, `POST …/{id}/return`, `POST …/{id}/lines/{lineId}/vat` | `approve` |
| `POST …/{id}/reverse` (whole entry or `lineIds`) | `approve` and `journal_entry:reverse` |

A refused entry answers 400 with the first mistake as its message and all of them in `problems` (line, field, message).

### 8. The other opening entries during a migration

- **Opening count and opening stock import:** other side 3900, journal `OPENING`, with the balance date. Their posting date
  stays the day they are posted, because the goods come in on that day.
- **Asset import:** the same. Its opening date cannot lie before the cut-off date, and depreciation has to be taken over up
  to a month that ended before it.
- **After finishing,** all of them are refused until step 5b gives them a controlled way.
- `POST /opening-balances` is refused from the day a cut-off date is set, so that nobody passes the approval by.

### 9. Three switches

All are `false` by default and belong to the installation ([OPERATIONS](../OPERATIONS.md)).

| Variable | Meaning |
|---|---|
| `OPENING_BALANCE_MIGRATION_ENABLED` | A company can set a cut-off date and enter old balances |
| `OPENING_BALANCE_DECLARED_VAT_ENABLED` | Advances with declared VAT; only after the written approval |
| `OPENING_BALANCE_EFRIS_TESTED` | The sandbox test of the tax authority's e-invoicing has passed. Before it, a company that sends its invoices to EFRIS cannot set a cut-off date |

Switched off again, nothing new is entered. What was posted stays, can be read and can be reversed.

### 10. Proof that nothing else changes

`OpeningRegressionCases` drives the four services and normal accounting in new companies, and compares everything they then
have in their ledger, line by line, with a recording: accounts, amounts, journals, dates, texts, keys, mappings and the
refusals. The recordings were made on the code before this ADR and are not edited. The cases run in three situations:

| Class | Situation |
|---|---|
| `OpeningRegressionIT` | As delivered, all switches off |
| `OpeningRegressionSwitchedOnIT` | Switched on, the company has no cut-off date |
| `OpeningRegressionNeighbourIT` | Switched on, another company is in its migration |

### 11. Old balances in reports (step 2a)

Two questions decide every figure. Each has one answer in the code, which all reports share.

| Question | Test | Where |
|---|---|---|
| Is this document a balance from other books, and no invoice or bill of this company? | `"sourceType" IS DISTINCT FROM 'opening_balance'` | `shared.persistence.OpeningDocument` |
| Did this entry of the ledger describe a position, and no event of the period? | `"balanceDate" IS NOT NULL` | `LedgerQueries` (`MOVEMENTS`, `OLD_BALANCES`, `oldBalances`) |

1. **Sales, tax and purchase figures leave old documents out,** whichever way they were entered, also through
   `POST /opening-balances`. A credit note on an old invoice stays: it is an event of its own day. An old customer is not a
   new customer.
2. **Figures about open amounts keep them:** ageing, overdue, credit limit, statements, payment schedule, cash forecast.
   A rate takes them out of both sides: money that pays off an old balance is collected, but no part of "Collected %",
   because the old balance is not among the invoices either.
3. **Ledger reports over a period** put old balances posted in it into the opening figure and say how much that is ("of
   which old balances entered in this period"). They are never lines of the period. Without a first day they are opening
   as well. A report without a column for the opening figure (analytic, branch and group trial balance) lists them apart in
   `oldBalances`. A report up to a day, the journal lists and the audit lists show everything, as before.
4. **Balances posted through `POST /opening-balances` have no balance date.** They leave the sales figures, but stay
   movements of their day in the ledger reports, as they were.
5. **Bank reconciliation, VAT settlement and withholding tax** ask for events of the period, so they leave out what was
   there at the cut-off date: the bank shows it as its own opening balance, and tax owed for earlier months belongs to the
   return of those months.
6. **The number and date of the old invoice** are shown wherever the document is: statement, ageing, invoice list, invoice
   PDF ("Opening balance"), customer portal. Days count from the due date given, or by document date from the old invoice,
   never from the day it was posted. Without a due date an old balance is not overdue and due on no day: no list of
   payments due has it, and a forecast shows it apart from its weeks.
7. **Answers grow only where there is something to say.** New fields (`oldBalances`, `oldNumber`, `oldDate`), columns and
   rows appear only when the company has old balances there. Every other answer is what it was.
8. **Views** (V879_1): `reporting.sales_lines`, `reporting.sales_register` and `bi.sales_lines` leave old invoices out;
   `bi.sales_invoices` and `bi.vendor_bills` mark them with `isOpeningBalance`, because they also carry what is owed;
   `reporting.journal_lines` and `bi.journal_lines` have `balanceDate`.

The example of the plan, as `OldBalancesAreOpeningIT` checks it in every ledger report: 10,000,000 in the bank at the
cut-off, 2,000,000 received in December, another old balance of 3,000,000 entered in January when December is closed,
1,000,000 received in January.

| Bank | Opening | of which old | Movement | Closing = ledger |
|---|---|---|---|---|
| December | 10,000,000 | 10,000,000 | 2,000,000 | 12,000,000 |
| January | 15,000,000 | 3,000,000 | 1,000,000 | 16,000,000 |

Proof that nothing else changes: `OldBalancesInReportsIT` lets three companies do the same business, one without old
balances, one that used the older page and one with a cut-off date. It asks every report and every page of figures, and
names for each the only fields that may differ.

### 12. Old debts wait until the move is finished (step 2b)

An old debt is owed and can be overdue from the first day. But until the balances have been compared with the old books,
nobody is reminded of it, charged a fee for it or refused credit over it. `OpeningDocument.waits` says which debts these
are: the entry (`OpeningBalanceBatch`) belongs to the current round of a migration that is open. There is no column to keep
up to date, so finishing sets every old debt free at the same moment. When a finished migration is opened again, a new round
starts: debts of the earlier round stay in collection, and those added now wait.

| Where | An old debt that waits |
|---|---|
| Reminder run with its fee and credit hold; worklist | Is left out. An ordinary invoice of the same customer is chased as always, by its own days. By e-mail the reminder comes without the statement, which would ask for the old debt as well |
| Follow-up card | Is in the amounts due and overdue and marked in the lines; status and suggested level look only at the rest. A promise to pay is for the rest, or for the old debt when that is all they owe |
| Monthly statements, and statements to every customer | The customer is skipped and counted in `oldDebts`. A customer somebody chooses gets theirs |
| Credit checks: orders, deliveries, invoices, the till, group limits, the credit period, the daily hold | Does not count |
| Figures of credit: exposure, credit control, quotation, till | Is shown beside the exposure as `oldDebts`, and is in no other figure |
| Use of the credit limit in reports (Credit Utilisation, Outstanding Customer Balances) | Is in what they owe, and not in what they use of the limit |
| Advice "30+ days overdue with open orders", and the advice of the sales presentation to make collection calls | Does not count, because they recommend a credit hold and calls |
| Customer page of the CRM, ageing, customer portal, lists of open invoices, all other reports | As in section 11: owed, and overdue at once |

- **Beside the exposure, not in it.** Every place that asks for room (headroom, till, alerts, the limit of a group, what a
  till takes along offline) reads the exposure. If waiting debts were inside it, each of them would need an exception, and a
  forgotten one would stop a sale.
- `oldDebts` appears in an answer only when there are any, so no other company sees a difference.
- Receipts not yet allocated, open credit notes and advances count as always, old advances too: that is money the company
  holds. As the old debt does not count against it yet, they can give such a customer more room than they had.
- A balance entered on the older page (`POST /opening-balances`) never waits, also when the company sets a cut-off date
  later: it was not entered for the move, and it is in collection already.
- The start date for reminder and fee days after finishing comes with step 5a.

### 13. Screens for customers (step 3)

Nobody has to know debit and credit to enter an old balance. The screens ask who owes whom, and show the journal only to
those who open the preview.

| Screen | Content |
|---|---|
| Opening Balances (menu; `create`, `approve` or `close`) | The cut-off date: while one is chosen, what still lies before it, and later why it can no longer change; the company at a glance; the entries with their state; a dialog to enter one |
| One entry | Its lines, who entered, approved and reversed it, the journal; correct, cancel, approve, send back, reverse as a whole or line by line, decide the VAT status of an advance |
| New customer (`create`) | A section "Opening balance": owes us, paid in advance, or nothing; one amount or a table of old invoices; preview |
| Customer page (`invoice:read`) | What the old balance was, what was paid, what is left, each old invoice, and the history in plain words. The tab appears only in a company with a cut-off date |
| Approvals inbox | Such a request opens its entry |

Routes added. They only read; there is no new table and no new permission.

| Route | Permission |
|---|---|
| `GET /opening-balances/summary` | any of `read`, `create`, `approve`, `close` |
| `GET /opening-balances/customers/{partnerId}` | `invoice:read` |

- **Preview for a customer who is not saved yet.** `POST /opening-balances/preview` takes an optional `newPartner` (name,
  receivable account); lines without a customer are theirs. So a mistake in the balance is found before the customer is
  created. If saving the balance fails after that, the page offers "Try again" and "Continue without it". It never creates
  the customer twice. If the customer's own settings were refused, among them their receivable account, the balance is not
  posted before the user has seen the new preview.
- **What somebody confirms is what they saw.** Correcting, approving and reversing work on the entry as it was when the
  dialog was opened. If somebody else changed it meanwhile, the server refuses (409) instead of overwriting it.
- **Who did what.** `GET /opening-balances/entries/{id}` also returns `history`: entered, corrected, sent back, approved,
  VAT decided, cancelled, reversed; by whom, when, why, and which lines. It is read from the audit trail, which nobody can
  change and which knows what the entry no longer shows, because a correction replaces its lines.
- **A saved exchange rate is not judged again** when its entry is shown or corrected, just as at the approval. Another
  rate, or a new cut-off date, is checked as usual.
- **The history is read from what is recorded anyway:** the payments, credit notes and uses of an advance. It covers the old
  balances only. The customer statement would have shown everything, but its route needs `report:ar`, which the people who
  enter old balances (Bookkeeper, Sales Manager) do not hold.
- Amounts of the page are in the company's currency at the rate of the old balance. A step is worth the difference between
  what was open before and after it, so the steps add up to what is left to the cent, in a foreign currency too. A debit
  note to the customer is `added`. A line keeps its own currency.
- An old debt that was paid from an advance says so ("Paid from an advance"): no money came in.
- Balances of a record that was merged into the customer belong to them, and so do those entered on the older page before the
  cut-off date was set.
- **An advance with declared VAT** cannot be chosen yet (section 6). The form points to "I don't know", which keeps it
  unused until somebody decides.
- "Post it right away" is offered to people with `approve`, unless the two-person rule applies or the cut-off date is still to
  come. Where a company has an approval workflow, the entry waits for it.
- "Opening Balances" is offered as a document type for approval rules only where the feature is on, or where there is such a
  rule already.
- **The older page** stays as it is for a company without a cut-off date. With one, only the list of what was entered on it
  is left. Its list (`GET /opening-balances`) leaves the entries of the new way out.
- **Switched off, no menu item, section or tile appears.** The only traces are two small requests: one when a customer
  page is opened (users with `invoice:read`), and at most one every five minutes to ask whether the feature is on (users with
  a permission for opening balances).

### 14. Suppliers, bank, cash, taxes and other accounts (step 6a)

| What the user says | Area | Debit | Credit | Becomes |
|---|---|---|---|---|
| We owed this supplier | `supplier_debt` | 3900 | Accounts Payable | An open bill `OB-…-1`, due on its old due date, paid like any other |
| We had paid this supplier in advance | `supplier_advance` | Accounts Payable | 3900 | An open payment without money, used on later bills |
| Money in the bank, in cash | `bank`, `cash` | The account | 3900 | One journal entry |
| Tax still owed, or to be refunded | `tax` | 3900, or the account | The account, or 3900 | One journal entry; never part of a VAT settlement |
| Any other asset or debt, such as a loan | `account` | The account, or 3900 | 3900, or the account | One journal entry |

`side` says on an account line whether the company has it (`debit`) or owes it (`credit`). A bank account can stand on both
sides, cash cannot be less than nothing.

- **An old bill has its own way into the ledger** (`post_opening`, `cancel_opening`, as old invoices have). So it does not
  wait for a bill approval, needs no goods receipt, may be due before the cut-off date, and tells no sister company. Its
  duplicate rule is supplier and old bill number. The rules that compare supplier, date and amount leave these bills out,
  because they all carry the same date. The rule on the bill number does not: a new bill with the number of an old one is
  refused.
- **An old advance is no payment of the month.** It has `paymentMethod = 'opening_balance'`, and every report of money paid
  leaves it out (`OpeningDocument.paid`), also `bi.payments` (V879_2). Lists of open advances show it.
- **Voided on its own page,** a bill or an advance takes its line along, as an invoice does. An advance that was used can only
  be taken back there, because voiding the payment opens the bill again; the entry's own reversal says so. After the move
  is finished both are refused. Where two people are asked for (`document_reversal`), whoever entered, corrected or approved
  the entry cannot take it back on that page either. That holds for old invoices too.
- **The account decides the area,** and one that a register keeps takes no old total: receivables and payables (entered for
  each customer or supplier), stock, stock on its way, fixed assets, gift cards, store credit, deposits, goods received and
  not billed, income that is not earned yet, contracts and work in progress of projects, payroll, production orders. A total
  written straight on such an account could never be found in its register. Equity is refused too: the owner's capital is
  what remains (step 5a). So is an account that asks for a cost center or another dimension with every entry, because an old
  balance has none.
- **The cash of a till** can be entered at any time, but it is posted and reversed only while no shift is open there: an open
  shift compares what it counts with the ledger of its drawer, and could not be closed any more. The register stays locked
  until the entry is through, so no shift opens in between (`TreasuryGuards.openShiftOn`). When a shift was opened since the
  cut-off date, its opening count has brought that money in already, usually from cash clearing. The preview says from where,
  so that it is not entered twice.
- **Money keeps its currency.** An account of money takes only the currency it is kept in. A dollar account is entered in
  dollars with a rate, and its journal keeps both amounts.
- **Posting day.** An entry is posted on the cut-off date, or today when that day is closed. A settled VAT period or a
  reconciled bank closes a day for their own accounts only. The preview says which day it will be.
- **Reversals** ask for the approval that a new document of the same kind would need: `invoice_cancel`, `vendor_bill_cancel`,
  `payment_void`. An account line has no document: the two-person rule for journal reversals applies to it, and its journal
  cannot be reversed without its line, neither as a journal nor through `POST /opening-balances/{id}/reverse` of the older
  page. The nightly check I30 reports a line that says something else than its journal.
- **Who sees what.** `create` is also held by people who look after customers only (Sales Manager). With this step the
  same pages would have shown them the company's bank, loans, taxes and supplier debts. So whoever may only enter old
  balances sees and enters those of suppliers with `expense:read`, and those of accounts with `account:read`: the rights
  that open them elsewhere. Otherwise the entries are not in the list and answer 403, and the overview has no figures of
  them. `approve`, `close` and `read` see everything (`OpeningArea.openTo`; on the pages `openKinds`). Somebody a workflow
  asks to decide on an entry can read that one, whatever it holds. Once posted, an old bill is a bill and an old supplier
  advance is a payment: `expense:read` and `payment:read` show them like any other. The ordinary journal entries before a
  cut-off date are listed for `close` and `journal_entry:read`; others learn how many there are.
- **An advance used at another rate.** `POST /payments/{id}/allocations` put the exchange difference of a supplier advance on
  the wrong side of the payable, so the entry did not balance and every such use was refused (ADR-S082 F, only the customer's
  side had been tested). A gain now always debits the receivable or payable, a loss credits it. It concerns ordinary supplier
  advances in a foreign currency too.
- **Not covered:** old gift cards, store credit, refundable and rental deposits. They have no import yet.

Routes added; the others take the new areas.

| Route | Permission |
|---|---|
| `GET /opening-balances/accounts` (accounts that take an old balance, with area, side and currency) | `account:read`, or `read`, `approve`, `close` |
| `GET /opening-balances/suppliers/{partnerId}` | `expense:read` |

The screens are those of section 13. The section is on the supplier form too, the tab on the supplier page, and the dialog
asks whether the balance is a customer's, a supplier's, or money and other accounts.

## Steps

| Step | Content | Status |
|---|---|---|
| 1 | Ledger rule, cut-off date, entries for customer debts and advances | Built |
| 2a | Old balances are no sales, and the two dates in every report | Built |
| 2b | No reminders, fees or credit blocks for old debts until finishing | Built |
| 3 | Customer screens, financial history and the screen for the cut-off date | Built |
| 6a | The same for suppliers, bank and cash, old tax debts and other accounts | Built |
| | **First use:** a company can enter all its old balances | |
| 4 | Import from Excel and CSV | Planned |
| 5a | Comparison with the old books, differences (3910), activation report, closing journal, finishing | Planned |
| 5b | Balances found late, reopening, checks at month-end and year-end | Planned |
| 6b | Stock and fixed assets in the same overview | Planned |
| 2c | Deduction and refund of advances with declared VAT | Waits for a tax accountant |

Each step may be merged on its own, because it does nothing while the switch is off; step 2a also corrects the figures of
companies that used the older page. **The switch stays off until step 6a is live:** from the day a company sets its cut-off
date the older page accepts nothing more, so before that step it could not enter its supplier debts and bank balances.
Steps 5a and 5b are merged and deployed together.

## Consequences

- Sales, tax and purchase figures of a company that used `POST /opening-balances` drop by those balances, for the month
  they were dated in. They were never sales.
- An installation that goes back to an older version keeps the posted balances. Only a reversal undoes them.
- A company cannot take back its cut-off date altogether; it can change it while nothing stands.
- A company without a cut-off date can still enter an old tax debt on the older page. That entry has no balance date, so it
  counts as VAT of the month it is dated in. The new way does not have this fault.

## Rejected

- **Using the mapping `retained_earnings` for 3900 during a migration.** Month-end close and asset revaluation read the same
  mapping; they would have posted to 3900.
- **Finding opening entries by the type of their journal.** A company can create journals of the type `opening` and post
  ordinary entries in them.
- **Posting on the old invoice dates.** The books before the cut-off date belong to the old system and are locked.
- **A second engine for old balances.** Everything goes through `PostingService`, the document workflow and the customer
  deposits that exist.
