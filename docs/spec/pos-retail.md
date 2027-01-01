# POS retail readiness (R-series) — contract

Source: `docs/audits/2026-12-01-pos-retail-readiness.md`. Owner decision 2026-12-01: fix every finding; make EFRIS,
cash rounding, serial/lot capture and the missing retail features configurable; where something is not configurable,
use the recommended option. All settings live in the `pos` module config (`GET/PATCH /pos/settings`), under `retail`,
except where noted. Partial `retail` patches merge into the stored object (like `serviceCharge`).

## Settings (`GET /pos/settings` → `retail`, defaults shown)

```jsonc
"retail": {
  "cashRounding": { "increment": 0, "mode": "nearest", "appliesTo": "cash" }, // increment 0 = off; mode nearest|down|up; appliesTo cash|all
  "serialCapture": "prompt",         // off | prompt | required  (serial-tracked products)
  "lotCapture": "auto",              // auto (FEFO by the stock engine) | prompt (till picks the lot)
  "expiredStock": "warn",            // allow | warn | block  (at the till, batch-tracked products)
  "scaleBarcode": { "enabled": false, "prefixes": ["20","21","22","23","24","25","26","27","28","29"],
                    "itemDigits": 5, "valueDigits": 5, "valueType": "weight", "valueDecimals": 3 },
  "returnWindowDays": null,          // null = no limit
  "refundToStoreCredit": true,       // the refund dialog may refund to store credit (exchange flow)
  "noSaleRequiresApproval": false,   // a "no sale" drawer opening needs a manager PIN
  "belowCostRequiresApproval": false, // a line below what it costs needs a manager PIN and a reason
  "minimumMarginRequiresApproval": false, // and so does a line that earns less than the smallest margin (margin floors)
  "autoPrintReceipt": false,         // print the receipt as soon as a sale settles
  "taxExemptCustomers": true,        // a customer flagged taxExempt buys without output tax
  "noReceiptReturns": "store_credit", // off | store_credit (refund as store credit only) | any (cash or store credit)
  "removalsRequireApproval": false,  // items leave a saved sale, and a parked sale is given up, only with a manager PIN
  "idleLockMinutes": null,           // 1-240: the till asks for the PIN again after that long without a touch; null = never
  "registeredTillsOnly": false       // only a device registered under Point of Sale > Devices takes payments
}
```
See "Controls at the till" for the last three.

New capability keys (ADR-S098 profile, org-overridable): `priceOverride` (retail on), `pricelists` (retail on).
Retail profile: `blindClose` now on by default (recommended for a counter shop).

Currency rounding is NOT configurable: every POS bill total and every refund is rounded to the currency's decimals
(UGX 0). The difference goes on a `rounding` bill line (`InvoiceItem.lineKind = 'rounding'`, the shared account
"Rounding Differences" `ROUNDING` / mapping `rounding`, created on first use). Cash rounding (when `increment > 0`) uses
the same line: see "Cash rounding".

## Quote / checkout / settle

- `POST /pos/orders/quote` and the checkout quote answer adds
  `rounding: { amount, increment, mode, appliesTo, total, cashTotal, cashAdjustment }`. The quote takes `partnerId`.
  `total` already includes currency rounding; `cashTotal` = the total when all of it is paid in cash (= total when off).
  A settle/checkout whose tenders include cash (or `paymentMethod` cash) is invoiced at what the other tenders pay plus
  the rounded cash; `expectedTotal` may be the quote's total or the total that applies.
- Line fields (checkout lines and order lines): `serialNumbers: string[]`, `lotId: string`,
  `overridePrice: number` + `priceOverrideReason: string` (needs `priceOverride` capability; manager approval with the
  bill's `overrideById`/`overridePin`, kind `price_change`, unless the caller holds `pos:price_override`).
  Errors: 403 "Price changes are turned off for this till", 400 "A reason is required to change the price",
  400 "The new price must be zero or more", 403 "This price change requires manager approval and PIN". A bill's one
  transaction-bound approval granted for `discount` also covers `price_change` (and back) when the same manager holds
  that right. The order line keeps `originalUnitPrice`, `priceOverrideReason`, `priceOverrideBy` (V766).
  `POST /pos/override/verify` accepts `overrideKind: price_change`.
- Serial / lot capture (checked before payment, never on an offline replay; V766 stores them on the order line, the
  stock issue takes exactly the scanned serials and draws the picked lot first):
  `serialCapture = required` → 400 "Scan the serial number of each unit of {name} ({n} needed, {m} scanned)";
  scanned serials must be `in_stock` at the till's location → 400 "Serial number(s) not in stock at this till: …";
  400 "More serial numbers than units of {name}"; `lotId` must be a lot of the product → 400 "The picked lot does not
  belong to {name}". `expiredStock = block` → 400 "The picked lot of {name} has expired and cannot be sold" /
  "Only {n} unexpired unit(s) of {name} in stock; expired stock cannot be sold" (only when expired stock is on hand there).
- Checkout: `replacesOrderId` — the open, unbilled server order this sale replaces (an order-backed retail cart that
  had to be sold through the offline checkout). The order is cancelled once the sale is booked ("Sold as <invoice>"). An
  order that is already paid refuses the sale before anything is written: 400 "This order is already billed as <invoice>.
  Check that sale before you take the payment again."
- Offline replay never refuses a discount for a missing reason/approval: the sale is kept, the note gets
  "Offline discount without approval" and an audit row `offline_discount_unapproved` is written.

## Lookup — `GET /pos/lookup?sku=<code>`
Array (≤5), exact matches first. Each row: product/menu fields as before plus
`match` (`sku|barcode|code|variant|packaging|scale`), and when relevant `variantId`, `variant {id,name,sku,barcode,price}`,
`packaging {id,name,quantity}` (quantity in the product's base unit), `scale {quantity?|price?}`,
`expiry {nearest, expiredOnHand, sellableOnHand}` for batch-tracked products, `serialTracking`.
`%` / `_` are literals. Variant and packaging barcodes are searched.

## Which unit is sold (owner decision 2026-12-31)
Some goods are sold by the piece, the packet and the carton. `Product.askUnitAtTill` (V887_15, off for every product; the
tick box *Ask at the till which unit is sold* in the card *Pack Sizes & Extra Units* of the product page) makes the shop
till ask: a tap on the product, its name in the search box or its own barcode opens a window with a number (1 to begin
with) and one button for each unit, with its price in the company's currency and as cash in each other currency of the till.

- **Units offered**: the unit the product is sold in, the stock unit and every active unit ticked under *Sell*, when it is
  a whole number of the unit the product is sold in. With fewer than two there is no question. To sell single pieces the
  product has to be counted in pieces.
- **What goes on the sale is always the unit the product is sold in**: a packet of 20 is a line of 20 pieces, so stock and
  returns stay in pieces, and full packs have the pack price by the rule of ADR-S115. The same goods cost the same whichever
  button was pressed. A packet and three single ones share a line, with "1 × Packet + 3 × Piece" under its name.
- **A pack barcode, or a label of the scale, says itself how much is sold** and opens no window.
- The window says what the till works out (`estimatePrice`, on the price list of the sale); the quote of the server has the
  last word, as for the tiles. A scan while the window is open is refused, as with every window of the till.
- It works without a connection: the tick box comes with the synced products, the units with `uomConversions`.
  A browser that is no registered till has only its product list: it prices full packs from that (`catalogueTill`), for every
  product. Before, it charged them as single ones without a connection.
- `GET /pos/catalog/products` and `/pos/catalog/resolve-barcode` send `askUnitAtTill`, and `pack` on each of `units[]`
  (full ones have the pack price), as the synced units do.

Not included: products with sizes, the restaurant till, the Android till, and packs on the printed receipt (it says how many
pieces were sold).

## Line voids — `POST /pos/line-voids` (pos:checkout, `Idempotency-Key`, 200 like every keyed POS route)
Body `{ orderId?, cashSessionId?, reason, lines: [{productId?, variantId?, menuItemId?, description, quantity, unitPrice}],
approvedById?, occurredAt? }` → `{ recorded: n }`. Audit + loss-prevention record of lines removed from a cart before
they were billed. Sync op `pos.line_void` (same payload) for offline tills.

## Loyalty / store credit
- `POST /pos/loyalty/earn` needs `partner:update` (back-office adjustment); points are earned by the server at settle.
- A refund reverses the earned points pro rata.
- `POST /pos/loyalty/redeem` converts the points into store credit (answer adds `storeCreditBalance`); the sale then
  takes a `store_credit` tender.
- `POST /pos/invoices/:id/refund` accepts `refundTo: original|store_credit`.

## No sale
With `retail.noSaleRequiresApproval`, `POST /pos/cash-drawer/openings` with `reason: no_sale` needs the caller's
`pos:override`, or `overrideById` + `overridePin` (approval kind `no_sale`, approver right `pos:override`):
403 "Opening the drawer without a sale requires manager approval and PIN". The approver is stored in
`CashDrawerOpening.approvedById` (V766). The sync op `cash_drawer.open` takes `approvedById` + `managerPin`; an offline
replay is never refused (note "Offline no-sale without approval").

## Controls at the till (2026-12-30; every switch is off until the company turns it on)
- **Removed items** (`removalsRequireApproval`, counter shop and retail only). `PUT /pos/orders/{id}/items` that leaves
  items out needs `removalApprovedById` + `removalPin`; `DELETE /pos/orders/{id}/items/{itemId}`,
  `POST /pos/orders/{id}/cancel` and `DELETE /pos/holds/{id}` need `overrideById` + `overridePin`. Approval kind `void`:
  the manager holds `pos:override` and `pos:void`. Without one: 403 "A manager approval and PIN are required to …".
  Audit kind `items_removed`. What a till recorded without a connection is not asked about again. The till asks at once
  for a removed line, and with the next save for a lowered quantity; when the manager says no, the items come back.
- **Refused sales given up.** `POST /pos/override/discard-refused-sale` (`pos:checkout`; `operationKey`, `reason`,
  `managerId`, `pin`, and what the sale was) checks the manager (kind `discard_sale`, right `pos:override`) and writes the
  audit entry. The till deletes its copy only after that answer, so it needs a connection.
- **Registered tills only** (`registeredTillsOnly`). The writes of the till carry `X-Device-Token`. A payment from a
  device that is not registered: 403 "This device is not a registered till, so it cannot take payments. …". The switch
  cannot be turned on while no device is registered (400).
- **Idle lock** (`idleLockMinutes`). The till goes back to the PIN window; the cart stays with its cashier. It does not
  lock while a payment, an approval, a hand-over or the end of the shift is open.
- **PINs.** A new PIN that is one digit repeated or digits in a row (1234, 4321) is refused (400 "This PIN is too easy
  to guess. …"). PINs in use stay valid.
- **Own refund.** The separation-of-duties pair `pos_refund_approval` ("Refund at the till", off by default): the person
  who gives the refund cannot approve it (403).
- **An unpaid bill.** When the order in the cart was billed on another till and something is still owed, the till names
  the bill and the amount.

## Cash rounding (owner decision 2026-12-23: only cash, and seen in the books)
With `retail.cashRounding.increment` (100 for UGX) and `appliesTo: cash`:

- **A sale.** Only what is paid in cash is rounded. 12,833 is 12,800 in cash and 12,833 by mobile money, card, credit or
  store credit. Paid 5,025 by mobile money, the other 7,808 are 7,800 in cash and the bill is 12,825. Before, the bill was
  rounded as a whole once any cash was in it, which left 7,775 to pay in coins. An amount is never rounded down to nothing.
- **A refund.** What goes back in cash is rounded the same way, once for the whole refund; mobile money goes back to
  the shilling, store credit too. The last goods of a bill take exactly what is left of it, so a sale taken back whole
  gives back what was paid. A return without a receipt paid in cash is rounded as well.
- **The rounding line is no item.** A return that names every item gets the rounding of the bill with the last of them.
  A bill rounded down could not be refunded whole at all ("Refund exceeds remaining invoice value"), one rounded up stayed
  open for the difference unless the line was named, and *Return everything* could not restock.
  `GET /returns/invoices/{id}` → `lines[].lineKind` (`rounding`, `service_charge`; left out for goods) lets the screen
  leave it out. Things that were free and goods worth less than the rounding do not hold the refund of the others up either
  (2026-12-24; [pos.md](pos.md), "On the server, for the web till and the return screen as well").
- **The ledger.** The difference is on "Rounding Differences" in the entry of the sale or the refund, untaxed. The bill,
  its payment, the drawer, the X and Z report and the ledger carry the same amounts. The revenue taken back by a refund
  (X/Z report, sales summary, till-to-ledger reconciliation) includes what it was rounded by, as the revenue of a sale
  does; a partly returned bill showed a difference of up to one unit there.
- **On the till** the payment window shows the rounded amount as the total due while *Cash* is chosen, the exact amount for
  the other ways to pay, and below it the bill, its cash and what is rounded. The receipt has a row for it.
- **Without a connection** the till rounds by the setting. A device that does not round (an Android till of before
  2026-12-24) is booked at the cash it took: no price difference is noted, and nothing is left owing. An Android till that
  rounds says by which rule, and its sales and refunds are booked by it when the company has changed the setting since
  ([sync.md](sync.md), `cashRounding`).
- **Money in another currency** counts at its value, like mobile money; the cash next to it, the change and a refund in the
  company's currency are rounded (all refunds of a bill together to no more than its cash, rounded once), and so are the
  shares of a split bill
  ([pos.md](pos.md), "Cash rounding next to another currency").
- **A later payment of a sale on account.** The bill was posted to the shilling. The cash that closes it is a round amount
  (39,285 is closed with 39,300), and the difference goes to "Rounding Differences" with the payment. The exact amount is
  still taken, and a part of the bill is any amount ([pos.md](pos.md), "The report of other currencies, and old credit
  bills").
- Not rounded: payments on a customer tab and of a repair.

## Selling below cost (owner decision 2026-12-23; needs `retail.belowCostRequiresApproval`)
A line that brings in less than its goods cost is sold only with a manager's approval **and** a reason, and the sale
keeps both. Off by default: a company that does not switch it on sells as before, and nothing below is in any answer.

- **What is judged.** Each line on its own, so that a good line does not hide a bad one: what it brings in after every
  discount and without tax, against what its stock costs now at the till's stock location (the standard cost, the unit
  cost of a named serial or lot, else the running average there, the last receipt, the product's cost price). A line sold
  in a carton is compared with the cost of the carton; a combo, a menu item and its extras with the stock they take. A
  price list, a promotion, a changed price, a discount and a low shelf price all count alike. A difference under 0.1 % of
  the cost, or under the smallest unit of the currency, is rounding and passes. A line without a known cost passes, and
  so do rentals, repairs and fees.
- **Who approves.** `overrideById` + `overridePin` (or the transaction-bound `approvalToken`), kind `below_cost`, right
  `pos:price_override` next to `pos:override`. A manager who sells is asked too, and answers with their own PIN. One
  approval covers everything the sale needs: its discount, its changed prices and its lines below cost.
- **The reason** is `belowCostReason` (500 characters are kept) on `POST /pos/checkout`, `/pos/orders/{id}/settle`,
  `/pos/orders/{id}/invoice`, `/pos/tabs/{id}/settle` and `/pos/split-bills/{id}/settle`.
- **Refusals**, before anything is written: 403 "Selling below cost requires manager approval and PIN: {items}", then 400
  "A reason for selling below cost is required: {items}".
- **The quote** says which lines, never what they cost: `authority.belowCostLines` (numbers from 0, only when there are
  any). It takes `cashSessionId`, which says from what location the goods come.
- **The record** is an audit row of the invoice, written with it in one transaction: `kind: below_cost_sale`, the reason,
  who approved, who sold, and per line the quantity, the amount, the cost and the loss.
- **A sale made without a connection** is never refused. It is recorded with `approved: false` and what was missing
  (`problem`). This is also how a sale of the Android till arrives, which does not ask for the approval yet.
- **`GET /pos/reports/below-cost-sales`** (`pos:reports`; `fromDate`, `toDate`, `cashierId`, `search`): one row per line.
  `cost` and `loss` are null without `inventory_valuation:read`. On screen: POS Reports → *Sales Below Cost*.

A line above its cost can still earn too little: see the next section.

## Selling below the smallest margin (ADR-S113; needs `retail.minimumMarginRequiresApproval`)
The company sets its smallest margin under Sales → *Margin Floors* (`/sales/margin-floors`), where quotations and orders
of the back office have had it all along. With this switch the tills keep to it too: a line that earns less needs a
manager's approval and a reason. Off by default, whether the company has margin floors or not.

- **What is judged** is what "Selling below cost" judges, with the same cost and the same allowance for rounding: each
  line after its quantity price, its discount and its share of the sale's discount, without tax, in the company's own
  currency. The margin is a percent of that price: goods that cost 9,000 need 10,000 for a margin of 10 %.
- **Which margin**: the floor of the product, else of its category, else the one for everything; among these the one for
  the customer's category and for the branch of the till's shift first. A menu item and a combo have only the one for
  everything. Without a floor a line passes.
- **The approval is the one for below cost**: kind `below_cost`, `belowCostReason`, one PIN for everything the sale needs.
  A manager who sells is asked too, because the reason is needed.
- **A line below its cost is always called that.** With this switch alone it is asked for when a floor covers it.
- **Refusals**: 403 "Selling below cost or below the smallest margin requires manager approval and PIN: {items}", then
  400 "A reason for selling below cost or below the smallest margin is required: {items}". They hold the words of the
  refusal below cost on purpose, so that a page loaded before this version asks the right question.
- **The quote** names the lines in `authority.belowMarginLines` (numbers from 0, only when there are any); a line is in
  this list or in `belowCostLines`, never in both. The margin is not in the answer, for it would tell what the goods cost.
- **The record** has kind `below_margin_sale` when no line of the sale is below its cost; such a line carries
  `minMarginPercent` and no `loss`.
- **The report** `GET /pos/reports/below-cost-sales` lists both: `belowMargin` true, `loss` null and `minMarginPercent`
  for a line that only earned too little (null without `inventory_valuation:read`, like the cost).
- **Without a connection** the till cannot check it: costs are never sent to a till. The sale is kept, and recorded and
  listed as not approved.

## Price lists (ADR-S113; needs the capability `pricelists`)
The cashier chooses the price list of a sale on the retail till. How the rules came about is in
[ADR-S113](../adr/ADR-S113-till-price-lists.md). Answers only gain keys, and prices are those of before until somebody
chooses a list. A client that sends none (the Android till, the café till, an old page) goes on working; what holds for
it as well is under "Without a chosen list".

- **Which lists a till offers**: the default list and every one ticked *Offer at the till* under Sales → Pricelists
  (`Pricelist.tillSelectable`, `sales:pricing:manage`). It must be active, valid that day, in the company's currency,
  not made for one customer site, and of the branch of the till's shift when it has a branch. A site list cannot be
  ticked: 400 "A site pricelist cannot be offered at the till".
- **`GET /pos/catalog/price-lists?cashSessionId=`** (`pos:read`): `[{id, code, name, isDefault, offered,
  basePricelistId, validFrom, validTo, items}]`, the default list first; `[]` when there is nothing to choose. `offered:
  false` is a list that is only there because the percentages of another one are taken from it. `items` are the rules,
  for the prices on the tiles; a rule worked out from the cost has `value: null`.
- **`GET /pos/customers/{partnerId}/price-list`** (`pos:read`): `{id, name, ids}`, the list of this customer's sales
  when nobody chooses one, and all those a cashier may choose for them without a manager.
- **`pricelistId`** on `POST /pos/orders/quote`, `POST /pos/orders`, `PUT /pos/orders/{id}/items` and `POST
  /pos/checkout`: a list chosen by hand. On a saved order `null` goes back to the usual prices, and left out leaves the
  choice as it is. A payment of a saved order takes the list of the order. Refused before anything is priced: 400 "This
  price list cannot be used at this till. Choose another price list.", 403 "Price lists are turned off for this till".
- **Prices**: the chosen list stands in front of every other one, and the customer's own list does not count for that
  sale. Agreements, prices of one customer and promotions stay ahead where the company has them ahead. A product that is
  not on the list has the price of the default list, else the catalogue price. **A price typed by hand stays** when the
  list changes.
- **The quote** says `priceList {id, name, chosen, needsApproval, automaticId}`: the list in force, and the one the sale
  would have without a choice.
- **Saved orders** say `pricelistId`, `pricelistName` (null: nobody chose one) in the list of open orders and on resume;
  resume adds `saleApproval {managerId, managerName, kinds, reason, approvedAt}` when an approval stands for the order
  as it is.

**Who approves.** A list the customer has anyway (their own, the one of their category, the default one) needs nobody.
Any other one needs `pos:price_override` at the till, or a manager with that right and `pos:override`: approval kind
`price_list`, with the bill's `overrideById` + `overridePin` like the other kinds. 403 "This price list requires manager
approval and PIN". The walk-in customer has no list of their own. The rule holds wherever a bill is made, and the
customer that counts is the one on the bill.

**`POST /pos/orders/{id}/approval`** (`pos:checkout`, 201, 10 a minute): keeps an approval with a saved order that has a
chosen list. Body `{managerId?, pin?, kinds, reason?, expectedVersion}`; without `managerId` whoever is signed in
approves, who then holds every right it takes. `kinds`: `price_list`, `price_change`, `discount`, `below_cost`. The
answer is the `saleApproval` of above. It stands for exactly this list, customer, lines, prices and discounts, so an
unchanged order is paid later, also by a colleague, without a second PIN; any change ends it, and so does a manager who
leaves or loses the right. A note, a serial number or a reason is not a change. Errors: 400 "Only a sale with a chosen
price list keeps its approval", "Say what is approved on this sale", "The manager's PIN is required", "The order is
empty", "A reason for selling below cost or below the smallest margin is required"; 403 "This sale requires manager
approval and PIN"; 409 "Order was modified by someone else. Reload and retry."

**One approval pays for one sale.** A checkout that takes the place of the order (`replacesOrderId`) brings the approval
along, once. After that a payment asks for a PIN again; one that is made at the same moment gets 403 "The manager
approval of this sale was used for another one. Ask for it again."

**At the payment** of an order with a chosen list the lines are priced again: 400 "The price has changed. Review the
refreshed quote before taking payment." So are the orders a table was split into (`POST /pos/tables/{id}/split-bill`)
and the one that items were moved to. A split bill (`/pos/split-bills`) keeps the prices of the order it is taken from,
and needs an approval of its own. A list that is not offered at the till any more is refused like any other, 400 or 403
as above; the till then goes back to the usual prices and shows the new total.

**Without a chosen list** these hold too, the first two where the capability `pricelists` is on:
- An order priced for a registered customer that somebody else pays (the payment names another `partnerId`) is priced
  again for the one who pays. It is billed as saved when that is no less than they pay today, else 400 as above.
- Items move only to an order they are priced right for. 409 "These two orders are priced with different price lists.
  Choose the same price list for both first." when the lists in force differ; 409 "These items have prices of another
  customer. Choose the same customer for both orders first." when the customer of the other order would pay more for
  them. This goes for merging tables and orders, moving items, and splitting a table for another customer.
- A price typed by hand stays one on a split bill and on a moved line: its payment asks for `price_change`.
- Lines are saved with the prices of the customer and the list the order has at that moment. When another till changed
  either in between: 409 "Order was modified by someone else. Reload and retry."

**On the till** the lists are buttons at the head of the sale, a drop-down when there are more than three, and stand
above the products on a phone. Picking a customer brings their list along; after the sale the till is back on the usual
one. Tiles and sizes show the prices of the list; where only the server can work a price out (from the cost, or by a
rule for a category of customers), a tile shows the shelf price. That a PIN will be asked is said as soon as the list is
chosen, and it is asked once, on the way to the payment, for everything the sale needs. The till reads the lists again
every five minutes. A sale whose list is not offered any more, parked or not, goes back to the usual prices, with a
message.

**Without a connection** a registered till prices the list itself and checks the PIN against the staff it holds. The PIN
is neither kept nor sent. The sale carries what was approved (`tillApproval`, [sync.md](sync.md), "Price lists at the
till"), and the server keeps that as the till's word (`till_reported`), never as an approval it checked. Changed prices
and discounts above the limit are asked for in the same way. A browser that is not registered cannot sell on a list that
needs a manager. Prices worked out from the cost, promotions and rules for one customer category stay the server's. When
the connection goes while the payment window is open, the same questions are asked before the till keeps the sale.

**What stays with the sale**: `Invoice.pricelistId`, the list in force; `Order.pricelistId`, the one chosen by hand; the
price snapshot of its lines, made with that list; the approvals (`PosSaleApproval`, rows are only added; `carriedFromId`
is the approval of the parked order this sale took the place of); and, for a bill whose list needed a manager, an audit
row of the invoice, `kind: price_list_approval` with `approved`, `approvedById`, `source` and `problem`. Whether one was
needed cannot be found out later, because customers get and lose their lists.

**`GET /pos/reports/price-list-sales`** (`pos:reports`; `fromDate`, `toDate`, `cashierId`, `registerId`, `search`):
`{lists, rows}`. `rows`: every sale with a list, newest first, with till, cashier, customer, `chosen`, `amount`,
`refunded`, `net` (as in the Sales Report, with tax) and `approval` (null: nobody had to approve it) `{approved,
approvedByName, source, problem}`. `source` is `server_checked` or `till_reported`; `problem` is why an approval does
not count, which only happens to a sale made without a connection. `lists` adds the same sales up by list, with the
number of sales that lack an approval. Money given back counts with its sale here, and on the day it was given back in
Profit & Loss. On screen: POS Reports → *Sales* → *Sales by Price List*, where the tills use price lists.

## Profit and loss of the tills
`GET /pos/reports/profit-loss` (`pos:reports` **and** `sales:cost:read`; `fromDate`, `toDate`, at most 366 days,
`groupBy` = `day` | `week` | `month`). On screen: POS Reports → *Profit* → *Profit & Loss*. Spring only; served by the sales
module (`TillProfitReport`), because the cost rule is that of the sales reports and POS must not depend on them.

- **Sales** are those of the *Daily Sales* report: trading days from 06:00 to 06:00, before tax, less discounts and returns,
  returns without a receipt included. The one difference is cash rounding, of sales and of refunds, which is revenue there and an expense here.
- **Cost of goods** is what the stock ledger says left the shelf for that line, else the cost price of the product
  (`estimatedLines` counts those). A return takes the cost back only when the goods went back to stock.
- **Expenses** are the operating and other expenses of the ledger, less other income, of the **whole company**. They are
  null, and so is the net profit, without `report:accounting` or for somebody limited to some branches.
- **Stock gains** (`expenses.stockGains`): income booked by stock adjustments and stock added without a purchase, a shop's
  opening stock among them. Shown, not counted as profit. So the net profit differs from the income statement by them and
  by everything sold outside the tills.
- `previous` holds the same figures of the period before; `periods`, `priceLists`, `categories` and `items` add up to `totals`.
- **By price list** (`priceLists`, ADR-S113): the list in force when the sale was billed; a refund counts for the list of its
  sale. A row with `pricelistId: null` holds what has none: sales from before the list was kept, sales without a list, and
  goods brought back without a receipt.

## The POS reports in another currency
`GET /pos/reports/currencies` (`pos:reports`; `toDate`), Spring only: the company's currency and each other one it has a
rate for, with that `rate` (units of the company's currency for 1 of the other). On screen: POS Reports → *Show in*, kept in
the address as `?currency=`.

- **The rate** is the one at which the tills take the currency, else the company's exchange rate for sales, as on receipts
  (`ReceiptEquivalent.rateOf`): the one in force when the trading day `toDate` ended. When there was none yet it is the one
  of now, with `current: true`, and the page says so.
- **One rate for the whole report**, so that rows still add up to totals and percentages stay the same. It is a way to read
  the report: nothing is stored, and the books stay in the company's currency.
- The web page converts what it shows, prints and exports. A CSV file gets the columns *Currency* and *Rate*, a PDF a line
  under its title. *Other Currencies* has no choice: its amounts are in their own currency.

## Shift handovers
A shift is handed over by who holds `pos:close_session`, with the PIN of the cashier who takes over and the PIN of a
manager who is neither of the two. `GET /pos/reports/shift-handovers` (`pos:reports`; `fromDate`, `toDate`, `registerId`)
lists them from the audit trail, those made before this report existed included: when, which till, who handed over to whom,
who approved and who recorded it, the opening cash, the cash expected and counted, the difference with its reason, the cash
the next shift starts with, the open orders that went along, and each drawer of another currency. On screen: POS Reports →
*Shift Handovers*. After a handover the till shows the slip, which both cashiers and the manager sign; the report prints it
again (`POST /pos/receipts/print-closing-statement` with the id of the shift that ended).

On the till: a manager who opens the window on somebody else's shift is its approver and chooses who comes in; a colleague
who may not approve takes the till over. Whoever is chosen to come in cannot be the approver. The drawer has to be
counted: an empty box is refused, and `0` is typed for an empty drawer.

**Approval of a handover (owner, 2026-12-31).** POS Settings → *Approval of a shift handover*, two settings per company in
`GET`/`PATCH /pos/settings`:

| Key | Default | Meaning |
|---|---|---|
| `handoverNeedsManager` | true | A manager approves every handover with a PIN. False: the two cashiers hand over alone; the PIN of who takes over is still asked. |
| `handoverCashierMayApprove` | false | That manager may be the one who hands over or takes over the till: for a shop whose managers run the tills themselves. |

- A wrong manager PIN is a refusal like any other: 401 "Invalid override PIN" with `safeToRetry: true`. The warning event
  it writes counted as something booked, so the request stayed `pending` on the server. The same holds for every money
  route that checks a manager's PIN before its own transaction.
- The window says why a handover did not go through: also when an earlier one on this device still waits for its answer
  (it read "Handover failed"), and when the server gave no answer.
- `approvedById` and `managerPin` of `POST /pos/shift/handover` are optional in the request; without them the answer is 400
  "A manager must approve the handover" unless `handoverNeedsManager` is off. A manager who is named proves it with the PIN
  whatever the settings say.
- Nobody approves a difference in their own drawer. Who hands over their own till approves the handover only: a difference is
  then listed for review, and from the company's limit on (or with a wallet that was not checked) the answer is 400
  `MANAGER_APPROVAL_REQUIRED` until another manager approves. The same holds with the approval switched off; the window then
  shows the two boxes for the manager.
- Only managers who have set a PIN are offered.
- The window names the managers it does not offer because they hand over or take over this till. The slip and the report
  name no manager when there was none.

## Till settings are audited
`PATCH /pos/settings` writes an audit row (`PosSettings`, the changed keys with their old and new values, who and when),
in the same transaction. A save that changes nothing writes none.

## Returns
- `retail.returnWindowDays`: a refund of a sale older than N days answers 400
  "This sale is outside the {n}-day return window".
- Refund cash from another cashier's session needs `sharedDrawer`, or the caller holding `cash_session:cash_out`.

### No-receipt returns — `POST /pos/returns/no-receipt` (pos:refund, `Idempotency-Key`, 200)
Body `{cashSessionId, reason, lines: [{productId, variantId?, quantity > 0, unitPrice?}], refundTo: cash|store_credit
(default store_credit), partnerId?, stockDisposition: restock|no_return (default restock), overrideById, overridePin}`.
Always a manager approval (kind `manual_refund`). Each line is priced at the lower of today's catalog price and the
given `unitPrice`, with the product's tax (inclusive or exclusive), rounded to the currency. Journal: Dr revenue (the
product's / category's income account) + Dr output tax / Cr "POS Returns Clearing" (code 2196, mapping
`pos_return_clearing`, created on first use); the refund empties the clearing account: `cash` = a drawer pay-out
(movement on the shift: expected cash and the "drawer does not contain enough cash" cap apply; another cashier's
drawer needs `sharedDrawer` or `cash_session:cash_out`), `store_credit` = the named customer's store credit.
`restock` receives the goods at the till's location at the current cost (Dr stock / Cr COGS). Row `PosNoReceiptReturn`
(number `NRR-000001`). Answer `{id, number, subtotal, taxAmount, amount, refundTo, partnerId, stockDisposition,
approvedById, lines, storeCreditBalance?}`. Errors: 403 "No-receipt returns are turned off", 400 "No-receipt returns
are refunded to store credit only", 400 "A refund to store credit needs a named customer", 400 "Nothing to refund: the
returned items are priced at zero". Online only.

## Gift cards
- `POST /pos/gift-cards` (pos:checkout, `Idempotency-Key`, 200): `{code? (4–40 [A-Za-z0-9-], generated
  `GC-XXXX-XXXX-XXXX` when absent; unique per organisation, case-insensitive), amount > 0, cashSessionId, method:
  cash|card|mobile_money, accountId?, partnerId?, expiresAt? (future date), note?}` → `{id, code, initialAmount,
  balance, status, expiresAt, partnerId, createdAt}`. Not revenue: cash is a drawer pay-in against "Gift Cards
  Outstanding" (code 2195, mapping `gift_card`, current liability); card / mobile money post Dr tender / Cr 2195.
  409 "Gift card code … is already in use".
- `GET /pos/gift-cards/{code}` (pos:checkout) → the card; 404 "Gift card not found".
- Tender `{method: "gift_card", amount, reference: <code>}` on checkout / settle / receive-payment: a payment through the
  2195 liability (Dr 2195 / Cr receivable), the card's balance drops under a row lock. Errors: "Enter the gift card
  code", "Gift card not found", "Gift card is void or expired", "Gift card <code> has only <n> left", "Gift cards
  cannot be taken offline" (an offline replay with a gift card tender is refused). A refund of a bill paid by gift card
  puts that share back on the same card (ledger `issue` / `redeem` / `refund` in `PosGiftCardLedger`).
- Write-off (manual breakage; no automatic release until the owner sets a breakage policy), permission `pos:write_off`:
  `GET /pos/gift-cards?filter=expired|balance|written_off|all&search=<full code>&limit=1..500` (default `expired`,
  100) → `{data, total, totalBalance}`, codes masked to their last 4 characters. `POST /pos/gift-cards/{id}/write-off`
  and `POST /pos/gift-cards/{id}/write-off/reverse` (`Idempotency-Key` required, 200, body `{reason}` ≤500) post
  Dr 2195 / Cr "Gift Card Breakage Income" (4297, mapping `gift_card_breakage`, other income, created on first use)
  and set the card `written_off` (balance 0); the undo reverses that entry, restores the balance and the card is
  `active` again (once per write-off). Errors: "Give a reason for the write-off", "Gift card ••••XXXX has no balance to
  write off", "Gift card ••••XXXX is valid until <date>; it can be written off once it has expired" (a card without an
  expiry date can be written off), "Gift card ••••XXXX has no write-off to undo", 404 "Gift card not found". Ledger
  kinds `write_off` / `write_off_reversal` carry `journalEntryId`, `note`, `reversesId`. Sub-ledger source
  `pos_gift_card_writeoff` (the generic journal reverse is refused; undo from the card).

## Receipts / numbering
- No foreign default header: the receipt falls back to the organisation's name, address and phone.
- Tax lines per rate; approver printed by name.
- Invoice number year uses the organisation timezone.

## Fiscal (EFRIS)
`SalesSettings.fiscalProvider` (`none` default | `mock` | `efris`) now also covers POS invoices (replacing the
`FISCAL_PROVIDER` env-var stub that only marked them pending). Each POS invoice is queued in the fiscal outbox
(`FiscalDocument`, `ownerKind = pos`, no Sale, reference `pos:<invoiceId>:<op>:<n>`, V767) and sent by the fiscal job
(every minute) with the existing claim → call → record protocol; a refund of a registered invoice queues a
`credit_note`. `Invoice.fiscalStatus`: `pending` → `signed` (FDN in `fiscalCode`, QR in `fiscalQr`) or `failed`.
Checkout answers `fiscal: {status, fdn, verificationCode, qrCode}` only when a provider is set; text/PDF receipts print
"FDN", "Verification code" and "Verify: <qr>" once signed.

`efris` (`EfrisFiscalAdapter`) talks to the URA EFRIS offline-mode enabler: T109 (receipt `invoiceKind 2`, invoice `1`
for a buyer with a TIN), T110 (credit note application), T106 (lookup by the outbox reference). Configuration
(`application` properties / env): `fiscal.efris.url`, `tin`, `device-no`, `legal-name`, `commodity-code` (default
UNSPSC goods category), `unit-code` (default `PP`), `timeout-seconds` (20). Without url/tin/device-no every submission
fails with "EFRIS is not configured…", nothing is sent. **Not certified yet**: the payload follows the published T109
interface but has not been run against the URA sandbox; keep `none` until it has. POS reaches the outbox through
`PosFiscalPort` (POS names the port, the sales fiscal service implements it — sales already depends on POS).

Recovery routes (`PosFiscalController`):
- `GET /pos/invoices/{id}/fiscal` (pos:read): the invoice's fiscal operations (raw `FiscalDocument` rows, oldest first).
- `POST /pos/invoices/{id}/fiscal/retry` (pos:override, `Idempotency-Key`): sends open operations again (unknown
  outcomes are looked up by reference first) and queues a `failed` issue / credit note once more under a new reference;
  answers the operations.
- `POST /pos/invoices/{id}/fiscal/{fiscalId}/resolve` (pos:override): `{resolution: issued|not_received, fiscalNumber
  (required for issued), externalRef?, note}` — only for status `review` / `unknown` ("Only an operation whose outcome
  is unknown can be reconciled by hand"); `issued` signs the invoice with that FDN, `not_received` sends it again.
- `GET /pos/fiscal/queue?status=open|failed|all` (pos:read): `{data: [...]}` latest 200 POS operations.
Web: fiscal status panel on the receipt preview / receipt detail, "Fiscal queue" page (`/pos/fiscal-queue`).
`EfrisFiscalAdapterTest` drives the adapter against a stub enabler (T109 / T110 / T106 envelopes, rejection, HTTP 5xx
and unreachable = unknown outcome, unconfigured). Certification on the URA sandbox is still required (runbook §5).

## Customers
`Partner.taxExempt` (boolean, default false, V766; `POST/PATCH /partners` accept it) — with
`retail.taxExemptCustomers` on, the POS prices the customer's taxed lines with the organisation's "Exempt" VAT (code
`EXEMPT`, rate 0, category exempt, created on first use; a null tax would fall back to the product's), and a
tax-inclusive price drops its tax share. `pricelists` capability (for a list the cashier chooses see "Price lists"): for
a named customer (not WALKIN) the Sales pricing engine (`PriceListService.resolve`: agreements, customer / category / branch / default pricelists, named price lists)
prices product lines without modifiers; menu items keep the menu price. Walk-in bills (no customer, or WALKIN) are
priced by the tiers that do not depend on a customer: active **promotions** (product / category / all, branch, dates,
minimum quantity) and the branch / organisation default lists. A tier's discount is applied on top of its unit price
(a percent promotion comes back as the list price + discount). A price list that states another currency than the
company's does not price a till line, and is not sent to devices (`priceLists` of `/sync/pull`); one that states no
currency does. Promotions apply at the till only
(`PriceListService.resolveWithPromotions`); sales documents keep their prices as before.

## Promotions (`/sales/promotions`)
New kind `buy_x_get_y` with `buyQuantity` and `freeQuantity` (> 0, product required, `value` 0; V768): for a line of
`q` units, `floor(q / (buy + free)) × free` units are free, applied as a line discount percent (so tax, refunds and
receipts treat it like any discount). "Buy 2 get 1": 3 → pay 2, 7 → pay 5. Errors: "A buy X get Y promotion needs a
buy quantity and a free quantity above zero", "A buy X get Y promotion must name its product".

## Migrations
- V766 `pos_retail_line_capture`: `OrderItem.serialNumbers/lotId/originalUnitPrice/priceOverrideReason/priceOverrideBy`,
  `Partner.taxExempt`, `CashDrawerOpening.approvedById`. Additive.
- V767 `pos_fiscal_outbox`: `FiscalDocument` owner rule admits `ownerKind = pos`; one live operation per POS invoice.
- V768 `pos_retail_promotions_gift_cards_returns`: `SalesPromotion.buyQuantity/freeQuantity` + kind `buy_x_get_y`;
  tables `PosGiftCard`, `PosGiftCardLedger`, `PosNoReceiptReturn` (RLS tenant policy). Additive.
- V832 `pos_gift_card_write_off`: gift card status `written_off`, ledger kinds `write_off` / `write_off_reversal`,
  `PosGiftCardLedger.journalEntryId/note/reversesId` (an undo cancels one write-off at most). Additive.
- V887_10 `till_price_lists`: `Pricelist.tillSelectable`, `Order.pricelistId`, `Invoice.pricelistId`, table `PosSaleApproval`
  (rows are only added, RLS tenant policy), review kind `till_approval`. Additive; the version before it runs on it.
- V887_15 `ask_unit_at_till`: `Product.askUnitAtTill`. Additive; the version before it runs on it.

## Not built (left for later, owner to prioritise)
Mix & match / happy-hour promotions, PLU keyboard, gift card void / reload, offline gift cards. EFRIS sandbox
certification (needs URA credentials). Android hardware (Bluetooth / USB printers, HID scanners, drawer kick) is built
and unit-tested but not yet tried on devices (runbook §1, §6).

## Deviations (from the NestJS reference; R-series, owner request 2026-12-01) — **approved by the owner 2026-12-01**
1. Bill totals and refunds rounded to currency decimals with a `rounding` line (Nest kept 6 dp).
2. Optional cash rounding (`retail.cashRounding`).
3. Offline replay keeps discounts / price changes without approval and flags them (Nest refused → dead letter).
4. `POST /pos/loyalty/earn` needs `partner:update` (was any cashier); points reversed on refund; redeem → store credit.
5. Refund cash from another cashier's open drawer needs `sharedDrawer` or `cash_session:cash_out`.
6. New: line voids route + sync op, `replacesOrderId`, price override, pricelists, tax-exempt customers, serial / lot /
   expiry capture, no-sale approval, return window, refund to store credit, POS fiscal outbox.
7. Receipt: no "Abiliz Cafe" default header; per-rate tax lines; approver by name; fiscal lines.
8. Invoice number year in the organisation timezone (was UTC).
9. `/pos/lookup`: exact match, products before menu items, variant / packaging / scale barcodes, `%`/`_` literal.
10. Gift cards (`/pos/gift-cards`, `gift_card` tender, 2195 liability), no-receipt returns (`/pos/returns/no-receipt`,
    2196 clearing), POS fiscal recovery routes, buy-X-get-Y promotions and promotions / default lists on walk-in POS
    bills (Nest priced POS bills from the catalog only).

11. Cash rounding is for the part paid in cash, in sales and in refunds, and a return takes the rounding of its bill along
    (owner decision 2026-12-23, "Cash rounding"). It was for the whole bill, and refunds were not rounded.
12. Selling below cost with approval and reason, its report, the list and the slip of shift handovers, and the audit of
    till settings (owner decision 2026-12-23). The bill split over several payers takes `overrideById`, `overridePin` and
    `belowCostReason`: a split bill with a discount over the limit had no way to be approved. A saved order settled with an
    approval given for a price change is accepted, like a checkout; it answered "This manager approval authorises
    price_change, not discount".
13. The till asks which unit is sold for products marked for it (owner decision 2026-12-31, "Which unit is sold"). Nest puts
    one of the unit a product is sold in on the sale.

## Wholesale and sales on account without a connection (2026-12-24, branch `fix/offline-wholesale-credit`; **deviations awaiting owner approval**)
A registered till (Settings → Offline devices) prices the cart itself while the server cannot be reached. It charged the
shelf price before, so a wholesale customer paid too much and a wholesale sale on account was refused when it was sent.

1. **Prices** (`web/src/features/pos/offline-quote.ts`, `estimatePrice` in `features/sales-field/offline-sales.ts`): the
   customer's own rules, the customer's list, then the default list; sizes, quantity prices, dates and base lists as in
   `SalesPricingEngine`. A rule for another unit (a carton) does not price a bottle. Only with the `pricelists`
   capability. Promotions, agreements and cost-plus rules stay the server's: the sale is booked at the server's price and
   the difference is noted. (The list of a customer category was one of these until ADR-S113.) Tax added on top of
   prices is not estimated.
   Shared examples for both sides: `contract-tests/sync-protocol/parity/till-prices.json`.
2. **Sale on account.** The till refuses it for a customer on hold, without a limit, or when the total is above what was
   left at the last sync less this till's unsent sales on account. More than that needs a connection.
3. **On the server** an offline sale on account is booked at the server's price when the till showed another one, and
   also when the customer is by then over the limit, on hold or without a limit (two tills in one outage): the goods
   have left the shop. Each case puts an item in Sales → Offline sales review. Without `pos:credit`, without a customer,
   with an unknown one or a walk-in it is still refused, and with a connection nothing changes.
4. A browser that is not registered works as before.
5. The installed web app follows the way the device is held (it was fixed to landscape), so a phone can be a till.

No migration, no new route. Tests: `SyncOfflineTillIT`; web `offline-quote`, `offline-sales`.

## Till rehearsal (2026-12-22, branch `fix/retail-till-rehearsal`; **deviations awaiting owner approval**)
A whole shop day was run on the retail till: two tills, scans, sizes, price lists, discounts, split payment, gift card,
parked sale, sale without a connection, returns with and without a receipt, cash movements and every report, each step
checked against the ledger. The points below came out of it. No migration, no new route; every answer only gains keys.

### Server
1. **Closing a shift in a shop.** In retail mode a shift answers for its own parked sales, and for those of its branch
   that no open shift answers for. A sale parked on till 2 no longer stops till 1 from closing. Café and rental tills keep
   the rule of one floor per branch (`SessionReconciliation.heldOrdersOf`).
2. **Printed receipt** (`ReceiptLayout`). An item name continues on the next row instead of being cut at a fixed column
   (four sizes of one drink printed the same text), and the amount columns grow with the largest amount. A discounted
   bill whose prices hold the tax starts with the total of the goods, less the discount. The service charge and the
   rounding have rows of their own and are no item lines (`serviceCharge`, `rounding` on the receipt answer). A sale paid
   in several ways lists each payment (`payments`), where it said only MIXED.
   The receipt a till prints (`receiptHtml`) ends with its number as a barcode (Code 128): a return begins with one scan.
3. **`GET /pos/settings` → `receipt`** `{businessName, contact[], taxId, footer}`: the head and foot the server prints, so
   that a receipt the till prints itself (no connection) carries the shop's own details.
4. **Reports.** The rounding and the service charge of a bill are groups of their own ("Rounding", "Service charge"),
   with no quantity, instead of "Uncategorised" items. A return without a receipt counts in the refunds of the X/Z report
   (`totals.noReceiptReturns`, part of `refundedTotal`) and of the daily, weekly and monthly summary.
5. **`GET /pos/customers/{id}/credit` → `allowUnlimited`**: whether a customer without a limit may buy on account
   (organisation setting `credit.allowUnlimited`). The till showed "No limit" and the server refused the sale.
6. **Approval kinds** of `POST /pos/override/verify`: `no_sale` (right `pos:override`) and `cash_out` (right
   `cash_session:cash_out`), so that a manager approves both with a PIN alone.
7. **`GET /cash-sessions/{id}/drop-targets` → `expenses`, `wallets`** `[{id, code, name}]`: what a cash-out may be spent on,
   and the mobile-money accounts; for those who hold `account:read` also `owner` and `owed` (loans and other money owed).
   The till offered every account of the ledger. Left out are the accounts the books post to by themselves (they are
   mapped: exchange loss, price variance, cash over and short…; the general expense and the wages stay) and the cost of
   goods, which are bought through purchasing.
8. **`GET /pos/auth/staff` → `canSell`, `canApproveShift`**: the handover offers only people who can take payments, and
   managers who may approve it.
9. **Product pictures.** The signed address of a file stays the same for a quarter of an hour (it is valid 45 to 60
   minutes), the download limit counts per file, and the browser may keep a picture until its address expires. Every
   refresh of the product list used to download all pictures again until the limit left the tiles empty.
10. **A saved sale follows its customer and its prices.** `PUT /pos/orders/{id}/items` and `POST /pos/tabs/{id}/save` price
    the lines for the customer they send; they were priced for the customer the order had before, so a trade customer
    chosen after the goods were scanned could not pay. `"partnerId": null` makes it a walk-in sale again (left out: the
    customer stays, as before). `GET /pos/orders/{id}/resume` and `/pos/tabs/{id}` → `lines[]` bring back what the till
    had captured: `overridePrice`, `priceOverrideReason`, `serialNumbers`, `lotId`. A settle whose `expectedTotal` is no
    longer the bill answers "The price has changed. Review the refreshed quote before taking payment." before the tenders
    are looked at; the till then saves the sale once more, at the price of now.
11. **`POST /pos/orders/quote` → `baseLines[].originalUnitPrice`**: the price before the cashier changed it, only on such
    lines.
12. **A receipt counts as printed once it is printed.** The settlement asked for a print and counted it, also where the
    server has no printer (`pos.printerHost` not set, as in the cloud) or could not reach it. The cashier's own *Print*
    was then the second one and refused ("Receipt already printed…"), so no cashier ever got a receipt on paper. Now the
    settlement leaves `receiptPrintCount` at 0 unless its printer printed, and `POST /pos/receipts/{id}/print` and
    `/reprint` send the paper along (`html`) when the server did not print it: the till prints it on the printer of its own
    computer. One original per receipt, and copies for a manager only, as before. The text of a receipt, with the name of
    the customer, is no longer written to the server log.
    A network printer that does not answer is left alone by the sales of the next minute (each of them waited five
    seconds for it); *Print* always tries it, and the first print that works ends the pause. On the printer's ticket a long
    name, address or foot continues on the next row, as on the receipt the till prints.
13. **`GET /pos/reports/waiter-report`**: the rounding of a bill has quantity 0, as in the other item reports.
14. **`POST /pos/checkout` → `replacesOrderId`**: refused with 400 when that order has been paid ("This order is already
    billed as …"). It was only written to the log, and the same goods were sold a second time. A sale replayed from the
    device lands in the failed sales, where a manager sees it.

### Till
1. The panel, the payment window, the customer display and the printed bill show the prices the server charges (price
   list, carton price, promotion), with the tax in a row of its own; amounts have the decimals of the currency.
2. A sale that needs a manager is approved once, before the payment window opens: one window names the discount and lists
   every changed price as it was and as it is now.
3. Payment: the typed amount counts as the payment, so *Settle* needs no *Add* first; the change shows while typing; a
   barcode scanned into the amount box is put back and named; the window does not close while a payment is on its way.
4. Returns are taken on the till: scan the receipt (or type its number, or pick the sale), enter what comes back, a
   supervisor approves.
5. A scan is a scan wherever the cursor stands, also right after a search by name; a code read in part is refused.
   A slow server does not hold up the counter: after two seconds a product the till knows itself goes on the sale (the
   server still decides the price and the stock rules at payment), and the till names the code it is still looking up.
   While the server fails (an update, a restart) the till's own list answers instead of "No product matches".
6. Cash in / cash out ask "where does it come from / go to" in groups (expenses, petty cash and safe, bank and mobile
   money, loans), and a cash-out is approved with the manager's PIN.
7. A till whose shift belongs to a colleague says so at once (drawers not shared) and offers the ways on: the cashier's own
   shift, or taking the till over. The top bar names the till and the cashier, in amber for a shift of an earlier day.
8. Sales made without a connection are sent as soon as the server answers again; the till shows that it is offline. A
   refusal the cashier has already seen is not kept as a failed sale. No check runs where the server is on the same PC.
   One window sends a sale at a time: the background sender leaves alone the sale that is being paid. The device keeps
   finished sales for a week (they stayed for good, and every payment read them all).
   A till that is restarted without a connection knows the open shift for a day after the server last confirmed it, and
   goes on selling. Only what names the shift is kept on the device, no amount; the server's next answer replaces it.
   With a connection it starts with that shift too, and does not offer "Open shift" before the server has answered.
9. Parked sales have a list without tables, guests and order types; one is given up in a window that asks why. When it is
   the sale on the screen, the cart is emptied with it. If a price changed while the sale was parked, the till says so
   and saves it at the new price before the payment window opens.
10. A line that asks for more than there is says "Only n in stock". The sale is not stopped.
11. Reports speak of cashiers, leave out tables and order types, show no decimals for a currency without them, and say
    that they are loading instead of showing a day of zeros.
12. A cashier starts on the till after signing in (the dashboard has nothing for them), the kitchen pages are not in the
    menu of a shop, and messages no longer cover *Close shift* and *Log off*.
13. The receipt window keeps its buttons on the screen however long the receipt is, and leaves the keyboard to the till: the
    next scan, F2 and Escape work while it is open and after printing.
14. The closing summary is read after the close, so a till that closes blind prints its cash line too. The check before the
    close says in the cashier's language which parked sales are left and what to do with them, and looks again each time
    it is opened.
15. Printing: the shop's network printer when the server reaches it, else the printer of this computer, for the receipt,
    its copy, the closing summary, the gift-card slip and the printing after each sale. "Printed" is said only when it was,
    and nothing is printed by both. Times on paper name the month ("05 Dec 2026, 21:05"): in figures alone their order
    came from the browser, and 05/12 reads as December here and as May elsewhere.
16. A customer can be taken off a sale again ("Remove …"); choosing the walk-in customer does the same.
17. The customer screen (`/pos/display`) is a page without the staff menu, opened from *More* → *Customer screen*. After the
    payment it shows the receipt number, the amount and the change (it said "UGX 0").
18. X- and Z-report ask for a shift: X any open till, Z the finished shifts of the chosen days, with the cash counted and
    the difference. The Z tab asked for the open shift, which has none, and could show nothing.
19. A printed report has all its columns (A4, landscape), the shop's name and the chosen filters, not the filter form. The
    columns on the right, with the counted cash and the difference, were cut off. The day, week and month summary says
    that its revenue is after refunds.
20. A new version of the web app waits while a window of the till is open (receipt, cash count, return). It reloaded the
    page under the receipt of the sale just paid.
21. Closing a shift: a wallet or bank account that took money waits for the balance its provider shows. A 0 was filled in
    before the figures had arrived, and all the takings of the account were reported missing. The manager who signs off
    is chosen from the staff of the till (`approvedById`) and enters a PIN; an e-mail address had to be typed.
22. A money request that a check before the booking turned down (sign-in, licence, permission, too many requests) is over:
    the cart and the drawer are free again. The till waited for its confirmation for good, and refused every other
    operation of that kind. One without an answer is kept as before.
    *Handover* is offered to those who may do it, and has a box for the reason of a difference at all times. On a till
    that counts blind, or when only a wallet differed, the server asked for a reason that could not be entered.
23. On a phone (up to 700 px) the products and the sale take turns on the screen, with the number of items and the total
    always in sight. The sale covered the products, so nothing could be added by hand. Beside the sale the products take
    as many columns as have room (five at most) and a name has three lines: on a screen of 1024 px and on an upright
    tablet the size at the end of a name was cut off, and four sizes of one drink read the same.

24. **A payment without an answer is asked again, never sold again.** The retail till dropped a payment whose answer was
    lost (connection gone, or slower than 30 seconds) and sold the cart once more through the checkout under a new key: two
    invoices where the first had been booked. Now the payment stays on the device under its key and goes out again under
    it; the server answers with the sale it has booked. After a server error the window says that the payment is still
    being confirmed, the till asks again every ten seconds, and the receipt opens by itself. Before, the window named the
    server error and the till stayed locked.
25. **"Saved offline" is said only when it is true.** Both tills took every failure without an answer for a sale kept on the
    device, and emptied the cart: also when the device could not store it, a manager's PIN could not be checked, or the
    order could not be saved before its payment. Now the cart stays and the reason is shown (`refusal.ts` `keptOnDevice`).
26. **The server restarts while the shop is open.** The web server in front of the API then answers with a page of its own
    (502, 503, 504). That counted as "the server is there", so the till could neither price nor sell. It now counts as no
    connection: the till sells offline and sends the sales when the API is back (`lib/api.ts` `answeredByGateway`). What
    waits on the device is sent every 15 seconds, also where the server runs on the same PC.
27. **A till stays signed in.** The session ended whenever its renewal, due every quarter of an hour, got no answer, and in
    every window but one when several were open: each presented the refresh token that another window had used. Only a
    refusal by the server ends it now, and the windows of a browser share what one of them has renewed. A PIN entered in
    the seconds after a session had run out was answered "Authentication required"; the session is renewed first.

28. **A sale refused after an outage can be sent again.** *Retry* sent it under its old key, for which the server repeats
    its first answer: raising the customer's limit, or adding the missing stock, changed nothing, and the window said
    "Nothing left to review". A sale of which the server said that nothing was booked (`safeToRetry`) now goes out under a
    new key, keeps its reference and the time it was sold, and the till says at once whether it was booked. Without that
    word the key stays. A manager's approval counts for the old key and for ten minutes only: a sale that waited longer
    comes to the review instead of being refused every 15 seconds, and is rung up again with a new approval. A refused
    payment that its cart has back is no longer in the review as well, where it could be sold a second time. The list names
    the sale and its total, also of a sale on account (it showed an address of the API and no amount).
29. **Customers are found without a connection.** The till keeps the active customers (500, by name) and looks in them until
    the server answers; the search asked the server only, and said "No customers found". Archived customers and suppliers
    are not offered any more. A phone number is found however it is written.
30. **A refused sale does not hide, and does not go round for good** (2026-12-24). Whatever refusal the server keeps under
    the key of a sale (`safeToRetry`), a conflict (409) too, brings the sale to the review; a conflict was sent again every
    15 seconds with the same answer. The close of the shift names such a sale with the ones not sent yet: it was finished
    at the till, so its money is in the drawer. Before, only a refusal without `safeToRetry` was named there.
31. **The next payment on a credit bill is a payment of its own** (2026-12-24). When the first part got no answer and was
    sent in the background, the till still held its key, and the next part was answered with the result of the first:
    "received", and never booked. In a window that stayed open the same amounts still are the same payment; other amounts
    are refused with "The payment before this one has been saved in the meantime. Look at what is still owed, then take the
    next one." A window opened later asks first: a payment that is over is forgotten; one still without an answer is shown
    with its amount and time, and only *Recover original collection* is offered until it has one. No page sends such a
    payment in the background outside the till, so the next part of the same amount would have gone out under its key.
32. **A refused sale frees the till** (2026-12-24). A table or a saved order is locked before it is settled, and the
    payment is checked, in transactions that write nothing; each of them counted as something booked. A refusal after them
    (the order was changed or paid on another till, too little stock, no credit) did not say `safeToRetry`, so the café
    till kept its cart locked, asked for the payment every ten seconds, and served nobody else. The refusal says now that
    nothing was booked. When a table or a saved order was paid on another till the café till says so, clears the cart and
    goes back to its tables, as the retail till did already; the items of a cancelled order without a table are kept.
    Two tills that charge one table or order at the same moment: the one that writes the bill takes its payment, the other
    is refused with "This order is already billed; collect against its existing invoice". As in Nest, it went on with the
    bill of the first one, and paid it or was told that it is fully paid (`PosRefusedSaleIT`). A till that had a table open
    before reads it again when it is opened once more; it showed the order as it was, so a table a colleague had served
    looked empty.
    An order without a table that was paid on another till does not come back as a new order when this till saves the next
    item: the paid items leave the cart, only what the order did not have yet stays. They started a new order before, and
    were sold twice. The payment window of a table closes with it when its bill turns out to be paid elsewhere.
    A payment the till asks for again, and that is then refused for good without the word that nothing was booked, moves to
    *Rejected offline sales* with its reason, and the till goes on with an empty cart (both tills): it went back into the
    queue each time, and the till stayed locked. A refused payment that its cart or its window has back is not in that list
    as well, where it could be taken a second time. After a server error the windows for a split bill and for a credit bill
    say what they say after a lost answer: it may already be saved, and trying again never books it twice.
    A cashier whose session ends while they press *Settle* (their password was changed, their sign-in was ended) is told
    that the payment was not saved; the cart is there after they sign in, and free. It came back locked, with "The original
    operation is missing. Ask a manager to review the payment", although nothing was booked.

The café till shares the payment window, the printed bill, the pictures, the approval and the offline sending; its order
flow is unchanged. *Print Bill* there no longer reports "Bill already printed" for the bill it has just registered, and
prints nothing more where the shop's network printer has printed it. A bill printed before is shown as a copy, which a
manager prints (`POST /pos/receipts/{id}/reprint-bill`). The bill lists the service charge above the tax, as the receipt
does. *Print KOT* is offered only where no kitchen printer took the ticket.
