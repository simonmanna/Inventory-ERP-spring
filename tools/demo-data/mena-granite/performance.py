"""Goals & Performance demo for MENA (step `performance`), with MENA's own people, through the running API only.

Adapted from tools/demo-data/performance/seed.py (the DEMO tool), which brings its own fictional staff; here the
company's existing employees play the parts:

| Who | Part |
|---|---|
| Joseph Mukasa | General manager: prepares the company scorecard, approves the department scorecards |
| Daniel | Director (Administrator): approves the company scorecard; leads Namasuba sales, prepares Grace's targets |
| Sarah Nakato | Manager of Sales: prepares the Sales scorecard, approves the team and salespeople scorecards |
| Alena | Leads the Kabalagala showroom team: prepares its scorecard and those of Brian and Juliet |
| Grace Atim | Namasuba salesperson, steadily at or above target |
| Juliet Namatovu | Showroom attendant, improving month after month |
| Brian Okello | Showroom salesperson, falling back, under target since the second month |
| David Kato, Esther Nabirye | Finance: its manager, and the accountant whose rates and averages are typed in |

Six closed months and the running one. Company and department scorecards exist only for months with sales, with
targets near the real net sales and overdue debt. The last month is left unfinished on purpose (Brian waits for his
evaluation by Alena, Esther's evaluation waits for Joseph) and this month Esther's targets wait for Joseph, so the
screens show what waits for whom. A finished month can be evaluated only after the hourly calculation (20 minutes
past the hour) has ended it: the step waits for it (at most 75 minutes; MENA_PERF_WAIT=0 stops instead and a second
run goes on). Safe to run again: every scorecard continues from the state it is in.
"""
import datetime as dt
import os
import time
import uuid
from urllib.parse import urlencode

import api
from api import Api, ids, log, rows, save

DOMAIN = "menagranite.test"
CARDS = "/performance/scorecards"
MONTHS = 6
TYPES = ("performance_targets", "performance_target_change", "performance_evaluation")
LOGIN = {"joseph": "admin", "sarah": "sales.manager", "daniel": "daniel", "alena": "alena", "david": "finance"}
CODES = {"joseph": "MG-001", "sarah": "MG-002", "brian": "MG-003", "grace": "MG-004", "esther": "MG-005",
         "david": "MG-006", "juliet": "MG-016", "daniel": "MG-017", "alena": "MG-018"}
# department name -> manager (employee code); every department gets one, so that approvals can find a manager
MANAGERS = {"Management": "MG-001", "Sales": "MG-002", "Finance": "MG-006", "Stores & Yard": "MG-008",
            "Logistics": "MG-009", "Production": "MG-010"}
TEAM = ("MG-KBL", "Kabalagala Showroom", "Sales", "alena", ["brian", "juliet"])
ROLE_RIGHTS = {"Sales Manager": ["performance:self", "performance:manage", "report_library:read"],
               "Finance Manager": ["performance:self", "performance:manage", "report_library:read"],
               "Salesperson": ["performance:self"], "Accountant": ["performance:self"]}
# typed-in KPIs: name, description, area, method, unit, label, lower is better
KPIS = {
    "MG-VISITS": ("Site visits", "Visits to customers' building sites, architects and contractors.", "sales", "count",
                  "number", None, False),
    "MG-QUOTES": ("Quotations sent", "Quotations sent to customers.", "sales", "count", "number", None, False),
    "MG-COMPLAINTS": ("Customer complaints", "Complaints received (breakage, late trucks, wrong sizes). Fewer is better.",
                      "sales", "count", "other", "complaints", True),
    "MG-RECONCILED": ("Accounts reconciled on time", "Bank, mobile money and customer accounts reconciled by the fifth"
                      " working day, out of all accounts.", "finance", "ratio", "percent", None, False),
    "MG-QUERY": ("Days to answer a query", "Working days until a question of a customer or supplier is answered.",
                 "finance", "average", "days", None, True),
}
# the last months, newest last: (site visits, quotations) against 80 / 30 for the showroom pair, 70 / 25 for Grace
JULIET = [(58, 22), (63, 24), (66, 25), (70, 27), (77, 30), (85, 33)]
BRIAN = [(80, 31), (76, 29), (71, 27), (66, 25), (60, 23), (54, 20)]
GRACE = [(71, 25), (74, 26), (69, 27), (76, 28), (73, 26), (78, 29)]
ESTHER = [((17, 20), (44, 20)), ((18, 20), (40, 20)), ((18, 20), (38, 20)), ((19, 20), (36, 20)), ((17, 20), (42, 20)),
          ((19, 20), (33, 20))]
COMPLAINTS = [4, 3, 6, 5, 4, 3]
# why a KPI was missed, month by month in turn: reason from the list, what happened, what is done about it
CAUSES = {
    "MG-VISITS": [
        ("Staffing", "The showroom was short of one person for two weeks and site visits stopped.",
         "Agree who covers the showroom during leave"),
        ("Execution", "Visits were not planned, so the far sites in Wakiso were left out.",
         "Plan the week's site visits every Monday")],
    "MG-QUOTES": [
        ("Execution", "Quotations were followed up too late after the site visit.",
         "Send every quotation within two days of the visit"),
        ("Price or competition", "Two competitors offered free delivery on large slab orders.",
         "Review transport prices for orders above 10 m2")],
    "MG-COMPLAINTS": [
        ("Supplier delay", "Most complaints were about trucks arriving late at the sites.",
         "Fix delivery days with the transporters"),
        ("Stock shortage", "Two granite colours were out of stock for ten days.",
         "Raise the minimum stock of Royal Red and Spotted Black")],
    "MG-RECONCILED": [
        ("Staffing", "The accountant was off sick during the closing days.", "Train a second person on the bank accounts"),
        ("Execution", "The mobile money statements were downloaded late.",
         "Download all statements on the first working day")],
    "MG-QUERY": [
        ("Unrealistic target", "Two days are not enough for questions a supplier has to answer.",
         "Count questions to suppliers separately")],
    "sales.net_sales": [
        ("Customer delay or cancellation", "Two building sites moved their slab pour to the next month.",
         "Ask for a deposit before stock is reserved"),
        ("Stock shortage", "Two granite colours were out of stock for ten days.",
         "Raise the minimum stock of Royal Red and Spotted Black"),
        ("Price or competition", "Two competitors offered free delivery on large slab orders.",
         "Review transport prices for orders above 10 m2")],
    "finance.overdue_debt": [
        ("Customer delay or cancellation", "Two contractors paid after the end of the month.",
         "Call large customers a week before the due date"),
        ("Execution", "The reminders went out two weeks late.", "Send the reminders every Monday")],
}
ORDER = ["draft", "submitted", "active", "review", "evaluated", "closed"]


def who(key):
    return Api(f"{LOGIN[key]}@{DOMAIN}").login()


def w(key, method, path, body=None):
    """A write as `key`; every call has its own Idempotency-Key, because the same body may be sent again on purpose
    (refresh, a second run that continues a scorecard)."""
    return who(key).call(method, path, body if body is not None else {}, key=f"perf-{uuid.uuid4()}")


def r(key, path):
    return who(key).get(path)


def month(back):
    today = dt.date.today()
    index = today.year * 12 + today.month - 1 - back
    return dt.date(index // 12, index % 12 + 1, 1)


def month_end(day):
    return (day.replace(day=28) + dt.timedelta(days=4)).replace(day=1) - dt.timedelta(days=1)


# ---- the company ---------------------------------------------------------------------------------------------------

def set_up():
    a = who("joseph")
    for role in rows(a.get("/roles", pageSize=100)):
        extra = set(ROLE_RIGHTS.get(role["name"], [])) - set(role.get("permissions") or [])
        if extra:
            a.patch(f"/roles/{role['id']}", {"permissions": sorted(set(role.get("permissions") or []) | extra)})
            log("   role", role["name"], "+", sorted(extra))
    emp = ids("employee")
    depts = {d["name"]: d for d in rows(a.get("/hr/departments", pageSize=200))}
    for name, code in MANAGERS.items():
        if depts[name].get("managerId") != emp[code]:
            a.patch(f"/hr/departments/{depts[name]['id']}", {"managerId": emp[code]})
    people = {k: {"id": emp[c]} for k, c in CODES.items()}

    code, name, dept, leader, members = TEAM
    teams = {t["code"]: t["id"] for t in rows(a.get("/hr/teams?pageSize=200"))}
    if code not in teams:
        teams[code] = a.post("/hr/teams", {"code": code, "name": name, "departmentId": depts[dept]["id"],
                                           "leaderId": people[leader]["id"]})["id"]
        a.post(f"/hr/teams/{teams[code]}/members", {"employeeIds": [people[m]["id"] for m in members],
                                                    "startDate": str(month(24))})
    kpis = {k["code"]: k["id"] for k in rows(a.get("/performance/kpis?pageSize=200"))}
    for kcode, (kname, text, area, method, unit, label, lower) in KPIS.items():
        if kcode not in kpis:
            kpis[kcode] = a.post("/performance/kpis", {
                "code": kcode, "name": kname, "description": text, "area": area, "method": method, "unit": unit,
                "lowerIsBetter": lower, "minPeriod": "week", **({"unitLabel": label} if label else {})})["id"]
    for k in rows(a.get("/performance/kpis?pageSize=200")):
        if k.get("sourceKey"):
            kpis[k["sourceKey"]] = k["id"]
    approvers(a)
    settings = a.get("/performance/settings")
    if not settings.get("generalManager"):
        keys = ("firstWeekday", "achievementCap", "actionBelow", "entryReminderDays", "evaluationReminderDays",
                "trendPeriods", "trendPoints")
        a.put("/performance/settings", {**{k: settings[k] for k in keys}, "generalManagerId": people["joseph"]["id"]})
    reasons = {x["name"]: x["id"] for x in a.get("/performance/reasons")}
    api.STATE.setdefault("performance", {})["team"] = teams[code]
    save()
    return {"people": people, "dept": {n: d["id"] for n, d in depts.items()}, "team": teams[code], "kpi": kpis,
            "reasons": reasons}


def approvers(a):
    """Departments and the company are approved by the Administrator role (Joseph for departments, Daniel for the
    company that Joseph prepares), where nobody has chosen approvers yet."""
    admin_role = next(x["id"] for x in rows(a.get("/roles", pageSize=100)) if x["name"] == "Administrator")
    empty = {(c["level"], c["entityType"]) for c in a.get("/performance/approval-setup")["cells"] if not c["steps"]}
    step = {"approver": "role", "roleIds": [admin_role]}
    cells = [{"level": level, "entityType": t, "steps": [step]} for level in ("department", "company") for t in TYPES
             if (level, t) in empty]
    if cells:
        a.put("/performance/approval-setup", {"cells": cells})


# ---- scorecards ----------------------------------------------------------------------------------------------------

def net_sales(day):
    report = r("joseph", "/sales/report-center/run/sales-by-salesperson?" + urlencode(
        {"from": day, "to": min(month_end(day), dt.date.today())}))
    return float((report.get("totals") or {}).get("revenue") or 0)


def overdue_debt(day):
    owed = who("joseph").call("POST", "/reports/run/ar.aging-summary",
                              {"asOf": str(min(month_end(day), dt.date.today()))}, key=f"perf-{uuid.uuid4()}")
    owed = (owed or {}).get("totals") or {}
    return sum(float(owed.get(age) or 0) for age in ("b30", "b60", "b90", "over"))


def near(value, share):
    target = value / share
    step = 10 ** max(0, len(str(int(target))) - 2)
    return max(step, round(target / step) * step)


def plan(ctx, back):
    """The scorecards of one month: owner, who prepares and who approves them, goals, typed-in figures."""
    i = MONTHS - back
    at = (lambda values: values[(len(values) - MONTHS + i) % len(values)]) if back else (lambda values: values[-1])
    part = dt.date.today().day / 30 if back == 0 else 1
    k, p = ctx["kpi"], ctx["people"]

    def some(n):
        return max(0, round(n * part))

    def ratio(pair):
        return tuple(some(v) for v in pair)

    (jv, jq), (bv, bq), (gv, gq), (er, ed) = at(JULIET), at(BRIAN), at(GRACE), at(ESTHER)
    cards = [
        {"level": "team", "ownerId": ctx["team"], "by": "alena", "approver": "sarah", "share": True, "goals": [
            {"kpiId": k["MG-VISITS"], "target": 160, "weight": 60, "rollUp": True},
            {"kpiId": k["MG-QUOTES"], "target": 60, "weight": 40, "rollUp": True}], "figures": [None, None]},
        {"level": "employee", "ownerId": p["juliet"]["id"], "by": "alena", "approver": "sarah", "goals": None,
         "figures": [some(jv), some(jq)]},
        {"level": "employee", "ownerId": p["brian"]["id"], "by": "alena", "approver": "sarah", "goals": None,
         "figures": [some(bv), some(bq)]},
        {"level": "employee", "ownerId": p["grace"]["id"], "by": "daniel", "approver": "sarah", "goals": [
            {"kpiId": k["MG-VISITS"], "target": 70, "weight": 60},
            {"kpiId": k["MG-QUOTES"], "target": 25, "weight": 40}], "figures": [some(gv), some(gq)]},
        {"level": "employee", "ownerId": p["esther"]["id"], "by": "david", "approver": "joseph", "goals": [
            {"kpiId": k["MG-RECONCILED"], "target": 95, "weight": 60},
            {"kpiId": k["MG-QUERY"], "target": 2, "weight": 40}], "figures": [ratio(er), ratio(ed)]},
    ]
    sold = net_sales(month(back))
    if sold > 0:
        share = [0.84, 0.91, 0.96, 1.04, 0.93, 1.02][i % 6]
        target = near(sold / part, share)
        owed = overdue_debt(month(back)) or sold / part / 2
        overdue = {"kpiId": k["finance.overdue_debt"], "target": near(owed, [1.12, 1.07, 1.04, 1.09, 0.98, 1.05][i % 6]),
                   "weight": 40}
        cards += [
            {"level": "department", "ownerId": ctx["dept"]["Sales"], "by": "sarah", "approver": "joseph", "goals": [
                {"kpiId": k["sales.net_sales"], "scope": "company", "target": target, "weight": 70},
                {"kpiId": k["MG-COMPLAINTS"], "target": 4, "weight": 30}], "figures": [None, some(at(COMPLAINTS))]},
            {"level": "department", "ownerId": ctx["dept"]["Finance"], "by": "david", "approver": "joseph", "goals": [
                {**overdue, "scope": "company", "weight": 50},
                {"kpiId": k["MG-RECONCILED"], "target": 95, "weight": 50}], "figures": [None, ratio(er)]},
            {"level": "company", "by": "joseph", "approver": "daniel", "goals": [
                {"kpiId": k["sales.net_sales"], "target": target, "weight": 60}, overdue], "figures": [None, None]},
        ]
    stop = {}
    if back == 1:
        stop = {p["brian"]["id"]: "review", p["esther"]["id"]: "evaluated"}
    elif back == 0:
        stop = {p["esther"]["id"]: "submitted"}
    for c in cards:
        c["until"] = stop.get(c.get("ownerId"), "closed" if back else "active")
    return cards


class Card:
    """One scorecard and the way to the state it shall be in."""

    def __init__(self, ctx, plan_, day):
        self.ctx, self.plan, self.day = ctx, plan_, day
        owner = plan_.get("ownerId")
        q = {"periodType": "month", "startDate": day, "level": plan_["level"], "pageSize": 50}
        found = [c for c in rows(r(plan_["by"], CARDS + "?" + urlencode({**q, **({"ownerId": owner} if owner else {})})))
                 if c["status"] != "cancelled"]
        if found:
            self.id = found[0]["id"]
        else:
            self.id = w(plan_["by"], "POST", CARDS, {"level": plan_["level"], "periodType": "month", "date": str(day),
                                                     "goals": plan_["goals"], **({"ownerId": owner} if owner else {})})["id"]
        self.read()

    def read(self):
        self.card = r(self.plan["by"], f"{CARDS}/{self.id}")
        return self.card

    def act(self, action, **more):
        self.card = w(self.plan["by"], "POST", f"{CARDS}/{self.id}/{action}", {"version": self.read()["version"], **more})

    def decide(self):
        card = r(self.plan["approver"], f"{CARDS}/{self.id}")
        w(self.plan["approver"], "POST", f"/approvals/{card['requestId']}/decide", {"status": "approved", "comment": None})
        self.read()

    def hand_down(self):
        """The team's goals are the sum of what Brian and Juliet agreed to."""
        p = self.ctx["people"]
        for g, target in zip(self.read()["goals"], (80, 30)):
            w(self.plan["by"], "POST", f"/performance/goals/{g['id']}/hand-down", {"targets": [
                {"level": "employee", "ownerId": p[m]["id"], "target": target, "weight": g["weight"]}
                for m in ("brian", "juliet")]})

    def figures(self):
        """Types the figures in, on three days of the month."""
        last = min(dt.date.today(), month_end(self.day))
        days = sorted({min(last, self.day + dt.timedelta(days=d)) for d in (6, 15, 26)})
        for goal, figure in zip(self.card["goals"], self.plan["figures"]):
            path = f"/performance/goals/{goal['id']}/entries"
            if figure is None or r(self.plan["by"], path)["entries"]:
                continue
            left = list(figure) if isinstance(figure, tuple) else [figure]
            for n, day in enumerate(days, 1):
                now = left if n == len(days) else [v // (len(days) - n + 1) for v in left]
                left = [x - y for x, y in zip(left, now)]
                w(self.plan["by"], "POST", path, {"date": str(day), "part": now[0],
                                                  **({"whole": now[1]} if len(now) > 1 else {})})
        w(self.plan["by"], "POST", f"{CARDS}/{self.id}/refresh", {})

    def evaluate(self):
        """A reason for every missed goal, an action for those far below."""
        goals, codes = [], {kpi: code for code, kpi in self.ctx["kpi"].items()}
        self.act("refresh")
        for g in self.read()["goals"]:
            if g["achievement"] is not None and g["achievement"] >= 100:
                continue
            causes = CAUSES[codes[g["kpiId"]]]
            reason, why, remedy = causes[self.day.month % len(causes)]
            goals.append({"goalId": g["id"], "reasonId": self.ctx["reasons"].get(reason) or next(iter(
                self.ctx["reasons"].values())), "explanation": why, "noActionNote": None})
            if g["achievement"] is None or g["achievement"] < 80:
                owner = self.plan.get("ownerId") if self.plan["level"] == "employee" else self.ctx["people"][
                    self.plan["by"]]["id"]
                due = (self.day.replace(day=28) + dt.timedelta(days=4)).replace(day=20)
                action = w(self.plan["by"], "POST", "/performance/actions", {"goalId": g["id"], "title": remedy,
                                                                             "ownerId": owner, "dueDate": str(due)})
                if due < dt.date.today() - dt.timedelta(days=45):
                    w(self.plan["by"], "PATCH", f"/performance/actions/{action['id']}",
                      {"status": "done", "note": "Done and kept up since."})
        summary = ("Every target was met." if not goals else
                   "Close to the targets, with clear causes for what is missing."
                   if self.card["overall"] and self.card["overall"] >= 85 else
                   "Below what was agreed. The actions are to change that.")
        w(self.plan["by"], "PUT", f"{CARDS}/{self.id}/evaluation", {"version": self.read()["version"], "goals": goals,
                                                                    "summary": summary})

    def forward(self):
        """Goes on until the planned state; false while the hourly calculation has to move the month on first."""
        until = ORDER.index(self.plan["until"])
        while ORDER.index(self.read()["status"]) < until:
            status = self.card["status"]
            if status == "draft":
                if self.plan.get("share"):
                    self.hand_down()
                self.act("submit")
            elif status == "submitted":
                self.decide()
                self.figures()
            elif status == "active":
                self.figures()
                return False
            elif status == "review":
                self.evaluate()
                self.act("evaluation/submit")
            else:
                self.decide()
        if self.card["status"] == "active":
            self.figures()
        return True


def step_performance():
    ctx = set_up()
    wait = os.environ.get("MENA_PERF_WAIT", "1") != "0"
    deadline = time.time() + 75 * 60
    while True:
        waiting = 0
        for back in range(MONTHS, -1, -1):
            for p in plan(ctx, back):
                waiting += not Card(ctx, p, month(back)).forward()
        log(f"  {dt.datetime.now():%H:%M} scorecards waiting for the hourly calculation: {waiting}")
        if not waiting or not wait or time.time() > deadline:
            break
        time.sleep(60)
    if waiting:
        log("  Run the step again after 20 minutes past the hour: the finished months can be evaluated then.")
        return
    for o in r("joseph", "/performance/trends?periodType=month")["owners"]:
        log(f"  {o['owner']['name']:28} {o['results'][-MONTHS:]} {o['trend']['direction'] or '-'}"
            + (", consistently under target" if o["trend"]["consistentlyUnder"] else ""))
