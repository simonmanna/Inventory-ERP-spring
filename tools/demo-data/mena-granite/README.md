# MENA Granite demo company (tenant `MENA`)

A ready-to-use demo company built from the client's product sheets: granite, aggregates, blocks and pavement,
ready-mix, sand and services. Everything goes through the running API (no SQL), so stock, valuation, opening balances
and separation of duties are the real ones. Contact details, staff and partners are fictional; prices are illustrative
UGX (the price levels of `../mena`).

```bash
# back up the database first
cd tools/demo-data/mena-granite
python3 make_images.py                                       # only if images/ is missing
MENA_PASSWORD='<10+ characters>' python3 run.py --confirm MENA     # the first seeding's steps
MENA_PASSWORD='<...>' python3 run.py --confirm MENA documents      # one step
MENA_PASSWORD='<...>' python3 run.py --confirm MENA additions      # the steps added on 2026-12-22, in order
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
| `company` | address/phone/TIN, branches MAIN (Namasuba HQ & Yard) + SHOW (the showroom: Ntinda until 2026-12-22, now Kabalagala), locations YARD / FACT / SHOW, revenue accounts per product line, Stanbic + Centenary bank accounts, payment terms, expense categories, VAT 18% (default sales tax), FY2027, units m², Rm, trip, product categories, 6 customers + 4 suppliers |
| `staff` | 10 users (Administrator, Sales Manager, 2 Salespeople, Accountant, Finance Manager, AR Clerk, Storekeeper, Dispatcher, Production Supervisor; the last two are custom roles), 6 HR departments, 16 employees (users linked) |
| `catalogue` | 19 products, 64 variants, photos (see below), product photos on quotations |
| `opening` | opening stock import (admin prepares, Finance Manager approves: separation of duties), cash/bank + AR/AP opening balances |
| `documents` | 3 draft quotations and 1 draft sales order (as the Sales Manager), VAT on every line |
| `sales` | 15 posted invoices (29 days ago to today) and 11 customer payments (bank, MTN MoMo; two part-paid, four open). Stock goods are sold only on the seeding day, because the opening stock is dated that day; earlier sales are services and ready-mix |

### Added on 2026-12-22 (`additions`)

Owner's request: employees Daniel and Alena with full administrator rights, both salespeople; Namasuba and Kabalagala as
the two branches, each with stock and sales; the supplier "Market"; CRM and Goals & Performance demo data. The owner
chose to rename the Ntinda showroom to Kabalagala (so the company keeps two branches) rather than add a third one.

| Step | What it does |
|---|---|
| `team` | Logins `daniel@` and `alena@` with the Administrator role; HR employees MG-017 Daniel (Branch Sales Lead, Namasuba) and MG-018 Alena (Showroom Sales Lead, Kabalagala) in Sales, linked to the logins; each works in their branch (the branch a sale is booked to) |
| `branches` | Branch SHOW and location SHOW renamed to Kabalagala; every employee gets a branch (Brian, Juliet and Alena at Kabalagala) and a line manager; an immediate transfer YARD → SHOW of 30 mm slabs, pavers and blocks (prepared by the admin, approved by Daniel) |
| `suppliers` | Supplier `S-MKT` "Market" for open-market cash purchases |
| `branch_sales` | 15 posted invoices with receipts: 8 at Namasuba by Daniel (stock from the yard) and 7 at Kabalagala by Alena (stock from the showroom), 18 days ago to today. The invoice route books a branch only for users limited to branches, so each seller is limited to their branch while their invoices are written and the limit is lifted again afterwards |
| `crm` | CRM rights for the Salesperson and Sales Manager roles (the shipped sales templates have none for the pipeline); sources, tags, lost reasons; teams "Namasuba Sales" (Daniel, Grace, Sarah; UGX 150M a month) and "Kabalagala Showroom" (Alena, Brian; UGX 60M); 6 prospects; 10 open opportunities across every stage, 3 won, 2 lost; 5 leads; 10 activities (overdue, today, upcoming, done); 3 quotations with real products (two sent); 3 cases; customers assigned to salespeople; and one deal from end to end (below) |
| `performance` | Goals & Performance with MENA's own people: managers for all six departments, the HR team "Kabalagala Showroom", five typed KPIs (`MG-…`), approvers (Administrator role) for departments and the company, Joseph Mukasa as general manager, and 6 closed months plus the running one of scorecards: prepared, approved, measured, evaluated (see `performance.py`) |

**The end-to-end deal** (Alena, Kabalagala): walk-in lead "Show-flat kitchens - Kisugu Garden Apartments" → converted
to an opportunity with a new customer → site visit done → quotation (Royal Red 30 mm, cutting, half-bullnose edges,
transport) submitted, sent and accepted → converted to a sales order (the opportunity is won) → confirmed → delivered
from the showroom (issued, departed, proof of delivery) → invoiced and posted → paid into Stanbic; a follow-up
opportunity for the remaining 10 apartments stays open in Proposition.

**Goals & Performance cast:** Joseph Mukasa (general manager) prepares the company scorecard, Daniel approves it and the
department scorecards are approved by Joseph; Sarah Nakato (Sales) and David Kato (Finance) prepare their departments';
Alena prepares the Kabalagala team's scorecard and hands its targets down to Brian Okello (falling back, under target)
and Juliet Namatovu (improving); Daniel prepares Grace Atim's (steady, at or above target); David prepares Esther
Nabirye's (typed rates and averages). Last month Brian still waits for his evaluation by Alena and Esther's evaluation
waits for Joseph; this month Esther's targets wait for Joseph. Past months can be evaluated only after the hourly
calculation (20 minutes past the hour): the step waits for it (`MENA_PERF_WAIT=0` stops instead; run it again later).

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
