# ADR-S113 — The cashier chooses the price list of a sale

- Status: **accepted** (owner, 2026-12-29: the plan was approved with five safeguards, all of them below). Built in one pull request
- Builds on: [ADR-S011](ADR-S011-sales-o2c.md) (price lists and their rules), [ADR-S022](ADR-S022-central-credit-and-pricing.md) (one
  pricing engine), [ADR-S072](ADR-S072-pos-variant-and-posting-integrity.md) (an offline sale is never refused),
  [ADR-S083](ADR-S083-offline-hybrid.md) (offline tills), [ADR-S098](ADR-S098-pos-modes-capabilities.md) (what a till can do, per mode)
- Migration: **V887_10** ([registry](migration-registry.md))
- Extension: no NestJS counterpart. New routes and request fields are additive. A till that sends no list has the prices of before, and keeps
  the rules of section 9
- Contract: [`docs/spec/pos-retail.md`](../spec/pos-retail.md), "Price lists"; [`docs/spec/sync.md`](../spec/sync.md), "Price lists at the till"

## Context

A shop sells the same goods at several prices: retail over the counter, wholesale to shops that buy by the crate, a price of its own for a
large customer. The pricing engine has always been able to do that: any number of lists, each with prices per product, variant, category,
quantity, unit and date, and a list per customer or per customer category. At the till none of it could be chosen. A cashier who wanted to
sell at wholesale prices to somebody without that list had to type every price.

What was missing were the buttons, and above all the rules around them: who may use a list, what the sale says about it afterwards, a
smallest margin at the till, reports per list, and a PIN that is also asked while there is no connection.

## Owner decisions (2026-12-29)

| Case | Manager's PIN |
|---|---|
| A customer who has the list (their own, or the one of their category) | No |
| Any other registered customer, and the walk-in customer | **Yes** |
| The default list, for a customer with a better one | No, the price is higher |
| A line below the smallest margin the company has set | **Yes**, with a reason |
| A price typed by hand, a discount above the limit | Yes, as before |

And five safeguards: prices stay exactly as they are when nobody chooses a list; an approval given without a connection is what a till
reports, not proof; margins are counted on what a line really brings in; a price typed by hand is never overwritten; a parked sale keeps its
customer, list, prices and approval, and is checked again at the payment.

**The program knows no list by its name.** Which lists a till offers, which is the default and which a customer has are data. VIP,
Distributor or Government need no change of the program; the tests use a list called "Government" to keep it that way.

## Decision

### 1. The list of a sale

- `Order.pricelistId` is the list **chosen by hand**. Empty: the sale is priced as always. Picking the list the sale has anyway chooses nothing.
- `Invoice.pricelistId` is the list **in force** when the sale was billed, chosen or not. It is written for till sales of a company whose tills
  use price lists, and is what the reports read. A parked sale that the back office bills keeps the list that was chosen for it.
- A cashier may choose the default list and every list ticked *Offer at the till* (`Pricelist.tillSelectable`, off for every list until somebody
  ticks it) that is active, valid on that day, in the company's currency, not made for one customer site, and of the till's branch when it
  has a branch. Anything else is refused before a price is made. An order saved without a shift is checked for the till that takes its payment.
- A customer's own list that is not ticked still prices their sales, and the till shows its name. It cannot be chosen for anybody else.

### 2. Prices

- The chosen list is one optional input of the engine (`PriceQuery.pricelistId`). Without it the engine takes the same path as before.
- It goes in front of all other lists, in the order the company has set. Prices agreed with a customer (agreements, customer rules) and
  promotions stay in front of it where the company has them in front.
- The customer's own list and the one of their category do not price a sale for which another list was chosen. A product that is not on the
  chosen list has the price of the default list, else the catalogue price.
- Quantity prices, units, variants and dates are those of the chosen list.

### 3. A price typed by hand stays

Choosing another list prices all lines again except those with a typed price, and the till says how many it kept. The order remembers that a
price was typed: by its reason (`OrderItem.priceOverrideReason`), also when it happens to equal the price of the list, and by the list's price
next to it (`originalUnitPrice`) when it does not. A manager approves a typed price that differs. One that equals the list's own is no
exception to it, so it is judged like the list's: for the customer who pays, and at today's price.

### 4. Who may choose a list

- "Needs no manager" has one meaning: the chosen list is among those the customer's sales have by themselves (their own, the one of their
  category, the default one). The walk-in customer is nobody, whatever list that record carries.
- Everything else needs the right `pos:price_override`. Who holds it at the till decides for themselves and is recorded as the approver; anybody
  else needs a manager with that right and `pos:override` (approval kind `price_list`).
- The rule stands where every bill is made, not on the screen: checkout, settling an order or a table, billing an order, split bills.
- The customer that counts is the one **on the bill**. A payment that names another customer than the saved sale is judged, and priced, for that one.
- One approval covers everything a sale needs. There is one question on the way to the payment, not one per rule.

### 5. What an approval stands for

- A manager approves a sale as it stands: list, customer, lines with quantity, price and discount, which prices were typed, and the discount
  of the whole sale. Together that is the fingerprint of the approval (`PosSaleApproval`, rows are only ever added).
- It is kept with the parked order (`POST /pos/orders/{id}/approval`). An unchanged sale is paid later, also by a colleague, without a second
  PIN. Any change asks again. A note, a serial number or a reason is no change: the approval is about goods, prices and discounts.
- **One approval pays for one sale.** A checkout may take the place of the parked order and bring its approval along, once: the approval is
  written to the new order as carried over (`carriedFromId`, unique), in the transaction of the bill, and is used up by that. Of several
  payments at once the first one gets it, and the others ask for a PIN. Who approved a typed price is written on the lines
  (`OrderItem.priceOverrideBy`) in that transaction too, so an order whose bill is refused does not count as approved.
- At the payment the server checks again: the manager is still active and still has the rights, the list is still valid, the prices are
  still today's. A price that changed gives the cashier the new total before anything is taken.
- The newest approval counts alone, so each question asks for everything the sale needs at that moment.

### 6. The smallest margin

- The tills keep to the margin floors that quotations and orders already have (Sales → *Margin Floors*). A line is judged after its quantity
  price, its discount and its share of the discount of the sale, without tax, against what its stock costs, in the company's own currency.
  These are the figures of the below-cost check, so the two can never disagree.
- The margin is a percent of the price: goods that cost 9,000 need 10,000 for a margin of 10 %.
- It has a switch of its own, off by default (`retail.minimumMarginRequiresApproval`), and is asked of whoever is at the till, a manager too,
  because a reason is needed.
- The till is told which lines are too low, never by how much: that would tell what the goods cost.

### 7. Without a connection

- A registered till prices with the lists it has synced and checks a PIN against the staff list it holds, with the same rights as the server. The
  PIN is neither stored nor sent.
- **The server cannot know that a PIN was typed.** It knows which till sent the sale, because each till has its own key. So the approval is kept
  as `till_reported`, with till, operation, manager, cashier, kinds, reason, time and whether that manager had the rights when the sale arrived.
  It is never written where a checked approval is written, and it never stands for another payment.
- The sale cannot be refused afterwards: the customer has paid. What is wrong with it opens an item in *Offline sales review* (kind
  `till_approval`): nobody approved the list, the PIN could not be verified, the manager may not approve that, the list is no longer offered, or it
  was not valid on the day of the sale (then the sale is priced without it).
- The day that counts for a chosen list is the day of the sale, not the day it arrives. A list that was switched off or deleted in between
  still prices the sale, because the customer paid by it; the review item says that it is not offered any more. A sale without a chosen list
  is priced on the day it arrives, as before, and `Invoice.pricelistId` names the list of that day.
- An approval the server keeps with the parked sale counts there too. The till names it once more: should a price of the list have changed
  before the sale arrives, the approval on the server is for another price, and the till's word is all there is.
- A change to the rights of a role sends everybody who has it to the tills again, so that a till asks the managers of today.
- A sale that a branch server passes on is recorded under the till that made it.
- Once a till has its connection back, its own approval no longer counts for a new payment: the server asks for the PIN.
- Costs never go to a till, so it cannot check the smallest margin. Such a sale is recorded and reported as not approved.
- A till without the synced tick (an older server) offers no lists while it is offline.

### 8. The reports

- *Sales by Price List* (`GET /pos/reports/price-list-sales`): each sale with a list, its till, cashier and customer, whether the list was chosen by
  hand, who approved it, and whether the server checked that or a till reports it.
- Whether an approval was needed cannot be found out later, because customers get and lose their lists. So a bill that needed one says so itself: an
  audit row `price_list_approval`, written in the transaction of the bill. A bill without it needed nobody.
- *Profit & Loss* adds sales, cost and profit up by list, in the same read as its totals. Older sales, sales without a list and goods brought back
  without a receipt are in a row of their own, so the lists always add up to the total.
- A refund counts on its own day in *Profit & Loss*, and with its sale in *Sales by Price List*. Over a period in which goods of an earlier sale
  came back, the two therefore differ by that refund.

### 9. What holds without a chosen list too

These rules go by what an order was priced for, and hold whatever till saved it. The first two need the capability `pricelists`.

- **Nobody pays by the prices of somebody else.** An order that was priced for a registered customer is priced again when another one pays it,
  and is not billed below what that one pays today: 400 with the new prices, as for a price that changed.
- **Moved items keep their prices, so they only move where these are right:** to an order with the same list in force, whose customer would not
  pay more for them. Else 409. The customer is made the same on both orders first. An order with a chosen list is checked when it is paid.
- **A typed price stays one** on a split bill and on an order that items are moved to. Its payment asks for the approval of a changed price.
- **Lines are saved with the prices of the customer and the list the order has at that moment.** When another till changed either in between: 409
  "Order was modified by someone else. Reload and retry."

## What the parts are

| Part | Where |
|---|---|
| Prices | `SalesPricingEngine` (`withChosenList`), behind the `PricingEngine` port, so that POS does not depend on sales |
| The list of a sale, and what a till may show | `PosPriceLists` |
| Who has to approve | `PricingPolicy.assertPriceList` |
| Approvals, kept, used up and reported | `PosSaleApprovals`, table `PosSaleApproval` |
| Orders paid by another customer, moved items | `PosOrdersService.assertPricesStand`, `assertMayMove` |
| The smallest margin | `PosBelowCost`, `PricingEngine.smallestMargin` |
| Reports | `PosControlReportsService.priceListSales`, `TillProfitReport` |
| The till | `PriceListSwitch.tsx`, `till-price-lists.ts`, `sale-approval.ts`, `offline-quote.ts`, `lib/offline/session.ts` |

## Limits, known and accepted

- **A customer's name can be borrowed.** A cashier could pick a wholesale customer for somebody else and avoid the PIN. The report shows every such
  sale with its cashier and customer. Who may add or change customers is a right of its own.
- A sale that is changed and then changed back to exactly what was approved has its approval again: it is the same sale.
- A split bill keeps the prices of the order it is taken from; it is not priced again when it is paid, and needs an approval of its own. The
  orders a table is split into, and the one that items were moved to, are priced again like any other.
- A company without a default list cannot switch a customer with an own list to normal prices: there is no list to choose for that.
- Rules of a list for one customer category, promotions, agreements and prices worked out from the cost stay the server's while a till is offline.
  So do an order of the price rules that the company set itself, and a customer's own list that belongs to another branch. A difference is noted on
  the sale, as before.
- Rules for the deliveries to one zone price no till sale, with or without a connection, because a till sale names no place.
- A sale made offline in a fiscal period that is closed by now is dated again by a supervisor. It is judged by its new day, like its prices: a
  list that has ended since is left out.
- Where the company's own order of the price rules leaves out the default list, that list is one to approve like any other.
- Should the server stop between writing an offline sale and its review item, the item is not made. The approval row and the report still show it.
- The discount limits of the company come to a till with its settings, not as a synced table of their own.
- A list of one branch goes by the branch of the shift. An order that is saved and billed without a shift goes by the branch it names.
- An offline sale that a branch server passed on, and that a supervisor sends again after it was refused, is recorded under the branch server.

## Not part of this

The Android till (it has no price lists), the café till, the name of the list on the receipt, returns without a receipt, and the order and invoice
screens of the back office.

## Alternatives rejected

- **Two prices per product, retail and wholesale.** Simple for two lists, and a dead end at the third.
- **A list per till or per cashier.** The same cashier serves both kinds of customers, often one after the other.
- **An own approval window per rule.** Three questions for one sale teach people to type the PIN without reading.
- **Signing offline approvals.** The till would hold the key, so the signature would prove the till and not the person. The till is known already.

## Tests

`PosPriceListIT`, `PosPriceListApprovalIT`, `PosPriceListOfflineIT`, `PosPriceListReportIT`, `PosPriceListDatabaseIT`, `PosSmallestMarginIT`,
`PosSaleApprovalsTest`, `TillProfitIT`, `SyncOfflineTillIT`; web `till-price-lists`, `cart-price-list`, `sale-approval`, `till-approval`,
`offline-quote`, `session`, `report-approval`, `till-offer`. Same prices with and without a connection: `contract-tests/sync-protocol/parity/till-prices.json`.
The pricing suites of before (`SalesPricingIT`, `CentralPricingIT`, `SalesPricingToolsIT`, `VariantPricingIT`, `PriceListIT`, `PosRetailIT`,
`PosRetailShopDayIT`, `PosBelowCostIT`) pass without an edit.
