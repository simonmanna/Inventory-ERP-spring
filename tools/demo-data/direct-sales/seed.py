"""Direct-sales demo for one organisation, through the running API only (no SQL).

Usage:  DS_PASSWORD='<admin password>' python3 seed.py --confirm DEMO [--dry]
Back up the database first. Safe to re-run: every sale carries the customer reference DSDEMO-<n> and a reference that
already exists on a direct sale is skipped. --dry prices every sale (POST /sales/direct-sales/preview) and keeps nothing.
Environment: ERP_BASE (default http://127.0.0.1:3001/api/v1, localhost only), DS_ORG (DEMO),
DS_EMAIL (admin@demo.test), DS_PASSWORD (Admin@123, the local seed default).

What it makes (docs/spec/sales-direct.md), all dated today, priced by the price engine: three walk-in cash sales
(exact cash; MTN + cash with change; card), named-customer sales on credit (15 / 30 / 45 days; unpaid, part-paid),
two "deliver later" sales (one credit, one cash), a cash sale paid by bank transfer, and a credit sale with a 25 %
discount that waits for approval. Products are the concrete blocks of the DEMO block plant (tools/demo-data/plm-blocks).
"""
import json
import os
import sys
import urllib.error
import urllib.request
import uuid
from decimal import ROUND_HALF_UP, Decimal
from urllib.parse import quote, urlparse

BASE = os.environ.get("ERP_BASE", "http://127.0.0.1:3001/api/v1")
ORG = os.environ.get("DS_ORG", "DEMO")
EMAIL = os.environ.get("DS_EMAIL", "admin@demo.test")
PASSWORD = os.environ.get("DS_PASSWORD", "Admin@123")
TOKEN = None


def call(method, path, body=None, key=False):
    req = urllib.request.Request(BASE + path, data=json.dumps(body).encode() if body is not None else None,
                                 method=method)
    req.add_header("Content-Type", "application/json")
    if key:
        req.add_header("Idempotency-Key", str(uuid.uuid4()))
    if TOKEN:
        req.add_header("Authorization", "Bearer " + TOKEN)
    try:
        with urllib.request.urlopen(req, timeout=120) as res:
            raw = res.read()
            return res.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read().decode(errors="replace")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw[:300]


def ok(method, path, body=None):
    status, res = call(method, path, body)
    if status >= 300:
        raise SystemExit(f"{method} {path} -> {status}: {res}")
    return res


def rows(res):
    return res["data"] if isinstance(res, dict) and "data" in res else res


def login():
    global TOKEN
    if "--confirm" not in sys.argv or sys.argv[sys.argv.index("--confirm") + 1:][:1] != [ORG]:
        raise SystemExit(f"Refusing to run: pass --confirm {ORG} (the organisation this writes to)")
    if urlparse(BASE).hostname not in ("127.0.0.1", "localhost"):
        raise SystemExit("ERP_BASE must be localhost: run this on the server")
    TOKEN = ok("POST", "/auth/login", {"email": EMAIL, "password": PASSWORD, "organizationCode": ORG})["accessToken"]


def whole(v):
    return float(Decimal(str(v)).quantize(Decimal("1"), ROUND_HALF_UP))


def main():
    login()
    dry = "--dry" in sys.argv
    prod = {p["code"]: p["id"] for p in rows(ok("GET", "/products?search=BLK&pageSize=100"))}
    cust = {c["name"]: c["id"] for c in rows(ok("GET", "/partners?type=customer&pageSize=200"))}
    walkin = ok("POST", "/sales/orders/walk-in-customer", {})["id"]
    modes = {m["label"]: m["id"] for m in ok("GET", "/sales/orders/payment-modes")}
    terms = {t["name"]: t["id"] for t in rows(ok("GET", "/payment-terms"))}

    def lines(*ls):
        return [dict(productId=prod[c], quantity=q, **({"discountPercent": d} if d else {})) for c, q, d in ls]

    def tender(mode, amount, ref=None):
        return dict(paymentModeId=modes[mode], amount=amount, **({"reference": ref} if ref else {}))

    # (ref, customer (None = walk-in), cash/credit, payment term, lines, deliver later, tenders for the total)
    sales = [
        ("DSDEMO-1", None, "cash", None, [("BLK-H6", 50, 0)], False, lambda t: [tender("Cash", t)]),
        ("DSDEMO-2", None, "cash", None, [("BLK-H4", 200, 0), ("BLK-S4", 40, 0)], False,
         lambda t: [tender("MTN Mobile Money", whole(t * 0.6), "MP261213A1"), tender("Cash", whole(t * 0.4) + 5000)]),
        ("DSDEMO-3", None, "cash", None, [("BLK-S6", 120, 0)], False, lambda t: [tender("Card", t)]),
        ("DSDEMO-4", "Mukono Builders Ltd", "credit", "30 Days", [("BLK-H8", 1000, 0), ("BLK-S6", 500, 0)], False,
         lambda t: []),
        ("DSDEMO-5", "Kampala Office Park", "credit", "15 Days", [("BLK-H6", 800, 0), ("BLK-H4", 400, 0)], False,
         lambda t: [tender("Bank", whole(t * 0.3), "TRF-KOP-5521")]),
        ("DSDEMO-6", "Ssenyonga Builders", "credit", "45 Days", [("BLK-H8", 600, 0)], True,
         lambda t: [tender("MTN Mobile Money", whole(t * 0.2), "MP261213B7")]),
        ("DSDEMO-7", "Kato Hardware Ltd", "cash", None, [("BLK-S4", 300, 0)], True,
         lambda t: [tender("Airtel Money", whole(t / 2), "AM9912034"), tender("Cash", t - whole(t / 2))]),
        ("DSDEMO-8", "Greenhill Residences", "cash", None, [("BLK-S6", 250, 0), ("BLK-H6", 150, 0)], False,
         lambda t: [tender("Bank Account 1", t, "GHR-TT-0442")]),
        ("DSDEMO-9", "Victoria Bay Hotel Ltd", "credit", "30 Days", [("BLK-H6", 400, 25)], False, lambda t: []),
    ]
    for ref, cname, mode, term, ls, later, tenders in sales:
        if rows(ok("GET", f"/sales/orders?saleType=direct&q={quote(ref)}&pageSize=5")):
            print(ref, "exists, skipped")
            continue
        missing = [c for c, _, _ in ls if c not in prod] + ([cname] if cname and cname not in cust else []) \
            + ([term] if term and term not in terms else [])
        if missing:
            print(ref, "skipped, not in this organisation:", missing)
            continue
        body = dict(partnerId=cust[cname] if cname else walkin, paymentMode=mode, customerRef=ref, lines=lines(*ls),
                    **({"paymentTermId": terms[term]} if term else {}))
        status, preview = call("POST", "/sales/direct-sales/preview", body)
        if status != 200:
            print(ref, "preview refused:", status, preview)
            continue
        total = float(preview["total"])
        paid = tenders(total)
        print(ref, cname or "Walk-in", mode, "total", total, "tenders", [p["amount"] for p in paid],
              "approval", preview.get("approvalReasons") or "-")
        if dry:
            continue
        status, res = call("POST", "/sales/direct-sales", dict(body, deliverLater=later, tenders=paid), key=True)
        if status != 201:
            print("   refused:", status, res)
            continue
        d = res.get("directSale") or {}
        print("   ->", res["number"], d.get("stage"), d.get("invoiceNumber") or "", "change", d.get("change"))


if __name__ == "__main__":
    main()
