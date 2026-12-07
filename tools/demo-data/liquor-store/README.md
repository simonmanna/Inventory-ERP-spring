# Liquor Store retail POS demo (tenant `LIQUOR`)

A ready-to-sell liquor store for trying the **retail POS** (`/pos/terminal`): "Bottle & Barrel Liquor Store",
Kamwokya, Kampala (fictional business, staff and partners). 49 real products - whisky, vodka, gin, rum, cognac,
liqueurs, wine, champagne, beer, cider, mixers and snacks - with real product photos and their real EAN barcodes, so a
USB barcode scanner works at the till. Everything goes through the running API (no SQL), so stock, valuation, opening
balances and separation of duties are the real ones.

```bash
# back up the database first
cd tools/demo-data/liquor-store
python3 fetch_images.py                                          # only if images/ is missing (needs internet)
LIQUOR_PASSWORD='<10+ characters>' python3 run.py --confirm LIQUOR        # all steps
LIQUOR_PASSWORD='<...>' python3 run.py --confirm LIQUOR catalogue         # one step
```

`ERP_BASE` defaults to `http://127.0.0.1:3001/api/v1` (only localhost is accepted). `LIQUOR_ORG` (default `LIQUOR`)
seeds a second copy under another code. All demo users share `LIQUOR_PASSWORD`. Re-running is safe: masters are
matched by code, name or email; opening stock and balances are recorded in `state.<ORG>.json` (git-ignored, keep it
next to the script on the server). Login is limited to 10 per 5 minutes, so tokens are cached for 10 minutes in
`.tokens.<ORG>.json`.

## Steps

| Step | What it does |
|---|---|
| `org` | `POST /organizations/bootstrap`: Bottle & Barrel Liquor Store, UGX, Africa/Kampala, admin `admin@liquorstore.test` |
| `company` | address/phone/TIN; the branch renamed "Kamwokya Shop"; locations SHOP (Shop Floor, the till location) and STORE (Back Store); registers TILL1 / TILL2 on the shop floor (each gets its drawer account DRW-TILL1 / DRW-TILL2); revenue accounts per product line; Stanbic bank account; card settlement account; expense categories; **VAT 18 % included in the shelf price** as the default sales tax; pack units; 12 product categories; 5 customers + 4 suppliers |
| `staff` | roles Cashier, Store Manager, Storekeeper (custom) + the shipped Administrator and Finance Manager; 6 users; till PINs; the manager's override PIN |
| `catalogue` | 47 products + 2 with bottle-size variants (Johnnie Walker Red 375 ml / 750 ml / 1 L, Absolut 350 ml / 700 ml / 1 L), photos, barcodes (product and variant), case / carton / crate units with their own price |
| `opening` | opening stock in SHOP and STORE (admin prepares, Finance Manager approves), opening cash / bank / mobile money, AR and AP |
| `pos` | POS mode `retail` (14-day returns, no-receipt returns to store credit, "no sale" needs approval) and the till tenders: Cash, MTN Mobile Money, Airtel Money, Card |

## Users

| Login | Name | Role | Till PIN |
|---|---|---|---|
| `admin@liquorstore.test` | Daniel Ssempijja | Administrator | - |
| `manager@liquorstore.test` | Patricia Namuli | Store Manager (also the override PIN) | 2468 |
| `cashier1@liquorstore.test` | Ivan Kiggundu | Cashier | 1357 |
| `cashier2@liquorstore.test` | Brenda Achieng | Cashier | 9753 |
| `stock@liquorstore.test` | Ronald Tumusiime | Storekeeper | - |
| `finance@liquorstore.test` | Harriet Nansubuga | Finance Manager | - |

Try it: sign in as a cashier, open **POS -> Terminal**, tap your name and enter the PIN, open the shift on Till 1
(the drawer holds UGX 300,000), then tap products or scan a bottle. Sales post to the drawer account, revenue per
product line, VAT (included) and cost of goods sold, and take stock from the Shop Floor.

## Images

`fetch_images.py` downloads each product's front photo from [Open Food Facts](https://world.openfoodfacts.org) by
its barcode (CC BY-SA 3.0; `IMAGE_FROM` in `data.py` names a clearer entry of the same product where the first one
was poor), trims a white background and pads it to a 600 x 600 white square. `images/CREDITS.md` lists the source of
each photo. Brand names and labels belong to their owners and are used only to show what a demo shop sells.
