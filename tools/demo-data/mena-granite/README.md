# MENA Granite demo company (tenant `MENA`)

A ready-to-use demo company built from the client's product sheets: granite, aggregates, blocks and pavement,
ready-mix, sand and services. Everything goes through the running API (no SQL), so stock, valuation, opening balances
and separation of duties are the real ones. Contact details, staff and partners are fictional; prices are illustrative
UGX (the price levels of `../mena`).

```bash
# back up the database first
cd tools/demo-data/mena-granite
python3 make_images.py                                       # only if images/ is missing
MENA_PASSWORD='<10+ characters>' python3 run.py --confirm MENA     # all steps
MENA_PASSWORD='<...>' python3 run.py --confirm MENA documents      # one step
```

`ERP_BASE` defaults to `http://127.0.0.1:3001/api/v1` (only localhost is accepted). `MENA_ORG` (default `MENA`)
seeds a second copy under another code. All demo users share `MENA_PASSWORD`. Re-running is safe: masters are matched
by code, name or email; opening stock, opening balances and documents are recorded in `state.<ORG>.json`.
`MENA_REFRESH_DOCS=1` rewrites the sample documents that are still drafts. Login is limited to 10 per 5 minutes, so
tokens are cached for 10 minutes in `.tokens.<ORG>.json`.

## Steps

| Step | What it does |
|---|---|
| `org` | `POST /organizations/bootstrap`: MENA Granite Ltd, UGX, Africa/Kampala, admin `admin@menagranite.test` |
| `company` | address/phone/TIN, branches MAIN (Namasuba HQ & Yard) + SHOW (Ntinda Showroom), locations YARD / FACT / SHOW, revenue accounts per product line, Stanbic + Centenary bank accounts, payment terms, expense categories, VAT 18% (default sales tax), FY2027, units m², Rm, trip, product categories, 6 customers + 4 suppliers |
| `staff` | 10 users (Administrator, Sales Manager, 2 Salespeople, Accountant, Finance Manager, AR Clerk, Storekeeper, Dispatcher, Production Supervisor; the last two are custom roles), 6 HR departments, 16 employees (users linked) |
| `catalogue` | 19 products, 64 variants, photos (see below), product photos on quotations |
| `opening` | opening stock import (admin prepares, Finance Manager approves: separation of duties), cash/bank + AR/AP opening balances |
| `documents` | 3 draft quotations and 1 draft sales order (as the Sales Manager), VAT on every line |
| `sales` | 15 posted invoices (29 days ago to today) and 11 customer payments (bank, MTN MoMo; two part-paid, four open). Stock goods are sold only on the seeding day, because the opening stock is dated that day; earlier sales are services and ready-mix |

## Products

| Product | Unit (also sold in) | Variants |
|---|---|---|
| Granite - Royal Red, Dragon Fire, Viscount White, Gray Wave, Spotted Green, Spotted Black with Brown, Spotted Green / Black | m², by size L × W (Rm of a 60 cm strip = 0.6 m²) | thickness 20 / 30 mm |
| Granite Skirting | Rm, by length | 7 colours × height 10 / 15 cm |
| Stone Dust | tonne (m³ = 1.6 t) | 0-5, 0-8, 0-10 mm |
| Aggregate | tonne (m³ = 1.5 t) | 10-14, 14-20, 14-25, 14-27 mm |
| Hardcore, White Sand | tonne (m³ = 1.6 t) | none |
| Hollow Block, Solid Block | piece (m² of wall = 10 pieces) | 4 / 6 / 8 inch |
| Pavement | m², by size (piece = 1/40 m²) | 60 / 80 mm × grey / red / charcoal |
| Ready-Mix Concrete | m², by size (no stock: made to order) | C20 / C25 / C30 × 100 / 150 mm |
| Transport (service) | trip | 4 delivery zones |
| Cutting, Molding (services) | Rm, by length | thickness; 5 edge profiles |

The client's sand sheet lists "Ton and m²"; sand is sold per tonne and per **m³** (owner confirmed 2026-12-03). The ready-mix form records m²,
so ready-mix is sold per m² with the slab depth as a variant.

Images: granite and aggregate photos are the ones the DEMO catalogue uses (`../granite/images`, the client's own photos);
blocks, pavement, ready-mix, sand and transport are drawn by `make_images.py`.

## Live server

Seeded on 2026-12-03 (backup before: `/opt/inventory-erp/backups/pre-mena-demo-20261203-175531.dump`). Opening stock
UGX 231,665,000; cash and bank UGX 112,500,000; receivables 25,650,000; payables 16,900,000. Sales step run the same day: revenue UGX 54.4M ex VAT, VAT 9.8M, cost of sales 10.55M. Sign-ins are in
`/etc/inventory-erp/test-accounts.txt`; the state file sits next to this README on the server.
