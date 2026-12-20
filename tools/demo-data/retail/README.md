# Retail POS drill

`drill.py` runs the retail money path through the HTTP API on a **non-production** stack and checks the release
gates: Z report = payments = ledger, quantity sold = quantity issued, drawer ledger = counted cash, no unfinished
stock job, no sync dead letter. Steps, options and what stays manual: `docs/runbooks/pos-retail-pilot.md` §8.

```bash
ERP_BASE=http://127.0.0.1:3021/api/v1 DRILL_PASSWORD='<drill users password>' python3 drill.py --confirm DEMO \
  --psql "docker exec <db container> psql -U postgres -d erp"
```

It reuses the API client, token cache and SQL helper of `../restaurant/drill.py`. Fixtures are recorded in
`drill-state.<ORG>.json` and tokens in `.drill-tokens.<ORG>.json` (mode 0600); both are git-ignored. Everything it
creates is named `RDRILL-*`; nothing is deleted. With blind close on, the cashier gets no expected cash for an open
shift; the drill then reads it with the manager's login and notes it in the evidence (W4).

A run leaves a `RDRILL-*` register, two products, three cash accounts (safe, bank, wallet) holding the drill's money,
one mobile-money payment method and, when the organisation had no payment method of its own, saved copies of the
default methods. After a run on a tenant people use, delete the `RDRILL` payment method and switch the register and
the two products off.
