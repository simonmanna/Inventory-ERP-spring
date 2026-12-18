# Restaurant POS demo (tenant DEMO)

POS remediation W6. A small table-service restaurant for pilots and drills: three floor zones with 18 tables,
Kitchen and Bar stations each with its own printer, 14 station-routed menu items in four categories, and modifier
groups (steak doneness, main extras, coffee milk). Everything goes through the running API (no SQL). It creates no
stock moves, GL postings or sales.

```bash
# back up the database first
cd tools/demo-data/restaurant
RESTO_ADMIN_PASSWORD='<admin password>' python3 run.py --confirm DEMO                    # POS mode untouched
RESTO_ADMIN_PASSWORD='<admin password>' python3 run.py --confirm DEMO --restaurant-mode  # also posMode=restaurant
```

| Variable | Default |
|---|---|
| `ERP_BASE` | `http://127.0.0.1:3001/api/v1` (only localhost is accepted) |
| `RESTO_ORG` | `DEMO` |
| `RESTO_ADMIN_EMAIL` | `admin@demo.test` |
| `RESTO_ADMIN_PASSWORD` | `Admin@123` (the local seed default) |
| `RESTO_KITCHEN_PRINTER`, `RESTO_BAR_PRINTER` | unset → browser delivery; `host:port` → server delivery (ESC/POS over TCP) |

Re-running is safe: each step is recorded in `state.<ORG>.json` and skipped next time. Delete that file only together
with the data. Menu items are not inventory-tracked, so selling them posts no stock; recipes and combos are left to the
existing beverage/menu demo data.

`--restaurant-mode` changes the organisation's POS settings (courses on, kitchen held until "Send course"). Switch back
in POS settings → mode, or `PATCH /pos/settings {"posMode":"cafe","capabilities":{}}`.

## Scripted pilot drill

`drill.py` runs the pilot drill (`docs/runbooks/pos-restaurant-pilot.md` §2–§6) against this demo through the API, on a
non-production stack only; see runbook §7 for the options and what stays manual. It also serves the fake printers
(`python3 drill.py serve-printer 9101 DIR`).

On an organisation with settings of its own (a copy of a live database, W4):
- **Blind close.** The cashier gets no expected cash for an open shift. The drill then reads the figure with the
  manager's login and says so in the evidence.
- **Service charge.** The drill pays fixed menu-price amounts and tests the service charge in its own step, so it
  switches an organisation's own service charge off at the start and puts it back at the end ("service charge put
  back…"). The saved values are in `drill-state.<ORG>.json` if a run is interrupted.
