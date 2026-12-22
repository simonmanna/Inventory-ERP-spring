"""Additions of 2026-12-22 to the MENA demo: Daniel and Alena, the Kabalagala branch, the supplier Market and sales
at both branches. Through the running API only, like run.py; safe to re-run (matched by code or email, documents
recorded in the state file).
"""
import uuid

import api
import data as D
from api import Api, ApiError, ids, log, rows, save

DOMAIN = "menagranite.test"


def admin():
    import run
    return run.admin()


def seller(local):
    """A signed-in member of NEW_STAFF, working in their own branch (a sale takes the branch of whoever makes it)."""
    s = Api(f"{local}@{DOMAIN}").login()
    want = ids("branch")[next(b for l, *_, b, _ in D.NEW_STAFF if l == local)]
    if s.user.get("defaultBranchId") != want:
        me = s.get("/auth/me")
        if (me.get("user") or me).get("defaultBranchId") != want:
            s.patch("/organizations/me/branch", {"defaultBranchId": want})
        s.user["defaultBranchId"] = want
    return s


# ------------------------------------------------------------------------------------------------------------ team

def step_team():
    """Daniel and Alena: Administrator logins, HR employees in Sales (linked to the logins), each in their branch."""
    a = admin()
    roles = {r["name"]: r["id"] for r in rows(a.get("/roles", pageSize=100))}
    users = {u["email"]: u for u in rows(a.get("/users", pageSize=200))}
    uid = ids("user")
    for local, first, last, role, *_ in D.NEW_STAFF:
        email = f"{local}@{DOMAIN}"
        user = users.get(email)
        if user is None:
            body = {"email": email, "password": api.PASSWORD, "firstName": first, "roleIds": [roles[role]]}
            if last:
                body["lastName"] = last
            user = a.post("/users", body)
            log("  login created", email, role)
        else:
            have = {r["id"] if isinstance(r, dict) else r for r in (user.get("roles") or user.get("roleIds") or [])}
            if roles[role] not in have:
                a.patch(f"/users/{user['id']}", {"roleIds": sorted(have | {roles[role]})})
                log("  role added", email, role)
        uid[local] = user["id"]
    save()

    depts = {d["name"]: d["id"] for d in rows(a.get("/hr/departments", limit=100))}
    emps = {e.get("employeeCode"): e for e in rows(a.get("/hr/employees", limit=200))}
    emp = ids("employee")
    for n, (local, first, last, _, job, dept, branch, code) in enumerate(D.NEW_STAFF):
        e = emps.get(code)
        if e is None:
            body = {"employeeCode": code, "firstName": first, "jobTitle": job, "departmentId": depts[dept],
                    "employmentType": "FULL_TIME", "hireDate": "2025-02-03", "phone": f"+256 701 {17 + n:03d} 000",
                    "payFrequency": "MONTHLY", "email": f"{local}@{DOMAIN}", "branchId": ids("branch")[branch]}
            if last:
                body["lastName"] = last
            e = a.post("/hr/employees", body)
            log("  employee created", code, first)
        if e.get("userId") != uid[local]:
            try:
                a.post(f"/hr/employees/{e['id']}/link-user", {"userId": uid[local]})
            except ApiError as err:
                log("  link-user skipped", code, err.status)
        emp[code] = e["id"]
    save()
    for local, *_ in D.NEW_STAFF:
        seller(local)
    log("  Daniel and Alena ready (Administrator, Sales, own branch)")


# -------------------------------------------------------------------------------------------------------- branches

def step_branches():
    """Ntinda becomes Kabalagala; staff get their branch and line manager; the head office stocks the showroom."""
    a = admin()
    br, loc = ids("branch"), ids("location")
    have = {b["code"]: b for b in rows(a.get("/branches", pageSize=100))}
    for code, name in D.BRANCHES:
        if have[code]["name"] != name:
            a.patch(f"/branches/{have[code]['id']}", {"name": name})
            log("  branch", code, "->", name)
    locs = {l["code"]: l for l in rows(a.get("/inventory/locations", pageSize=200))}
    for code, name, *_ in D.LOCATIONS:
        if locs[code]["name"] != name:
            a.patch(f"/inventory/locations/{locs[code]['id']}", {"name": name})
            log("  location", code, "->", name)

    emps = {e.get("employeeCode"): e for e in rows(a.get("/hr/employees", limit=200))}
    for code, e in sorted(emps.items()):
        if not code or not code.startswith("MG-"):
            continue
        want = {"branchId": br["SHOW" if code in D.SHOWROOM_STAFF else "MAIN"]}
        if code in D.SUPERVISORS:
            want["supervisorId"] = emps[D.SUPERVISORS[code]]["id"]
        change = {k: v for k, v in want.items() if e.get(k) != v}
        if change:
            a.patch(f"/hr/employees/{e['id']}", change)
    log("  staff branches and line managers set")

    if not api.done("kabalagala_transfer"):
        # The storekeeper's admin prepares it; Daniel (Namasuba, the sending branch) approves: maker and checker
        prod, uid = ids("product"), ids("user")
        tid = api.STATE.get("kabalagalaTransfer")
        if not tid:
            items = []
            for code, want, qty in D.KABALAGALA_TRANSFER:
                v = next(v for v in a.get(f"/products/{prod[code]}/variants")
                         if all(v["attributes"].get(k) == x for k, x in want.items()))
                items.append({"productId": prod[code], "variantId": v["id"], "qtyRequested": qty})
            tid = a.post("/inventory/transfers", {
                "fromLocationId": loc["YARD"], "toLocationId": loc["SHOW"], "mode": "immediate",
                "responsibleById": uid["stores"], "approvedById": uid["daniel"],
                "notes": "Opening range for the Kabalagala showroom: 30 mm slabs, pavers and blocks",
                "items": items})["id"]
            api.STATE["kabalagalaTransfer"] = tid
            save()
        status = a.get(f"/inventory/transfers/{tid}").get("status")
        if status == "pending":
            status = (seller("daniel").call("POST", f"/inventory/transfers/{tid}/approve", {},
                                            key="kbl-transfer-approve") or {}).get("status")
        log("  transfer YARD -> SHOW", tid, status)
        if status in ("pending", "draft", "cancelled"):
            raise SystemExit(f"Transfer {tid} is {status}: it should have been posted")
        api.mark("kabalagala_transfer")


# ------------------------------------------------------------------------------------------------------- suppliers

def step_suppliers():
    """The supplier "Market" for open-market purchases."""
    a = admin()
    code, name, cust, supp, term, phone, email, company = D.MARKET_SUPPLIER
    par = ids("partner")
    have = {p.get("code"): p["id"] for p in rows(a.get("/partners", pageSize=500)) if p.get("code")}
    if code not in have:
        have[code] = a.post("/partners", {"code": code, "name": name, "isCompany": company, "isCustomer": cust,
                                          "isSupplier": supp, "paymentTermId": ids("term")[term],
                                          "notes": D.MARKET_NOTE})["id"]
        log("  supplier created", code, name)
    par[code] = have[code]
    save()


# ---------------------------------------------------------------------------------------------------- branch sales

def branch_of(local):
    return ids("branch")[next(b for l, *_, b, _ in D.NEW_STAFF if l == local)]


def step_branch_sales():
    """Posted invoices at Namasuba (Daniel) and Kabalagala (Alena), with their payments.

    The invoice route stamps a branch only for users whose data access is limited to branches; it then issues the
    stock from that branch's warehouse. So each seller is limited to their own branch while their invoices are
    written, and the limit is lifted again afterwards: Daniel and Alena stay administrators of the whole company.
    """
    a = admin()
    uid = ids("user")
    sellers = sorted({who for _, who, *_ in D.BRANCH_SALES})
    try:
        for who in sellers:
            a.call("PUT", f"/user-data-scopes/{uid[who]}", {"branchIds": [branch_of(who)], "locationIds": []},
                   key=f"scope-on-{who}-{uuid.uuid4()}")
        _branch_sales()
    finally:
        for who in sellers:
            a.call("PUT", f"/user-data-scopes/{uid[who]}", {"branchIds": [], "locationIds": []},
                   key=f"scope-off-{who}-{uuid.uuid4()}")
        log("  data access of", ", ".join(sellers), "back to the whole company")


def _branch_sales():
    import run
    par, acc = ids("partner"), ids("account")
    done = ids("branch_sale")
    for key, who, offset, cust, mode, lines, payments in D.BRANCH_SALES:
        if key in done and done[key].get("paid") == len(payments):
            continue
        s = seller(who)
        rec = done.setdefault(key, {})
        if "invoiceId" not in rec:
            body = {"partnerId": par[cust], "issueDate": api.day(offset), "paymentMode": mode,
                    "reference": f"DEMO-{key}", "salespersonId": ids("user")[who],
                    "lines": [dict(run.doc_line(s, code, qty if not isinstance(qty, dict) else None,
                                                qty if isinstance(qty, dict) else None, uom,
                                                **{k.replace(" ", "_"): v for k, v in want.items()}),
                                   lineType="product") for code, qty, uom, want in lines]}
            inv = s.call("POST", "/invoices", body, key=f"branch-sale-{key}")
            rec["invoiceId"] = inv["id"]
            save()
        if not rec.get("number"):
            posted = s.call("POST", f"/invoices/{rec['invoiceId']}/post", {}, key=f"branch-post-{key}")
            rec["number"] = posted.get("documentNumber") or posted.get("number")
            rec["total"] = float(posted.get("total") or posted.get("totalAmount"))
            save()
        for n, (poff, method, account, share) in enumerate(payments[rec.get("paid", 0):], rec.get("paid", 0)):
            amount = round(rec["total"] * share)
            s.call("POST", "/payments", {
                "partnerId": par[cust], "paymentDate": api.day(poff), "amount": amount, "paymentMethod": method,
                "accountId": acc[account], "reference": f"RCPT-{rec['number']}", "branchId": branch_of(who),
                "allocations": [{"documentId": rec["invoiceId"], "amount": amount}]}, key=f"branch-receipt-{key}-{n}")
            rec["paid"] = n + 1
            save()
        log("  ", key, who, rec["number"], f"{rec['total']:,.0f}", f"{len(payments)} payment(s)")
