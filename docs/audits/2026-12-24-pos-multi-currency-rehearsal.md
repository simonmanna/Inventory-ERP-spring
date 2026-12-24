# POS multi-currency tills: rehearsal of whole days on a copy of real data (ADR-S106)

Date: 2026-12-24. Scope: the cafe till and the retail till taking US dollars and South Sudanese pounds next to Uganda
shillings, with everything that goes wrong in a shop: lost answers, a server that restarts, no connection, two tills at one
table, a session that ends. It follows the [check in the browser](2026-12-22-pos-multi-currency-browser-check.md) of phase
MC-5, which ran with demo data, without cash rounding and with a connection that never failed.

## Result

Every flow below ends with exactly one sale, one drawer movement per currency and a ledger that agrees with the drawers.
Getting there took the fixes listed under "Faults": most of them stop a sale from being lost, counted twice or stuck, and
several also happened in the company's own currency. After the last shift `GET /pos/reports/currency-reconciliation` answers
`ok: true` without an issue.

## How it was run

- The web client as it is built for production and an API of this branch, against a restored copy of a running database on
  the same machine. Nothing ran against the live server. The copy is deleted after the work.
- Books in UGX. USD with a buy and a sell rate that moved several times during the rehearsal, SSP with one rate, a drawer per
  currency and till. Cash rounded to 100, and switched off for flow 12. Blind count on.
- Signed in as two cashiers with a till each, the store manager and the administrator, each with the role the shop uses.
- A small web server between the browser and the API could lose an answer after the server had booked, answer 500 or 502
  instead, delay, refuse, or cut the line. After each payment the invoice, the payment, the drawer movements and the journal
  were read from the database.

## Flows

Retail till, cash rounded to 100:

| # | Flow | Result |
|---|---|---|
| 1 | Example A: bill 90,000 with 10 USD, 50,000 SSP and 50,000 UGX | Change UGX 27,900; one payment per currency, each with its rate |
| 2 | Example B: 100 USD on a bill of 90,000, change mostly in dollars | "USD 75 + UGX 1,000" at the sell rate; the exchange gain is booked |
| 3 | Example C: three bills paid at 3,790 come back after the rate moved to 3,900 / 3,950 | In UGX: 90,000. In the currency paid, at the rate of the sale: "Hand back USD 23 + UGX 2,800". At today's rate: "Hand back USD 22 + UGX 3,100". The goods return to stock, the difference goes to realised exchange and "Rounding Differences" |
| 4 | A sale below cost, paid in dollars | The manager's approval with its reason comes before the payment window |
| 5 | The answer is lost, the server answers 500 after booking, the web server answers 502, the server restarts | The till finds the sale again by itself; booked once each time |
| 6 | The line is cut and the rate changes meanwhile | The sale keeps the rate the customer saw, is booked when the line is back and is listed under "Sold without a connection at another rate" |
| 7 | A cashier's session ends while they press "Settle" | "You were signed out before this payment was saved"; the cart is there after signing in; one sale |
| 8 | An administrator stops offering SSP, then USD, while a shift holds both and the payment window is open | Refused before anything is written. What was in that currency comes off the list, and 12 dollars typed but not added go back to the amount due in UGX; the sale is then finished in UGX. The window for old credit bills does the same. When only "Change may be given in it" goes off, the sale says "Change cannot be given in USD" and offers the other ways |

Cafe till, cash rounded to 100:

| # | Flow | Result |
|---|---|---|
| 9 | A table paid in dollars with a lost answer, a 500, a restart | One sale; the table is free again |
| 10 | Two tills at one table: both charge at the same moment; one pays while the other still shows the table; a takeaway order open on both | The first one books. The other is told, goes back to its tables or keeps only the items the paid order did not have |
| 11 | A bill split in halves: 10 USD; 10,000 SSP and mobile money; both with a failing server | Each half is booked once, with its own receipt |

Other rounding and old bills:

| # | Flow | Result |
|---|---|---|
| 12 | Rounding switched off: bill 120,876, 40 USD | "USD 8 + UGX 3,524", exact; no rounding line in the journal |
| 13 | Old credit bills paid in dollars and pounds, in part and in full, with a lost answer | One payment each; the rest stays open or the bill closes, with the difference on "Rounding Differences" |

One whole day at a till:

| # | Flow | Result |
|---|---|---|
| 14 | 200 USD from the drawer to the bank account held in USD | The drawer goes down and the bank up by the same dollars, at their carrying value |
| 15 | Handover to the next cashier, counted blind, one dollar short | A reason is asked for; the dollar is booked at what it cost (3,783.73); the next cashier starts with 294 USD, 60,000 SSP and the shillings counted |
| 16 | The next cashier sells, SSP is no longer offered, the shift closes blind | SSP still has to be counted, because it lies in the drawer. UGX, USD and SSP agree with the books |
| 17 | The next shift opens | The window says what each drawer holds; a currency left empty opens with that |
| 18 | The store manager reads the day | USD: 693 taken, 133 given as change, 45 refunded, 200 banked, 1 missing, 314 at the end: "Matches" |
| 19 | Two more shifts, after the fixes below: 10 USD banked, a handover 1,000 SSP short; then sales in SSP and USD, 28 USD banked, closed one dollar short | The slip names all three currencies handed over. The closing statement adds up in each drawer: UGX 647,876 - 16,400 change = 631,476; SSP 59,000 + 100,000 = 159,000; USD 316 + 20 - 8 - 28 = 300, counted 299. The Z report, the handover report, "Other Currencies" (314 + 40 - 16 - 38 - 1 = 299) and the ledger say the same |

## Faults found and fixed

The faults of flows 5 to 13 are described in the pull request and in [pos.md](../spec/pos.md),
[pos-retail.md](../spec/pos-retail.md) and [kernel.md](../spec/kernel.md), with their tests. The whole day (flows 14 to 18)
and the way back (flow 8) brought these:

| # | Fault | Fix | Test |
|---|---|---|---|
| 1 | After a refusal because a currency was no longer offered, the payment window went on offering it, and kept the amount on its list | After every refused payment with other money the window reads again what the till takes and drops what it no longer takes; an amount typed in that currency is not read as shillings | `till-currency.test.ts` (`takesCurrency`), flow 8 |
| 2 | The closing statement of a shift with other money could not be added up: bank deposits and cash in and out of a currency were missing, and the change given in shillings for dollars was in no line | Each drawer has the same lines, the company's own too when other money was taken: opening float, received, change, refunds, in, out, expected, counted | `currency-drawers.test.ts` |
| 3 | The Z report did not say how much change the drawer gave for other currencies, so its expected cash could not be followed | A card "Change for other currencies" | flow 19 |
| 4 | The handover slip listed only the shillings under "Cash handed over", though both cashiers sign for all of it | A line per currency | `handover-slip.test.ts` |
| 5 | The report of the handovers said "Difference 0" when only the dollars were short | A column "Other currencies" with the count and the difference; "short" and "over" count every drawer; it is in the CSV and the PDF | flow 19 |
| 6 | The server told a cashier who counts blind how much change the drawer had given for other currencies | Left empty like the other takings of an open shift | `PosTillCurrencySaleIT.blindCashierIsNotToldWhatTheDrawerHolds` |
| 7 | A till without a connection sold at the rates of its last payment window, on a new shift at yesterday's | An open till reads the rates every five minutes and when its shift opens | screen check |
| 8 | A session that ended during a payment left the cart locked with "The original operation is missing" | The payment was refused at the door, so its cart is free again and the cashier is told | `offline-queue.test.ts` |

## Limits

- No real drawer, receipt printer or customer display was used. That is the trial day in the shop.
- The Android till was not part of this rehearsal; it has its own step (ADR-S106, section 19).
- A refund on the phone or without a receipt is paid out in the company's currency.
