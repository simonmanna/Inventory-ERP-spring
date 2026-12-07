"""Liquor Store retail POS demo company, through the running API only (no SQL).

Usage:  LIQUOR_PASSWORD='<10+ chars>' python3 run.py --confirm LIQUOR [org] [company] [staff] [catalogue] [opening] [pos]
With no step names all run in that order. Back up the database first. Safe to re-run: masters are matched by code,
name or email; opening stock and balances are recorded in state.<ORG>.json and not repeated.
"""
import os
import sys

import api
import data as D
from api import Api, ApiError, ids, log, rows, save

ADMIN = f"admin@{D.DOMAIN}"


def admin():
    if not hasattr(admin, "a"):
        admin.a = Api(ADMIN).login()
    return admin.a


# ------------------------------------------------------------------------------------------------------------ org

def step_org():
    try:
        Api(ADMIN).login()
        log("  organisation exists")
        return
    except ApiError as e:
        if e.status not in (400, 401, 404):
            raise
    c = D.COMPANY
    res = Api().call("POST", "/organizations/bootstrap", {
        "organizationCode": api.ORG, "organizationName": c["name"], "timezone": c["timezone"],
        "currencyCode": c["currency"], "adminEmail": ADMIN, "adminFirstName": "Daniel", "adminLastName": "Ssempijja",
        "adminPassword": api.PASSWORD})
    api.STATE["orgId"] = res["organization"]["id"]
    save()
    log("  created", res["organization"])


# -------------------------------------------------------------------------------------------------------- company

def step_company():
    a = admin()
    c = D.COMPANY
    me = a.get("/organizations/me")
    settings = dict(me.get("settings") or {})
    settings.update({"address": c["address"], "phone": c["phone"], "email": c["email"], "taxNumber": c["tin"],
                     "sidebarTagline": "Wines, spirits, beer & mixers"})
    a.patch("/organizations/me/settings", {"settings": settings})

    # one shop: rename the bootstrap branch (if any) instead of leaving an unused one
    br = ids("branch")
    have = rows(a.get("/branches", pageSize=100))
    code, name = D.BRANCH
    mine = next((b for b in have if b["code"] == code), None) or (have[0] if len(have) == 1 else None)
    if mine:
        a.patch(f"/branches/{mine['id']}", {"name": name, "timezone": c["timezone"]})
        br[code] = mine["id"]
    else:
        br[code] = a.post("/branches", {"code": code, "name": name, "timezone": c["timezone"]})["id"]
    loc = ids("location")
    have = {l["code"]: l["id"] for l in rows(a.get("/inventory/locations", pageSize=200))}
    for lcode, lname, typ in D.LOCATIONS:
        loc[lcode] = have.get(lcode) or a.post("/inventory/locations", {
            "code": lcode, "name": lname, "type": typ, "branchId": br[code]})["id"]
    save()

    # tills on the shop floor (each creates its drawer account DRW-<code>, which the opening balances fund)
    have = {r["code"]: r["id"] for r in rows(a.get("/cash-registers"))}
    reg = ids("register")
    for rcode, rname in D.REGISTERS:
        reg[rcode] = have.get(rcode) or a.post("/cash-registers", {
            "code": rcode, "name": rname, "locationId": loc["SHOP"], "branchId": br[code]})["id"]
    save()

    # chart of accounts additions, bank register
    cats = {}
    for x in rows(a.get("/account-categories")):
        cats[x.get("key") or x["name"].lower().replace(" ", "_").replace("-", "_")] = x["id"]
    acc = ids("account")
    for x in rows(a.get("/accounts", pageSize=500)):
        acc[x["code"]] = x["id"]
    for acode, aname, ckey, parent in D.ACCOUNTS:
        if acode not in acc:
            acc[acode] = a.post("/accounts", {"code": acode, "name": aname, "categoryId": cats[ckey],
                                              "parentAccountId": acc.get(parent), "isPostable": True})["id"]
    save()
    banks = {b.get("accountId") for b in rows(a.get("/bank-accounts"))}
    for acode, bname, bank, number in D.BANKS:
        if acc[acode] not in banks:
            a.post("/bank-accounts", {"accountId": acc[acode], "name": bname, "bankName": bank,
                                      "accountNumber": number})
    have = {x["name"] for x in rows(a.get("/expense-categories"))}
    for acode, ename in D.EXPENSE_CATEGORIES:
        if ename not in have:
            a.post("/expense-categories", {"name": ename, "ledgerAccountId": acc[acode]})

    # VAT 18 % included in the shelf price, the default sales tax
    taxes = {t.get("code"): t["id"] for t in rows(a.get("/taxes", pageSize=100))}
    if "VAT18I" not in taxes:
        taxes["VAT18I"] = a.post("/taxes", {"name": "VAT 18% (incl.)", "code": "VAT18I", "type": "vat", "rate": 18,
                                            "isInclusive": True, "vatCategory": "standard"})["id"]
    ids("tax")["VAT18I"] = taxes["VAT18I"]
    a.put("/settings/company", {"defaultSalesTaxId": taxes["VAT18I"]})

    # pack units (count category): a case or crate of N bottles; the factor is set per product
    uom = {u["code"]: u for u in rows(a.get("/uoms", pageSize=200))}
    for ucode, uname, sym in D.PACK_UNITS:
        if ucode not in uom:
            uom[ucode] = a.post("/uoms", {"code": ucode, "name": uname, "symbol": sym,
                                          "categoryId": uom["UNIT"]["categoryId"], "factor": 1, "ratio": 1,
                                          "uomType": "bigger"})
    ids("uom").update({k: v["id"] for k, v in uom.items()})

    pc = ids("pcat")
    have = {x["name"]: x["id"] for x in rows(a.get("/product-categories", pageSize=200))}
    for cname, income in reversed(list(D.CATEGORIES.items())):  # lists show the newest first: Whisky leads
        pc[cname] = have.get(cname) or a.post("/product-categories", {"name": cname,
                                                                      "incomeAccountId": acc[income]})["id"]
    save()

    par = ids("partner")
    have = {p.get("code"): p["id"] for p in rows(a.get("/partners", pageSize=500)) if p.get("code")}
    for pcode, pname, cust, supp, phone, email, company in D.PARTNERS:
        body = {"code": pcode, "name": pname, "isCompany": company, "isCustomer": cust, "isSupplier": supp}
        if phone:
            body["phone"] = phone
        if email:
            body["email"] = email
        par[pcode] = have.get(pcode) or a.post("/partners", body)["id"]
    save()
    log("  locations", len(loc), "categories", len(pc), "partners", len(par))


# ---------------------------------------------------------------------------------------------------------- staff

def step_staff():
    a = admin()
    roles = {r["name"]: r for r in rows(a.get("/roles", pageSize=100))}
    for name, (desc, perms) in D.CUSTOM_ROLES.items():
        if name not in roles:
            roles[name] = a.post("/roles", {"name": name, "description": desc, "permissions": perms})
        elif set(roles[name].get("permissions") or []) != set(perms):
            roles[name] = a.patch(f"/roles/{roles[name]['id']}", {"permissions": perms})
    fm = roles["Finance Manager"]
    want = sorted(set(fm.get("permissions") or []) | set(D.FINANCE_MANAGER_EXTRA))
    if set(want) != set(fm.get("permissions") or []):
        a.patch(f"/roles/{fm['id']}", {"permissions": want})
    users = {u["email"]: u["id"] for u in rows(a.get("/users", pageSize=200))}
    uid = ids("user")
    for local, first, last, role, _job, pin in D.STAFF:
        email = f"{local}@{D.DOMAIN}"
        uid[local] = users.get(email) or a.post("/users", {"email": email, "password": api.PASSWORD,
                                                           "firstName": first, "lastName": last,
                                                           "roleIds": [roles[role]["id"]]})["id"]
        if pin:
            a.post(f"/users/{uid[local]}/pin", {"pin": pin}, key=f"pin|{local}|{pin}")
    save()
    # the manager's override PIN authorises voids, refunds and price overrides at the till
    mgr = next(s for s in D.STAFF if s[0] == "manager")
    Api(f"manager@{D.DOMAIN}").login().post("/pos/override/pin", {"pin": mgr[5]})
    log("  users", len(uid))


# ------------------------------------------------------------------------------------------------------ catalogue

def size_attribute(a):
    have = {x["name"]: x for x in a.get("/variant-attributes")}
    sizes = []
    for _c, _n, _cat, _d, vs in D.SIZED:
        sizes += [v[0] for v in vs if v[0] not in sizes]
    if "Bottle Size" not in have:
        have["Bottle Size"] = a.post("/variant-attributes", {"name": "Bottle Size", "displayType": "pills",
                                                             "values": [{"name": s} for s in sizes]})
    x = have["Bottle Size"]
    return x["id"], {v["name"]: v["id"] for v in x["values"]}


def product_body(a, code, name, cat, desc, price, cost, image, pack):
    uom, pc = ids("uom"), ids("pcat")
    body = {"code": code, "sku": code, "name": name, "description": desc, "productType": "stockable",
            "categoryId": pc[cat], "uomId": uom["UNIT"], "salesUomId": uom["UNIT"], "purchaseUomId": uom["UNIT"],
            "salesPrice": price, "costPrice": cost, "trackInventory": True, "canBeSold": True, "isActive": True,
            "allowFractionalSale": False, "stockPolicy": "warn", "costingMethod": "AVCO",
            "taxId": ids("tax")["VAT18I"], "image": image}
    if pack:
        ucode, factor, pack_price = pack
        body["units"] = [{"uomId": uom[ucode], "factor": factor, "isSales": True, "isPurchase": True,
                          "salePrice": pack_price}]
    return body


def step_catalogue():
    a = admin()
    have = {p["code"]: p["id"] for p in rows(a.get("/products", pageSize=500)) if p.get("code")}
    prod = ids("product")
    upload = lambda code: a.upload(os.path.join(api.IMAGES, code + ".jpg"))["id"]  # noqa: E731
    # the till grid lists the newest product first: create in reverse catalogue order (sized ones after their
    # category's first product, so Johnnie Walker Red and Absolut lead their shelves)
    order = []
    for p in D.P:
        order += [("s", s) for s in D.SIZED if s[2] == p[2] and ("s", s) not in order]
        order.append(("p", p))
    for kind, x in reversed(order):
        code = x[0]
        if code not in have:
            if kind == "p":
                _c, name, cat, _bc, price, cost, _qty, pack, desc = x
            else:
                _c, name, cat, desc, sizes = x
                pack, price, cost = None, sizes[0][2], sizes[0][3]
            have[code] = a.post("/products", product_body(a, code, name, cat, desc, price, cost, upload(code),
                                                          pack))["id"]
            log("  created", code)
        prod[code] = have[code]
        save()

    att, val = size_attribute(a)
    for code, name, cat, desc, sizes in D.SIZED:
        base = sizes[0]
        pid = prod[code]
        if not a.get(f"/products/{pid}/variants"):
            cfg = a.put(f"/products/{pid}/attribute-lines", {"lines": [
                {"attributeId": att, "valueIds": [val[s[0]] for s in sizes]}]})
            line = cfg["lines"][0]
            a.patch(f"/products/{pid}/attribute-lines/{line['id']}/values", {"values": [
                {"valueId": val[s[0]], "priceExtra": s[2] - base[2]} for s in sizes if s[2] != base[2]]})
        by_size = {v["attributes"].get("Bottle Size"): v for v in a.get(f"/products/{pid}/variants")}
        for size, barcode, price, cost, _qty in sizes:
            v = by_size[size]
            if v.get("barcode") != barcode:
                a.patch(f"/products/{pid}/variants/{v['id']}", {
                    "sku": f"{code}-{size.replace(' ', '').upper()}", "barcode": barcode,
                    "description": f"{name} {size}"})

    # product barcodes: the product form has no barcode field, the product import sets it on existing products
    rows_in = [{"rowNo": n, "code": code, "barcode": bc} for n, (code, _nm, _c, bc, *_r) in enumerate(D.P, 1)]
    pre = a.post("/products/import/preview", {"rows": rows_in})
    todo = [r for r in (pre.get("rows") or []) if r.get("action") == "update"]
    errs = [r for r in (pre.get("rows") or []) if r.get("errors")]
    if errs:
        raise SystemExit(f"Barcode import refused: {str(errs)[:1500]}")
    if todo:
        a.post("/products/import/apply", {"rows": rows_in, "previewToken": pre["previewToken"], "approve": True,
                                           "fileName": "liquor-barcodes.csv"})
    log("  products", len(prod), "barcodes set on", len(todo))


# -------------------------------------------------------------------------------------------------------- opening

def finance():
    if not hasattr(finance, "a"):
        finance.a = Api(f"finance@{D.DOMAIN}").login()
    return finance.a


def step_opening():
    a = admin()
    if not api.done("opening_stock"):
        rows_in = []
        for code, _n, _c, _b, _p, cost, (shop, store), *_r in D.P:
            rows_in += [{"productCode": code, "locationCode": "SHOP", "quantity": str(shop), "unitCost": str(cost)},
                        {"productCode": code, "locationCode": "STORE", "quantity": str(store), "unitCost": str(cost)}]
        for code, _n, _c, _d, sizes in D.SIZED:
            for size, _bc, _p, cost, (shop, store) in sizes:
                sku = f"{code}-{size.replace(' ', '').upper()}"
                rows_in += [{"productCode": code, "variantSku": sku, "locationCode": lc, "quantity": str(q),
                             "unitCost": str(cost)} for lc, q in (("SHOP", shop), ("STORE", store))]
        for n, r in enumerate(rows_in, 1):
            r["rowNo"] = n
        pre = a.post("/inventory/opening-stock/preview", {"rows": rows_in, "fileName": "liquor-opening-stock.csv"})
        errs = [r for r in (pre.get("rows") or []) if r.get("errors")]
        if errs or not pre.get("previewToken"):
            raise SystemExit(f"Opening stock preview refused: {str(errs or pre)[:1500]}")
        res = finance().post("/inventory/opening-stock/import", {
            "rows": rows_in, "previewToken": pre["previewToken"], "approve": True,
            "fileName": "liquor-opening-stock.csv", "notes": "Opening stock at go-live (demo)"})
        api.STATE["openingStockRun"] = res.get("id") or res.get("runId")
        api.mark("opening_stock")
        log("  opening stock:", {k: res.get(k) for k in ("status", "totalValue") if k in res})
    if not api.done("opening_balances"):
        acc, par = ids("account"), ids("partner")
        cash = sum(D.OPENING_CASH.values())
        lines = [{"accountId": acc[c], "debit": v, "credit": 0, "description": "Opening balance"}
                 for c, v in D.OPENING_CASH.items()]
        lines.append({"accountId": acc["3010"], "debit": 0, "credit": cash, "description": "Owner's capital"})
        res = a.post("/opening-balances", {
            "date": api.day(-30), "reference": "GO-LIVE-OPENING", "accounts": lines,
            "customers": [{"partnerId": par[p], "amount": v, "dueDate": api.day(7), "reference": "Opening AR " + p}
                          for p, v in D.OPENING_AR.items()],
            "suppliers": [{"partnerId": par[p], "amount": v, "dueDate": api.day(14), "reference": "Opening AP " + p}
                          for p, v in D.OPENING_AP.items()]})
        api.STATE["openingBalances"] = res.get("batchId") or res.get("id")
        api.mark("opening_balances")
        log("  opening balances posted")


# ------------------------------------------------------------------------------------------------------------ pos

def step_pos():
    a = admin()
    a.patch("/pos/settings", {"posMode": "retail", "retail": {
        "returnWindowDays": 14, "noSaleRequiresApproval": True, "autoPrintReceipt": False,
        "refundToStoreCredit": True, "noReceiptReturns": "store_credit"}})
    acc = ids("account")
    have = {m["code"]: m for m in rows(a.get("/accounts/pos-payment-methods"))}
    for n, (code, label, kind, acode, ref) in enumerate(D.PAYMENT_METHODS):
        if code not in have:
            a.post("/accounts/pos-payment-methods", {
                "code": code, "label": label, "kind": kind, "accountId": acc[acode] if acode else None,
                "sortOrder": n, "isActive": True, "requiresReference": ref, "trackInShift": True})
    methods = a.get("/pos/payment-methods")
    log("  registers", len(ids("register")), "payment methods",
        [(m.get("code"), m.get("kind"), bool(m.get("accountId"))) for m in (methods or [])])


STEPS = {"org": step_org, "company": step_company, "staff": step_staff, "catalogue": step_catalogue,
         "opening": step_opening, "pos": step_pos}


def main():
    api.guard(sys.argv)
    chosen = sys.argv[3:] or list(STEPS)
    for s in chosen:
        if s not in STEPS:
            raise SystemExit(f"Unknown step {s}; choose from {list(STEPS)}")
    for s in chosen:
        log("==", s)
        STEPS[s]()
    log("done")


if __name__ == "__main__":
    main()
