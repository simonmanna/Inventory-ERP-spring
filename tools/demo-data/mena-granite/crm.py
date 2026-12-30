"""CRM demo for MENA (step `crm`), through the running API only.

Two sales teams (Namasuba led by Daniel, Kabalagala led by Alena), prospects, an opportunity pipeline across every
stage with won and lost deals, leads, planned / overdue / done activities, quotations with real products linked to
opportunities, customer cases, and one deal followed from end to end: lead -> qualified opportunity -> site visit ->
quotation -> sent -> accepted -> won -> sales order -> confirmed -> delivered -> invoiced -> paid.
Safe to re-run: lookups, teams and customers are matched by name or code; everything else is recorded in the state
file under "crm" and not repeated.
"""
from datetime import datetime, timedelta, timezone

import api
from api import Api, ids, log, rows, save

DOMAIN = "menagranite.test"

SOURCES = ["Architect / engineer", "Site visit"]  # on top of the standard list (Walk-in, Referral, Website, ...)
TAGS = [("Residential", "emerald"), ("Commercial", "sky"), ("Hotel", "violet"), ("Institution", "amber"),
        ("Contractor", "slate"), ("Repeat buyer", "rose")]
LOST_REASONS = ["Too expensive", "Chose a competitor", "Timing not right"]
# The shipped sales role templates (V791) carry no CRM pipeline rights; the demo's salespeople work their own leads,
# opportunities, quotations and cases, and the sales manager sees the whole pipeline and its reports.
SALES_CRM = ["crm:dashboard:read", "crm:deal:read", "crm:deal:write", "crm:lead:read", "crm:lead:write",
             "crm:quotation:read", "crm:quotation:write", "crm:quotation:convert", "crm:case:read", "crm:case:write",
             "sales:pricing:read", "partner_category:read"]  # the CRM customers page lists the customer categories
ROLE_RIGHTS = {"Salesperson": SALES_CRM,
               "Sales Manager": SALES_CRM + ["crm:deal:view_all", "crm:report:read", "crm:quotation:approve"]}

# name, branch, leader, members (user keys of the state file), monthly target UGX, colour
TEAMS = [("Namasuba Sales", "MAIN", "daniel", ["daniel", "grace.atim", "sales.manager"], 150_000_000, "sky"),
         ("Kabalagala Showroom", "SHOW", "alena", ["alena", "brian.okello"], 60_000_000, "emerald")]
TEAM_OF = {"daniel": "Namasuba Sales", "grace.atim": "Namasuba Sales", "sales.manager": "Namasuba Sales",
           "alena": "Kabalagala Showroom", "brian.okello": "Kabalagala Showroom"}
# existing customers -> their salesperson
ACCOUNT_OWNERS = {"C-CANAN": "daniel", "C-FIDEL": "daniel", "C-ZERI": "grace.atim", "C-KABS": "alena",
                  "C-PAUL": "alena"}

PROSPECTS = [  # fictional: code, name, email, phone
    ("C-LKV", "Lakeside Villas Developers Ltd", "projects@lakesidevillas.test", "+256 700 100 301"),
    ("C-HTS", "Hilltop Suites Hotel", "procurement@hilltopsuites.test", "+256 700 100 302"),
    ("C-MYH", "Muyenga Heights Apartments", "info@muyengaheights.test", "+256 700 100 303"),
    ("C-SGM", "Southgate Mall Developers", "site@southgatemall.test", "+256 700 100 304"),
    ("C-KCS", "Kansanga Community School", "bursar@kansangaschool.test", "+256 700 100 305"),
    ("C-GRM", "Ggaba Road Medical Centre", "admin@ggabamedical.test", "+256 700 100 306"),
]

# key, name, customer code, amount, stage (0 New .. 3 Negotiation), owner, source, tags, priority, close in days
OPPS = [
    ("o-lkv-paving", "Compound paving & kerbs - 40 villas", "C-LKV", 68_000_000, 2, "daniel",
     "Architect / engineer", ["Residential"], 3, 20),
    ("o-lkv-blocks", "Walling blocks - phase 2 villas", "C-LKV", 45_500_000, 1, "grace.atim", "Referral",
     ["Residential", "Contractor"], 2, 35),
    ("o-hts-lobby", "Lobby & reception floor - Viscount White", "C-HTS", 52_000_000, 3, "alena",
     "Architect / engineer", ["Hotel"], 3, 7),
    ("o-hts-rooms", "Bathroom vanity tops - 36 rooms", "C-HTS", 38_000_000, 1, "alena", "Site visit", ["Hotel"], 2, 30),
    ("o-myh-kitchens", "Kitchen worktops - 24 apartments", "C-MYH", 41_000_000, 2, "alena", "Walk-in",
     ["Residential"], 2, 15),
    ("o-sgm-slab", "Ground-floor slab - ready-mix C30", "C-SGM", 96_000_000, 0, "daniel", "Trade show",
     ["Commercial"], 3, 45),
    ("o-sgm-agg", "Aggregates & hardcore for the car park", "C-SGM", 27_500_000, 1, "grace.atim", "Phone",
     ["Commercial", "Contractor"], 2, 25),
    ("o-kcs-class", "New classroom block - blocks & sand", "C-KCS", 18_200_000, 2, "daniel", "Referral",
     ["Institution"], 2, 18),
    ("o-zeri-road", "Mukono road works - aggregates for Q1", "C-ZERI", 74_000_000, 3, "sales.manager", "Referral",
     ["Contractor", "Repeat buyer"], 3, 10),
    ("o-canan-stairs", "Show-house stairs & skirting", "C-CANAN", 12_600_000, 0, "brian.okello", "Website",
     ["Residential", "Repeat buyer"], 1, 40),
]
WON = [  # key, name, customer, amount, owner, source, tags
    ("w-kabs-paving", "Compound paving - plot 41", "C-KABS", 9_800_000, "alena", "Walk-in",
     ["Residential", "Repeat buyer"]),
    ("w-fidel-stock", "Quarterly block supply", "C-FIDEL", 22_000_000, "daniel", "Referral",
     ["Contractor", "Repeat buyer"]),
    ("w-grm-counter", "Clinic reception counter - Royal Red", "C-GRM", 6_400_000, "brian.okello", "Walk-in",
     ["Institution"]),
]
LOST = [  # key, name, customer, amount, owner, reason, note
    ("l-myh-tiles", "Corridor floor tiles", "C-MYH", 14_000_000, "grace.atim", "Too expensive",
     "Chose ceramic tiles at half the price."),
    ("l-kcs-paving", "Playground paving", "C-KCS", 8_500_000, "daniel", "Timing not right",
     "The school moved the playground to next year's budget."),
]
LEADS = [  # key, name, company, contact, phone, amount, source, tags, owner
    ("ld-church", "Church floor & altar steps", "Hill View Church", "Rev. Kato", "+256 772 400 501", 15_000_000,
     "Referral", ["Institution"], "alena"),
    ("ld-villa", "Villa kitchen & bathrooms", None, "Mrs. Nankya", "+256 772 400 502", 9_500_000, "Walk-in",
     ["Residential"], "alena"),
    ("ld-factory", "Factory floor slab - Namanve", "Namanve Packaging Ltd", "Mr. Opio", "+256 772 400 503",
     64_000_000, "Website", ["Commercial"], "daniel"),
    ("ld-fuel", "Fuel station forecourt paving", "Equator Fuels Ltd", "Ms. Auma", "+256 772 400 504", 23_000_000,
     "Phone", ["Commercial"], "grace.atim"),
    ("ld-hostel", "Student hostel washrooms", "Makindye Student Hostels", "Mr. Okot", "+256 772 400 505",
     11_000_000, "Social media", ["Residential"], "brian.okello"),
]
# opportunity key, type, title, due in days, owner, outcome (None = still planned)
ACTIVITIES = [
    ("o-hts-lobby", "meeting", "Site visit - measure the lobby with the architect", -2, "alena", None),
    ("o-zeri-road", "call", "Confirm Q1 tonnage with the site engineer", 0, "sales.manager", None),
    ("o-lkv-paving", "email", "Send paver colour samples and the price list", 1, "daniel", None),
    ("o-myh-kitchens", "meeting", "Measure the show-house kitchen", 3, "alena", None),
    ("o-sgm-slab", "call", "Agree pour dates with the contractor", 5, "daniel", None),
    ("o-sgm-agg", "task", "Check aggregate stock for 12 trucks", -1, "grace.atim", None),
    ("o-kcs-class", "call", "Follow up on the school board's approval", 7, "daniel", None),
    ("o-hts-lobby", "call", "Intro call with the hotel's architect", -10, "alena", "Wants Viscount White 30 mm, 130 m2"),
    ("o-lkv-paving", "meeting", "Developer meeting at the Namasuba yard", -6, "daniel",
     "Liked 60 mm grey pavers; asked for charcoal kerbs too"),
    ("o-myh-kitchens", "email", "Sent the granite catalogue", -8, "alena", "Shortlisted Royal Red and Spotted Green"),
]
# key, opportunity, customer, owner, lines (product code, qty or size, unit, attributes), send it?
QUOTES = [
    ("q-hts-lobby", "o-hts-lobby", "C-HTS", "alena", [
        ("GRN-VW", {"pieces": 1, "length": 13.0, "width": 10.0}, None, {"Slab Thickness": "30 mm"}),
        ("SRV-CUT", {"pieces": 1, "length": 46.0}, None, {"Slab Thickness": "30 mm"}),
        ("SRV-TRN", 2, None, {"Delivery Zone": "Within 10 km"})], True),
    ("q-lkv-paving", "o-lkv-paving", "C-LKV", "daniel", [
        ("PAV", {"pieces": 1, "length": 40.0, "width": 25.0}, None, {"Paver Thickness": "60 mm", "Paver Colour": "Grey"}),
        ("PAV", {"pieces": 1, "length": 40.0, "width": 5.0}, None,
         {"Paver Thickness": "80 mm", "Paver Colour": "Charcoal"}),
        ("SRV-TRN", 6, None, {"Delivery Zone": "10-25 km"})], False),
    ("q-zeri-road", "o-zeri-road", "C-ZERI", "sales.manager", [
        ("AGG-STONE", 900, None, {"Aggregate Size": "14-25 mm"}),
        ("AGG-HARD", 650, None, {}),
        ("SRV-TRN", 40, None, {"Delivery Zone": "25-50 km"})], True),
]
CASES = [  # key, customer, type, category, priority, subject, description
    ("c-canan-chip", "C-CANAN", "complaint", "quality", "high", "Chipped edge on a delivered worktop",
     "One Royal Red worktop arrived with a 3 cm chip on the front edge."),
    ("c-zeri-late", "C-ZERI", "complaint", "delivery", "normal", "Aggregate trucks arrived a day late",
     "Two trucks for the Mukono site came on Thursday instead of Wednesday."),
    ("c-kabs-reseal", "C-KABS", "service_request", "service", "low", "Re-seal compound pavers before handover",
     "Request to clean and re-seal the plot 41 pavers before the owner moves in."),
]
# The end-to-end deal: a walk-in lead at Kabalagala for a show flat, followed up to cash.
E2E_LEAD = {"name": "Show-flat kitchens - Kisugu Garden Apartments", "companyName": "Kisugu Garden Apartments",
            "contactName": "Mr. Ssekitto", "phone": "+256 772 400 509", "amount": 2_500_000}
E2E_LINES = [("GRN-RR", {"pieces": 2, "length": 3.0, "width": 0.6}, None, {"Slab Thickness": "30 mm"}),
             ("SRV-CUT", {"pieces": 1, "length": 6.0}, None, {"Slab Thickness": "30 mm"}),
             ("SRV-MLD", {"pieces": 1, "length": 6.0}, None, {"Molding Profile": "Half bullnose"}),
             ("SRV-TRN", 1, None, {"Delivery Zone": "Within 10 km"})]
E2E_FOLLOW_UP = ("Kitchen worktops - remaining 10 apartments", 19_000_000)


def at(days, hour=10):
    """ISO instant `days` from today at `hour`:00 UTC (negative = past)."""
    d = datetime.now(timezone.utc).replace(hour=hour, minute=0, second=0, microsecond=0) + timedelta(days=days)
    return d.isoformat().replace("+00:00", "Z")


def user(local):
    return Api(f"{local}@{DOMAIN}").login()


def approver_of(owner):
    """Quotations are approved by the sales manager; her own by Daniel (nobody approves their own)."""
    return "daniel" if owner == "sales.manager" else "sales.manager"


def release(st, once, key, owner):
    """Submit, approve (when the rules ask for it) and send the quotation recorded under `key`."""
    qid = st[key]
    once(f"{key}-submitted", lambda: user(owner).post(f"/crm/quotations/{qid}/submit", {}).get("status") or "submitted")
    if st[f"{key}-submitted"] == "pending_approval":
        once(f"{key}-approved", lambda: user(approver_of(owner)).post(
            f"/crm/quotations/{qid}/approve", {"comment": "Prices, discount and margin checked"}).get("status")
            or "approved")
    once(f"{key}-sent", lambda: user(owner).post(f"/sales/quotations/{qid}/send", {}).get("status") or "sent")


def step_crm():
    import run
    a = run.admin()
    st = api.STATE.setdefault("crm", {})
    uid, par, br = ids("user"), ids("partner"), ids("branch")

    def once(key, fn):
        if key not in st:
            st[key] = fn()
            save()
            log("  +", key)
        return st[key]

    log("  CRM rights of the sales roles")
    for r in rows(a.get("/roles", pageSize=100)):
        extra = set(ROLE_RIGHTS.get(r["name"], [])) - set(r.get("permissions") or [])
        if extra:
            a.patch(f"/roles/{r['id']}", {"permissions": sorted(set(r.get("permissions") or []) | extra)})
            log("   ", r["name"], "+", len(extra))

    log("  lookups and teams")
    stages = [s for s in a.get("/crm/config/stages") if s.get("isActive") and not s.get("isWon")]
    lk = a.get("/crm/config/lookups")
    have = {k: {r["name"]: r["id"] for r in lk.get(k, [])} for k in ("sources", "tags", "lostReasons")}
    for name in SOURCES:
        if name not in have["sources"]:
            have["sources"][name] = a.post("/crm/config/sources", {"name": name})["id"]
    for name, color in TAGS:
        if name not in have["tags"]:
            have["tags"][name] = a.post("/crm/config/tags", {"name": name, "color": color})["id"]
    for name in LOST_REASONS:
        if name not in have["lostReasons"]:
            have["lostReasons"][name] = a.post("/crm/config/lost-reasons", {"name": name})["id"]
    depts = {d["name"]: d["id"] for d in rows(a.get("/hr/departments", limit=100))}
    teams = {t["name"]: t["id"] for t in lk.get("teams", [])}
    for name, bcode, leader, members, target, color in TEAMS:
        if name not in teams:
            teams[name] = a.post("/crm/config/teams", {
                "name": name, "leaderId": uid[leader], "memberIds": [uid[m] for m in members],
                "monthlyTarget": target, "color": color, "branchId": br[bcode],
                "departmentId": depts["Sales"]})["id"]
    st["teams"] = teams
    save()

    log("  customers")
    known = {p.get("code"): p["id"] for p in rows(a.get("/partners", pageSize=500)) if p.get("code")}
    for code, name, email, phone in PROSPECTS:
        if code not in known:
            known[code] = a.post("/partners", {"code": code, "name": name, "isCompany": True, "isCustomer": True,
                                               "email": email, "phone": phone,
                                               "paymentTermId": ids("term")["NET30"]})["id"]
        par[code] = known[code]
    save()
    for code, who in ACCOUNT_OWNERS.items():
        prof = a.get(f"/partners/{par[code]}/profile")
        if (prof or {}).get("salespersonId") != uid[who]:
            a.patch(f"/partners/{par[code]}/profile", {"salespersonId": uid[who]})

    def opp(name, customer, amount, stage, who, source, tags, priority, close):
        return user(who).post("/crm/opportunities", {
            "name": name, "partnerId": par[customer], "amount": amount, "ownerId": uid[who],
            "teamId": teams[TEAM_OF[who]], "sourceId": have["sources"][source], "priority": priority,
            "tagIds": [have["tags"][t] for t in tags], "expectedClose": api.day(close),
            "stageId": stages[min(stage, len(stages) - 1)]["id"]})["id"]

    log("  opportunities")
    for key, *o in OPPS:
        once(key, lambda o=o: opp(*o))
    for key, name, customer, amount, who, source, tags in WON:
        def won(name=name, customer=customer, amount=amount, who=who, source=source, tags=tags):
            oid = opp(name, customer, amount, len(stages) - 1, who, source, tags, 2, -3)
            user(who).post(f"/crm/opportunities/{oid}/won", {})
            return oid
        once(key, won)
    for key, name, customer, amount, who, reason, note in LOST:
        def lost(name=name, customer=customer, amount=amount, who=who, reason=reason, note=note):
            oid = opp(name, customer, amount, 1, who, "Website", [], 1, -5)
            user(who).post(f"/crm/opportunities/{oid}/lost",
                           {"lostReasonId": have["lostReasons"][reason], "lostNote": note})
            return oid
        once(key, lost)

    log("  leads")
    for key, name, company, contact, phone, amount, source, tags, who in LEADS:
        once(key, lambda name=name, company=company, contact=contact, phone=phone, amount=amount, source=source,
             tags=tags, who=who: user(who).post("/crm/leads", {
                 "name": name, "companyName": company, "contactName": contact, "phone": phone, "amount": amount,
                 "ownerId": uid[who], "teamId": teams[TEAM_OF[who]], "sourceId": have["sources"][source],
                 "tagIds": [have["tags"][t] for t in tags]})["id"])

    log("  activities")
    for i, (key, typ, title, due, who, outcome) in enumerate(ACTIVITIES):
        def act(key=key, typ=typ, title=title, due=due, who=who, outcome=outcome):
            u = user(who)
            x = u.post("/crm/planner", {"dealId": st[key], "type": typ, "title": title,
                                        "dueAt": at(due, 7 + (len(title) % 7)), "assignedToId": uid[who]})
            if outcome:
                u.post(f"/crm/planner/{x['id']}/done", {"outcome": outcome})
            return x["id"]
        once(f"act-{i}", act)

    log("  quotations")
    for key, deal, customer, who, lines, send in QUOTES:
        def quote(deal=deal, customer=customer, who=who, lines=lines):
            u = user(who)
            return u.post("/crm/quotations", {
                "partnerId": par[customer], "dealId": st[deal], "validUntil": api.day(30),
                "lines": [run.doc_line(u, c, q if not isinstance(q, dict) else None, q if isinstance(q, dict) else None,
                                       uom, **{k.replace(" ", "_"): v for k, v in want.items()})
                          for c, q, uom, want in lines]})["id"]
        once(key, quote)
        if send:
            release(st, once, key, who)

    log("  cases")
    for key, customer, ctype, cat, prio, subject, desc in CASES:
        once(key, lambda customer=customer, ctype=ctype, cat=cat, prio=prio, subject=subject, desc=desc: a.post(
            "/crm/cases", {"partnerId": par[customer], "caseType": ctype, "category": cat, "priority": prio,
                           "subject": subject, "description": desc})["id"])

    end_to_end(st, once, stages, have, teams)
    log("  CRM demo complete")


def end_to_end(st, once, stages, have, teams):
    """One deal from the first contact to the money in the bank, by Alena at the Kabalagala showroom."""
    import extras
    import run
    uid, acc = ids("user"), ids("account")
    al = extras.seller("alena")
    log("  end to end: lead -> opportunity -> quotation -> order -> delivery -> invoice -> payment")
    once("e2e-lead", lambda: al.post("/crm/leads", dict(E2E_LEAD, ownerId=uid["alena"],
                                                        teamId=teams["Kabalagala Showroom"],
                                                        sourceId=have["sources"]["Walk-in"],
                                                        tagIds=[have["tags"]["Residential"]]))["id"])
    once("e2e-opportunity", lambda: al.post(f"/crm/leads/{st['e2e-lead']}/convert",
                                            {"createCustomer": True, "stageId": stages[1]["id"]})["id"])
    deal = al.get(f"/crm/opportunities/{st['e2e-opportunity']}")
    partner = deal.get("partnerId") or (deal.get("partner") or {}).get("id")
    st["e2e-customer"] = partner
    save()

    def visit():
        x = al.post("/crm/planner", {"dealId": st["e2e-opportunity"], "type": "meeting",
                                     "title": "Measure the show-flat kitchens on site", "dueAt": at(-1, 8),
                                     "assignedToId": uid["alena"]})
        al.post(f"/crm/planner/{x['id']}/done", {"outcome": "Two kitchens, 3.0 m runs; client chose Royal Red 30 mm"})
        return x["id"]
    once("e2e-visit", visit)
    once("e2e-stage", lambda: al.patch(f"/crm/opportunities/{st['e2e-opportunity']}",
                                       {"stageId": stages[2]["id"]})["id"])
    once("e2e-quote", lambda: al.post("/crm/quotations", {
        "partnerId": partner, "dealId": st["e2e-opportunity"], "validUntil": api.day(14),
        "notes": "Two show-flat kitchens: Royal Red 30 mm worktops, cut and half-bullnose edges, delivered.",
        "lines": [run.doc_line(al, c, q if not isinstance(q, dict) else None, q if isinstance(q, dict) else None, uom,
                               **{k.replace(" ", "_"): v for k, v in want.items()})
                  for c, q, uom, want in E2E_LINES]})["id"])
    release(st, once, "e2e-quote", "alena")
    once("e2e-accepted", lambda: al.post(f"/sales/quotations/{st['e2e-quote']}/accept", {})["id"])

    once("e2e-order", lambda: al.call("POST", f"/crm/quotations/{st['e2e-quote']}/convert", {"target": "sales_order"},
                                      key=f"e2e-convert-{st['e2e-quote']}")["converted"]["id"])
    once("e2e-confirmed", lambda: al.post(f"/sales/orders/{st['e2e-order']}/confirm", {})["id"])
    st_deal = al.get(f"/crm/opportunities/{st['e2e-opportunity']}")
    if not (st_deal.get("stage") or {}).get("isWon") and st_deal.get("status") != "won":
        once("e2e-won", lambda: al.post(f"/crm/opportunities/{st['e2e-opportunity']}/won", {})["id"])

    def delivery():
        # what remains to deliver, as the delivery screen lists it (services too: this company bills what is delivered)
        summary = al.get(f"/sales/orders/{st['e2e-order']}/delivery-summary")
        left = [(l["lineId"], float(l.get("ordered") or 0) - float(l.get("delivered") or 0))
                for l in summary.get("lines") or []]
        d = al.post(f"/sales/orders/{st['e2e-order']}/deliveries", {
            "deliveryMethod": "site_delivery", "plannedDate": api.day(0), "vehiclePlate": "UBK 512X",
            "driverName": "Robert Kizza", "locationId": ids("location")["SHOW"],
            "lines": [{"lineId": line, "quantity": qty} for line, qty in left if qty > 0]})
        return d["id"]
    once("e2e-delivery", delivery)
    once("e2e-issued", lambda: al.call("POST", f"/sales/deliveries/{st['e2e-delivery']}/issue", {},
                                       key=f"e2e-issue-{st['e2e-delivery']}")["id"])
    once("e2e-departed", lambda: al.post(f"/sales/deliveries/{st['e2e-delivery']}/depart", {})["id"])

    def confirm():
        d = al.get(f"/sales/deliveries/{st['e2e-delivery']}")
        return al.call("POST", f"/sales/deliveries/{st['e2e-delivery']}/confirm", {
            "receiverName": "Mr. Ssekitto", "notes": "Both worktops received in good condition",
            "lines": [{"loadLineId": l["id"], "deliveredQty": float(l.get("dispatchedQty") or l.get("quantity") or 0),
                       "rejectedQty": 0, "damagedQty": 0} for l in d.get("lines") or []]},
            key=f"e2e-confirm-{st['e2e-delivery']}")["id"]
    once("e2e-delivered", confirm)

    def invoice():
        inv = al.call("POST", f"/sales/orders/{st['e2e-order']}/invoices", {"issueDate": api.day(0)}, key=f"e2e-inv-{st['e2e-order']}")
        inv_id = inv.get("id") or (inv.get("invoice") or {}).get("id")
        posted = al.call("POST", f"/invoices/{inv_id}/post", {}, key=f"e2e-post-{inv_id}")
        st["e2e-invoice-number"] = posted.get("documentNumber") or posted.get("number")
        st["e2e-invoice-total"] = float(posted.get("total") or posted.get("totalAmount"))
        return inv_id
    once("e2e-invoice", invoice)
    once("e2e-payment", lambda: al.call("POST", "/payments", {
        "partnerId": partner, "paymentDate": api.day(0), "amount": st["e2e-invoice-total"], "paymentMethod": "bank",
        "accountId": acc["1210"], "reference": f"RCPT-{st['e2e-invoice-number']}", "branchId": ids("branch")["SHOW"],
        "allocations": [{"documentId": st["e2e-invoice"], "amount": st["e2e-invoice-total"]}]}, key=f"e2e-pay-{st['e2e-invoice']}")["id"])
    name, amount = E2E_FOLLOW_UP
    once("e2e-follow-up", lambda: al.post("/crm/opportunities", {
        "name": name, "partnerId": partner, "amount": amount, "ownerId": uid["alena"],
        "teamId": teams["Kabalagala Showroom"], "sourceId": have["sources"]["Referral"], "priority": 3,
        "tagIds": [have["tags"]["Residential"], have["tags"]["Repeat buyer"]], "expectedClose": api.day(21),
        "stageId": stages[2]["id"]})["id"])
