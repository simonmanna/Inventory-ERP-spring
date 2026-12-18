"""Scripted retail POS drill (docs/runbooks/pos-retail-pilot.md §8) through the HTTP API.

Usage (NON-PRODUCTION stack only):

  ERP_BASE=http://127.0.0.1:3021/api/v1 DRILL_PASSWORD=... \\
    python3 drill.py --confirm DEMO --psql "docker exec <db> psql -U postgres -d erp" [--steps R1,R2,...]

It opens a shift on a till of its own, sells, voids a line and settles, merges two orders, refunds with restock, takes
a mobile-money payment and settles it to the bank, drops cash to the safe, banks cash, closes the shift and checks the release
gates: Z report = payments = ledger, quantity sold = quantity issued, drawer ledger = counted cash, no open stock
posting job, no sync dead letter. Each step prints PASS / FAIL / SKIP with evidence; the exit code is 1 when a step
failed.

Every record it creates is named RDRILL-*; nothing is deleted. It refuses port 3001 and any host that is not loopback
unless --i-know-this-is-not-production is passed. The API client, the token cache and the SQL helper are the restaurant
drill's (tools/demo-data/restaurant/drill.py); --psql runs read-only checks only.
"""
import argparse
import importlib.util
import json
import os
import sys
import time
import uuid
from decimal import Decimal
from urllib.parse import urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("restaurant_drill", os.path.join(HERE, "..", "restaurant", "drill.py"))
R = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(R)

ORG = os.environ.get("DRILL_ORG", "DEMO")
D = Decimal
Fail, Skip, log, money = R.Fail, R.Skip, R.log, R.money
PRICE_A, PRICE_B = 5000, 3000
STEPS = []


def step(num, title):
    def deco(fn):
        STEPS.append((num, title, fn))
        return fn
    return deco


class Drill(R.Drill):
    def __init__(self, args):
        self.args, self.base, self.seed = args, args.base, {}
        self.state = json.load(open(R.DRILL_STATE_FILE)) if os.path.exists(R.DRILL_STATE_FILE) else {}
        self.results, self.ctx, self.run_started = [], {}, None

    def on_hand(self, product):
        if not self.ctx.get("location"):
            raise Skip("no open drill shift (R1 failed)")
        return D(self.sql1('SELECT coalesce(sum(quantity), 0) FROM "StockItem" WHERE "productId" = %s AND'
                           ' "locationId" = %s', product, self.ctx["location"]))

    def wait_on_hand(self, product, want, seconds=90):
        """Stock is posted by a job right after the sale; wait for it instead of guessing."""
        deadline = time.time() + seconds
        while True:
            got = self.on_hand(product)
            if got == want or time.time() > deadline:
                return got
            time.sleep(1.5)

    def levels(self, product):
        body = self.as_("cashier").ok("GET", f"/pos/stock-levels?cashSessionId={self.session_id()}")
        rows = [r for r in body.get("products", []) if r["productId"] == product]
        return sum((D(str(r["available"])) for r in rows), D(0)) if rows else None

    def expected_cash(self):
        return R.expected_cash(self, self.session_id())

    def recon(self):
        return self.as_("admin").ok("GET", "/reports/accounting/pos-gl-reconciliation")

    def sale(self, lines, tenders, tendered=None):
        body = {"cashSessionId": self.session_id(), "orderType": "takeaway", "lines": lines, "tenders": tenders}
        if tendered is not None:
            body["amountTendered"] = tendered
        r = self.as_("cashier").keyed("POST", "/pos/checkout", body)
        if r.status != 200:
            raise Fail(f"checkout: {r}")
        self.ctx.setdefault("invoices", []).append(r.body["invoiceId"])
        return r.body

    def pline(self, which, qty):
        return {"productId": self.state["product." + which], "description": "RDRILL item " + which, "quantity": qty,
                "unitPrice": PRICE_A if which == "A" else PRICE_B}


def _rows(body):
    if isinstance(body, dict):
        return body.get("data") or body.get("rows") or body.get("items") or []
    return body or []


def _tender_row(recon, method):
    for r in (recon.get("tenders") or {}).get("rows") or []:
        if r.get("method") == method or r.get("paymentMethod") == method or r.get("key") == method:
            return r
    return None


@step("R0", "setup: logins, a till of its own, two stocked products, manager PIN, a safe and a bank account")
def s_setup(d):
    adm = d.as_("admin")
    sfx = d.state.setdefault("sfx", uuid.uuid4().hex[:4].upper())
    if "register" not in d.state:
        d.state["register"] = adm.ok("POST", "/cash-registers", {"code": "RDRILL-" + sfx,
                                                                   "name": "RDRILL till " + sfx})["id"]
        d.save()
    if "pin" not in d.state:
        d.state["pin"] = str(10_000_000 + int.from_bytes(os.urandom(4), "big") % 89_999_999)
        d.save()
    d.as_("manager").ok("POST", "/pos/override/pin", {"pin": d.state["pin"]})
    for which, price in (("A", PRICE_A), ("B", PRICE_B)):
        if "product." + which not in d.state:
            d.state["product." + which] = adm.ok("POST", "/products", {
                "code": f"RDRILL-{which}-{sfx}", "name": f"RDRILL item {which} {sfx}", "productType": "stockable",
                "trackInventory": True, "salesPrice": price, "costPrice": price // 2})["id"]
            d.save()
    for key, body in (("safe", {"code": "RDS" + sfx, "name": "RDRILL safe " + sfx, "accountType": "cash"}),
                      ("bank", {"code": "RDB" + sfx, "name": "RDRILL bank " + sfx, "accountType": "bank",
                                "bankName": "Drill Bank"})):
        if key not in d.state:
            d.state[key] = adm.ok("POST", "/accounts/cash-flow", body)["id"]
            d.save()
    # A mobile-money method of the drill's own on a wallet account, so R6 has a balance to settle to the bank. (A card
    # method may only use a bank account or the account mapped as card_clearing.)
    if "clearing" not in d.state:
        d.state["clearing"] = adm.ok("POST", "/accounts/cash-flow", {
            "code": "RDC" + sfx, "name": "RDRILL wallet " + sfx, "accountType": "mobile_money"})["id"]
        d.save()
    if "wallet_method" not in d.state:
        # An organisation with no payment method of its own gets a default list worked out from its accounts; the
        # first saved method replaces that list. Save the defaults first, so every till keeps cash, card and bank.
        # The drill's own wallet is left out of that copy: it gets one method of its own just below, and two methods
        # with the same label showed twice on the payment screen (live test 2026-12-18).
        if not adm.ok("GET", "/accounts/pos-payment-methods"):
            for m in d.as_("cashier").ok("GET", "/pos/payment-methods"):
                if str(m.get("id", "")).startswith("synthetic:") and m.get("accountId") != d.state["clearing"]:
                    body = {k: m[k] for k in ("code", "label", "kind", "provider", "accountId", "sortOrder",
                                              "requiresReference", "trackInShift") if m.get(k) is not None}
                    adm.ok("POST", "/accounts/pos-payment-methods", body)
        d.state["wallet_method"] = adm.ok("POST", "/accounts/pos-payment-methods", {
            "code": "RDRILL-MOMO-" + sfx, "label": "RDRILL wallet " + sfx, "kind": "mobile_money",
            "accountId": d.state["clearing"], "trackInShift": False})["id"]
        d.save()
    d.ctx["wallet_account"] = d.state["clearing"]
    d.ctx["caps"] = (adm.ok("GET", "/pos/settings").get("capabilities") or {})
    return (f"register={d.state['register'][:8]} products A={d.state['product.A'][:8]} B={d.state['product.B'][:8]} "
            f"safe={d.state['safe'][:8]} bank={d.state['bank'][:8]} wallet={d.ctx['wallet_account'][:8]}")


@step("R1", "open the shift as the cashier; receive 40 of each product at the till's stock location")
def s_open(d):
    cash = d.as_("cashier")
    reg = d.state["register"]
    cur = cash.call("GET", f"/cash-sessions/open?registerId={reg}")
    if cur.status == 200 and isinstance(cur.body, dict) and cur.body.get("id") and cur.body.get("status") == "open":
        d.ctx["session"] = cur.body["id"]
        note = "reused open shift"
    else:
        # The drawer holds what its ledger account says (the last count, less what was banked after it).
        carried = D(d.sql1('SELECT coalesce(sum(l."baseDebit" - l."baseCredit"), 0) FROM "JournalLine" l JOIN'
                           ' "JournalEntry" e ON e.id = l."journalEntryId" WHERE e.status::text = \'posted\' AND'
                           ' l."accountId" = (SELECT "defaultAccountId" FROM "CashRegister" WHERE id = %s)', reg))
        r = cash.keyed("POST", "/cash-sessions/open", {"cashRegisterId": reg, "openingFloat": float(carried)})
        if r.status not in (200, 201):
            raise Fail(f"open shift: {r}")
        d.ctx["session"] = r.body["id"]
        note = f"opened, float={carried}"
    d.ctx["since_sql"] = d.sql1("SELECT now()")
    d.ctx["drawer"] = d.sql1('SELECT "drawerAccountId" FROM "CashSession" WHERE id = %s', d.ctx["session"])
    levels = cash.ok("GET", f"/pos/stock-levels?cashSessionId={d.ctx['session']}")
    d.ctx["location"] = levels.get("locationId")
    if not d.ctx["location"]:
        raise Fail("the till has no stock location (set one on the register or in POS settings)")
    if not d.state.get("stocked"):
        adm = d.as_("admin")
        adj = adm.keyed("POST", "/inventory/adjustments", {
            "locationId": d.ctx["location"], "responsibleById": d.uid("admin"), "approvedById": d.uid("manager"),
            "reason": "initial_count", "notes": "RDRILL opening stock",
            "items": [{"productId": d.state["product.A"], "qtyActual": 40},
                      {"productId": d.state["product.B"], "qtyActual": 40}]})
        if adj.status not in (200, 201):
            raise Fail(f"stock adjustment: {adj}")
        ok = None
        for role in ("manager", "admin"):
            ok = d.as_(role).keyed("POST", f"/inventory/adjustments/{adj.body['id']}/approve", {})
            if ok.status in (200, 201):
                break
        if ok.status not in (200, 201):
            raise Fail(f"approve the stock adjustment: {ok}")
        d.state["stocked"] = True
        d.save()
    a, b = d.on_hand(d.state["product.A"]), d.on_hand(d.state["product.B"])
    d.ctx["start"] = {"A": a, "B": b}
    d.ctx["sold"] = {"A": D(0), "B": D(0)}
    d.ctx["recon0"] = d.recon()
    d.ctx["counts0"] = d.as_("admin").ok("GET", "/pos/posting-monitor/counts")
    return f"session={d.ctx['session']} {note}; location={d.ctx['location'][:8]}; on hand A={a} B={b}"


@step("R2", "cash sale of 3 A with change: stock issued = sold; the tile badge figure drops by 3")
def s_sale(d):
    pa = d.state["product.A"]
    before, badge0 = d.on_hand(pa), d.levels(pa)
    exp0 = d.expected_cash()
    sale = d.sale([d.pline("A", 3)], [{"method": "cash", "amount": 3 * PRICE_A}], tendered=20000)
    d.ctx["sale_invoice"] = sale["invoiceId"]
    d.ctx["sold"]["A"] += 3
    after = d.wait_on_hand(pa, before - 3)
    badge1, exp1 = d.levels(pa), d.expected_cash()
    ev = (f"invoice={sale.get('invoiceNumber')} change={sale.get('change', sale.get('changeDue'))}; on hand "
          f"{before} -> {after}; badge {badge0} -> {badge1}; expected cash {exp0} -> {exp1}"
          + ("; blind close is on: the cashier is not told the expected cash (manager's figure used)"
             if d.ctx.get("blind") else ""))
    errs = []
    if before - after != 3:
        errs.append(f"stock issued {before - after}, sold 3")
    if badge0 is None or badge1 is None or badge0 - badge1 != 3:
        errs.append("the stock-levels figure did not drop by 3")
    if exp1 - exp0 != 3 * PRICE_A:
        errs.append("expected cash did not rise by the sale")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("R3", "void then settle: order of 2 A + 1 B, void the B line, settle; invoice = payment, only A leaves stock")
def s_void_settle(d):
    cash = d.as_("cashier")
    pa, pb = d.state["product.A"], d.state["product.B"]
    a0, b0 = d.on_hand(pa), d.on_hand(pb)
    order = cash.ok("POST", "/pos/orders", {"orderType": "takeaway", "guestCount": 1, "cashSessionId": d.session_id(),
                                           "lines": [d.pline("B", 1), d.pline("A", 2)]})
    full = cash.ok("GET", f"/pos/orders/{order['id']}")
    items = full.get("items") or full.get("lines") or []
    b_line = next(i for i in items if i.get("productId") == pb)
    a_line = next(i for i in items if i.get("productId") == pa)
    body = {"reason": "Customer changed mind", "quantity": 1, "overrideById": d.uid("manager"),
            "overridePin": d.state["pin"]}
    v = cash.keyed("DELETE", f"/pos/orders/{order['id']}/items/{b_line['id']}", body)
    if v.status not in (200, 201):
        raise Fail(f"void the B line: {v}")
    total = money(cash.ok("GET", f"/pos/orders/{order['id']}")["totalAmount"])
    r = cash.keyed("POST", f"/pos/orders/{order['id']}/settle", {"cashSessionId": d.session_id(), "tenders": [
        {"method": "cash", "amount": float(total)}]})
    if r.status != 200:
        raise Fail(f"settle after the void: {r}")
    inv = r.body["invoiceId"]
    d.ctx.setdefault("invoices", []).append(inv)
    d.ctx["sold"]["A"] += 2
    a1 = d.wait_on_hand(pa, a0 - 2)
    b1 = d.on_hand(pb)
    lines = d.sql('SELECT "productId", quantity, "orderItemId" FROM "InvoiceItem" WHERE "invoiceId" = %s', inv)
    paid = D(d.sql1('SELECT coalesce(sum(pa.amount), 0) FROM "PaymentAllocation" pa WHERE pa."invoiceId" = %s', inv))
    inv_total = D(d.sql1('SELECT "totalAmount" FROM "Invoice" WHERE id = %s', inv))
    ev = (f"order total after void={total}; invoice lines={len(lines)} total={inv_total} paid={paid}; "
          f"A {a0} -> {a1}, B {b0} -> {b1}")
    errs = []
    if money(total) != money(2 * PRICE_A) or money(inv_total) != money(total) or money(paid) != money(total):
        errs.append("order, invoice and payment disagree after the void")
    if len(lines) != 1 or lines[0][0] != pa or lines[0][2] != a_line["id"]:
        errs.append("the invoice line is not the order line that was left (orderItemId)")
    if a0 - a1 != 2 or b1 != b0:
        errs.append("stock moved for the voided line, or not for the sold one")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("R4", "merge two open orders (1 A, 2 B) and settle the merged order: one invoice, both lines, payment = bill")
def s_merge(d):
    cash = d.as_("cashier")
    pa, pb = d.state["product.A"], d.state["product.B"]
    a0, b0 = d.on_hand(pa), d.on_hand(pb)
    mk = lambda ln: cash.ok("POST", "/pos/orders", {"orderType": "takeaway", "guestCount": 1,
                                                     "cashSessionId": d.session_id(), "lines": [ln]})
    target, source = mk(d.pline("A", 1)), mk(d.pline("B", 2))
    m = d.as_("manager").call("POST", f"/pos/orders/{target['id']}/merge", {"sourceOrderId": source["id"]})
    if m.status not in (200, 201):
        raise Fail(f"merge: {m}")
    total = money(cash.ok("GET", f"/pos/orders/{target['id']}")["totalAmount"])
    src = cash.call("GET", f"/pos/orders/{source['id']}")
    late = cash.keyed("POST", f"/pos/orders/{source['id']}/settle", {"cashSessionId": d.session_id(), "tenders": [
        {"method": "cash", "amount": 2 * PRICE_B}]})
    r = cash.keyed("POST", f"/pos/orders/{target['id']}/settle", {"cashSessionId": d.session_id(), "tenders": [
        {"method": "cash", "amount": float(total)}]})
    if r.status != 200:
        raise Fail(f"settle the merged order: {r}")
    d.ctx.setdefault("invoices", []).append(r.body["invoiceId"])
    d.ctx["sold"]["A"] += 1
    d.ctx["sold"]["B"] += 2
    a1, b1 = d.wait_on_hand(pa, a0 - 1), d.wait_on_hand(pb, b0 - 2)
    n_inv = d.sql1('SELECT count(*) FROM "Invoice" WHERE "orderId" IN (%s, %s)', target["id"], source["id"])
    ev = (f"merged total={total}; source order status={(src.body or {}).get('status')}; settling the source -> "
          f"{late.status}; invoices for both orders={n_inv}; A {a0} -> {a1}, B {b0} -> {b1}")
    errs = []
    if money(total) != money(PRICE_A + 2 * PRICE_B):
        errs.append("merged total is not the sum of both orders")
    if late.status in (200, 201) or n_inv != "1":
        errs.append("the merged-away order could still be settled, or two invoices exist")
    if a0 - a1 != 1 or b0 - b1 != 2:
        errs.append("stock issued != sold on the merged order")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("R5", "refund 1 of the 3 A with restock (manager PIN): stock +1, cash out of the drawer, one refund on replay")
def s_refund(d):
    inv = d.need("sale_invoice", "needs R2")
    pa = d.state["product.A"]
    a0, exp0 = d.on_hand(pa), d.expected_cash()
    line = d.sql1('SELECT id FROM "InvoiceItem" WHERE "invoiceId" = %s AND "productId" = %s', inv, pa)
    body = {"reason": "RDRILL faulty item", "overrideById": d.uid("manager"), "overridePin": d.state["pin"],
            "stockDisposition": "restock", "cashSessionId": d.session_id(), "lines": [{"lineId": line, "quantity": 1}]}
    key = str(uuid.uuid4())
    r1 = d.as_("cashier").call("POST", f"/pos/invoices/{inv}/refund", body, key)
    if r1.status not in (200, 201):
        r1 = d.as_("manager").call("POST", f"/pos/invoices/{inv}/refund", body, key)
        d.ctx["refund_by"] = "manager"
    if r1.status not in (200, 201):
        raise Fail(f"refund: {r1}")
    r2 = d.as_(d.ctx.get("refund_by", "cashier")).call("POST", f"/pos/invoices/{inv}/refund", body, key)
    d.ctx["sold"]["A"] -= 1
    a1 = d.wait_on_hand(pa, a0 + 1)
    exp1 = d.expected_cash()
    n = d.sql1('SELECT count(*) FROM "PosRefund" WHERE "invoiceId" = %s', inv)
    ev = (f"refund -> {r1.status} (by {d.ctx.get('refund_by', 'cashier')}), replay -> {r2.status}; refunds={n}; "
          f"A {a0} -> {a1}; expected cash {exp0} -> {exp1}")
    errs = []
    if a1 - a0 != 1:
        errs.append("the returned unit is not back on the shelf")
    if exp0 - exp1 != PRICE_A:
        errs.append("expected cash did not fall by the refund")
    if n != "1":
        errs.append("the replay made a second refund")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("R6", "mobile-money sale, then settle the wallet balance to the bank: wallet back to where it was, bank up")
def s_wallet_settlement(d):
    acct = d.ctx["wallet_account"]
    pb = d.state["product.B"]
    b0 = d.on_hand(pb)
    bal = lambda a: D(d.sql1('SELECT coalesce(sum(l."baseDebit" - l."baseCredit"), 0) FROM "JournalLine" l JOIN'
                             ' "JournalEntry" e ON e.id = l."journalEntryId" WHERE l."accountId" = %s AND'
                             ' e.status::text = \'posted\'', a))
    w0, bank0 = bal(acct), bal(d.state["bank"])
    sale = d.sale([d.pline("B", 4)], [{"method": "mobile_money", "amount": 4 * PRICE_B, "accountId": acct,
                                         "reference": "RDRILL-MOMO-" + uuid.uuid4().hex[:6]}])
    d.ctx["sold"]["B"] += 4
    b1 = d.wait_on_hand(pb, b0 - 4)
    w1 = bal(acct)
    sources = d.as_("admin").ok("GET", "/cash-sessions/tender-settlements/sources")
    src = next((s for s in sources.get("sources", []) if s.get("accountId") == acct), None) or {}
    gross, fee = 4 * PRICE_B, 300
    fee_account = d.sql1('SELECT a.id FROM "Account" a JOIN "AccountCategory" c ON c.id = a."categoryId" WHERE'
                         ' a."organizationId" = (SELECT "organizationId" FROM "CashSession" WHERE id = %s) AND'
                         ' c."reportSection" = \'operating_expense\' AND a."isPostable" AND a."isActive" AND'
                         ' a."deletedAt" IS NULL ORDER BY a.code LIMIT 1', d.session_id())
    st = d.as_("admin").keyed("POST", "/cash-sessions/tender-settlements", {
        "sourceAccountId": acct, "destinationAccountId": d.state["bank"], "grossAmount": gross, "feeAmount": fee,
        "feeAccountId": fee_account, "reference": "RDRILL-BATCH-" + uuid.uuid4().hex[:6],
        "settledAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())})
    if st.status not in (200, 201):
        raise Fail(f"tender settlement: {st}")
    w2, bank1 = bal(acct), bal(d.state["bank"])
    ev = (f"invoice={sale.get('invoiceNumber')}; wallet {w0} -> {w1} -> {w2}; bank {bank0} -> {bank1} "
          f"(gross {gross}, fee {fee}); settlement page listed it with balance={src.get('balance')} suggested="
          f"{src.get('suggestedAmount')} directToBank={src.get('directToBank')}; B {b0} -> {b1}")
    errs = []
    if w1 - w0 != gross or w2 != w0:
        errs.append("the wallet account did not rise by the sale and return after the settlement")
    if bank1 - bank0 != gross - fee:
        errs.append("the bank did not receive gross less the fee")
    if not src or D(str(src.get("suggestedAmount") or 0)) != gross or src.get("directToBank"):
        errs.append("the settlement page did not list the wallet balance to settle")
    if b0 - b1 != 4:
        errs.append("stock issued != sold")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("R7", "safe drop (manager PIN) and bank deposit from the till: targets listed, expected cash falls by both")
def s_drop_and_bank(d):
    cash = d.as_("cashier")
    sid = d.session_id()
    targets = cash.ok("GET", f"/cash-sessions/{sid}/drop-targets")
    safes, banks = [s["id"] for s in targets.get("safes", [])], [b["id"] for b in targets.get("banks", [])]
    exp0 = d.expected_cash()
    drop, deposit = 10000, 15000
    nopin = cash.keyed("POST", "/cash-sessions/movement", {
        "sessionId": sid, "movementType": "pay_out", "amount": drop, "counterpartAccountId": d.state["safe"],
        "reason": "Safe drop"})
    mv = cash.keyed("POST", "/cash-sessions/movement", {
        "sessionId": sid, "movementType": "pay_out", "amount": drop, "counterpartAccountId": d.state["safe"],
        "reason": "Safe drop: RDRILL bag 1", "approverEmail": R.USERS["manager"], "managerPin": d.state["pin"]})
    if mv.status not in (200, 201):
        raise Fail(f"safe drop: {mv} (without a manager: {nopin.status})")
    dep = cash.keyed("POST", f"/cash-sessions/{sid}/banking", {
        "destinationAccountId": d.state["bank"], "amount": deposit, "bankName": "Drill Bank",
        "reference": "RDRILL-SLIP-1"})
    if dep.status not in (200, 201):
        raise Fail(f"bank deposit: {dep}")
    exp1 = d.expected_cash()
    d.ctx["banked"] = D(drop + deposit)
    ev = (f"targets: safes={len(safes)} banks={len(banks)}, drill safe listed={d.state['safe'] in safes}, drill bank "
          f"listed={d.state['bank'] in banks}, drawer listed={d.ctx['drawer'] in safes + banks}; drop without a "
          f"manager -> {nopin.status}; drop -> {mv.status}; deposit -> {dep.status}; expected cash {exp0} -> {exp1}")
    errs = []
    if d.state["safe"] not in safes or d.state["bank"] not in banks or d.ctx["drawer"] in safes + banks:
        errs.append("drop targets are wrong")
    if "balance" in json.dumps(targets):
        errs.append("drop targets show a balance")
    if nopin.status in (200, 201):
        errs.append("a pay-out went through without a manager")
    if exp0 - exp1 != drop + deposit:
        errs.append("expected cash did not fall by the drop and the deposit")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("R8", "close with a sale still queued on the till: refused (SYNC_PENDING_OPS); then a normal close; Z = payments")
def s_close(d):
    sid = d.session_id()
    cash = d.as_("cashier")
    expected = d.expected_cash()
    body = {"sessionId": sid, "closingCounted": float(expected), "notes": "RDRILL close"}
    tracked = d.sql('SELECT DISTINCT "accountId" FROM "PosPaymentMethod" WHERE "organizationId" = (SELECT'
                    ' "organizationId" FROM "CashSession" WHERE id = %s) AND "isActive" AND "deletedAt" IS NULL AND'
                    ' "trackInShift" AND "accountId" IS NOT NULL', sid)
    if tracked:
        body.update({"uncountedAccounts": {r[0]: "Card batch settled separately (drill)" for r in tracked},
                     "approvedById": d.uid("manager"), "managerPin": d.state["pin"]})
    queued = cash.keyed("POST", "/cash-sessions/close", {**body, "pendingSyncCount": 1})
    forced = cash.keyed("POST", "/cash-sessions/close", {**body, "pendingSyncCount": 1,
                                                         "syncOverrideReason": "RDRILL: try to close anyway"})
    still_open = d.sql1('SELECT status::text FROM "CashSession" WHERE id = %s', sid)
    r = cash.keyed("POST", "/cash-sessions/close", body)
    if r.status != 200:
        raise Fail(f"close: {r} (queued -> {queued}, forced -> {forced.status})")
    d.ctx["closed"], d.ctx["counted"] = True, expected
    z = cash.call("GET", f"/pos/reports/z-report?cashSessionId={sid}")
    if z.status != 200:
        z = d.as_("manager").call("GET", f"/pos/reports/z-report?cashSessionId={sid}")
    if z.status != 200:
        raise Fail(f"z-report: {z}")
    d.ctx["z"] = z.body
    zt, pays = R._z_tenders(z.body), d.payments_by_tender(sid)
    code = (queued.body or {}).get("code") if isinstance(queued.body, dict) else None
    ev = (f"close with 1 queued sale -> {queued.status} {code}; with a reason but no pos:override -> {forced.status}; "
          f"shift then {still_open}; close -> 200 counted={expected}; Z tenders={ {k: str(v) for k, v in zt.items()} }; "
          f"payments={ {k: str(v) for k, v in pays.items()} }")
    errs = []
    if queued.status != 409 or code != "SYNC_PENDING_OPS":
        errs.append("a close over a queued sale was not refused with SYNC_PENDING_OPS")
    if forced.status in (200, 201) or still_open != "open":
        errs.append("the cashier closed over a queued sale without pos:override")
    if {k: money(v) for k, v in zt.items() if v} != {k: money(v) for k, v in pays.items() if v}:
        errs.append("Z-report tenders != payments by tender")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("R9", "release gates: Z = payments = ledger; sold = issued; drawer ledger = counted cash; no open job or dead "
            "letter")
def s_gates(d):
    sid = d.session_id()
    if not d.ctx.get("closed"):
        raise Skip("needs R8")
    errs, ev = [], []
    # 1. each invoice of the shift has a balanced journal of its total; allocations = invoices
    inv = d.sql('SELECT id, "invoiceNumber", "totalAmount", "journalEntryId" FROM "Invoice" WHERE "cashSessionId" = %s',
                sid)
    for iid, num, total, je in inv:
        if not je:
            errs.append(f"{num}: no journal entry")
            continue
        dr, cr = (D(x) for x in d.sql('SELECT coalesce(sum("baseDebit"),0), coalesce(sum("baseCredit"),0) FROM'
                                      ' "JournalLine" WHERE "journalEntryId" = %s', je)[0])
        if dr != cr or money(dr) != money(total):
            errs.append(f"{num}: journal {dr}/{cr} != invoice {total}")
    # 2. POS side and ledger side of the app's own report moved by the same amount over the drill
    r0, r1 = d.ctx["recon0"], d.recon()
    pos_moved = D(str(r1["pos"]["expectedNetRevenue"])) - D(str(r0["pos"]["expectedNetRevenue"]))
    gl_moved = D(str(r1["gl"]["actualNetRevenue"])) - D(str(r0["gl"]["actualNetRevenue"]))
    ev.append(f"invoices={len(inv)}; net revenue moved: POS {pos_moved} = ledger {gl_moved}")
    if pos_moved != gl_moved:
        errs.append("POS revenue and ledger revenue moved by different amounts")
    tender_ev = []
    for row in (r1.get("tenders") or {}).get("rows") or []:
        name = row.get("method") or row.get("paymentMethod") or row.get("key")
        old = next((x for x in (r0.get("tenders") or {}).get("rows") or []
                    if (x.get("method") or x.get("paymentMethod") or x.get("key")) == name), {})
        p = D(str(row.get("pos") or 0)) - D(str(old.get("pos") or 0))
        g = D(str(row.get("gl") or 0)) - D(str(old.get("gl") or 0))
        if p or g:
            tender_ev.append(f"{name}: POS {p} / ledger {g}")
        if p != g:
            errs.append(f"tender {name}: POS {p} != ledger {g}")
        if int(row.get("unposted") or 0) != int(old.get("unposted") or 0):
            errs.append(f"tender {name}: unposted payments appeared")
    ev.append("tenders moved: " + ("; ".join(tender_ev) or "none"))
    # 3. quantity sold = quantity issued, per product, and the app's own sold-not-issued check did not grow
    for which in ("A", "B"):
        now = d.on_hand(d.state["product." + which])
        want = d.ctx["start"][which] - d.ctx["sold"][which]
        ev.append(f"{which}: start {d.ctx['start'][which]} - net sold {d.ctx['sold'][which]} = {want}, on hand {now}")
        if now != want:
            errs.append(f"product {which}: on hand {now} != start - net sold {want}")
    c0, c1 = d.ctx["counts0"], d.as_("admin").ok("GET", "/pos/posting-monitor/counts")
    sni = lambda c: int(((c.get("soldNotIssued") or {}).get("count")) or 0)
    ev.append(f"sold-not-issued {sni(c0)} -> {sni(c1)}")
    if sni(c1) > sni(c0):
        errs.append("sold-not-issued findings appeared")
    # 4. the drawer account in the ledger = the cash counted at close
    drawer = D(d.sql1('SELECT coalesce(sum(l."baseDebit" - l."baseCredit"), 0) FROM "JournalLine" l JOIN "JournalEntry"'
                      ' e ON e.id = l."journalEntryId" WHERE l."accountId" = %s AND e.status::text = \'posted\'',
                      d.ctx["drawer"]))
    ev.append(f"drawer ledger {drawer} = counted {d.ctx['counted']} (after {d.ctx.get('banked', 0)} dropped and banked)")
    if money(drawer) != money(d.ctx["counted"]):
        errs.append("drawer ledger balance != counted cash")
    # 5. nothing left behind
    jobs = d.sql('SELECT j.status::text, count(*) FROM "StockPostingJob" j WHERE j."invoiceId" IN (SELECT id FROM'
                 ' "Invoice" WHERE "cashSessionId" = %s) AND j.status::text NOT IN (\'completed\', \'done\','
                 ' \'succeeded\') GROUP BY 1', sid)
    dl = d.sql('SELECT count(*) FROM "SyncOpDeadLetter" WHERE status::text IN (\'open\', \'investigating\') AND'
               ' "createdAt" >= %s', d.ctx["since_sql"])
    ev.append(f"open stock posting jobs={jobs or 0}; sync dead letters since the start={dl[0][0] if dl else 0}")
    if jobs:
        errs.append(f"stock posting jobs not finished: {jobs}")
    if dl and dl[0][0] != "0":
        errs.append("sync dead letters open")
    if errs:
        raise Fail("; ".join(errs) + " | " + "; ".join(ev))
    return "; ".join(ev)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--confirm", required=True)
    ap.add_argument("--steps", help="comma list of step numbers (default: all); R0 and R1 always run")
    ap.add_argument("--base", default=os.environ.get("ERP_BASE", "http://127.0.0.1:3001/api/v1"))
    ap.add_argument("--psql", required=True, help='read-only SQL checks, e.g. "docker exec <db> psql -U postgres -d erp"')
    ap.add_argument("--cashier-email", help="the till user (default sarah@demo.test)")
    ap.add_argument("--i-know-this-is-not-production", action="store_true", dest="not_prod")
    args = ap.parse_args()
    if args.confirm != ORG:
        raise SystemExit(f"Pass --confirm {ORG} to run the drill against tenant {ORG}.")
    u = urlparse(args.base)
    if (u.hostname not in ("127.0.0.1", "localhost") or (u.port or 80) == 3001) and not args.not_prod:
        raise SystemExit(f"Refusing {args.base}: the drill writes sales, refunds and a shift close. Use a "
                         "non-production stack on loopback (not port 3001), or pass --i-know-this-is-not-production.")
    password = os.environ.get("DRILL_PASSWORD")
    if not password:
        raise SystemExit("Set DRILL_PASSWORD (the drill users' password).")
    R.USERS.clear()
    R.USERS.update({"admin": "admin@demo.test", "manager": "manager@demo.test",
                    "cashier": args.cashier_email or "sarah@demo.test"})
    R.DRILL_STATE_FILE = os.path.join(HERE, f"drill-state.{ORG}.json")
    R.TOKEN_FILE = os.path.join(HERE, f".drill-tokens.{ORG}.json")
    d = Drill(args)
    d.tokens = R.Tokens(args.base, password)
    for role in R.USERS:
        d.tokens.get(role)
    wanted = set(args.steps.split(",")) if args.steps else None
    fails = 0
    for num, title, fn in STEPS:
        if wanted and num not in wanted and num not in ("R0", "R1"):
            continue
        t0 = time.time()
        try:
            ev, res = fn(d), "PASS"
        except Skip as e:
            res, ev = "SKIP", str(e)
        except Fail as e:
            res, ev = "FAIL", str(e)
            fails += 1
        except Exception as e:  # a crash in the drill itself is a failure too, with its trace
            import traceback
            res, ev = "FAIL", f"drill error: {e!r} {traceback.format_exc(limit=3)}"
            fails += 1
        d.results.append((num, res, title, ev))
        log(f"[{res}] {num} {title} ({time.time() - t0:.1f}s)\n        {ev}")
    log(f"\n{sum(1 for r in d.results if r[1] == 'PASS')} passed, {fails} failed, "
        f"{sum(1 for r in d.results if r[1] == 'SKIP')} skipped")
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
