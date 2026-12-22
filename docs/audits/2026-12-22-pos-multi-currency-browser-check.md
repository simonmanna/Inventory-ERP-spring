# POS multi-currency tills: check in the browser (ADR-S106, phase MC-5)

Date: 2026-12-22. Scope: the web tills of phase MC-4 (cafe and retail), used as a cashier, a manager and an
administrator would use them. Decision record: [ADR-S106](../adr/ADR-S106-pos-multi-currency-tender.md). The figures
behind the screens were proved earlier, without a screen, in the
[reconciliation gate](2026-12-22-pos-multi-currency-reconciliation.md).

## Result

Every flow of the plan was run on the production bundle and passes after the fixes listed below. The two limits on
taps are met: cash in another currency with change takes 4 taps, the three-currency example takes 9. The check found
14 faults in the screens and in what the server tells them; all 14 are fixed in this phase and covered by tests.
After the last shift the reconciliation report and the ledger check of the company show no failure.

## How it was run

- The web client as it is built for production (`vite build` of this branch), served from a static server that
  passes `/api` to a local API. The API ran this branch against a throwaway PostgreSQL 16 with the demo seed. Nothing
  ran against the live server and no live data was read or changed.
- Company DEMO, books in UGX. Till currencies: USD with a buy and a sell rate (4,500 / 4,600 at the start, moved
  twice during the check) and SSP with one rate (1.2). Notes for the three currencies, a drawer account per currency
  on the register, a safe and a bank account held in USD.
- The ADR writes its examples for a company with books in SSP. Here the books are in UGX, so the examples were run
  with the ADR's rates and amounts and with UGX and SSP in each other's place.
- Signed in as the seeded cashier (by PIN at the till), the seeded manager, the administrator and a second
  administrator (for the approval of a rate). The cashier has the cashier role as seeded, not more.
- A scripted Chromium at desktop size drove the screens; every result below was read from the screen and from the
  answer of the request the screen sent.

## Flows

| # | Flow | Result |
|---|---|---|
| 1 | Example B, cafe till: bill 100,000, a 100 USD note | 4 taps (currency, note, suggested change, settle). Change "USD 76 + UGX 400". The receipt prints the tender with its rate and the change per currency |
| 2 | Example A, cafe till: 10 USD + 20,000 SSP + 40,000 UGX on a bill of 100,000 | 9 taps. Change UGX 9,000. The receipt lists the three tenders, each with its rate |
| 3 | The rate changes while the payment screen is open | The sale is refused with the reason, the entered tenders are cleared, the screen shows the new rate, the second attempt settles |
| 4 | Change the drawer cannot give | Suggestions stop at what each drawer holds. A typed amount above it shows "The SSP drawer does not hold that much." and blocks Settle |
| 5 | Example C, the sale: 25 USD at 4,500 on a bill of 100,000 | 3 taps, change UGX 12,500 |
| 6 | Example C, the three refunds after the rate moved to 4,700 / 4,800 (manager, Returns page) | Original currency at the original rate: "Hand back USD 22 + UGX 1,000". Original currency at today's rate: "Hand back USD 20 + UGX 4,000". Company currency: UGX 100,000 |
| 7 | Bank payment into the account held in USD | "Amount to charge (USD)": USD 20.83 = UGX 99,984 at the rate shown; the rest of UGX 16 in cash |
| 8 | Safe drop of USD 20 to the USD safe (manager's approval), bank deposit of SSP 5,000 into a UGX bank account with the amount the bank credited, cash in of USD 10 from the USD safe | All recorded; the drawer's trail lists each with a running total per currency |
| 9 | X report during the shift (manager) | A row per drawer of another currency that adds up on screen: USD float 93, collected 50, change 28, refunds 0, cash in 10, cash out 5, expected 120 |
| 10 | Close of the shift, cafe till: UGX 507,616, SSP 5,000, USD 31 against 32 expected | The count does not go on while a currency is uncounted. Closed with a reason; USD 1 short is posted at the drawer's carrying value |
| 11 | Next shift opens | The opening screen shows what each drawer holds (USD 31, SSP 5,000) and offers only accounts in UGX as the source of a float |
| 12 | Retail till (blind count is on by default there): bill 100,000, a 50 USD note | 4 taps. Change "USD 28 + UGX 2,800" |
| 13 | Retail till, blind: a suggestion above what the drawer holds | The till is not told what a drawer holds, so the server refuses and names the currency, not the amount. The same sale settles on the next attempt |
| 14 | Amharic | Payment screen and shift screens are translated; amounts read "USD 8 + UGX 800" |
| 15 | Arabic | The page runs right to left; amounts, rates and currency codes stay left to right. A sale and a blind close of the shift with a note-by-note count were completed in Arabic |
| 16 | Set-up (administrator): till currencies, rates, switches, refund policies, notes | A rate entered with approval on waits ("It takes effect once another person approves it"); the person who entered it gets no Approve button; a second person approves it and the card shows it in force. A sell rate below the buy rate is refused |
| 17 | Registers page and payment modes page | A drawer account per currency per register; a mode on an account in another currency carries its currency |
| 18 | Register page (manager) | A drawer of another currency is stated in its own currency (USD 93 at the start, 50 received, 120 expected, 120 in the ledger); its movements are listed in the order they happened, each with the running total |
| 19 | Close of a shift on the retail till, counted blind, with one dollar too many | The count screens show no expected amount. The result screen stays, says "UGX cash balanced", lists "USD · expected 141" against "USD 142 +1" and that a manager will review it. The closing statement prints a block per drawer |

After the last shift the read-only report `GET /pos/reports/currency-reconciliation` answered `ok: true` (2 drawers,
14 shift rows from 7 shifts, 14 payments and 2 refunds checked, none failing) and
`GET /reports/accounting/integrity/live` answered `ok: true` for all 30 checks, I29 `currency_drawers` among them.

## Faults found and fixed in this phase

| # | Fault | Fix | Test |
|---|---|---|---|
| 1 | A sale refused for a till-currency reason at a table or an order (rate changed, drawer short) could not be sent again: the next attempt was taken for a repeat of the first | The checks run before anything is locked or written (`PosInvoiceService.preflightTill`), so the refusal says it may be sent again | `PosTillCurrencySaleIT.refusedSaleMayBeSentAgain` |
| 2 | The till let the cashier ask for change a drawer does not hold and only the server refused | The payment screen warns and blocks Settle | `currency-drawers.test.ts` |
| 3 | The choice of how a refund is paid out sat in a dialog that no till opens | The choice is on the Returns page; `GET /returns/invoices/{id}` names the currencies the sale was paid in | `PosTillCurrencySaleIT` (refund policies) |
| 4 | The close of a shift went on to the review with a currency uncounted and stopped only at the last button | The Review button stops and says which currency is missing | `currency-drawers.test.ts` |
| 5 | Cash in and cash out offered accounts the server refuses for the chosen currency | The list follows the currency of the drawer | `currency-drawers.test.ts` |
| 6 | The trail of a drawer listed the change before the sale it belongs to | Order by time, sale first | `PosTillCurrencySaleIT.changeAtTheSellRate` |
| 7 | The opening screen offered an account held in another currency as the source of the float in the company's currency | `GET /pos/payment-accounts` names the currency; the screen leaves such accounts out | `PosTillShiftCurrencyIT.dialogsAreToldOfEachCurrency` |
| 8 | A wallet or bank account held in another currency was asked for at the close of a shift, valued in the company's currency, which no cashier can compare with what the provider shows | Such an account is not counted in the shift (it is reconciled in Cash and Banks) | `PosTillShiftCurrencyIT.dialogsAreToldOfEachCurrency`, `shift-tracked-accounts.test.ts` |
| 9 | The X and Z report row of a drawer did not add up on screen: cash in and cash out were missing | Two more columns | screen check |
| 10 | The register page stated a drawer of another currency in the company's currency | Stated in its own currency | screen check |
| 11 | The set-up card showed a rate up to 30 seconds old after another person approved one | The card and the history read again each time they open | screen check |
| 12 | The result screen of a closed shift disappeared a moment after the close, so its figures and the closing statement were never seen | The screen stays until the cashier closes it | screen check |
| 13 | The close did not answer what the drawers of other currencies were counted at, so the result screen and the closing statement had nothing to show for them | `POST /cash-sessions/close` and `force-close` answer `currencies[]`. With a currency over or short the screen says which cash balanced and no longer praises an exact count | `PosTillShiftCurrencyIT` (over and short) |
| 14 | A refused change told any caller what the drawer holds, also a cashier who counts blind | Such a cashier is told only that the drawer does not hold that much | `PosTillCurrencySaleIT.blindCashierIsNotToldWhatTheDrawerHolds` |

Four step lines of the close-shift dialog were in English in every language; they now have Amharic and Arabic texts.

One more fault was found by the web test suite in CI, not by this check, which ran on a device in the company's
own time zone: the start time of a rate typed on the set-up card was sent as the device's time. It is now sent as
the instant that time means on the company's clock (ADR-S105; `company-day-guard.test.ts`).

## Console

A shift from opening to closing with a sale in another currency in between logs no error. The errors seen during
the check were answers the screen expects and shows to the user: the refusals of flows 3, 4 and 13 (400 or 409 on the settle request), and the X and Z report tabs opened while
no shift is open (404 and 400 with the reason on screen).

## Limits

- One browser engine at desktop size, driven by a script. Phones and tablets, a real cash drawer, a receipt printer
  and a customer display were not part of this check; the receipt was read as text.
- Selling offline with another currency and the handover between two cashiers were not driven in the browser. Both
  are covered by integration tests (`PosTillCurrencyReconciliationIT.aReplayedSaleIsOneSale`,
  `PosTillShiftCurrencyIT`).
- Tigrinya, Luganda and Swahili show the new phrases in English until they are translated.
- On the register page a safe or a bank account held in another currency that is not a drawer of the shift is
  still stated at its value in the company's currency.
- The Android till does not take other currencies yet (planned separately).

## Points for the owner

1. A wallet or bank account held in another currency is left out of the shift's check of provider balances. Counting
   it in the shift, in its own currency, is a later step.
2. A bank or mobile payment in another currency rarely covers a bill to the unit: flow 7 leaves UGX 16 to be paid
   in the company's currency. The till shows the rest; it does not round it away.
3. A refused sale that may be sent again stays in the till's list of failed sales for review, as every refusal of
   that kind does today.
4. On a till that counts blind, a suggested change can be refused because the till is not told what a drawer holds.
5. The retail till closes blind by default; the cafe till does not. The currency screens follow that setting.

## Tests that ran for this phase

Backend (`fastTest` on a fresh database, run again after each round of fixes; the last round is the one that
counts): `PosTillCurrencySaleIT` (14), `PosTillShiftCurrencyIT` (8), `PosTillCurrencyReconciliationIT` (5),
`PosMoneyIT` (8), `PosTillW3IT` (4), `PosBlindCloseAndLedgerReportIT` (3), `PosSaleIT` (14), `PosResilienceW6IT` (8):
64 tests, none failing. The first round also ran `PosFlows2IT`, `PosMenuIT` and `SalesReturnsIT`. Web: `tsc`,
`eslint` on the changed files, `currency-drawers.test.ts`, `shift-tracked-accounts.test.ts`, `till-currency.test.ts`
(43 tests), the phrase check, and after the last fix the whole web suite (79 files, 656 tests). The architecture and
module-boundary suites (8 tests) pass. The full backend build was not run locally; CI runs it on push.
