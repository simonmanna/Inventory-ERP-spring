# Direct sales demo (tenant DEMO)

Nine direct sales (Sales → Sales, `docs/spec/sales-direct.md`), each registered in one API call, so every one has its
real invoice, receipts, stock movement and journal entries:

| Ref | Customer | Shows |
|---|---|---|
| DSDEMO-1 | Walk-in | cash, exact |
| DSDEMO-2 | Walk-in | split tenders: MTN + cash, 5,000 change |
| DSDEMO-3 | Walk-in | card |
| DSDEMO-4 | Mukono Builders Ltd | credit, 30 days, unpaid |
| DSDEMO-5 | Kampala Office Park | credit, 15 days, 30 % paid by bank transfer |
| DSDEMO-6 | Ssenyonga Builders | credit, 45 days, 20 % paid by MTN, **deliver later** |
| DSDEMO-7 | Kato Hardware Ltd | cash (Airtel + cash), **deliver later** |
| DSDEMO-8 | Greenhill Residences | cash paid in full by bank transfer |
| DSDEMO-9 | Victoria Bay Hotel Ltd | credit, 25 % discount over the 5 % limit: **waits for approval** |

```bash
# back up the database first; run on the server
cd tools/demo-data/direct-sales
DS_PASSWORD='<admin password>' python3 seed.py --confirm DEMO --dry   # prices every sale, keeps nothing
DS_PASSWORD='<admin password>' python3 seed.py --confirm DEMO
```

| Variable | Default |
|---|---|
| `ERP_BASE` | `http://127.0.0.1:3001/api/v1` (only localhost is accepted) |
| `DS_ORG` | `DEMO` |
| `DS_EMAIL` | `admin@demo.test` |
| `DS_PASSWORD` | `Admin@123` (the local seed default) |

Re-running is safe: a sale whose `DSDEMO-<n>` customer reference already exists is skipped. A sale whose product,
customer or payment term is missing in the organisation is skipped with a message. Prices come from the price engine
and every sale is dated the run date (registering a sale has no back-dating).

Needs: the block plant products (`BLK-H4`, `BLK-H6`, `BLK-H8`, `BLK-S4`, `BLK-S6`, sellable in the PLM lifecycle and in
stock), the named customers, the payment modes Cash / MTN Mobile Money / Airtel Money / Card / Bank / Bank Account 1,
and the standard payment terms (V851).

Live DEMO was seeded on 2026-12-13: DS-2026-00001 … 00009, UGX 13,292,000.
