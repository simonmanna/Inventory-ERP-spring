# ADR-S106 — A till takes payment in several currencies

- Status: **accepted as a design** (owner, 2026-12-21: the plan was approved together with a reviewer's six additions).
  **Built so far: MC-1**, the set-up (till rates, till currencies, drawer accounts, notes and coins, the refund-policy
  setting, the release switch). No sale, shift or receipt reads it yet. Each phase below is its own pull request, and
  the phase that builds a rule updates this file. Until MC-2 and MC-3 the code behaves as ADR-S076 says: the till takes
  the company's currency only
- Builds on: [ADR-S054](ADR-S054-shared-fx-resolution-realised-fx.md) (rate resolution),
  [ADR-S076](ADR-S076-foreign-currency-treasury.md) (accounts held in a currency, carrying value, realised FX),
  [ADR-S082](ADR-S082-fx2-functional-currency-rate-policies.md) (rate types, approval, policies per context)
- Changes, once MC-2 and MC-3 are merged: the row "POS, register shifts: functional only" of ADR-S076 and point P-12 of
  [`docs/accounting/FX-TREASURY-PLAN.md`](../accounting/FX-TREASURY-PLAN.md)
- Migrations: **V870–V879** reserved ([registry](migration-registry.md)); each lands with the phase that uses it
- Extension: no NestJS counterpart. New routes and request fields are additive; a client that sends none of them gets
  today's behaviour

## Context

Shops and restaurants take several currencies at one till, often in one sale: part in the company's currency, part in
US dollars, part in a neighbour's currency, and they give change back in whatever the drawer holds.

The till cannot record this. Every POS payment path is in the company's currency, and two guards refuse foreign money on
purpose:

- `TenderAccount.resolve`: "POS tenders must use the organization currency; convert foreign currency through treasury
  first";
- `PaymentService.record`: "A foreign-currency payment settles documents only: no withholding, store credit, deposit,
  cash session, refund or POS invoice".

A shift holds one float, one expected amount, one count and one difference. Receipts print one "paid" and one "change".
So today a cashier who takes 10 USD either records it as local money at a rate worked out by hand, or keeps it outside
the system. Both leave the drawer and the books apart, and nobody can say how many dollars should be in the drawer.

The accounting side already has what is needed: a rate table with types, approval and policies, cash accounts held in a
currency with a carrying value, journal lines that carry a currency amount and a functional amount, and realised gain
and loss. This ADR puts the till on that engine. It does not add a second one.

## Owner decisions (2026-12-21)

| Point | Decision |
|---|---|
| Drawer | Each accepted currency has its own drawer balance, float, count and over/short |
| Change | The cashier chooses: the company's currency or any accepted currency the drawer holds, also split |
| Rate | A manager sets the till rate. A cashier cannot change it. It is stored on the payment and printed on the receipt |
| Scope | Web tills (restaurant and retail), cash, mobile money and bank. The Android till follows as a second step |
| Review additions | Buy and sell rates; change suggestions; rate history; refund policies; denominations as data; a reconciliation gate before any screen; one phase per pull request |

## Decision

### 1. Three currencies, kept apart

| Concept | Meaning | Where it lives |
|---|---|---|
| Tender currency | What the customer hands over or gets back | `tenderCurrencyId`, `tenderAmount`, `tenderRate`, `tenderRateId` on the payment and on each cash-out line |
| Functional currency | The company's books | `Payment.amount`, allocations, the invoice and every existing total. Unchanged |
| Account currency | What a drawer or a bank account holds | `Account.currencyId` of the account the leg posts to |

In this release the tender currency of a leg must be the currency of its account ("USD cash goes to the USD drawer");
anything else is refused. The three are stored separately all the same, so that a later release can land a tender in an
account of another currency by conversion without a change of schema.

### 2. Prices stay in the company's currency

The bill is an invoice in the functional currency, as today. The till shows the amount due in each accepted currency.
Cash rounding stays a rule of the functional currency: money in another currency counts at its value, and only
functional cash is rounded, coming in and going out (section 15; until 2026-12-23 a cash leg in any currency made the
whole bill due at its cash total).

### 3. Till currencies and drawers

- A company lists the currencies its tills accept (`PosTillCurrency`): active, order, one rate or two, change allowed.
- A register has one drawer account per accepted currency (`CashRegisterCurrencyAccount`). It is a cash account held in
  that currency (`Account.currencyId`, designated as in ADR-S076). The register's existing drawer account stays the
  drawer of the functional currency.
- A mobile-money or bank payment method is in the currency of its account. "Bank USD" is a payment method that points at
  a USD bank account; nothing else marks it.
- Card, gift card, store credit, tips and customer-tab payments stay in the functional currency in this release.

### 4. Two till rates: taking and giving

- For each till currency there is a rate for taking payment (**buy**) and a rate for giving it out as change or refund
  (**sell**). A company that wants one rate for both says so per currency (`rateMode = single`); then the buy rate is
  used for both.
- They are rows of the existing `CurrencyRate` table with two new rate types, `till_buy` and `till_sell`. No existing
  lookup asks for these types, so no other transaction can pick a till rate up by accident, and the general rate route
  keeps refusing them.
- Direction is the engine's: functional units per 1 unit of the foreign currency.
- **The sell rate may not be lower than the buy rate.** Otherwise a customer gains by paying in one currency and taking
  the change in the other.
- Value of a tender = `round(tenderAmount × buy rate, functional decimals)`, half up. Value of a cash-out =
  `round(amount × sell rate, functional decimals)`. The server computes both.
- The till sends the id of the rate row it showed. If that is no longer the rate in force, the server refuses, so the
  cashier sees the new amount before taking the money (the same idea as `expectedTotal`).

### 5. Rate control, history and audit

- A till rate is entered with a reason, which is mandatory. Permission: `currency:update`, as for every other rate.
- New policy context `pos`. Its default is: approved rates only, and a second person approves (`currency:approve`; the
  person who entered a rate cannot decide on it, as `CurrencyService.decideRate` already rules). A shop with one manager
  switches the second person off in the rate policy; then a rate is in force as entered.
- The `pos` policy holds one choice, second person or not, and is read and saved through the till's own route
  (`/pos/till-rates/policy`, `currency:policy` to change it). It is not one of the ten contexts of ADR-S082: those choose
  among the four general rate types, and a till uses its own two.
- The two rates of one entry are decided together: approving or rejecting either one decides both, so the buy and the
  sell rate in force always come from the same entry.
- A pending rate cannot be approved once a rate entered after it is approved; it would take over from the newer one.
  It can be rejected.
- A rate is in force from its stated time or its approval, whichever is later. A rate cannot start in the past.
- **One rate per currency is active: the one entered last** (owner, 2026-12-31: "always use the latest active exchange rate; if
  a new rate is created, deactivate all the others"). Once it has started, every rate entered before it is out of use for good.
  Before, the start time decided: an older entry that was to start later took over from the newer one. The rows stay as
  evidence; the history calls them inactive.
- The window for a new rate asks for no start time any more: a rate is active as soon as it is saved or approved. The time was typed from a
  clock an hour ahead of the company's, so each new rate came an hour late. The route still takes `effectiveAt`. Planned rates get
  a screen of their own with section 23.
- **A till rate is never overwritten.** Every change is a new row. The general rate route replaces a row that has the
  same pair, time and type; the till-rate path does not use it. A database guard, like the evidence guards of V826,
  allows one change only, pending to approved or rejected, and no delete.
- Each row keeps: pair, side, the rate it replaced, the new rate, who entered it, who approved it, when it was entered,
  when it was approved, from when it applies, and the reason. Each change is also written to the audit log.
- Every payment and every cash-out line stores the rate and the id of the rate row. The journal keeps its own snapshot
  (`JournalEntryFxRate`). A later rate never changes an earlier transaction.

### 6. Change

- Only one tender may be more than what is still owed, and it must be cash.
- Change is a list of cash legs from the drawers of this shift. Their values (foreign legs at the sell rate) must add up
  exactly to the change due. A foreign amount that does not divide exactly is completed in the functional currency.
  Where the company rounds its cash, that functional leg is what is left in whole steps (section 15).
- A leg that is larger than the drawer's balance in its currency is refused, naming the currency.
- **Suggestions.** One function, the same on every client, so that the Android till can port it as it is:
  1. all of it in the functional currency (preselected);
  2. for the currency that was over-tendered, then for each other currency that allows change, in till order:
     `n = floor(change ÷ (sell rate × smallest note)) × smallest note`, capped at what the drawer holds;
     when `n > 0`, the option is `n` in that currency and the rest in the functional currency.

  At most three options are shown. The cashier may edit any leg; the server checks the result whatever was suggested.
  In a shift with a blind count the till is not told the balances, so options are not capped and the server's refusal
  names the currency that is short.

### 7. Posting

- Foreign cash in is valued at the buy rate.
- Foreign cash out is relieved at the drawer's carrying rate (ADR-S076). The difference to the value given, which is the
  sell rate or the refund policy's rate, is realised gain or loss (`fx_gain`, `fx_loss`).
- The inflows of an entry are applied before its outflows.
- The POS tender path passes its own rate legs with context `pos` to `PostingService.post`, which stores one snapshot
  per currency pair. The source mapping of `PostingService.fxContext` does not change: the sale itself stays functional.
- Rows are locked in one order: the shift, then the drawer accounts by id. Tills that share a drawer meet on one account.

### 8. Refunds

- A refund is linked to the original payment (`Payment.refundOfId`, already used by the POS refund) and to its journal
  entry. Its value is always the functional amount the invoice received.
- A company setting lists the pay-out policies that are allowed and the default:

  | Policy | Pay-out |
  |---|---|
  | `base_original` (default) | Functional currency at the original value. No exchange difference |
  | `tender_original` | The original tender currency at the rate stored on the original payment |
  | `tender_current` | The original tender currency at today's approved sell rate. Needs a manager's approval at the till |

- A sale paid with several tenders is refunded share by share over its original payments, as today. Each share follows
  its own payment.
- No more goes back in a currency than was received in it on that payment.
- A foreign bank or mobile-money tender goes back to the same account at the original rate. Given back in parts, each part
  is at least the smallest unit of that currency, and the last one takes what is left of the tender (2026-12-24).
- A refund to store credit stays in functional value.
- The shares follow the payments in the order they were taken, so that a till without a connection divides a refund as the
  server does (2026-12-24, section 19).

### 9. Stored amounts

`Payment.amount` and the allocation stay in the functional currency, so every existing reader (reports, refunds,
`amountPaid`, sales by method) stays correct without change. The tender side is stored next to it. For the same reason
the movements of the functional drawer keep their table and meaning, and the movements of a foreign drawer get their own
rows: no existing sum can add two currencies by accident.

### 10. Denominations are data

Notes and coins are rows per currency (`CurrencyDenomination`: face value, note or coin, active), for the functional
currency too. They are listed largest first, so there is no order to maintain, and "note or coin" may be left empty.
Shift counts, quick-cash buttons and change suggestions read them. The lists in the client code stop being the source.

A currency a company never set up answers with a starter list: the list the shift-close count already uses for that
currency in the web client, and the usual 1-2-5 steps for a currency without one. Adding a till currency stores the
starter list as rows, for that currency and for the company's own, and from then on the company edits the rows.

### 11. Shift

- Per accepted currency: opening float, movements, expected amount, counted amount, difference and denomination count.
  The functional currency keeps its present columns.
- A shift cannot close while a currency with a balance is not counted.
- Over or short of a currency posts to `cash_short_over` at the drawer's carrying rate. The approval threshold compares
  the total of all currencies in functional value. A shift that was right in the functional currency and short in another
  one is reviewed and approved like any other (2026-12-24).
- Pay-in, pay-out and banking name their currency. Banking a foreign drawer into an account of the same currency is a
  plain move; into another currency it is an exchange with the received amount stated.
- X and Z reports and the closing statement gain a block per currency. The functional totals stay as they are.

### 12. A sale made offline

The till keeps the rate rows it last received. A sale made offline carries the id of the rate it used, and the server
keeps that rate: the money was really taken at it. When the rate in force at that moment was another one, the sale is
still accepted and is listed for review.

That holds however the sale is sent. A registered device sends an operation of the sync protocol. A web till without
one sends the payment again over the route it was made on, with the time it was made (`X-Offline-Recorded-At`,
2026-12-24): the customer has left with the change, so the rate, a currency that was switched off since and what the
drawers gave are not a reason to refuse it. Its first attempt, with the customer still at the till, is refused when the
rate has changed. The price, the stock and the approvals of such a sale are checked like those of any other request.

The steps cash is rounded in can change in the same way between the sale and the day it is sent. A phone says with each
sale and refund which rule it rounded by, and that rule holds for them (2026-12-24): otherwise the books would hold 39,285
where the drawer holds 39,300, and the shift could not close. It has to be a rule the company has had, so a saved change
keeps the one it replaces; any other is not believed, and the present one applies. A web till does not say its rule; the
change it gave is taken when it is what was due, rounded by one the company has had.

A phone also closes its shift by what it knows. The books can disagree with a count that was right at the phone: the
office changed a price while the sales waited, or added an account to be counted. The cashier has gone home by then, so
the close is booked as it was made, and the difference goes on the manager's list with the reason "Not seen at the till"
(2026-12-24). It was refused before, and the shift stayed open for good.

A reason and an approval given at the phone are about the difference the phone showed. The close therefore says what the
phone expected (`tillExpected`). When the books expect another amount where there is a difference, the shift goes on the
manager's list too: with the cashier's reason, the note "the books expected another amount than the till" and the person
who approved. A close from a device that does not say it is booked as approved. A wallet the phone counted and the office
has removed since does not hold the close up.

### 13. The unchanged path

A sale with tenders and change in the functional currency only runs the present code and posts the present journals,
including the present netting of change on the cash leg. A company with no till currency sees nothing of this feature.

### 14. Release switch

The phases merge one at a time into a branch that is also deployed. An installation setting, off by default, decides
whether till currencies can be set up and foreign tenders taken. It is switched on in tests, and on an installation only
after the reconciliation gate has passed. Switching it off again stops new foreign tenders; drawers that already hold
foreign cash are still counted, banked and reported, and a sale a till made before it knew of the switch is still booked
when it arrives.

### 15. Cash rounding next to another currency (2026-12-23)

A company that rounds its cash (100 for UGX) rounds what is paid and given in **its own notes and coins**, nothing else:

- **Money in another currency counts at its exact value, like mobile money.** 5 USD at 3,750 pay 18,750 of a bill. What
  is paid next to it in functional cash is rounded; what is paid next to it by mobile money, card or bank is not.
- **A rest that no coin can pay is dropped.** 32 USD at 3,750 (120,000) settle a bill of 120,040; the 40 are the
  rounding of the bill.
- **Change and refunds in functional cash are given in whole steps.** 10,375 of change is 10,400, and 40 is nothing. The
  difference to what was due goes to the account "Rounding Differences", as one line `Cash rounding · till` in the entry
  of the payment. The cash of one refund is rounded once, whatever number of payments it goes back on.
- **Many refunds of one bill hand out no more than its cash, rounded once** (2026-12-24). Goods taken back one at a time are
  each rounded, possibly up. When a pay-out would take the refunds of a bill above that amount, the whole steps in what is
  left are handed out, or nothing. Five items of 750 for 1 USD at 3,750, steps of 100, rounding up: 800 four times, then
  600; that is 3,800 as for all five at once, not 4,000. Cash of the company's own currency goes back as it was taken, and
  the limit leaves room for it. What goes back in notes of the other currency is taken off at its value.
- **Notes of another currency are never rounded.** They already are whole notes.
- With `appliesTo: all` the bill is rounded first, then the functional cash next to the other currency.
- A split bill is rounded like any other bill (it was not, in the functional currency either).

| Bill 120,875, steps of 100 | Paid | The bill | To the rounding account |
|---|---|---|---|
| 5 USD at 3,750 and mobile money | 18,750 + 102,125 | 120,875 | nothing |
| 5 USD at 3,750 and cash | 18,750 + 102,100 | 120,850 | 25, by the bill's rounding line |
| 35 USD at 3,750, change in shillings | 131,250 − 10,400 | 120,875 | 25, by the payment's line |
| 10 USD at 3,755 and cash | 37,550 + 83,300 | 120,850 | 25, by the bill's rounding line |

With `nearest` a rounding is never more than half a step. Before, the whole bill was rounded as soon as
any cash was in it, whatever its currency: at a rate that does not end in 00 a sale could stay open for an amount that no
payment covers, and change could be due in coins that do not exist. A sale in functional currency alone runs the code it
ran before.

### 16. A wrong or an old rate (2026-12-23)

- **A rate far from the one in force has to be confirmed.** 37,500 typed for 3,750 is refused (409
  `TILL_RATE_LARGE_CHANGE`, with both rates and the change in percent) until it is sent again as confirmed. The limit is
  10 % unless the company sets another one; the first rate of a currency is held against its other side.
- **Whoever may approve is told** that a rate waits: a notice with the new rate, the one in force and the reason, which
  opens the Currency page. The list there shows both sides of a till rate as one decision, the change in percent, the
  reason and who entered it. The person who entered it gets no notice and still cannot decide. The web app shows its
  notices on no page yet, so its header has a button of its own, "Rates to approve: 2", for whoever may decide.
- **A manager enters the rate without the right to change every setting (2026-12-25).** The window for a new rate was only
  on POS Settings, a page that needs `setting:update`: a store manager who holds `currency:update` could not get there.
  The Currency page, where rates are approved, now lists the rates of the tills, since when they hold, their history and,
  for whoever holds `currency:update`, the same window. While a rate waits, the page asks again every 10 seconds, so the
  manager sees the approval without a reload. It lists nothing in a company whose tills take no other currency.
  Its older window "Add Rate" is for the rates of the books, and says so where the tills have their own.
- **The amount box starts with whole notes (2026-12-26).** With cash in another currency it held what is owed to the cent:
  2.98 for a bill of 11,000 at 3,700. Nobody can hand that over, and a cashier who took it as it stood had a drawer that was
  a few cents out at every count. It now holds the lowest amount that one kind of note makes up, 3, with the rest as change,
  and "Exact" stands only on an amount the notes make up. What is owed to the cent in each currency the till takes stands
  under "Remaining", from the start. The window for old credit bills does the same. The server takes any amount, as before,
  and the Android till still starts with the amount to the cent.
- **The payment window says since when the rate holds**, in amber once it is older than 24 hours (a setting; 0 = never).
  It does not stop the sale: a shop must be able to sell while its manager is away.

### 17. The report of the money in other currencies (2026-12-24)

A shift says what one drawer holds and the ledger what an account holds. Nobody could see, day by day, what the tills take
in dollars. POS Reports has a tab for it, "Other Currencies", with one row per day, till and currency: at the start, taken,
given as change, refunded, cash in and out, banked, found by a count, at the end.

- **A row ends with what the books hold.** Its last figure is the balance of the drawer's account in the ledger after
  everything up to that day, in the currency and in value, and each row starts where the one before it ended.
- **A day is the day of the shift,** as on its X and Z report: what a shift sells, counts and banks after midnight is on the
  row of the evening it was opened on. What has no shift counts on the day that starts at 06:00, like the other reports of
  the POS. The journal dates a sale after midnight on the new day and the count and the deposits of the same shift on the
  old one; rows by the date of the entry would show a drawer below zero every such night.
- **A row says whether it matches the books:** the drawer movements the tills wrote are what their entries put on the
  account. A difference, an entry no till made and a balance below zero are named on the row. The page also shows the
  result of the reconciliation (every drawer, shift, payment and refund).
- **Money that never was in the drawer** (a mobile-money or bank account held in the currency) has a column of its own.
- **Sales made without a connection at a rate that had changed** (section 12) are listed below with both rates and the
  difference. They were marked before and shown nowhere.
- **A blind count stays blind.** To a caller who closes blind, a till with an open shift shows neither its takings since
  the shift was opened nor what it holds. The same now goes for the reconciliation route.

### 18. An old credit bill: paid in another currency, closed in whole steps (2026-12-24)

- **A bill sold on credit can be paid in every currency the till takes.** The money pays what it is worth at the buy rate:
  a part of the bill, all of it, or more, with change as at a sale. What the request says of currencies is checked before
  anything is written, so a refused rate can be sent again.
- **The cash that closes the bill is given in whole steps.** Its total was posted when it was sold and cannot change any
  more, so the difference goes to "Rounding Differences" with the payment, as the line `Cash rounding · till`. Before, a
  bill of 39,285 could not be closed in cash where cash is rounded to 100.
- Only the payment that closes the bill is rounded, and only its cash; the exact amount is taken as before.
- Goods of such a bill that come back give back what was handed over for it, 39,300, in the same steps.
- A payment on a customer tab (a balance of its own) and of a repair stays exact and in the functional currency.

| Old bill, steps of 100 | Paid | Open after | To the rounding account |
|---|---|---|---|
| 39,285 | 39,300 in cash | 0 | 15 more than the bill |
| 39,235 | 39,200 in cash | 0 | 35 less |
| 120,875 | 20 USD at 3,750 | 45,875 | nothing |
| 120,875 | 5 USD at 3,750 and 102,100 in cash | 0 | 25 less |
| 120,875 | 35 USD at 3,750, change 10,400 | 0 | 25 less |
| 120,040 | 32 USD at 3,750 | 0 | 40 less, no coin can pay it |

### 19. The Android till (2026-12-24)

The phone sells from its own queue and cannot ask the server before a sale. It follows the rules above with what it was
sent last, and the server books what it did (section 12).

- **It knows what the web till knows:** the currencies with their rates and ids, the notes, which register has which drawer
  and what the books hold in it, and how cash is rounded. All of it comes with every sync.
- **At most 24 hours old.** Without a sync since then the phone takes the company's currency only and says why. That is the
  limit the app already has for selling without a connection at all.
- **A drawer first.** A currency is taken in cash when this register has a drawer for it and the shift was opened with it. A
  currency set up during a shift can be taken from the next one on.
- **A rate that changes while the customer pays** takes the payment off the bill again, with a note. The last check stands
  directly before the sale is written.
- **Change that the drawer may not hold,** in any currency and in the company's own, is refused as on the web till, except to
  a cashier who closes blind: telling them would tell them the balance. The sale has happened, so the server books it, and
  the count of the shift shows it.
- **What the server would never take is refused before the money moves.** The server says no to a refund above the drawer or
  without a shift, to half a shilling next to another currency, and to a card account held in another currency. On a phone
  that answer comes hours later, when nothing can be undone and the refused record keeps the shift from closing.
- **Refunds are paid out in the company's currency,** and the till says how much goes back in cash and how much on which
  account. The phone has no list of what the server would allow at that moment. With the last of the goods the tip goes
  back too, as the server books it: while its shift is open and, for a cash tip, when the drawer still holds it.
- **A refund comes to the same on the phone and in the books.** The money has been handed over before the server hears of
  it, so the phone does the server's sum: goods at what they were sold for with their add-ons, tax and share of a discount,
  the service charge with them, the rounding of the bill with the last of them, all of it over the payments by what is left
  of each. It keeps with a sale what each line was sold for, and with a refund what went back on which payment.
- **The phone goes by its own refunds of a sale.** One made on the web or at another till is not known to it, and it offers
  the same goods again. The server then books what is left of the bill, or refuses the refund when nothing is; the money is
  missing at the count, and a manager has to look at it. That is as with any other sale made without a connection.
- **A refund the server did not take** has to be sent again or given up before the next one of that sale: what the next one
  comes to depends on it.
- **A sale from before the update** goes back whole; a part of it only when its prices alone say what the part is worth.
- **What a wallet should hold at the close** counts what came in, less what refunds sent back on it, and the cash the drawer
  gave to it or fetched from it.
- **With a branch server** the 24 hours count from the last contact with that server. How old its own copy of the rates is,
  the phone cannot see; a sale at a rate that had changed is on the review list as always (section 12).
- **The same sums.** One file of 301 cases, made by a generator that shares no code with the server, the web till or the
  phone, is run by all three. One recorded day goes both ways: the server writes what it sends, the phone works a day with
  it, and the server books that day; every bill comes to the phone's total and every drawer to its count. A second day, in
  a café whose money has no cents, takes many bills back a part at a time: what the phone told its cashier for each refund
  is what the server books on each payment.

### 20. The cash book of a till (2026-12-27)

The drawers were right, but nobody could read them. The register page listed the company's own drawer, and below it the
movements of the others: a sale paid with 2 USD and 7,000 given back was one line in each list. Change out of the
company's own cash was not shown at all, because only what stayed in the drawer is a movement. A register with more than
one currency now has one card per drawer and one list.

- **One line per transaction**, with what came in, what went out and what the drawer should then hold, in each currency.
  Nothing is converted, and nothing is added up across currencies.
- **What changed hands, not what was kept.** A bill of 100,000 paid with 150,000 is 150,000 in and 50,000 out.
- **Read, not stored.** There is no migration, and a sale writes what it wrote before. Money in another currency and change
  legs are on record as they were. For a sale in the company's own cash the amount handed over is on the invoice
  (`amountTendered`); the change is that amount less what the payments of the same settlement kept. Sales made before this
  section are therefore listed in the same way. In less out is always the movement of the drawer, so the list cannot
  disagree with the count.
- **Money that is in no drawer** (mobile money, a card) is named on the line of its sale and is in no column.
- **An opening states every currency side by side**, the company's own last. Each box starts at what the ledger holds, so an
  opening that changes nothing posts nothing. No box may be left empty: an empty drawer is 0.
- **A receipt lists its money** in the same way: what was received, the rate it was taken at, what was given back, and what
  the receipt did to each drawer. A later refund is on it too.
- **An amount no notes make** is said in the payment window: 0.80 USD where the smallest note is 1 is what the change came
  to, not what was handed over. It is not refused, because the list of notes may be incomplete.
- **A blind count stays blind.** Until the count, a cashier who closes blind sees the opening balances and what was moved by
  hand; takings, change, refunds, balances and every total made of them are hidden. The opening of a drawer in another
  currency was hidden on the closing form and is shown there now, like that of the company's own: the cashier counted it in.
- **A shop without a bank** says so with one setting ("The cash of the tills goes to a bank", on by default). Off, the
  register page has the drawers of the till only, without the list of the company's accounts, and no till screen offers a
  bank, not as a way to pay either unless a method of that kind is set up. It changes what is offered, not what the server
  accepts, and not what a close has to count: mobile money and cards are still confirmed.
- **A register with one currency is as it was**, on every screen and in every answer.

### 21. A supplier paid in another currency (2026-12-27, V887_8)

A purchase could be paid out of a drawer only in the company's currency. A shop that hands its supplier a 100-dollar note
had to write down something else, and both drawers were wrong at the count: one had less than the books said, the other
more. Now `POST /procurement/purchase-orders/{id}/pay` with method `cash` takes three more fields: `tenderCurrency` and
`tenderAmount`, what was handed over, and `changeAmount`, the company's own cash the supplier gave back. `amount` stays
what the payment settles on the order, and has to be stated.

- **Only from the drawer of an open shift.** The register must have a drawer for that currency, and it must hold enough.
  The refusal does not say how much it holds, for a cashier who closes blind.
- **The amounts say the rate**: what was settled plus what came back, for what was handed over. Nobody types a rate that
  the money does not agree with.
- **Which rates are accepted.** The till rate for giving cash out always is. Any other rate is one the two sides agreed
  on: the company's policy for outgoing payments (`payment_out`) has to allow it, and it may not be further from the till
  rate than a new till rate may be without being confirmed (section 16, 10 % unless the company set another limit).
  Further off is refused, because it is nearly always a zero too many. When the market has moved that far, the till rate
  is entered first. Without a till rate the comparison is with what the cash in the drawer cost.
- **One journal entry.** Debit the payable with what is settled and the own drawer with the change; credit the other
  drawer with what its cash was carried at, with the amount in its currency; the rest is realised exchange gain or loss.
  The rule for change and refunds (sections 6 and 8) holds here too: cash leaves at what it cost.
- **One line in the cash book** (section 20): the dollars out, the change in, "Payment PO …".
- **An order in that same currency** is settled by the amount handed over: `amount` and `tenderAmount` are equal and there
  is no change. An order in a third currency is refused; a payment never spans three.
- **The payment remembers it**: `tenderCurrencyId`, `tenderAmount`, `tenderRate`, `changeAmount` and `fxAmount` on
  `PurchasePayment`, and the order lists them.
- `GET /procurement/purchase-orders/payment-currencies?cashRegisterId=` (`purchase_order:pay`) lists the drawers of the
  open shift with the till rate, and what each should hold for whoever may see shifts and does not close them blind.
- **On the screen** the Pay page asks for one number, what is handed over. It fills in the rate and what comes back; both
  can be changed, and a tick says that the supplier takes the amount as full payment.

Not part of it: paying a supplier in another currency by bank or mobile money, on a supplier bill, or as an expense.

Example, in a company that keeps its books in UGX. The drawer holds 300 USD that came in at 3,700; the till rate for
giving a dollar out is 3,800. A purchase of 400,000 is paid with 200 USD, worth 760,000, and the supplier gives 360,000
back:

| Account | Debit | Credit |
|---|---:|---:|
| Accounts payable | 400,000 | |
| Cash drawer | 360,000 | |
| Cash drawer USD (200 USD) | | 740,000 |
| Exchange gain | | 20,000 |

With 100 USD, worth 380,000, there are 20,000 left to pay. If the supplier takes them as full payment, the rate is 4,000
and nothing is left.

### Rates through the day: sections 22 to 28 (2026-12-28, design; nothing of it is built)

In some markets the rate changes several times a day. Sections 22 to 28 say what happens then. One rule stands above them:

> A rate can change, a price can change, a till can lose its connection and a sale can arrive hours later. None of that changes
> the financial meaning of a sale that has already happened.

**Everything here is a setting or a permission of the company, and the default is how it works today.** Each section is one phase
(FR-1 to FR-7 below), with a pull request of its own. The phase that builds a section says so here.

### 22. A new rate reaches every till (FR-1)

- **A signal, and a question.** Entering, approving or cancelling a till rate publishes a domain event; the POS sends the signal
  `till_rate` on commit (ADR-S097). A signal can get lost, so a till also asks every 60 seconds and after each reconnect.
- **An open payment window says so.** It shows the old and the new rate, takes the lines worked out at the old one off the list
  and waits until the cashier confirms the new amount. No amount changes silently. The server's refusal `TILL_RATE_CHANGED`
  stays as it is.
- **The same rate as yesterday is entered too.** "Same as yesterday" writes a new row with the same rate, so the history shows that somebody checked it.
- **The till shows its rate** in the header, since when it holds, and that it has no connection when it has none.
- **Which till holds which rate.** A till names the rate rows it *holds* when it asks or syncs, and the server keeps the last answer per till:
  the rate in force, the planned one, when. That the server sent a rate proves nothing. The office sees per till: up to date,
  an older rate, not confirmed, offline. A browser that is no registered device counts through its open shift.

### 23. How long a rate is good, and who may go past it (FR-2)

- **Settings** (`multiCurrency` of the POS settings): `rateValidity` is `none` (default), `hours` with a number, or `trading_day`, the day that starts at 06:00
  company time as in the POS reports. `oldRateAction` is `warn` (default) or `approve`. The till is told `validUntil`.
- **The company's own currency never waits for a rate.** Only a tender or change in another currency does.
- **With `approve`, an expired rate needs a manager's PIN and a reason** (approval kind `old_rate`, permission `pos:override`). Without them the server answers
  `TILL_RATE_EXPIRED`. The approval counts once, for one sale and its amounts, never for the till or the shift.
- **Without a connection** the till checks the PIN itself: against the hash it holds, with the permissions of its last sync and the same lockout as the sign-in.
  The PIN is never stored or sent. This ends 24 hours after the last sync (a setting), and exists only on registered devices. The sale carries the rate row,
  the manager, the cashier, the device, the time, the reason and the version of the staff list. Wrong PINs are sent with the next sync and audited.
- **A time the till can trust.** At each contact it keeps the server's time together with a running counter that a change of the clock does not touch
  (`performance.now()`, `elapsedRealtime()`). The time now is the server's time plus the counter; the clock is only compared with it.
  - More than 5 minutes apart, in either direction: not trusted.
  - A restart ends the counter, and some devices stop it while they sleep. Then the clock counts, but never earlier than the latest time seen. Earlier than
    that, or more than 12 hours later (a setting) without any contact: not trusted.
  - Not trusted means expired: another currency only with a PIN, and a planned rate does not start. The next contact sets it right.
  - Each sale carries what the till based its time on, and the server works it out again.
- **Money that changed hands is booked, once.** Whether it was approved and whether somebody looked at it are two facts:

  | | On the payment, never changes | Review (`SyncReviewItem`, kind `old_rate`) |
  |---|---|---|
  | The rate was good | `current` | none |
  | A manager approved, and the server finds that this person had the right | `override` | open until reviewed |
  | No approval, the right was missing, or the time cannot be believed | `unauthorized` | open until reviewed, marked |

  Whoever approved a sale cannot close its review.
- **An approval offline is weaker than one online, and is called so.** Whoever controls the device controls its stored data, its clock and the
  program. A signature on the staff list would not change that, so there is none. The protection is that the server judges every such
  approval again and lists it. Screens and reports say "approved offline". Managers should use a PIN of 6 digits or more.
- **Planned rates.** The till is told the approved rate that comes next and moves to it by itself, also offline. It can be cancelled until it starts, and
  no longer blocks the approval of a rate that starts before it. An offline sale at a cancelled rate is booked and listed.

### 24. A sale keeps the price it was made at (FR-3)

- **The measure is the price the till had.** A till confirms the state of prices it holds by sending back the position of its last sync. The server keeps it
  per device: the *last confirmed price state*.
- An offline sale names its price state, time and device; each line its unit price, price version, unit, variant and discounts with
  where they came from.
- **A price of the last confirmed state is accepted,** whatever the server's price is by then, and is no reason to list the sale. The bill, the unit prices, the discounts and the
  total are what the customer paid. A state the server has sent and the till has not confirmed yet counts too: the answer may have been lost.
- **A price of no such state is not believed.** A price changed by hand needs its approval, as before.
- **It holds for everything that makes a price:** product, variant, unit and pack, menu item, combo and extras, discounts, promotions (by the time of the sale), price
  lists, service charge, tax and cash rounding. Every change of a price is kept in a history with a version.
- A sale that a browser sends again after a lost answer keeps its price in the same way.

| Time | Event | |
|---|---|---|
| 08:00 | The till syncs; the price is 10,300 | confirmed |
| 10:00 | The connection is lost | |
| 11:00 | The office sets 11,400 | |
| 12:00 | The till sells at 10,300 | |
| 14:00 | The till sends the sale | the bill is 10,300, paid, not listed |

### 25. The till's rate is not the rate of the books (FR-4)

- Till rates, the rates of supplier documents and the rates of the books stay separate rows with separate policies (ADR-S082).
- Setting `booksRate`: `off` (default); `propose`: an approved till rate leaves a *proposed* rate of the books that somebody with `currency:approve` accepts, changes
  or rejects; `apply`: it is taken over at once, for a company whose accountant has confirmed that in writing.
- A rate of the books that a posted entry has used is never overwritten; a later one is a new row.
- The Currency page says when the rate of the books is missing, older than the till's, or more than 10 % away from it.

**Built 2026-12-31 on the owner's word: `off` and `apply`** (setting `accounting.tillRateForBooks`, the box "Use this rate in the whole system" on the page Exchange Rates, right `currency:policy`).

- A till rate that takes effect (entered without approval, or approved) is stored as the `official` rate of its day, source `till`. Switching on takes over the rates in force at once. Only the rate for taking payment is used.
- **One official rate per day,** as with a rate typed by hand: the last till rate of the day replaces the one before, and also one typed or fetched for that day. This differs from the third point above: many documents carry
  a date without a time, so a second rate on the same day would not be found. Every document and entry keeps the rate it was made at, and each change is audited.
- A planned rate goes to the day it starts, and holds for that whole day.
- A company whose policies name another rate type (bank, cash, market) for a purpose keeps that for the purpose. A policy that wants official rates approved applies: such a rate then waits once more.
- Off by default. Whether a company may switch it on is for its accountant to confirm. `propose` and the notice on the Currency page are not built.

### 26. Changing money at the drawer (FR-5)

Replaces point 12 of the open points for a company that switches it on.

- **An operation of its own** (`currency_exchange`), never a sale or a payment, and in no sales report. Cash of one currency leaves the drawers of an open shift, cash of another comes in. Online only.
- It asks for both amounts, the name of the money changer and the receipt number. The amounts say the rate; more than 10 % from the till rate is refused.
- **Approval by amount,** in the company's own currency. The limits are the company's; an empty one does not apply:

  | Exchange | Approval |
  |---|---|
  | Up to the manager's limit | A manager's PIN, also when a manager does it |
  | Above it | A second person with the right |
  | Above the limit of the day, over all tills together | `cash_session:exchange_approve` |
  | Without a receipt | A reason, and it goes on the review list |

  The sum of the day is read under a lock: neither splitting an exchange nor two tills at the same moment gets around it.
- **One journal entry.** Cash that leaves does so at its book value (section 7); the rest is realised gain or loss. 300 USD carried at 7,600, changed for 2,310,000 SSP:

  | Account | Debit | Credit |
  |---|---:|---:|
  | Cash drawer | 2,310,000 | |
  | Cash drawer USD (300 USD) | | 2,280,000 |
  | Exchange gain | | 30,000 |

- One line in the cash book with both amounts. A mistake is reversed, never edited.

### 27. Prices when the rate moves (FR-6)

- **A price never changes by itself.** A page lists the items whose price is out of line, says why in words, and suggests one. Somebody with the right to change prices ticks and applies.
- Shown per item: the price, what it is worth in the other currency at the old and the new rate, the last buying cost with its date and currency, the margin, the suggestion. Costs only to those who may see them.
- **How to suggest** is set per category, with exceptions per product, and so is whether the cost follows the other currency. Price 10,300, cost 7,186.86, rate from 7,600 to 8,400, steps of 100:

  | Way | Suggestion |
  |---|---:|
  | Keep the margin (default), the cost follows the dollar | 11,400 |
  | Keep the margin, a local item whose cost has not changed | 10,300 |
  | Keep the value in the other currency | 11,400 |
  | A fixed amount on top of the cost, the cost follows the dollar | 11,100 |
  | Leave as it is | 10,300 |

- Applied in one transaction, from a preview that is refused when something has changed since. It is built after section 24, not before.

### 28. Reports in another currency, at the rate of each day (FR-7)

- **A view for managers.** The ledger in the company's currency is the only set of books; page, print and export say so and name the method.
- Sales and their cost are converted at the till rate in force when the sale was made; gross profit is the difference of the two. A return uses the rate of its original
  sale and stands on the day of the return. Expenses use the rate of their day. Realised and unrealised exchange differences have lines of their own.
- **What sales are worth and what was received are two blocks** that nothing adds up. A sale of 760,000 SSP at 7,600, paid in SSP, is worth about 100 USD, and no dollar was received. Calculated amounts carry "≈" and "worth in USD"; counted ones never do.
- Totals are the sum of their rows. The page shows the first, lowest and last rate of the period. One rate for the whole report stays as a choice.
- **Known limit, said on the page:** stock bought at an earlier rate has a low cost in a currency that falls, so profit in the other currency looks better than it is.

## Numeric proofs

Functional currency SSP. One note of 1 USD is the smallest USD denomination.

### A. Three currencies in, change in the functional currency

Buy rates: 1 USD = 4,500 and 1 UGX = 1.2. Bill 100,000. The customer hands 10 USD, 20,000 UGX and 40,000 SSP.

| Tender | Value | Applied to the bill | Still owed after |
|---|---|---|---|
| 10 USD | 45,000 | 45,000 | 55,000 |
| 20,000 UGX | 24,000 | 24,000 | 31,000 |
| 40,000 SSP | 40,000 | 31,000 | 0, change 9,000 |

| Journal line | Currency amount | Functional |
|---|---|---|
| Dr Drawer USD | 10 USD | 45,000 |
| Dr Drawer UGX | 20,000 UGX | 24,000 |
| Dr Drawer SSP (40,000 in, 9,000 change out, netted as today) | | 31,000 |
| Cr Receivable | | 100,000 |

Debits 100,000 = credits 100,000. Three payments are stored with amounts 45,000, 24,000 and 31,000.

### B. Change with a sell rate

Bill 100,000. The customer hands 100 USD. Buy 4,500, so the value is 450,000 and the change 350,000. Sell 4,600.

Suggestions: (1) 350,000 SSP; (2) `floor(350,000 ÷ 4,600) = 76` USD, worth 349,600, and 400 SSP.

With option 2 and a USD drawer that holds 200 USD carried at 4,500 before the sale:

| Journal line | Currency amount | Functional |
|---|---|---|
| Dr Drawer USD (in, buy rate) | 100 USD | 450,000 |
| Cr Receivable | | 100,000 |
| Cr Drawer USD (change, carrying rate 4,500) | 76 USD | 342,000 |
| Cr FX gain, 76 × (4,600 − 4,500) | | 7,600 |
| Cr Drawer SSP (change) | | 400 |

Debits 450,000 = credits 450,000. The drawer then holds 224 USD at 1,008,000, still 4,500 each.

The order of rule 7 matters when the drawer is carried at another rate. Had it held 100 USD at 4,400 (440,000), the
inflow makes 200 USD at 890,000, so 4,450 each; the 76 USD leave at 338,200 and the gain is 349,600 − 338,200 = 11,400.

With one rate for both directions (4,500) the suggestion is 77 USD and 3,500 SSP, and there is no gain line.

### C. Refund after the rate moved

Sale of 100,000 paid with 25 USD at 4,500 (value 112,500, change 12,500 SSP). The next day: buy 4,700, sell 4,800. The
goods come back in full. The refund is worth 100,000, whatever the policy.

| Policy | Rate | Customer gets | Check |
|---|---|---|---|
| `base_original` | — | 100,000 SSP | 100,000 |
| `tender_original` | 4,500 | 22 USD + 1,000 SSP | 99,000 + 1,000 |
| `tender_current` | 4,800 | 20 USD + 4,000 SSP | 96,000 + 4,000 |

No policy pays back more than the 25 USD that came in. With the drawer carried at 4,500: `tender_original` relieves
99,000 for a value of 99,000, no difference; `tender_current` relieves 90,000 for a value of 96,000, a gain of 6,000.
With the drawer carried at 4,600, `tender_original` relieves 101,200 for a value of 99,000, a loss of 2,200.

## Reconciliation gate (MC-3.5, before any screen is built)

A till can look right and still post wrong figures. So the screens are not built before these are proved, through the
API and in integration tests, with the results written to `docs/audits/`:

| Proof | How |
|---|---|
| Foreign cash equals the ledger | Per drawer account and currency: ledger balance in the currency = floats + movements of that currency; the carrying value ties to the journal lines. A read-only report, and the same check as SQL |
| Shifts reconcile per currency | Expected = float + in − change − refunds ± movements; the posted over or short = counted − expected, for each currency |
| Refunds reverse correctly | Each of the three policies: entries, link to the original payment and entry, refunded ≤ received per currency, part refunds, sales paid with several tenders |
| Exchange differences | Total gain and loss = total of (value given − carrying value) of foreign cash out; the trial balance balances; proofs A to C to the cent |
| No negative drawer | Sales at the same moment that give change from one shared drawer: no balance below zero, no deadlock |
| No duplicate from offline | The same idempotency key or sync `opId` sent again, also after a rate change: one payment, the till's rate kept |
| Existing tills untouched | A sale in the functional currency only posts the same journal as before |

## Phases

One phase is one branch and one pull request, tested and able to merge alone. A phase starts when the one before it has
been reviewed.

| Phase | Content | Migrations |
|---|---|---|
| MC-0 | This ADR, number reservations | none |
| MC-1 (built) | Till rates (two types, reason, history, guard, policy context), till currencies, drawer accounts, denominations, refund-policy setting, release switch, their routes | V870 rate types and guard; V871 till set-up tables |
| MC-2 (built) | Tender in a till currency, change legs, refunds, receipts, offline replay | V872 drawer movement type `change`; V873 tender columns on `Payment`, `PosCashOutLine`, `CashCurrencyMovement` |
| MC-3 (built) | Shift per currency: open, movements, close, over/short, banking, X/Z reports | V874 `CashSessionCurrency` |
| MC-3.5 (built) | The reconciliation gate: read-only report, integrity check I29, the checks as SQL, the record in `docs/audits/2026-12-22-pos-multi-currency-reconciliation.md` | none |
| MC-4 (built) | Web tills: payment screen, set-up, shift screens, languages, offline | none |
| MC-5 (built) | Check in the browser as a cashier, a manager and an administrator; the faults it found, fixed; the record in `docs/audits/2026-12-22-pos-multi-currency-browser-check.md` | none |
| MC-6 (built) | Android till (section 19) | none on the server |
| FR-0 | Sections 22 to 28 and their acceptance, text only | none |
| FR-1 | A new rate reaches every till; which till holds which rate (section 22) | one small |
| FR-2 | How long a rate is good, approval also offline, planned rates (section 23) | one |
| FR-3 | A sale keeps the price it was made at (section 24) | one |
| FR-4 | The rate of the books (section 25) | one small |
| FR-5 | Changing money at the drawer (section 26) | one |
| FR-6 | Prices when the rate moves (section 27) | one |
| FR-7 | Reports at the rate of each day (section 28) | none |
| FR-8 | Sections 22 to 24 on the Android till | none on the server |

FR-1 to FR-3 are released together. The FR phases take the next free migration numbers when they are written, not the range V870–V879.

The plan put every table into MC-1. A table now lands with the phase whose code and tests use it, because a merged
migration cannot be edited and a table drawn before its code is the one most likely to be wrong.

How MC-2 was built, where the rules above left a choice:

- **Request.** `amount` of a tender stays what it pays of the bill in the functional currency. A tender in a till
  currency adds `tenderCurrency`, `tenderAmount` and `rateId`; a functional cash tender that is over-paid states what
  was handed over as its own `tenderAmount`. Change is `change[]` (`currency`, `amount`, `rateId`); left out, all of it
  is functional. A request with none of these fields runs the code it ran before, line for line.
- **Drawer movements.** The functional drawer keeps `CashMovement`; its sale row is what the drawer took in (the amount
  paid plus the value of change given in other currencies). A tender in another currency brings no functional cash in,
  so its functional change is a row of the new type `change`. Drawers of other currencies have their own table,
  `CashCurrencyMovement`, so no existing total can add two currencies.
- **Payment rows are evidence.** The tender is written with the row (`guard_payment`); the one figure that moves later
  is `tenderRefundedAmount`, which only grows and is held within `tenderAmount` by a CHECK.
- **Refund pay-out.** The server works the legs out: whole notes of the currency (the smallest active face value), never
  more than was received in it or than the drawer holds, the rest functional. Every POS refund already needs a
  manager's approval, and that approval covers `tender_current`.
- **A cash tip** is functional (owner point 4), so it is refused when the over-paid cash is in another currency: "A cash
  tip is taken in SSP. Take it from SSP cash, or record the tip on its own".
- **Offline.** A replayed sale keeps the rate row its till named and is never refused for a drawer balance; when that
  row was not the rate in force at the time, the payment carries `tenderRateReview` and the invoice an audit entry
  `offline_till_rate_variance`. Change the till did not state is completed in the functional currency. The clock of a
  till counts only here: any other payment is made at the rate in force when the server gets it.
- **Receipts** print the company's own currency code where the Nest receipt printed `UGX` for every company, one line
  per tender in another currency (`USD 100 @ 4,500:`), and the change per currency when any of it left in another one.

How MC-3 was built, where the rules above left a choice:

- **One row per drawer and shift** (`CashSessionCurrency`): float, and at the close expected, counted, difference and
  its functional value. A database guard freezes a row once it is counted. The functional drawer keeps its columns.
- **A till that knows nothing of other currencies keeps working.** A drawer the opening does not name opens with its
  ledger balance and nothing is posted. A drawer named after the shift opened gets its row with its first movement.
- **Counts that differ at opening** follow the rule of the functional drawer: more cash than the ledger needs its
  source (an account held in the same currency) or `autoAdjust`; less needs `autoAdjust`, a reason and an approver.
- **A drawer that should hold money must be counted**; an empty one that stayed empty counts as zero. The exception is
  a close made offline by a till that sends no counts: it is accepted, the drawer stays uncounted and the next shift
  opens with its ledger balance.
- **The threshold adds up absolute differences**, each at its carrying value, so an over in one currency cannot hide a
  short in another.
- **An exchange is not a drawer movement.** A pay-in or pay-out of another currency goes to or comes from an account
  held in that currency, or one that is not cash or bank. Banking into a functional bank is the one exchange a shift
  makes, and it states what the bank credited.
- **One register, one drawer account per currency.** Treasury moves, expense payments and petty cash refuse a
  till-currency drawer account, as they refuse a register's functional drawer.

How the gate (MC-3.5) was run:

- **All seven proofs pass**, each as an integration test that runs on every build; the record with the figures is
  `docs/audits/2026-12-22-pos-multi-currency-reconciliation.md`. No proof needed a change to MC-1, MC-2 or MC-3.
- **The checks stay in the product.** `GET /pos/reports/currency-reconciliation` (read-only, `pos:reports`) compares
  drawers, shifts, payments, refunds and exchange differences with the ledger; integrity check I29
  (`currency_drawers`) runs with the nightly ledger monitor; the same checks exist as SQL for `psql`.
- **The checks can fail.** A test writes a drawer movement without a journal entry and expects the report, I29 and
  the shift reconciliation each to name it.
- **Sign-off.** The plan stops here for the owner's sign-off. On 2026-12-22 the owner asked for all phases to be
  finished together, so MC-4 was built on this result without a pause; the sign-off of the record is still the
  owner's, before anything is merged.

The payment screen of MC-4 shows only: currency, amount received, its functional value, what is still owed, change due,
suggested change, and the rate in one line. No setting can be reached from it. It is accepted when a foreign cash sale
with change takes four taps (currency, amount or quick note, suggestion, settle) and proof A at most nine.

## Acceptance of sections 22 to 28

A point is ticked with the name of the test or record that proves it. A phase is released when its points are ticked.

| # | Must hold | Phase | Proof |
|---|---|---|---|
| 1 | An offline price is checked against the till's last confirmed price state | FR-3 | open |
| 2 | The till uses a time it can trust; a changed clock counts as an expired rate | FR-2 | open |
| 3 | An offline approval counts once, for one sale and its amounts, and somebody else reviews it | FR-2 | open |
| 4 | Till rate, supplier rate and rate of the books stay separate | FR-4 | open |
| 5 | Every payment keeps its amount in its own currency, the rate row and the rate | built (MC-2) | `PosTillCurrencySaleIT` |
| 6 | A sale has the same unit prices, discounts and total at the till, on the receipt and in the books | FR-3 | open |
| 7 | Changing money is never a sale and has the approval its amount asks for | FR-5 | open |
| 8 | Reports keep what sales are worth apart from money received | FR-7 | open |
| 9 | Whatever moves money can be sent twice and is booked once | every phase | open |
| 10 | A full day with hours offline closes with no difference in any currency | before each release | open |

Each case is a test:

| Case | Expected |
|---|---|
| The rate changes while a payment window is open | The new amount within seconds; the cashier confirms it; the sale has the new rate |
| The signal is lost | The till has the rate after 60 seconds at most; until then the office sees "older rate" |
| A new rate while a till is offline | The office sees that it is offline and which rate it holds; the till says so too |
| No rate today, a sale in the company's currency | Goes through |
| No rate today, a sale in another currency, online and offline | PIN and reason; `override`; review open |
| An approval used for another sale or amount | Refused |
| Five wrong PINs offline | Locked; the attempts are audited after the sync |
| The manager lost the right while the till was offline | Booked, `unauthorized`, review open |
| A role changed on the server | The till has it after its next sync |
| Last sync more than 24 hours ago | No approval offline; the company's currency goes on |
| The clock is set back or forward while offline | Noticed at the till; the rate counts as expired |
| Restart while offline | The rate runs to its end when the clock is plausible, else it counts as expired |
| A planned rate starts while the till is offline | Used from its start; no difference when the sale is sent |
| The price goes up, or down, between an offline sale and its sync | The bill is what the customer paid: no debt, no cash over |
| The same for variant, pack, combo, discount, promotion and price list | As above, one test each |
| A price the till never had | Not believed |
| Two offline tills with different rates | Each sale keeps its own |
| The same sale sent twice after a lost answer | Booked once |
| A till rate is approved, `booksRate` off | The rate of the books is unchanged |
| 300 USD changed for 2,310,000 SSP | Both drawers right, gain 30,000, no sale, the trial balance balances |
| Above the manager's limit, the same person twice | Refused |
| Two exchanges at the same moment that pass the day's limit together | One goes through; the other needs the higher approval |
| A local item whose cost has not changed | No higher price suggested |
| A month in another currency | The days add up to the total, and an SQL control sum agrees |
| A return of a sale from an earlier month | At the rate of the sale |
| A company whose tills take no other currency | The same answers as before, field by field |

## Rollback and recovery

**Rollback** is undoing the release, and it is safe as long as no foreign tender was recorded:

- switch the release switch off, or deactivate the till currencies: tills behave as before;
- an older build runs on the new schema: every new column is nullable, every new table is unused by it, and the two new
  rate types are never asked for by its lookups. The migrations stay.

**Recovery** is what is left once foreign tenders exist. An older build must not run then: it would close shifts without
the foreign drawers. The records are corrected forward, never edited:

| Fault | Recovery |
|---|---|
| A wrong till rate was approved | Enter the right rate; it is a new row. Sales already made keep their rate. A sale that must be corrected is refunded and sold again |
| A tender was taken in the wrong currency | Refund the sale to the original tender and take the payment again |
| A drawer count of a currency was wrong | The over or short is already posted; a correction is a movement in that currency in the next shift, with its reason |
| Foreign cash is left in drawers after the switch is turned off | Shifts still count it; bank it or exchange it through the shift's banking |

## Deviations from Nest (for the owner's approval)

All are additions. A client that sends none of the new fields is served as before.

| # | Nest | Now, when a company has till currencies |
|---|---|---|
| 1 | A till takes the company's currency only; a tender into an account held in another currency is refused | A till takes each till currency in cash, mobile money and bank |
| 2 | Change is one amount in the company's currency | Change is a list of legs, in any currency the drawer holds |
| 3 | One float, count and difference per shift | One per currency |
| 4 | An entered rate replaces a row with the same pair, time and type | Still so for the general rate types. A till rate is insert-only, has a reason, and keeps the rate it replaced |
| 5 | A refund pays back functional amounts | Three pay-out policies; the value refunded is unchanged |
| 6 | Notes and coins are lists in the client code | Rows per currency |
| 7 | `GET /pos/settings` has no `multiCurrency` key | It returns `multiCurrency` (allowed refund policies and the default), for every company, with its defaults (built in MC-1) |
| 8 | No routes under `/pos/till-currencies`, `/pos/till-rates`, `/pos/denominations` | Eleven new routes (built in MC-1; listed in `docs/spec/pos.md`) |
| 9 | A tender is `accountId`, `method`, `amount`, `reference`; a refund has no pay-out choice | Optional `tenderCurrency`, `tenderAmount`, `rateId` on a tender, `change[]` on checkout, tab settle, invoice payment and split-bill settle, `refundPolicy` on a refund (built in MC-2) |
| 10 | Responses carry `change` as one number | `change` stays the value in the company's currency; `changeLines[]` is added when a tender or a leg was in another currency, and a refund adds `refundPolicy` and `payoutLines[]` (built in MC-2) |
| 11 | Drawer movement types: sale, refund, supplier_payment, pay_in, pay_out, adjustment | One more, `change`, written only for a tender in another currency whose change left the functional drawer (built in MC-2) |
| 12 | Every receipt prints `UGX` before its amounts | The company's own currency code. A company with UGX books prints what it printed (built in MC-2) |
| 13 | Shift open, close, force-close, handover, movement and banking take functional amounts only | Optional `openingCurrencies[]`, `closingCurrencies[]`, `currency`, `receivedAmount`; shift reads gain `currencies[]` and `currencyMovements[]` when the shift has a drawer of another currency (built in MC-3) |
| 14 | The variance approval threshold compares the functional difference | It compares the functional difference plus the absolute difference of each other currency at its carrying value (built in MC-3) |
| 15 | A cash or bank account can be the drawer of any number of registers for another currency (MC-1) | One register per drawer account and currency; treasury, expenses and petty cash refuse such an account (built in MC-3) |

| 16 | Cash rounding, for a sale with money in another currency | Only the functional cash is rounded, in, out and in refunds; the rest too small for any coin is dropped; payments carry a `Cash rounding · till` line. Split bills are rounded too (section 15) |
| 17 | A rate is stored as entered | A till rate more than 10 % (a setting) from the one in force is refused until it is confirmed; approvers get a notice and a button in the header; the till marks a rate older than 24 hours (a setting) (section 16) |
| 18 | What a device sends through the sync is checked like a request | Work a device already did is booked as it happened: a shift close without the counts of other currencies, a refund without a pay-out rule (then in the functional currency) and a no-sale opening without approval are accepted |
| 19 | No report of money in other currencies | `GET /pos/reports/currency-takings` and the tab "Other Currencies"; it and the reconciliation keep a blind count blind (section 17) |
| 20 | A bill sold on credit is paid to its last unit, in the company's currency | At a till also in every currency it takes, with change; the cash that closes the bill is given in whole steps, and the difference is posted with the payment (section 18) |
| 21 | A refund is divided over the payments of a bill in no stated order, and one that comes to more than the rounded bill has left is refused | In the order they were taken. Lines without a value do not keep a bill open. Goods worth more than what the roundings left of the bill are refunded with what is left (sections 8 and 19) |
| 22 | A close from a device is refused when the count is not what the books hold and nobody approved it | Closed, and on the manager's list, when the device could not know of the difference, or somebody approved another one there (section 12) |
| 23 | Every refund paid out in the company's currency is rounded on its own | So it is, but all refunds of a bill together hand out no more than its cash, rounded once (section 15) |
| 24 | The movements of a shift, the shift list, the day report, the drawer balance and a receipt state the company's own cash | They also state each drawer and each transaction per currency when a register has several (section 20). `GET`/`PATCH /pos/settings` have `tillBanking`. A cashier who closes blind is told what the drawers of other currencies opened with |
| 25 | A purchase is paid out of a drawer in the company's currency | Also in cash of another currency the shift has a drawer for, with change in the company's own (section 21): optional `tenderCurrency`, `tenderAmount`, `changeAmount` on the pay route, and `GET /procurement/purchase-orders/payment-currencies` |

## Points still open for the owner

1. Two rates are the default for a new till currency; one rate is a switch.
2. A till rate needs a second person by default; a shop with one manager switches that off.
3. The default refund policy is `base_original`; the other two are opt-in.
4. Card, gift card, store credit, tips and customer-tab payments stay functional in this release. (A bill sold on credit
   can be paid in another currency since section 18.)
5. A sale made offline keeps the rate the till had and is listed for review when the rate had changed.
6. The starter denomination lists need a check by someone who handles the notes daily, before MC-1 seeds them.
7. A cash tip cannot be taken out of over-paid cash in another currency (MC-2); the cashier takes it from functional
   cash or records it on its own.
8. The server decides the legs of a refund pay-out in another currency (whole notes, the rest functional); the cashier
   chooses the policy, not the amounts.
9. An offline sale whose price the server corrected keeps its tenders; the difference is booked as change in the
   functional currency and shows as cash over at the count, as it does today for functional cash.
10. The approval threshold at close adds up the absolute differences of all currencies (MC-3). The alternative, the
    net of overs and shorts, would let an over in one currency hide a short in another.
11. A close made offline by a till that sends no count for a drawer of another currency is accepted and leaves that
    drawer uncounted (MC-3); the web till always sends the counts. The alternative is to refuse it, which leaves a
    shift open on the server until someone closes it by hand.
12. Changing money at the drawer (a pay-in of one currency against cash of another) is not offered (MC-3); a shop buys
    or sells currency through treasury, and a shift only banks.
13. The two limits of section 16: a new rate is asked about from 10 % on, a rate is marked as old after 24 hours. Both are
    settings of the company.
14. Section 25: which rate each kind of document uses (supplier bills, goods received, expenses, month-end valuation) is for the
    company's accountant to say. Until then `booksRate` stays off.
15. Section 26: the limits for changing money are for each company to choose; the program proposes none.
