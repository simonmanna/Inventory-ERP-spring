"""MENA Granite demo company, through the running API only (no SQL).

Usage:  MENA_PASSWORD='<10+ chars>' python3 run.py --confirm MENA [org] [company] [staff] [catalogue] [opening] [documents]
        MENA_PASSWORD='<10+ chars>' python3 run.py --confirm MENA additions     (the steps added on 2026-12-22)
With no step names the first seeding's steps run in that order. Back up the database first. Safe to re-run: masters are matched by code,
name or email; opening entries and documents are recorded in state.<ORG>.json and not repeated.
"""
import os
import sys

import api
import data as D
from api import Api, ApiError, ids, log, rows, save

ADMIN = "admin@menagranite.test"
DOMAIN = "menagranite.test"


def admin():
    if not hasattr(admin, "a"):
        admin.a = Api(ADMIN).login()
    return admin.a


# ------------------------------------------------------------------------------------------------------------ org

def step_org():
    probe = Api(ADMIN)
    try:
        probe.login()
        log("  organisation exists")
        return
    except ApiError as e:
        if e.status not in (400, 401, 404):
            raise
    c = D.COMPANY
    res = Api().call("POST", "/organizations/bootstrap", {
        "organizationCode": c["code"], "organizationName": c["name"], "timezone": c["timezone"],
        "currencyCode": c["currency"], "adminEmail": ADMIN, "adminFirstName": "Joseph", "adminLastName": "Mukasa",
        "adminPassword": api.PASSWORD})
    api.STATE["orgId"] = res["organization"]["id"]
    save()
    log("  created", res["organization"])


# -------------------------------------------------------------------------------------------------------- company

def step_company():
    a = admin()
    me = a.get("/organizations/me")
    settings = dict(me.get("settings") or {})
    c = D.COMPANY
    settings.update({"address": c["address"], "phone": c["phone"], "email": c["email"], "taxNumber": c["tin"],
                     "sidebarTagline": "Granite, aggregates, blocks & ready-mix"})
    a.patch("/organizations/me/settings", {"settings": settings})

    # branches and locations
    br = ids("branch")
    for b in rows(a.get("/branches", pageSize=100)):
        br[b["code"]] = b["id"]
    for code, name in D.BRANCHES:
        if code in br:
            a.patch(f"/branches/{br[code]}", {"name": name, "timezone": c["timezone"]})
        else:
            br[code] = a.post("/branches", {"code": code, "name": name, "timezone": c["timezone"]})["id"]
    loc = ids("location")
    have = {l["code"]: l["id"] for l in rows(a.get("/inventory/locations", pageSize=200))}
    for code, name, typ, bcode in D.LOCATIONS:
        loc[code] = have.get(code) or a.post("/inventory/locations", {"code": code, "name": name, "type": typ,
                                                                      "branchId": br[bcode]})["id"]
    save()

    # chart of accounts additions, bank registers
    cats = {}
    for x in rows(a.get("/account-categories")):
        cats[x.get("key") or x["name"].lower().replace(" ", "_").replace("-", "_")] = x["id"]
    acc = ids("account")
    for x in rows(a.get("/accounts", pageSize=500)):
        acc[x["code"]] = x["id"]
    for code, name, ckey, parent in D.ACCOUNTS:
        if code not in acc:
            acc[code] = a.post("/accounts", {"code": code, "name": name, "categoryId": cats[ckey],
                                             "parentAccountId": acc.get(parent), "isPostable": True})["id"]
    save()
    banks = {b.get("accountId") for b in rows(a.get("/bank-accounts"))}
    for code, name, bank, number in D.BANKS:
        if acc[code] not in banks:
            a.post("/bank-accounts", {"accountId": acc[code], "name": name, "bankName": bank,
                                      "accountNumber": number})

    # payment terms, expense categories, VAT, next fiscal year
    term = ids("term")
    have = {t["code"]: t["id"] for t in rows(a.get("/payment-terms", pageSize=100)) if t.get("code")}
    for code, name, days in D.PAYMENT_TERMS:
        term[code] = have.get(code) or a.post("/payment-terms", {
            "code": code, "name": name, "netDays": days, "method": "net_days" if days else "immediate"})["id"]
    have = {x["name"] for x in rows(a.get("/expense-categories"))}
    for code, name in D.EXPENSE_CATEGORIES:
        if name not in have:
            a.post("/expense-categories", {"name": name, "ledgerAccountId": acc[code]})
    taxes = {t.get("code"): t["id"] for t in rows(a.get("/taxes", pageSize=100))}
    if "VAT18" not in taxes:
        taxes["VAT18"] = a.post("/taxes", {"name": "VAT 18%", "code": "VAT18", "type": "vat", "rate": 18,
                                           "isInclusive": False, "vatCategory": "standard"})["id"]
    ids("tax")["VAT18"] = taxes["VAT18"]
    a.put("/settings/company", {"defaultSalesTaxId": taxes["VAT18"]})  # owner: VAT 18% on every sale by default
    periods = {p["name"] for p in rows(a.get("/fiscal-periods"))}
    if "FY2027" not in periods:
        a.post("/fiscal-periods", {"name": "FY2027", "startDate": "2027-01-01", "endDate": "2027-12-31"})

    # units: square metre (new Area category), running metre, truck trip
    uom = {u["code"]: u for u in rows(a.get("/uoms", pageSize=200))}
    ucats = {x["name"]: x for x in rows(a.get("/uom-categories"))}
    if "M2" not in uom:
        if "Area" not in ucats:
            ucats["Area"] = a.post("/uom-categories", {"name": "Area"})
        uom["M2"] = a.post("/uoms", {"code": "M2", "name": "Square metre", "symbol": "m²",
                                     "categoryId": ucats["Area"]["id"], "category": "area", "factor": 1, "ratio": 1,
                                     "uomType": "reference", "isBase": True})
        a.patch(f"/uom-categories/{ucats['Area']['id']}", {"referenceUomId": uom["M2"]["id"]})
    for code, name, sym, like in (("RM", "Running metre", "Rm", "M"), ("TRIP", "Truck trip", "trip", "UNIT")):
        if code not in uom:
            uom[code] = a.post("/uoms", {"code": code, "name": name, "symbol": sym,
                                         "categoryId": uom[like]["categoryId"], "factor": 1, "ratio": 1,
                                         "uomType": "bigger"})
    STATE_u = ids("uom")
    STATE_u.update({k: v["id"] for k, v in uom.items()})

    # product categories with their income accounts
    pc = ids("pcat")
    have = {x["name"]: x["id"] for x in rows(a.get("/product-categories", pageSize=200))}
    for name, income in D.CATEGORIES.items():
        pc[name] = have.get(name) or a.post("/product-categories", {"name": name,
                                                                    "incomeAccountId": acc[income]})["id"]
    save()

    # customers and suppliers
    par = ids("partner")
    have = {p.get("code"): p["id"] for p in rows(a.get("/partners", pageSize=500)) if p.get("code")}
    for code, name, cust, supp, t, phone, email, company in D.PARTNERS:
        body = {"code": code, "name": name, "isCompany": company, "isCustomer": cust, "isSupplier": supp,
                "paymentTermId": term[t]}
        if phone:
            body["phone"] = phone
        if email:
            body["email"] = email
        par[code] = have.get(code) or a.post("/partners", body)["id"]
    save()
    log("  branches", len(br), "locations", len(loc), "partners", len(par))


# ---------------------------------------------------------------------------------------------------------- staff

def step_staff():
    a = admin()
    roles = {r["name"]: r["id"] for r in rows(a.get("/roles", pageSize=100))}
    known = None
    for name, (desc, perms) in D.CUSTOM_ROLES.items():
        if name not in roles:
            roles[name] = a.post("/roles", {"name": name, "description": desc, "permissions": perms})["id"]
    users = {u["email"]: u["id"] for u in rows(a.get("/users", pageSize=200))}
    uid = ids("user")
    for local, first, last, role, *_ in D.STAFF:
        email = f"{local}@{DOMAIN}"
        if role not in roles:
            raise SystemExit(f"Role {role} is missing in {api.ORG}")
        uid[local] = users.get(email) or a.post("/users", {"email": email, "password": api.PASSWORD,
                                                           "firstName": first, "lastName": last,
                                                           "roleIds": [roles[role]]})["id"]
    save()

    # HR: departments, employees (users linked), workers without a login
    try:
        depts = {d["name"]: d["id"] for d in rows(a.get("/hr/departments", limit=100))}
    except ApiError as e:
        log("  HR module not reachable, staff users only:", e)
        return
    for i, name in enumerate(D.DEPARTMENTS, 1):
        if name not in depts:
            depts[name] = a.post("/hr/departments", {"name": name, "code": f"D{i:02d}"})["id"]
    emps = {e.get("employeeCode"): e["id"] for e in rows(a.get("/hr/employees", limit=200))}
    emp = ids("employee")
    people = [(f, l, job, dept, local) for local, f, l, _, job, dept, _ in D.STAFF] + \
             [(f, l, job, dept, None) for f, l, job, dept in D.WORKERS]
    for n, (first, last, job, dept, local) in enumerate(people, 1):
        code = f"MG-{n:03d}"
        if code not in emps:
            body = {"employeeCode": code, "firstName": first, "lastName": last, "jobTitle": job,
                    "departmentId": depts[dept], "employmentType": "FULL_TIME", "hireDate": "2024-01-15",
                    "phone": f"+256 701 {n:03d} 000", "payFrequency": "MONTHLY"}
            if local:
                body["email"] = f"{local}@{DOMAIN}"
            emps[code] = a.post("/hr/employees", body)["id"]
            if local:
                try:
                    a.post(f"/hr/employees/{emps[code]}/link-user", {"userId": uid[local]})
                except ApiError as e:
                    log("  link-user skipped", code, e.status)
        emp[code] = emps[code]
    save()
    log("  users", len(uid), "employees", len(emp))


# ------------------------------------------------------------------------------------------------------ catalogue

def attributes(a):
    have = {x["name"]: x for x in a.get("/variant-attributes")}
    for name, (display, values) in D.ATTRIBUTES.items():
        if name not in have:
            have[name] = a.post("/variant-attributes", {"name": name, "displayType": display, "values": [
                {"name": v, **({"htmlColor": c} if c else {})} for v, c in values]})
    return ({n: x["id"] for n, x in have.items()},
            {n: {v["name"]: v["id"] for v in x["values"]} for n, x in have.items()})


def step_catalogue():
    a = admin()
    att, val = attributes(a)
    uom, pc = ids("uom"), ids("pcat")
    have = {p["code"]: p["id"] for p in rows(a.get("/products", pageSize=200)) if p.get("code")}
    prod = ids("product")
    images = {}
    for p in D.products():
        if p["code"] in have:
            prod[p["code"]] = have[p["code"]]
            log("  skip", p["code"])
            continue
        if p["img"] not in images:
            images[p["img"]] = a.upload(os.path.join(api.IMAGES, p["img"] + ".jpg"))["id"]
        stocked = p["type"] == "stockable"
        body = {"code": p["code"], "sku": p["code"], "name": p["name"], "description": p["desc"],
                "productType": p["type"], "categoryId": pc[p["cat"]], "uomId": uom[p["uom"]],
                "salesUomId": uom[p["uom"]], "purchaseUomId": uom[p["uom"]], "salesPrice": p["price"],
                "costPrice": p["cost"], "trackInventory": stocked, "canBeSold": True,
                "isActive": True,
                "allowFractionalSale": p.get("fractional", True), "image": images[p["img"]]}
        if stocked:
            body["stockPolicy"] = "warn"
            body["costingMethod"] = "AVCO"
        if p["units"]:
            body["units"] = [{"uomId": uom[u], "factor": f, "isSales": s, "isPurchase": pu}
                             for u, f, s, pu in p["units"]]
        pid = a.post("/products", body)["id"]
        prod[p["code"]] = pid
        save()
        if p.get("sizing"):
            mode, l, w, h = p["sizing"]
            sz = {"sizingMode": mode, "sizingUnit": "m", "defaultLength": l}
            if w:
                sz["defaultWidth"] = w
            if h:
                sz["defaultHeight"] = h
            a.put(f"/products/{pid}/sizing", sz)
        if p["lines"]:
            cfg = a.put(f"/products/{pid}/attribute-lines", {"lines": [
                {"attributeId": att[n], "valueIds": [val[n][v] for v, _ in vs]} for n, vs in p["lines"]]})
            for line in cfg["lines"]:
                n = next(k for k, i in att.items() if i == line["attributeId"])
                extras = [{"valueId": val[n][v], "priceExtra": e} for v, e in dict(p["lines"])[n] if e]
                if extras:
                    a.patch(f"/products/{pid}/attribute-lines/{line['id']}/values", {"values": extras})
            for i, v in enumerate(a.get(f"/products/{pid}/variants"), 1):
                a.patch(f"/products/{pid}/variants/{v['id']}", {"sku": f"{p['code']}-{i:02d}",
                                                                "description": f"{p['name']} - {v['name']}"})
        log("  created", p["code"])
    # product photos on quotations, VAT available per line
    try:
        a.put("/sales/settings", {"quoteLineImages": True})
    except ApiError as e:
        log("  sales settings skipped:", e.status)
    save()


# -------------------------------------------------------------------------------------------------------- opening

def variant_sku(a, pid, want, cache={}):
    if pid not in cache:
        cache[pid] = a.get(f"/products/{pid}/variants")
    for v in cache[pid]:
        if all(v["attributes"].get(k) == x for k, x in want.items()):
            return v["sku"]
    raise SystemExit(f"No variant {want} on {pid}")


def finance():
    """The checker: David Kato (Finance Manager) approves what the admin prepared (separation of duties)."""
    if not hasattr(finance, "a"):
        a = admin()
        role = next(r for r in rows(a.get("/roles", pageSize=100)) if r["name"] == "Finance Manager")
        perms = sorted(set(role.get("permissions") or []) | set(D.FINANCE_MANAGER_EXTRA))
        if set(perms) != set(role.get("permissions") or []):
            a.patch(f"/roles/{role['id']}", {"permissions": perms})
        finance.a = Api(f"finance@{DOMAIN}").login()
    return finance.a


def step_opening():
    a = admin()
    prod, loc = ids("product"), ids("location")
    if not api.done("opening_stock"):
        rows_in = []
        for n, (code, want, lcode, qty, cost) in enumerate(D.opening_stock(), 1):
            r = {"rowNo": n, "productCode": code, "locationCode": lcode, "quantity": str(qty),
                 "unitCost": str(cost)}
            if want:
                r["variantSku"] = variant_sku(a, prod[code], want)
            rows_in.append(r)
        pre = a.post("/inventory/opening-stock/preview", {"rows": rows_in, "fileName": "mena-opening-stock.csv"})
        errs = [r for r in (pre.get("rows") or []) if r.get("errors")]
        if errs or not pre.get("previewToken"):
            raise SystemExit(f"Opening stock preview refused: {str(errs or pre)[:1500]}")
        res = finance().post("/inventory/opening-stock/import", {
            "rows": rows_in, "previewToken": pre["previewToken"], "approve": True,
            "fileName": "mena-opening-stock.csv", "notes": "Opening stock at go-live (demo)"})
        api.STATE["openingStockRun"] = res.get("id") or res.get("runId")
        log("  opening stock:", {k: res.get(k) for k in ("status", "id", "runId", "totalValue") if k in res})
        api.mark("opening_stock")
    if not api.done("opening_balances"):
        acc, par = ids("account"), ids("partner")
        cash = sum(D.OPENING_CASH.values())
        lines = [{"accountId": acc[c], "debit": v, "credit": 0, "description": "Opening balance"}
                 for c, v in D.OPENING_CASH.items()]
        lines.append({"accountId": acc["3010"], "debit": 0, "credit": cash, "description": "Owner's capital"})
        res = a.post("/opening-balances", {
            "date": api.day(-30), "reference": "GO-LIVE-OPENING", "accounts": lines,
            "customers": [{"partnerId": par[p], "amount": v, "dueDate": api.day(0), "reference": "Opening AR " + p}
                          for p, v in D.OPENING_AR.items()],
            "suppliers": [{"partnerId": par[p], "amount": v, "dueDate": api.day(15), "reference": "Opening AP " + p}
                          for p, v in D.OPENING_AP.items()]})
        api.STATE["openingBalances"] = res.get("batchId") or res.get("id")
        api.mark("opening_balances")
        log("  opening balances posted")


# ------------------------------------------------------------------------------------------------------ documents

def doc_line(a, code, qty=None, size=None, uom=None, **want):
    """A line for the variant of `code` whose attributes match `want` (underscores stand for spaces)."""
    pid = ids("product")[code]
    want = {k.replace("_", " "): v for k, v in want.items()}
    vs = a.get(f"/products/{pid}/variants") if want else []
    out = {"productId": pid, "taxId": ids("tax")["VAT18"]}  # the default sales tax (the web form fills it in)
    if want:
        v = next((v for v in vs if all(v["attributes"].get(k) == x for k, x in want.items())), None)
        if v is None:
            raise SystemExit(f"No variant {want} on {code}")
        out.update(variantId=v["id"], description=v.get("description") or code)
        if not uom:  # in another unit the server converts the variant price (per m3, per m2 of wall, per piece)
            out["unitPrice"] = float(v["salesPrice"])
    if uom:
        out["uomId"] = ids("uom")[uom]
    out.update(size or {"quantity": qty})
    return out


def section(name):
    return {"displayType": "line_section", "description": name}


def once(key, fn):
    docs = api.STATE.setdefault("documents", {})
    if key in docs:
        log("  skip", key, docs[key])
        return
    doc = fn()
    docs[key] = doc.get("number") or doc.get("documentNumber") or doc["id"]
    save()
    log("  created", key, docs[key])


def step_documents():
    a = Api(f"sales.manager@{DOMAIN}").login()
    par = ids("partner")
    top = {"pieces": 2, "length": 3.0, "width": 0.6}
    docs = [("quote-granite", "/sales/quotations", {
        "partnerId": par["C-CANAN"], "validUntil": api.day(30),
        "notes": "Kitchen worktops, stairs skirting and delivery - Canan Developers show house.", "lines": [
            section("Kitchen worktops"),
            doc_line(a, "GRN-RR", size=top, Slab_Thickness="30 mm"),
            doc_line(a, "GRN-VW", size={"pieces": 1, "length": 2.4, "width": 0.6}, Slab_Thickness="20 mm"),
            section("Fabrication"),
            doc_line(a, "SRV-CUT", size={"pieces": 1, "length": 8.4}, Slab_Thickness="30 mm"),
            doc_line(a, "SRV-MLD", size={"pieces": 1, "length": 8.4}, Molding_Profile="Full bullnose"),
            section("Skirting"),
            doc_line(a, "GRN-SKT", size={"pieces": 15, "length": 2.4}, Granite_Colour="Royal Red",
                     Skirting_Height="10 cm"),
            section("Delivery"),
            doc_line(a, "SRV-TRN", 1, Delivery_Zone="Within 10 km")]}),
            ("quote-blocks", "/sales/quotations", {
        "partnerId": par["C-KABS"], "validUntil": api.day(30),
        "notes": "Walling, compound paving and ground-floor slab - Kabalagala Homes, plot 41.", "lines": [
            section("Walling"),
            doc_line(a, "BLK-HOL", 2400, Block_Size="6 inch"),
            doc_line(a, "BLK-SOL", 600, Block_Size="8 inch"),
            doc_line(a, "BLK-HOL", 45, uom="M2", Block_Size="4 inch"),
            section("Paving"),
            doc_line(a, "PAV", size={"pieces": 1, "length": 12.0, "width": 10.0}, Paver_Thickness="80 mm",
                     Paver_Colour="Grey"),
            doc_line(a, "PAV", 400, uom="UNIT", Paver_Thickness="60 mm", Paver_Colour="Red"),
            section("Ready-mix"),
            doc_line(a, "RMX", size={"pieces": 1, "length": 10.0, "width": 8.0}, Concrete_Grade="C25",
                     Slab_Depth="150 mm"),
            section("Delivery"),
            doc_line(a, "SRV-TRN", 3, Delivery_Zone="10-25 km")]}),
            ("quote-aggregates", "/sales/quotations", {
        "partnerId": par["C-ZERI"], "validUntil": api.day(14),
        "notes": "Aggregates, dust, hardcore and sand for the Mukono road works.", "lines": [
            doc_line(a, "AGG-STONE", 30, Aggregate_Size="14-25 mm"),
            doc_line(a, "AGG-STONE", 12, Aggregate_Size="10-14 mm"),
            doc_line(a, "AGG-DUST", 20, uom="M3", Stone_Dust_Grade="0-5 mm"),
            doc_line(a, "AGG-HARD", 40),
            doc_line(a, "SND-WHT", 15),
            doc_line(a, "SND-WHT", 6, uom="M3"),
            doc_line(a, "SRV-TRN", 4, Delivery_Zone="25-50 km")]}),
            ("order-fidel", "/sales/orders", {
        "partnerId": par["C-FIDEL"], "notes": "Monthly stock order - Fidel Hardware.", "lines": [
            doc_line(a, "BLK-HOL", 1500, Block_Size="4 inch"),
            doc_line(a, "BLK-HOL", 1500, Block_Size="6 inch"),
            doc_line(a, "SND-WHT", 10),
            doc_line(a, "AGG-DUST", 10, Stone_Dust_Grade="0-8 mm"),
            doc_line(a, "SRV-TRN", 2, Delivery_Zone="Within 10 km")]})]
    for key, path, doc in docs:
        if key in api.STATE.get("documents", {}) and os.environ.get("MENA_REFRESH_DOCS") == "1":
            number = api.STATE["documents"][key]
            found = [d for d in rows(a.get(path, search=number, pageSize=20)) if d.get("number") == number]
            if found and found[0].get("status") == "draft":
                a.put(f"{path}/{found[0]['id']}", doc)
                log("  refreshed", key, number)
            continue
        once(key, lambda: a.post(path, doc))


# ---------------------------------------------------------------------------------------------------------- sales

def step_sales():
    """Posted invoices and customer payments (D.SALES), so the dashboard and reports show sales."""
    a = admin()
    par, acc = ids("partner"), ids("account")
    done = ids("sale")
    for key, offset, cust, mode, lines, payments in D.SALES:
        if key in done and done[key].get("paid") == len(payments):
            continue
        rec = done.setdefault(key, {})
        if "invoiceId" not in rec:
            body = {"partnerId": par[cust], "issueDate": api.day(offset), "paymentMode": mode,
                    "reference": f"DEMO-{key}",
                    "lines": [dict(doc_line(a, code, qty if not isinstance(qty, dict) else None,
                                            qty if isinstance(qty, dict) else None, uom,
                                            **{k.replace(" ", "_"): v for k, v in want.items()}),
                                   lineType="product") for code, qty, uom, want in lines]}
            inv = a.call("POST", "/invoices", body, key=f"sale-{key}")
            rec["invoiceId"] = inv["id"]
            save()
        if not rec.get("number"):
            posted = a.call("POST", f"/invoices/{rec['invoiceId']}/post", {}, key=f"post-{key}")
            rec["number"] = posted.get("documentNumber") or posted.get("number")
            rec["total"] = float(posted.get("total") or posted.get("totalAmount"))
            save()
        for n, (poff, method, account, share) in enumerate(payments[rec.get("paid", 0):], rec.get("paid", 0)):
            amount = round(rec["total"] * share)
            a.call("POST", "/payments", {
                "partnerId": par[cust], "paymentDate": api.day(poff), "amount": amount, "paymentMethod": method,
                "accountId": acc[account], "reference": f"RCPT-{rec['number']}",
                "allocations": [{"documentId": rec["invoiceId"], "amount": amount}]}, key=f"receipt-{key}-{n}")
            rec["paid"] = n + 1
            save()
        log("  ", key, rec["number"], f"{rec['total']:,.0f}", "paid" if payments else "open",
            f"{len(payments)} payment(s)")


def _extras():
    import crm
    import extras
    import performance
    return {"team": extras.step_team, "branches": extras.step_branches, "suppliers": extras.step_suppliers,
            "branch_sales": extras.step_branch_sales, "crm": crm.step_crm, "performance": performance.step_performance}


STEPS = {"org": step_org, "company": step_company, "staff": step_staff, "catalogue": step_catalogue,
         "opening": step_opening,
         "documents": step_documents, "sales": step_sales}
# Added 2026-12-22 (Daniel and Alena, Kabalagala, Market, CRM, Goals & Performance). Run by name; a run without step
# names does not include them, so that the first seeding stays as it was.
EXTRA_STEPS = ["team", "branches", "suppliers", "branch_sales", "crm", "performance"]


def main():
    api.guard(sys.argv)
    chosen = sys.argv[3:] or list(STEPS)
    if chosen == ["additions"]:
        chosen = EXTRA_STEPS
    for s in chosen:
        if s not in STEPS and s not in EXTRA_STEPS:
            raise SystemExit(f"Unknown step {s}; choose from {list(STEPS) + EXTRA_STEPS} or 'additions'")
    steps = dict(STEPS, **_extras()) if any(s in EXTRA_STEPS for s in chosen) else STEPS
    for s in chosen:
        log("==", s)
        steps[s]()
    log("done")


if __name__ == "__main__":
    main()
