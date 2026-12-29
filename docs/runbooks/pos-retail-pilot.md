# Retail POS pilot runbook

R-series (audit `docs/audits/2026-12-01-pos-retail-readiness.md`, contract `docs/spec/pos-retail.md`). Use this to
run a counter-shop pilot (supermarket, hardware, pharmacy) on tenant DEMO, or on a pilot customer once the owner
approves. ITs prove the rules; this drill proves the till on real scanners, printers and networks.

## 0. Preconditions

- The R-series branch merged and deployed. Migrations V766 (line capture, tax-exempt flag, no-sale approver), V767
  (POS fiscal outbox) and V768 (buy-X-get-Y, gift cards, no-receipt returns) are additive; rollback = the previous
  build, the new columns and tables can stay.
- Database backup taken.
- Deviations in `docs/spec/pos-retail.md` → "Deviations": approved by the owner 2026-12-01.
- `PATCH /pos/settings {"posMode": "retail"}` on the pilot organisation.
- Receipt header: fill in the company's address and phone (company settings, or POS → Receipt settings). Lines left
  empty are not printed (W5).
- Customers at the till: a cashier finds and attaches customers. Adding a new one needs `partner:create` on the
  cashier's role; without it the till says "Ask a manager to add the customer" (W5).
- Settings chosen (defaults are the recommended ones; change only what the shop needs):

| Setting | Default | Typical change |
|---|---|---|
| `retail.cashRounding.increment` | 0 (off) | 50 or 100 for UGX cash, `mode: nearest` |
| `retail.serialCapture` | `prompt` | `required` for phones / electronics shops |
| `retail.lotCapture` | `auto` (FEFO) | `prompt` only if the shop picks lots by hand |
| `retail.expiredStock` | `warn` | `block` for a pharmacy |
| `retail.scaleBarcode.enabled` | false | true for a shop with a label scale (check prefix / digits) |
| `retail.returnWindowDays` | none | e.g. 14 |
| `retail.refundToStoreCredit` | true | — |
| `retail.noSaleRequiresApproval` | false | true where cash control is weak |
| `retail.belowCostRequiresApproval` | false | true where a manager answers for prices below cost (PIN and reason; listed under POS Reports → *Sales Below Cost*) |
| `retail.minimumMarginRequiresApproval` | false | true where a price must also leave a margin: set it under Sales → *Margin Floors* first (same PIN, reason and report) |
| `retail.autoPrintReceipt` | false | true with a receipt printer on every till |
| `retail.taxExemptCustomers` | true | — (flag the customers: `Partner.taxExempt`) |
| `retail.noReceiptReturns` | `store_credit` | `off` where returns are not accepted; `any` to allow cash |
| `SalesSettings.fiscalProvider` | `none` | `efris` **only after** the URA sandbox certification below |

- Every till has a manager with a PIN (`POST /pos/override/pin`) for discounts, price changes, voids and no-sale.
- **Till roles (W4):** the seeded Cashier role is enough for the web till. Since W4 the till reads its registers,
  products, categories, variants and staff names through routes of its own, so a till role needs no back-office
  permission (`cash_register:read`, `product:read`, `product_category:read`, `user:read`) and sees no cost price.
- **Price lists (ADR-S113):** nothing shows at a till until a list is ticked.
  - Installing: after closing, with the API stopped (V887_10 holds the order and invoice tables while it builds an index),
    the server first and the web files after it.
  - Before the first tick, look at who approves: a manager needs `pos:price_override` besides `pos:override`, and the
    built-in Manager role does not have it. Without it the till says "Wrong PIN, or its owner may not approve this", and
    five wrong tries stop approvals by PIN alone for ten minutes.
  - Then tick *Offer at the till* under Sales → Pricelists, assign the list to a customer category there, and put the
    trade customers in that category: they need no PIN, everybody else does.
  - A tick set or taken away reaches the tills within five minutes. A sale that is on such a list at that moment gets
    its usual prices back before it is paid, and the till says so.
  - PINs are also asked without a connection at tills registered under Settings → Offline devices.
  - Going back to the version before: first pay or cancel the parked sales on a chosen list. That version knows no lists
    chosen at a till.

## 1. Scanner and speed drill (web till, ~20 minutes)

1. Open shift. Scan 30 different barcodes as fast as the scanner allows (keyboard wedge). Every item appears once, in
   order; the search box never keeps stray digits.
2. Scan an unknown code: error toast + beep, nothing added.
3. Open and close each dialog (payment, discount, customer). After each, a scan lands in the cart without clicking.
4. Scan a case (pack) barcode: the line shows the pack quantity. Scan a variant barcode: the variant line. With
   `scaleBarcode` on, scan a scale label: the weight (or price) comes from the label.
5. Type a product name slowly: the list filters; nothing is added until a line is picked.

## 2. Money drill

1. 15 % discount on a 3,333 item: the bill shows 2,833 (rounding line −0.05), the receipt and Z report agree.
2. With cash rounding 50: the cash total is 2,850; a card payment pays 2,833.
3. Price change: cashier without `pos:price_override` → manager PIN asked; the receipt shows the new price, the
   order line keeps the original price, reason and approver.
4. Refund one of three units of a discounted bill: whole-currency amount. Refund to store credit for a named customer:
   the store credit balance rises, no cash leaves the drawer.
5. Refund on another cashier's drawer: refused unless `sharedDrawer` or the caller holds `cash_session:cash_out`.
6. Tax-exempt customer: the taxed item sells without VAT; the receipt shows no VAT line.
7. No sale with `noSaleRequiresApproval`: cashier is asked for a manager PIN; Loss Prevention shows the opening with
   its approver.

8. Gift card: sell one for 20,000 cash (drawer expected +20,000, no revenue); pay a 15,000 bill with it + cash;
   balance 5,000. Refund that bill: the card is back to 20,000. A wrong code / too high amount is refused.
9. No-receipt return: with `noReceiptReturns = store_credit` a cash refund is refused; to a named customer it asks a
   manager PIN, refunds the catalog price (or the lower price given) as store credit and restocks the item.
10. Promotions: a 10 % product promotion and a "buy 2 get 1" show on a walk-in bill; the receipt and Z agree.
11. Safe drop (More → Safe drop): amount, the safe, a manager's e-mail and PIN. Expected cash falls by the amount; the
    safe account rises. Without the manager it is refused. The list shows safes only, never another till's drawer.
12. Bank deposit (More → Bank deposit): amount, the bank, the slip number. Expected cash falls; the bank account
    rises. The cashier of the shift does this alone (the server's existing rule). Both need a connection.
13. Stock badge: a stock-tracked item shows what is left on its tile; amber at 5 or fewer, red "Out of stock" at
    zero. Sell one: the figure drops within a minute (it follows the stock ledger, posted up to 30 seconds after the
    sale). An item that is not stock-tracked has no badge.
14. Card or mobile money not yet in the bank: Money → Settlements lists the balance; settle it to the bank less the
    fee. The clearing or wallet account returns to zero.
15. Price lists: pick a trade customer, the till goes to their list and nobody is asked. Take the customer off and choose
    the list by hand: the till says that a PIN will be asked, asks once before the payment, and the sale is under POS
    Reports → *Sales by Price List* with the manager's name. Change a price by hand, then the list: the typed price stays.
    Park such a sale after the PIN and let a colleague pay it: no second PIN. Change its quantity first: a new PIN.

## 3. Voids and offline drill

1. Scan 3 items, delete one with a reason before saving: `POST /pos/line-voids` (or the `pos.line_void` op offline)
   records it; Loss Prevention lists the void.
2. Pull the network cable mid-sale (cart already on a server order). Press Pay: the sale completes through the offline
   checkout. Reconnect: the sale syncs once; the old order shows cancelled "Sold as <invoice>".
3. Android till offline: line and order discount ask for a reason; the sale syncs as applied. A discount without
   approval shows "Offline discount without approval" on the invoice and in the audit log, not in the dead letters.
4. Registered web till without a connection: choose a trade list for a walk-in customer. The till asks for a manager's
   PIN and refuses a wrong one. After the connection is back, the sale is in *Sales by Price List* as "reported by the
   till", and nothing is under Sales → Offline sales review.

## 4. Serial / expiry drill (hardware, phones, pharmacy)

1. `serialCapture = required`: selling a phone without scanning its serial is refused before payment; a serial not in
   stock at the till is refused; the right serial sells and that unit leaves stock.
2. `expiredStock = block`: an item whose only stock at the till is expired is refused; `warn` shows a warning only.

## 5. EFRIS certification (before `fiscalProvider = efris`)

1. Install the URA EFRIS offline-mode enabler for the taxpayer and device; set `FISCAL_EFRIS_URL`,
   `FISCAL_EFRIS_TIN`, `FISCAL_EFRIS_DEVICE_NO`, `FISCAL_EFRIS_LEGAL_NAME`, `FISCAL_EFRIS_COMMODITY_CODE`.
2. On a **sandbox** taxpayer: sell a receipt (walk-in), an invoice (buyer with TIN), a 0 % / exempt item and a refund.
   Check in the EFRIS portal: FDN, verification code, tax lines and the credit note application.
3. Stop the enabler and sell: the invoice stays `pending`; restart it: the job signs it within a minute, once
   (lookup by reference before any resend). Stop it again until an issue `failed` (5 attempts): it shows on
   POS → Fiscal queue; Retry sends it under a new reference. An operation in `review` / `unknown`: check the EFRIS
   portal, then Resolve as `issued` (with the FDN) or `not_received` (sends again).
4. Only then switch the organisation to `efris`. Until then keep `none` (or `mock` for demos).

## 6. Android hardware drill (per device model)

1. Receipt printer on each transport the shop uses (More → Receipt printer: Network / Bluetooth / USB): Test print,
   Open drawer. A cash sale prints and kicks the drawer; a card sale prints without the kick; a reprint never kicks.
2. Keyboard-wedge scanner with no field focused: 30 fast scans land in the cart; typing in the search box still works.
3. Case barcode of a product sold in a unit other than its base unit: the line shows the pack in the sales unit.
4. Fresh install on a tenant with the full catalog: the first sync shows page progress and completes; barcode lookups
   are instant.

## 7. Alerts (POS terminals readiness W3)

With `ENABLE_ALERTS=true`, Alerts → Rules lists two POS rules, checked hourly, sent in-app and by e-mail to holders of
`pos:override` unless other recipients are set:

- **POS print failed**: a kitchen ticket failed, may not have printed, or waited more than 10 minutes. Act on it
  from the kitchen screen's print panel (retry, or reprint as a copy).
- **POS fiscal failed**: a fiscal operation failed, or got no answer for an hour. Act on it from POS → Fiscal queue.
  Silent while `fiscalProvider = none`.

Prometheus has the same four figures (`erp_pos_print_jobs_failed`, `erp_pos_print_jobs_stuck`,
`erp_pos_fiscal_failed`, `erp_pos_fiscal_stuck`) with rules in `infra/monitoring/alerts.yml`.

## 8. Scripted drill (non-production stack)

`tools/demo-data/retail/drill.py` runs the money path through the HTTP API and checks the release gates. It prints
PASS, FAIL or SKIP per step with evidence, and exits non-zero when a step fails. Python 3 standard library only.

**Never run it on production.** It sells, refunds, banks cash and closes a shift. It refuses port 3001 and any host
that is not loopback unless `--i-know-this-is-not-production` is passed. Use a copy of the database on its own port
with its own API process.

```bash
cd tools/demo-data/retail
ERP_BASE=http://127.0.0.1:3021/api/v1 DRILL_PASSWORD='<drill users password>' python3 drill.py --confirm DEMO \
  --psql "docker exec <db container> psql -U postgres -d erp" [--steps R2,R5] [--cashier-email <till user>]
```

Accounts used (one password): admin (setup, settlement), manager (PIN approvals, merge), sarah (cashier).
`--psql` runs read-only checks only. Everything it creates is named `RDRILL-*`; nothing is deleted.

| Step | What it proves |
|---|---|
| R0 | A till of its own, two stock-tracked products, a manager PIN, a safe, a bank, a mobile-money wallet method |
| R1 | Shift opens with the float the drawer's ledger holds; 40 of each product received at the till's location |
| R2 | Cash sale with change: stock issued = sold; the stock-levels figure drops by the quantity |
| R3 | Void then settle: the invoice keeps only the line that was left, tied to its order line; payment = bill |
| R4 | Merge two orders and settle: one invoice; the merged-away order can no longer be settled |
| R5 | Refund with restock under a manager PIN: unit back on the shelf, cash out of the drawer, one refund on replay |
| R6 | Mobile-money sale, then settlement to the bank less a fee: wallet back to zero, bank up by the net |
| R7 | Safe drop refused without a manager, accepted with one; bank deposit; expected cash falls by both |
| R8 | Close with a sale still queued on the till: 409 `SYNC_PENDING_OPS`; no override without `pos:override`; then a normal close; Z = payments |
| R9 | Gates: POS revenue and tenders = ledger; on hand = start − net sold; no sold-not-issued finding; drawer ledger = counted cash; no unfinished stock job; no sync dead letter |

Notes:
- An organisation that never saved a payment method gets a default list worked out from its accounts, and the first
  saved method replaces that list. R0 saves the defaults first, so the other tills keep cash, card and bank.
- A card method may only use a bank account or the account mapped as `card_clearing`; the drill uses a mobile-money
  wallet for the settlement step for that reason.
- A bank deposit from the till to a bank account that is also a shift-tracked payment account counts in that
  account's expected balance at the close. With blind close on the expected figure is hidden: the cashier enters the
  deposited amount for that account, or the close is refused with the difference.
- The till asks for the PIN again whenever the cashier's sign-in has ended (after 12 hours, or when the cashier was
  taken off the tills). The shift stays open.
- Still by hand: scanners, printers, the drawer kick, the browser offline mode (§1, §3, §6).

Last run: 2026-12-17 on a freshly seeded DEMO stack built from `phase/R-pos-ready-w3`: see
`docs/audits/2026-12-08-pos-terminals-readiness.md`, "Wave 3".

## 9. Go / no-go

Go when §1–§4 and §6 pass on the pilot hardware, §5 passed on the sandbox (if the shop is VAT-registered), the
scripted drill of §8 passes on a copy of the pilot database, the Z report of the drill shift balances to the drawer
count, and the owner has approved the deviations.
