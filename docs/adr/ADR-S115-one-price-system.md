# ADR-S115 — One place for every selling price

- Status: **accepted** (owner, 30 December 2026: the design, and the three questions this text asked, all as recommended). Built in steps, see the end.
  Real sales have not started, so breaking changes are allowed
- Builds on: [ADR-S003](ADR-S003-product-units.md) (units of a product), [ADR-S022](ADR-S022-central-credit-and-pricing.md) (one pricing
  engine), [ADR-S083](ADR-S083-offline-hybrid.md) (offline tills), [ADR-S113](ADR-S113-till-price-lists.md) (price lists at the till)
- Replaces: the named price lists (SALES-3, V63) and the CRM price rules (ADR-S010, V17), and their two tiers in ADR-S022 section 4
- Migrations: **V887_12** (step 2), **V887_13** (step 3); the later ones take the next free numbers when they are written ([registry](migration-registry.md))
- Extension: no NestJS counterpart

## Context

A selling price can stand in five places today: the product, its packs, price lists, named price lists and CRM price rules. Two of them do the
same work as the third. And a company that wants loose bottles to cost less from a full carton on has to write the carton price a second time, as a
rule on its default list. That rule wins over the pack price of the product, so whoever changes only the product changes nothing at the till.

## Decision

1. **Retail is the product.** Sales price, pack prices and variant prices are the normal prices. There is no second copy.
2. **Every other price level is a price list** (`Pricelist`, `PricelistItem`): wholesale, distributor, contract, one customer. One kind of list,
   one kind of rule.
3. **Full packs are a rule of the company, not of a list** (section 1), off unless it is switched on.
4. **The company's default list has no rules.** It is the name for "normal prices", which the till needs for its button.
5. Nothing here knows a trade. Units, pack sizes, price levels and the switch are data.

### 1. The pack rule

It answers one question: what do *n* stock units cost when they are sold loose?

1. The packs that count: units of the product that are active, sold, hold **more than one** stock unit, have a price of their own on this price level,
   and cost less than the same number of single ones.
   "Less" means at least 0.00001 for each piece: a price that was only worked out must not count as cheaper because of its rounding.
2. Take the largest (of two of the same size the cheaper one). As many whole ones as fit have its price. Go on with the rest and the next smaller one.
3. What is left has the single price. With the switch off, or without such a pack, everything has it.

Bottle 0.75, carton of 12 at 8.40, carton of 24 at 15.60:

| Bottles | 1 | 11 | 12 | 12.5 | 13 | 24 | 25 | 36 | 37 |
|---|---|---|---|---|---|---|---|---|---|
| Total | 0.75 | 8.25 | 8.40 | 8.775 | 9.15 | 15.60 | 16.35 | 24.00 | 24.75 |

- **Largest first, always.** The engine does not look for a cheaper mix: with packs of 10 and 6, 12 pieces are one 10 and two single ones. A rule that
  a cashier can say in one sentence is worth more than the last cent.
- **Per line.** Two lines of 6 bottles are no carton. The till puts the same product on one line anyway.
- **Variants.** The variant's own pack price counts; without one it has its single price. The product's pack price is never used for a variant.
- **On a price list** the rule is the same, with the prices of that list: wholesale bottle 0.65 and wholesale carton 7.50 make 13 bottles 8.15. A list with
  only a bottle price charges that for every bottle: 12 are 7.80.
- **A percent rule** takes its percent off the normal price for that quantity: 10 % off 13 bottles is 10 % off 9.15.
- **A rule "from 12 pieces"** stays what it is: all pieces have its price, not only those above 12. It gives the single price; packs are taken before it
  when they are cheaper.

**The same goods cost the same, however they were entered** (owner, 30 December 2026). A line in a pack unit is priced by the pieces it holds: 2 cartons of 12
are 24 bottles, and cost 15.60 when a carton of 24 does. One carton of 12 is 8.40 as before. This matters for a product with two packs and for parts of a pack: half a carton is six
bottles, 4.50 and not 4.20. It also means that an order
which the back office stores as 24 bottles (`OrdersService.applyEntryUnits`) has the same price when the till prices it again.

One exception: **a pack that costs more than its pieces** (a gift box, say) keeps its own price when it is sold as that pack. Somebody set it on purpose, and a rule
that quietly charged less would hide it. Loose pieces never get it.

### 2. One line, one price

The line keeps one unit price: total divided by quantity, six decimals, half up. 13 bottles: 0.703846. Screens and receipts show the split,
"1 × 12 + 1", so that the average explains itself. A return pays back the average.

**Rounding, measured with 200,000 random lines of up to 2,000 pieces each:** with prices in whole cents and no percentage the line total was
the exact one every time. With prices of six decimals, or with a percentage, 2 to 4 % of the lines were **one cent** off, never more. Both engines round in the
same steps, so a till without a connection comes to the same cent.

### 3. Which price wins

1. A price typed by hand
2. Agreement
3. Promotion (where promotions apply)
4. List of the delivery site
5. Rule for this customer or its category
6. The list chosen at the till; without one, the customer's list, then the one of its category
7. Default list of the branch
8. Standing discount of the customer, off the normal price
9. The normal price, with packs

The order of 2 to 8 can still be changed per company. The tiers `crm_rule` and `price_list` are gone. A product that is not on the list in force has the normal price.

**Inside a list:** priority, variant before product, product before category before all, customer before nobody in particular, **the unit of the line
before the stock unit (new)**, larger minimum quantity, older rule. Today the unit is not looked at: a bottle rule that was entered first beats the carton's own
price. The same rule cannot be entered twice (unique index over list, item, variant, unit, minimum quantity, customer, branch, zone and dates).

### 4. The answer of the engine

A pack price has the source `pack_price`, never `list`. Invoices, orders, deliveries and the till take `list` for "nothing found" and put their own
catalogue price in its place, which knows no packs.

If pricing a line fails, the till charges the catalogue price and writes a line in the log (`PosOrdersService.applyRetail`). That stays, because a till must go on
selling, but each one counts in `erp_pricing_failures_total`, which raises the alert `TillPricingFailed`.

## Who uses the default list today

Checked in the code. Each gets a test with an empty default list before any rule is removed.

| Consumer | How | With an empty default list |
|---|---|---|
| Till, online | `PosPriceLists.forTill`, `PricingEngine.tillLists` | The button stays. Prices are those of the product, packs included |
| Till, offline | `SyncSalesScopes.priceLists`, `estimatePrice`, `till-price-lists.ts` | Same. `SyncPullService.uomConversions` sends `pack`, `salePrice` and `variantPrices`; a till that gets none of them prices as before |
| Tills of a company without price lists | `applyRetail` asks for the normal price with packs only (`packPrice`) | Packs, and no list, rule or promotion |
| Field sales without a connection | `FieldSalesPage`, `estimatePrice` | Same as the till, by the same function |
| Quotations, sales orders | `SalesPricingEngine` directly | Normal price with packs |
| Invoices, orders, deliveries | `PriceListService.resolve` | Same, through `pack_price` |
| CRM | `CrmPricingService.resolve` hands over to the engine; its own second calculation goes | Same |
| Choice of a list without a PIN | `automaticLists` | The default list is among them, as before |
| Name on bills, sales by list, profit and loss | `Order.pricelistId`, `Invoice.pricelistId` | The list and its name stay |
| Lists that take a percentage off the default list | `basePricelistId` | Off the normal price for the quantity |
| Default list of a branch | own tier, before the company's | Unchanged. It may have rules: prices of that branch |
| Promotions | own tier, before every list | Unchanged |
| Standing discount of a customer | tier after the default list | **Changes**: it now counts for every quantity |
| Android till | sells at the catalogue price, knows no lists | Unchanged: no pack rule there, as today. The server keeps the price it sends |

## What changes for a company that has the rule today

**Loose pieces beyond a full pack cost more** (agreed by the owner). Until now, "from 12" made **every** bottle a twelfth of the carton. With the pack rule only the full
> carton is: 13 bottles 9.10 → 9.15, 18 bottles 12.60 → 12.90, 23 bottles 16.10 → 16.65. Below 12 and at whole cartons nothing changes.

**A customer's standing discount counts for every quantity** (agreed by the owner). Until now the rule of the default list came before it, so from 12 bottles on the customer
got none.

## Saving

- A product and its prices are saved in one transaction. `ProductService` calls a port that lives in `core`; `sales` implements it with
  `Propagation.MANDATORY`, so without a transaction it fails instead of committing on its own.
- The port asks for `sales:pricing:manage` itself. Whoever may edit products but not prices is refused when list prices are sent.
- Events and the audit of a product already wait for the commit.
- A rule that somebody else changed since the page was opened: 409, nothing is saved.
- The page sends for each price also the one it saw. That is how the change of somebody else is found; the page then shows theirs beside what was typed.
- **This test must pass before the page may be merged:** a change of a product with three list prices of which the last is refused leaves product, packs, prices, history
  and audit as they were, and sends no event. A new product in that case does not exist.

## Rights

`crm:pricing:read` becomes `sales:pricing:read`: both show the cost behind a price today. **`price_list:read` stays**, for looking up a price on orders and
invoices: turning it into `sales:pricing:read` would show purchase costs to people who do not see them now. `price_list:manage` and `crm:pricing:manage` go
without a replacement; nobody gets a wider right by a migration. API clients are treated like roles.

## Migration

One migration, all or nothing. It stops with a message that names the company and the row when

- one of the four old tables (`PriceList`, `PriceListItem`, `PriceListAssignment`, `CrmPriceRule`) holds a row, or
- a default list of a company holds anything but full-pack rules that equal the pack price of the product (to half a cent per pack).

Otherwise it

1. finds the switch (`PricingPolicy.packPricing`) and the table for the pack price of a variant (`ProductVariantUomPrice`) of step 2 in place,
2. for each company whose default list holds only such rules: writes down for each variant the pack price it had until now (by a rule for the variant, else by the
   one for the product), switches the pack rule on, removes the rules,
3. adds the unique index (it stops when a list holds the same rule twice), clears the two old tiers from stored orders of rules, moves the right,
   and lets sales order and quotation lines say `pack_price`: with the switch on they could not be saved before,
4. drops the four tables with the function `sales_price_list_item_history` and its trigger. Old rows of `SalesPriceHistory` stay.

Read on 30 December from a database at version 887.11: the four tables are empty; the only foreign keys to them are their own; no view and no other function names them. `OnePriceSystemMigrationIT` runs the migration on a database of its own: the whole take-over, and each reason to stop.

### Release and way back

1. Checks above repeated; the migration run on a restored copy; prices of old and new program compared.
2. After closing: tills closed, nothing waiting to be sent.
3. Fresh backup, **restored once into a separate database and compared**. Only then the migration and the program.
4. Every till loads the page again. Prices are read on it with and without a connection: 1, 11, 12, 13 bottles.

**Way back:** the backup **and** the program that belongs to it, together. The new tables have no way back of their own, and the old program does not start without the
old ones. After the first new sale this loses sales, so it is decided the same evening.

## Tests

- `contract-tests/sync-protocol/parity/till-prices.json` is read by the server test and by the web test. Every case of section 1 goes in there: packs of 6, 12 and 24;
  12.5; a pack that costs more than single ones; an inactive pack; a unit smaller than the stock unit; variants with and without a pack price; a wholesale
  carton; a percent rule; the switch off. A rule built in one engine only fails there.
- Server: promotion, agreement, price typed by hand, pack unit, each consumer above, unit before stock unit, the same rule twice, the migration with a row that must stop it.
- A pack price changed while a till has no connection: the sale stands, and the till has the new price after the next exchange.
- Comparison on a copy, old against new program: 1, pack − 1, pack, pack + 1, two packs, by the piece and by the pack, with and without the wholesale list. Differences are
  allowed only for loose pieces beyond a full pack and for standing discounts.

## The price table

- A product's **own price** on a list is a plain rule: a fixed price for this product (or one variant), one unit, every customer, place, day and quantity. A price for
  the stock unit is written without a unit, as rules always were. Everything else the list says about the product is a **special rule**: shown beside the table,
  opened in the rule window, saved at once.
- A list is a column while it is in use and valid today. Lists of one customer site are not shown; the default list only when it has rules, because without any it says
  what Retail says.
- Grey prices come from the engine. While something is typed and not saved, the page works them out from the same source; the engine has the last word after saving.
- An own price that does not count, because a rule with a higher priority goes before it, says so. So does one that is dearer than Retail.
- A variant's pack price can be typed where the company has the pack rule. Without the rule it would never be used.
- Sales Price and the prices of packs are typed in the table and nowhere else on the page. Emptying Sales Price takes it away; before, that was ignored.

## Price history

The database writes it, so a page, an import, the sync and a job are all in it: the price of the product, of a variant, of a pack, of a variant's pack, and
the rules of a pricelist, each with unit, currency, before and after. The person comes from the setting `app.user_id` of the connection, which is set with
the company; without one the change says "unknown". Nothing is written when the price stays the same; for a rule also its customer, dates and place count, its
note does not. Units of a product are changed in place on a save (before, all were deleted and written again); a unit that goes takes its variant prices with it.

## Steps

| Step | What |
|---|---|
| 1 | Two faults of the product pages (web), no part of these rules |
| 2 | The engine with the pack rule and the unit order, tills with and without a connection, the switch (Pricing Tools → Precedence). **V887_12**, additions only; off in every company, so no price changes |
| 3 | The two old systems go, the default lists lose their copied rules and those companies get the switch: the migration above (**V887_13**). Until then the switch alone changes nothing where such rules still stand |
| 4 | Price history: person, unit, variant and sales price, whatever changed them (**V887_14**) |
| 5 | The page: units as rows, price levels as columns, saved together. The pack price of a variant is entered there; "1 × 12 + 1" is shown |

## Alternatives rejected

- **Wholesale price as a column of the product.** A dead end at the third level (ADR-S113 says the same).
- **Pack prices as rules of the default list only.** Then the product has none, and every client that reads `units[].salePrice` has to change.
- **Saving both copies together from the page.** An import, a sync or the list page would still change one of them.
- **Splitting a line into packs and single pieces.** Exact to the cent, but quantity, discount, return and stock would then have two lines for one thing.
- **The cheapest mix of packs.** Cannot be explained at the counter, and two engines have to find the same one.
