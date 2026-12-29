# ADR-S112 — Books in one currency, shelf prices in another

- Status: **design, nothing of it is built** (owner, 2026-12-29: the plan was approved). Each step below is its own pull request,
  and the step that builds a rule updates this file.
- Builds on: [ADR-S076](ADR-S076-foreign-currency-treasury.md) (accounts held in a currency, carrying value),
  [ADR-S082](ADR-S082-fx2-functional-currency-rate-policies.md) (books currency, rate policies),
  [ADR-S106](ADR-S106-pos-multi-currency-tender.md) (tills that take several currencies, a sale keeps its price)
- Changes, once built and only for a company that uses it: ADR-S106, section 2, "Prices stay in the company's currency"
- Migrations: the next free numbers when a step is written ([registry](migration-registry.md))
- Extension: no NestJS counterpart. A company that does not set a selling currency gets today's answers, field by field

## Context

Some businesses buy in a stable currency and sell in a local one that loses value. They want purchases, stock and profit in the first (USD)
and shelf prices, bills and most cash in the second (SSP in the examples). The office side can do this today: orders and invoices in another
currency, accounts held in a currency, realised and unrealised exchange differences. The tills cannot: a till bill is always in the currency
of the books.

This is not for one country or one shop. It is **one company, one books currency, several transaction currencies, several price lists.**

## Owner decisions (2026-12-29)

| Point | Decision |
|---|---|
| Who | New companies can have books in one currency and sell in another. A company that has posted entries is never switched |
| Shelf price when the rate moves | It stays until a manager changes it. The system suggests a new one (ADR-S106, section 27) |
| History | The original amount, currency and rate of every transaction are kept |
| Stock cost | The historical cost in the books currency. It is never worked out again at a later rate |

## Decision

### 1. The rule

> The bill is what the customer sees and pays, in the selling currency. The books are its value in the books currency at the rate of
> that moment. Both are stored, and neither is ever worked out again.

| Currency | Example | Where it lives |
|---|---|---|
| Books | USD | `Organization.currencyCode`; fixed after the first posting (ADR-S082) |
| Selling | SSP | New setting `sellingCurrency`. Empty: the books currency. Fixed after the first till bill |
| Payment | SSP, USD, … | The till currencies (ADR-S106) |
| Purchase | USD, SSP, … | The order or supplier bill |

### 2. The till bill is a document in the selling currency

It carries its currency and its rate, as sales invoices already do, and the posting translates it. Lines, discounts, tax, cash rounding, total and
what is still owed are in the selling currency and use its decimals.

**Not chosen: a bill in the books currency with the shelf price beside it.** At 7,600 one cent is 76 SSP. Three items at 1,500 would come to
4,450 or 4,550 in notes instead of 4,500, and the drawer, the receipt and the bill would differ by such amounts all day.

### 3. Prices and costs

- Prices of products, variants, units and menu items are in the selling currency, costs in the books currency. Every screen that shows one says which.
- A price list that states another currency is converted at the till rate and rounded to the cash step. It is never read as if it were in the selling currency.
- Whatever compares a price with a cost converts first: the below-cost check, margin floors, cost-plus rules, price suggestions, margin reports.
- Sales orders and quotations take the product price as one in the selling currency and convert it to the currency of the document.

### 4. The rate

- It is typed and shown the way people say it, "1 USD = 7,600", also where the books need the inverse. The typed number is stored.
- The inverse is kept with at least 12 decimals (1 / 7,600 = 0.000131578947). Stored rates keep their values.
- A bill takes the till rate in force when it is made; an offline one the rate the till had (ADR-S106, sections 22 to 24). A bill has one rate.

### 5. Payment

- What is settled is counted in the currency of the bill. Its value in the books is stored next to it: `Payment.amount` stays in the books currency, the
  amount in the bill's currency stands on the allocation.
- A bill can be paid in the selling currency, in the books currency, in another till currency, or in several at once.
- Cash rounding and the steps of change follow the selling currency.
- Money received in a currency is held in that currency with its book value. When it leaves, the difference is a realised gain or loss; at the end of the month what is
  left is revalued (ADR-S076, S081).

### 6. Returns and credit

- A return reverses the sale at the rate of the **sale**. The cash that goes out leaves at its book value.
- A bill on credit is owed in the selling currency. A payment at another rate books the difference as realised. Limits, ageing and statements name the currency.

### 7. Shifts and reports

- The drawer of the selling currency is the main drawer: opening float, count, over and short, limits and banking are in it. Limits are entered in it.
- Till reports show sales in the selling currency and, in columns of their own, sales, cost and profit in the books currency. The two are never added.
- The ledger, stock value and financial statements are in the books currency.

### 8. What the first release refuses, with a message that says so

Store credit, gift cards, loyalty points, tips, customer tabs, returns without a receipt, split bills, and Android tills. Each follows in a step of its own.
The setting itself is refused until step UB-7 has passed.

## Numeric proofs

Books in USD. The sale of examples A to D is 50,000 SSP at 5,000; the goods cost 7 USD.

| | Case | Selling currency | Books |
|---|---|---|---|
| A | Paid with 50,000 SSP | 50,000 settled | Dr cash SSP 10, Cr sales 10; Dr cost 7, Cr stock 7; gross profit 3 |
| B | Paid with 5 USD and 25,000 SSP | 25,000 + 25,000 settled | Dr cash USD 5, Dr cash SSP 5, Cr sales 10 |
| C | Returned when the rate is 5,500; the drawer is carried at 5,000 | 50,000 paid out | Dr sales 10, Cr cash SSP 10; Dr stock 7, Cr cost 7; no exchange difference |
| D | On credit, paid with 50,000 SSP when the rate is 5,500 | 50,000 owed, 50,000 paid | Dr cash SSP 9.09, Dr exchange loss 0.91, Cr receivable 10 |
| E | Goods for 700 USD paid with 3,500,000 SSP (at 5,000) that is carried at 4,800 | 3,500,000 paid out | Dr payable 700, Dr exchange loss 29.17, Cr cash SSP 729.17; the stock stays 700 |

**F. A fixed shelf price while the rate moves.** Price 10,300 SSP, cost 0.945639 USD:

| Rate | Bill | Sales in the books | Cost | Gross profit | Margin |
|---:|---:|---:|---:|---:|---:|
| 7,600 | 10,300 | 1.355263 | 0.945639 | 0.409624 | 30.2 % |
| 8,400 | 10,300 | 1.226190 | 0.945639 | 0.280551 | 22.9 % |

To keep the margin the price would be 11,384, in steps of 100: 11,400. The system suggests that; it does not apply it.

## Steps

| Step | Content |
|---|---|
| UB-1 | This ADR, text only |
| UB-2 | The setting, the rate as people say it, currency next to every price and cost, conversion where they are compared, price lists |
| UB-3 | Bill, payment, change, rounding and receipt in the selling currency, online and offline |
| UB-4 | Shifts, X and Z reports |
| UB-5 | Returns, credit, statements, write-off, revaluation of open bills |
| UB-6 | Reports and financial statements |
| UB-7 | A practice company runs one full month and passes the gate below; then the setting is released |
| UB-8 | What the first release refuses (section 8), one by one |
| UB-9 | The Android till |

UB-2 starts after ADR-S106, section 24 (a sale keeps the price it was made at), because UB-3 builds on it.

## Gate before the first real company

A point is ticked with the name of the test or record that proves it.

| # | Must hold | Proof |
|---|---|---|
| 1 | Till, receipt, bill and drawer show the same total in the selling currency, to its last unit | open |
| 2 | The trial balance balances in the books currency, and every cash account agrees with its count in its own currency | open |
| 3 | The bills at their stored rates equal the sales in the ledger; open bills equal the receivables account; the stock list equals the stock account | open |
| 4 | Examples A to F are tests with these numbers, also for sales sent later by an offline till, and sent twice | open |
| 5 | Payment in two currencies, change in both, a return after the rate moved, credit, a supplier paid in either currency, a cash transfer, month-end revaluation and its reversal | open |
| 6 | Two tills sell while the rate changes: every bill has one rate and nothing is left over | open |
| 7 | A company without a selling currency gets the same answers as before, field by field | open |
| 8 | An accountant has signed the statements of the practice month | open |

## Moving an existing company

The books currency of a company with posted entries is never changed. Such a business starts a new company with counted stock and cash and the open balances
of customers and suppliers at the end of a month (ADR-S108). The old company stays readable. Which currency the books must have follows the business and
the law of the country; an accountant says so, not the program.

## Rollback and recovery

Without the setting nothing changes. Migrations only add. Once a company has sold in its selling currency, a fault is corrected forward, not by
going back to an older program.

## Deviations from Nest (for the owner's approval)

Everything here is an addition. A company without `sellingCurrency` is served as before.
