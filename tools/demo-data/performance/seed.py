"""Performance & Goals demo for one organisation, through the running API only (no SQL).

Usage:  PERF_ADMIN_PASSWORD='<admin password>' PERF_PASSWORD='<new password>' python3 seed.py --confirm DEMO [--wait]
Back up the database first. What the demo contains and how to read it: README.md in this folder.

Safe to run again: what exists is kept, and every scorecard goes on from the state it is in. A finished month waits for
the hourly calculation (20 minutes past the hour) before it can be evaluated, so either pass --wait or run it a second
time after that. Environment: ERP_BASE (default http://127.0.0.1:3001/api/v1, localhost only), PERF_ORG (DEMO),
PERF_ADMIN (admin@demo.test), PERF_ADMIN_PASSWORD (required), PERF_PASSWORD (required: the password of the seven new
logins, at least 8 characters), PERF_MONTHS (6 closed months).
"""
import datetime as dt
import json
import os
import sys
import time
import urllib.error
import urllib.request
from urllib.parse import quote, urlencode, urlparse

BASE = os.environ.get("ERP_BASE", "http://127.0.0.1:3001/api/v1")
ORG = os.environ.get("PERF_ORG", "DEMO")
ADMIN = os.environ.get("PERF_ADMIN", "admin@demo.test")
ADMIN_PASSWORD = os.environ.get("PERF_ADMIN_PASSWORD")
PASSWORD = os.environ.get("PERF_PASSWORD")
MONTHS = int(os.environ.get("PERF_MONTHS", "6"))
CARDS = "/performance/scorecards"
TYPES = ("performance_targets", "performance_target_change", "performance_evaluation")

# key: first name, last name, department, line manager, role. The logins are <first name>.perf@<domain of the admin>
PEOPLE = {
    "grace": ("Grace", "Okello", "Management", None, "top"),
    "samuel": ("Samuel", "Deng", "Commercial", "grace", "manager"),
    "ruth": ("Ruth", "Akello", "Commercial", "samuel", "manager"),
    "alice": ("Alice", "Nakato", "Commercial", "ruth", "staff"),
    "brian": ("Brian", "Ochieng", "Commercial", "ruth", "staff"),
    "fatima": ("Fatima", "Hassan", "Accounts", "grace", "accounts"),
    "daniel": ("Daniel", "Tesfaye", "Accounts", "fatima", "staff"),
}
DEPARTMENTS = {"Management": ("PMGT", "grace"), "Commercial": ("PCOM", "samuel"), "Accounts": ("PACC", "fatima")}
ROLES = {
    "staff": ("Performance demo staff", ["performance:self"]),
    "manager": ("Performance demo manager", ["performance:self", "performance:manage", "report_library:read",
                                              "sales:report:read"]),
    "accounts": ("Performance demo accounts manager", ["performance:self", "performance:manage", "report_library:read",
                                                       "report:ar"]),
    "top": ("Performance demo general manager", ["performance:self", "performance:manage", "performance:manage_all",
                                                  "performance:read", "performance:approve", "report_library:read",
                                                  "report_library:schedule", "sales:report:read",
                                                  "report:ar"]),
}
# typed-in KPIs: name, description, area, method, unit, label, lower is better
KPIS = {
    "PD-VISITS": ("Customer visits", "Visits to customers and sites, from the visit list.", "sales", "count", "number",
                  None, False),
    "PD-QUOTES": ("Quotations sent", "Quotations sent to customers.", "sales", "count", "number", None, False),
    "PD-COMPLAINTS": ("Customer complaints", "Complaints received. Fewer is better.", "sales", "count", "other",
                      "complaints", True),
    "PD-RECONCILED": ("Accounts reconciled on time", "Accounts reconciled by the fifth working day, out of all"
                      " accounts.", "finance", "ratio", "percent", None, False),
    "PD-CLOSING": ("Days to answer a query", "Working days until a question of a customer or supplier is answered.",
                   "finance", "average", "days", None, True),
}
# what happened in the last months, the newest last: (visits of 80, quotations of 30), three typed figures a month
ALICE = [(62, 24), (66, 25), (64, 27), (67, 26), (74, 29), (84, 33)]
BRIAN = [(79, 31), (75, 29), (70, 28), (66, 25), (59, 22), (55, 21)]
DANIEL = [((17, 20), (44, 20)), ((18, 20), (40, 20)), ((18, 20), (38, 20)), ((19, 20), (36, 20)), ((17, 20), (42, 20)),
          ((19, 20), (33, 20))]
COMPLAINTS = [4, 3, 6, 5, 4, 3]
# why each KPI was missed, month by month in turn: the reason from the list, what happened, what is done about it
CAUSES = {
    "PD-VISITS": [
        ("Staffing", "One person was on leave for two weeks and nobody took over the round.",
         "Agree who takes over a round during leave"),
        ("Execution", "The weeks were not planned, so far sites were left out.", "Plan the visits for the week every Monday")],
    "PD-QUOTES": [
        ("Execution", "Follow-up calls were made too late.", "Call every open quotation within three days"),
        ("Price or competition", "Two competitors offered delivery free of charge.", "Review the price list for large orders")],
    "PD-COMPLAINTS": [
        ("Supplier delay", "Most complaints were about two late deliveries of one supplier.",
         "Agree fixed delivery days with the supplier"),
        ("Stock shortage", "Two sizes were out of stock for ten days.", "Raise the minimum stock of the fast sizes")],
    "PD-RECONCILED": [
        ("Staffing", "One person was ill during the closing days.", "Train a second person for the bank accounts"),
        ("Execution", "Two bank statements were downloaded late.", "Download the statements on the first day of the month")],
    "PD-CLOSING": [
        ("Unrealistic target", "Two days are not enough for questions that a supplier has to answer.",
         "Count questions to suppliers separately")],
    "sales.net_sales": [
        ("Customer delay or cancellation", "Three sites moved their start to the next month.",
         "Ask for a deposit before stock is reserved"),
        ("Stock shortage", "Two sizes were out of stock for ten days.", "Raise the minimum stock of the fast sizes"),
        ("Price or competition", "Two competitors offered delivery free of charge.", "Review the price list for large orders")],
    "finance.overdue_debt": [
        ("Customer delay or cancellation", "Two large customers paid after the end of the month.",
         "Call large customers a week before the due date"),
        ("Execution", "The reminders went out two weeks late.", "Send the reminders every Monday")],
}
TOKENS = {}


def call(method, path, body=None, who="admin"):
    req = urllib.request.Request(BASE + path, data=None if body is None else json.dumps(body).encode(), method=method)
    req.add_header("Content-Type", "application/json")
    if who in TOKENS:
        req.add_header("Authorization", "Bearer " + TOKENS[who])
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


def ok(method, path, body=None, who="admin"):
    status, res = call(method, path, body, who)
    if status >= 300:
        raise SystemExit(f"{who}: {method} {path} -> {status}: {res}")
    return res


def rows(res):
    """The list in an answer: newer routes call it "data", the HR ones "rows"."""
    return next((res[k] for k in ("data", "rows") if k in res), res) if isinstance(res, dict) else res


def login(who, email, password):
    TOKENS[who] = ok("POST", "/auth/login", {"email": email, "password": password, "organizationCode": ORG},
                     who)["accessToken"]


def month(back):
    """The first day of the month that lies {@code back} months before this one."""
    today = dt.date.today()
    index = today.year * 12 + today.month - 1 - back
    return dt.date(index // 12, index % 12 + 1, 1)


# ---- the company ---------------------------------------------------------------------------------------------------

def set_up():
    """Departments, people with logins, a team, KPIs, approvers. Returns the ids the scorecards need."""
    roles = {r["name"]: r for r in rows(ok("GET", "/roles"))}
    role = {}
    for key, (name, permissions) in ROLES.items():
        have = roles.get(name) or ok("POST", "/roles", {"name": name, "description": "Demo of Performance & Goals",
                                                        "permissions": permissions})
        role[key] = have["id"]
        if set(permissions) - set(have["permissions"]):
            ok("PATCH", f"/roles/{have['id']}", {"permissions": sorted(set(permissions) | set(have["permissions"]))})
    known = {d["code"]: d for d in rows(ok("GET", "/hr/departments?pageSize=200"))}
    dept = {n: (known.get(c) or ok("POST", "/hr/departments", {"code": c, "name": n}))["id"]
            for n, (c, _) in DEPARTMENTS.items()}
    users = {u["email"]: u["id"] for u in rows(ok("GET", "/users?pageSize=200"))}
    domain = ADMIN.split("@")[1]
    people = {}
    for key, (first, last, department, boss, r) in PEOPLE.items():
        email = f"{key}.perf@{domain}"
        found = [e for e in rows(ok("GET", f"/hr/employees?pageSize=50&search={quote(first)}"))
                 if (e["firstName"], e["lastName"]) == (first, last)]
        employee = found[0]["id"] if found else ok("POST", "/hr/employees", {
            "firstName": first, "lastName": last, "departmentId": dept[department], "hireDate": str(month(24)),
            **({"supervisorId": people[boss]["id"]} if boss else {})})["id"]
        if email not in users:
            users[email] = ok("POST", "/users", {"email": email, "firstName": first, "lastName": last,
                                                 "password": PASSWORD, "roleIds": [role[r]]})["id"]
            ok("POST", f"/hr/employees/{employee}/link-user", {"userId": users[email]})
        people[key] = {"id": employee, "userId": users[email], "email": email}
    for name, (_, boss) in DEPARTMENTS.items():
        ok("PATCH", f"/hr/departments/{dept[name]}", {"managerId": people[boss]["id"]})
    teams = {t["code"]: t["id"] for t in rows(ok("GET", "/hr/teams?pageSize=200"))}
    if "PD-FIELD" not in teams:
        teams["PD-FIELD"] = ok("POST", "/hr/teams", {"code": "PD-FIELD", "name": "Field Sales",
                                                     "departmentId": dept["Commercial"],
                                                     "leaderId": people["ruth"]["id"]})["id"]
        ok("POST", f"/hr/teams/{teams['PD-FIELD']}/members", {"employeeIds": [people["alice"]["id"], people["brian"]["id"]],
                                                              "startDate": str(month(24))})
    kpis = {k["code"]: k["id"] for k in rows(ok("GET", "/performance/kpis?pageSize=200"))}
    for code, (name, text, area, method, unit, label, lower) in KPIS.items():
        if code not in kpis:
            kpis[code] = ok("POST", "/performance/kpis", {
                "code": code, "name": name, "description": text, "area": area, "method": method, "unit": unit,
                "lowerIsBetter": lower, "minPeriod": "week", **({"unitLabel": label} if label else {})})["id"]
    for k in rows(ok("GET", "/performance/kpis?pageSize=200")):
        if k.get("sourceKey"):
            kpis[k["sourceKey"]] = k["id"]
    approvers(role["top"])
    settings = ok("GET", "/performance/settings")
    if not settings["generalManager"]:
        keys = ("firstWeekday", "achievementCap", "actionBelow", "entryReminderDays", "evaluationReminderDays",
                "trendPeriods", "trendPoints")
        ok("PUT", "/performance/settings", {**{k: settings[k] for k in keys}, "generalManagerId": people["grace"]["id"]})
    for key in ("grace", "samuel", "ruth", "fatima"):
        login(key, people[key]["email"], PASSWORD)
    reasons = {r["name"]: r["id"] for r in ok("GET", "/performance/reasons")}
    return {"people": people, "dept": dept, "team": teams["PD-FIELD"], "kpi": kpis, "reasons": reasons}


def approvers(top):
    """Who decides for departments and the company, unless somebody has chosen that already (APR-13)."""
    me = ok("GET", "/auth/me")
    me = me.get("user", me)["id"]
    # nobody has chosen yet: the cell is empty or still has the rule every company starts with
    empty = {(c["level"], c["entityType"]) for c in ok("GET", "/performance/approval-setup")["cells"]
             if all(s["approver"] == "permission" for s in c["steps"])}
    steps = {"department": {"approver": "role", "roleIds": [top]}, "company": {"approver": "user", "userIds": [me]}}
    cells = [{"level": level, "entityType": t, "steps": [step]} for level, step in steps.items() for t in TYPES
             if (level, t) in empty]
    if cells:
        ok("PUT", "/performance/approval-setup", {"cells": cells})


# ---- scorecards ----------------------------------------------------------------------------------------------------

def net_sales(day):
    """Net sales of the month as the report shows them, to set a target near what really happened."""
    last = (day.replace(day=28) + dt.timedelta(days=4)).replace(day=1) - dt.timedelta(days=1)
    report = ok("GET", "/sales/report-center/run/sales-by-salesperson?" + urlencode({"from": day, "to": min(last, dt.date.today())}))
    return float((report.get("totals") or {}).get("revenue") or 0)


def overdue_debt(day):
    """What customers owed past the due date on the last day of the month, as the ageing report shows it."""
    last = (day.replace(day=28) + dt.timedelta(days=4)).replace(day=1) - dt.timedelta(days=1)
    owed = ok("POST", "/reports/run/ar.aging-summary", {"asOf": str(min(last, dt.date.today()))}).get("totals") or {}
    return sum(float(owed.get(age) or 0) for age in ("b30", "b60", "b90", "over"))


def near(value, share):
    """A round target of which {@code value} is about {@code share}."""
    target = value / share
    step = 10 ** max(0, len(str(int(target))) - 2)
    return max(step, round(target / step) * step)


def plan(ctx, back):
    """The scorecards of one month: owner, who prepares and who approves them, their goals and typed-in figures."""
    i = MONTHS - back  # 0 for the oldest month, MONTHS for the running one
    at = (lambda values: values[(len(values) - MONTHS + i) % len(values)]) if back else (lambda values: values[-1])
    part = dt.date.today().day / 30 if back == 0 else 1  # the running month has only begun
    k, p = ctx["kpi"], ctx["people"]

    def some(n):
        return max(0, round(n * part))

    def ratio(pair):
        return tuple(some(v) for v in pair)

    (av, aq), (bv, bq), (dr, dd) = at(ALICE), at(BRIAN), at(DANIEL)
    cards = [
        {"level": "team", "ownerId": ctx["team"], "by": "ruth", "approver": "samuel", "share": True, "goals": [
            {"kpiId": k["PD-VISITS"], "target": 160, "weight": 60, "rollUp": True},
            {"kpiId": k["PD-QUOTES"], "target": 60, "weight": 40, "rollUp": True}], "figures": [None, None]},
        {"level": "employee", "ownerId": p["alice"]["id"], "by": "ruth", "approver": "samuel", "goals": None,
         "figures": [some(av), some(aq)]},
        {"level": "employee", "ownerId": p["brian"]["id"], "by": "ruth", "approver": "samuel", "goals": None,
         "figures": [some(bv), some(bq)]},
        {"level": "employee", "ownerId": p["daniel"]["id"], "by": "fatima", "approver": "grace", "goals": [
            {"kpiId": k["PD-RECONCILED"], "target": 95, "weight": 60},
            {"kpiId": k["PD-CLOSING"], "target": 2, "weight": 40}], "figures": [ratio(dr), ratio(dd)]},
    ]
    sold = net_sales(month(back))
    if sold > 0:
        share = [0.84, 0.91, 0.96, 1.04, 0.93, 1.02][i % 6]
        target = near(sold / part, share)
        # fewer is better: 1.08 times the target is 92 %
        owed = overdue_debt(month(back)) or sold / part / 2
        overdue = {"kpiId": k["finance.overdue_debt"], "target": near(owed, [1.12, 1.07, 1.04, 1.09, 0.98, 1.05][i % 6]),
                   "weight": 40}
        cards += [
            {"level": "department", "ownerId": ctx["dept"]["Commercial"], "by": "samuel", "approver": "grace", "goals": [
                {"kpiId": k["sales.net_sales"], "scope": "company", "target": target, "weight": 70},
                {"kpiId": k["PD-COMPLAINTS"], "target": 4, "weight": 30}], "figures": [None, some(at(COMPLAINTS))]},
            {"level": "department", "ownerId": ctx["dept"]["Accounts"], "by": "fatima", "approver": "grace", "goals": [
                {**overdue, "scope": "company", "weight": 50},
                {"kpiId": k["PD-RECONCILED"], "target": 95, "weight": 50}], "figures": [None, ratio(dr)]},
            {"level": "company", "by": "grace", "approver": "admin", "goals": [
                {"kpiId": k["sales.net_sales"], "target": target, "weight": 60}, overdue], "figures": [None, None]},
        ]
    # last month is not finished everywhere, so that the screens show what waits for whom
    stop = {}
    if back == 1:
        stop = {p["brian"]["id"]: "review", p["daniel"]["id"]: "evaluated"}
    elif back == 0:
        stop = {p["daniel"]["id"]: "submitted"}
    for c in cards:
        c["until"] = stop.get(c.get("ownerId"), "closed" if back else "active")
    return cards


ORDER = ["draft", "submitted", "active", "review", "evaluated", "closed"]


class Card:
    """One scorecard and the way to the state it shall be in."""

    def __init__(self, ctx, plan_, day):
        self.ctx, self.plan, self.day = ctx, plan_, day
        owner = plan_.get("ownerId")
        q = {"periodType": "month", "startDate": day, "level": plan_["level"], "pageSize": 50}
        found = [c for c in rows(ok("GET", CARDS + "?" + urlencode({**q, **({"ownerId": owner} if owner else {})})))
                 if c["status"] != "cancelled"]
        if found:
            self.id = found[0]["id"]
        else:
            self.id = ok("POST", CARDS, {"level": plan_["level"], "periodType": "month", "date": str(day),
                                         "goals": plan_["goals"], **({"ownerId": owner} if owner else {})},
                         plan_["by"])["id"]
        self.read()

    def read(self):
        self.card = ok("GET", f"{CARDS}/{self.id}", who=self.plan["by"])
        return self.card

    def act(self, action, **more):
        self.card = ok("POST", f"{CARDS}/{self.id}/{action}", {"version": self.read()["version"], **more}, self.plan["by"])

    def decide(self):
        card = ok("GET", f"{CARDS}/{self.id}", who=self.plan["approver"])
        ok("POST", f"/approvals/{card['requestId']}/decide", {"status": "approved", "comment": None}, self.plan["approver"])
        self.read()

    def hand_down(self):
        """The team's goals are the sum of what Alice and Brian agreed to."""
        p = self.ctx["people"]
        for g, target in zip(self.read()["goals"], (80, 30)):
            ok("POST", f"/performance/goals/{g['id']}/hand-down", {"targets": [
                {"level": "employee", "ownerId": p[who]["id"], "target": target, "weight": g["weight"]}
                for who in ("alice", "brian")]}, self.plan["by"])

    def figures(self):
        """Types the figures in, on three days of the month."""
        last = min(dt.date.today(), (self.day.replace(day=28) + dt.timedelta(days=4)).replace(day=1) - dt.timedelta(days=1))
        days = sorted({min(last, self.day + dt.timedelta(days=d)) for d in (6, 15, 26)})
        for goal, figure in zip(self.card["goals"], self.plan["figures"]):
            path = f"/performance/goals/{goal['id']}/entries"
            if figure is None or ok("GET", path, who=self.plan["by"])["entries"]:
                continue
            left = list(figure) if isinstance(figure, tuple) else [figure]
            for n, day in enumerate(days, 1):
                now = left if n == len(days) else [v // (len(days) - n + 1) for v in left]
                left = [a - b for a, b in zip(left, now)]
                ok("POST", path, {"date": str(day), "part": now[0], **({"whole": now[1]} if len(now) > 1 else {})},
                   self.plan["by"])
        ok("POST", f"{CARDS}/{self.id}/refresh", {}, self.plan["by"])

    def evaluate(self):
        """A reason for every missed goal, an action for those far below (EVA-2, EVA-4)."""
        goals, codes = [], {kpi: code for code, kpi in self.ctx["kpi"].items()}
        self.act("refresh")
        for g in self.read()["goals"]:
            if g["achievement"] is not None and g["achievement"] >= 100:
                continue
            causes = CAUSES[codes[g["kpiId"]]]
            reason, why, remedy = causes[self.day.month % len(causes)]
            goals.append({"goalId": g["id"], "reasonId": self.ctx["reasons"].get(reason) or next(iter(self.ctx["reasons"]
                          .values())), "explanation": why, "noActionNote": None})
            if g["achievement"] is None or g["achievement"] < 80:
                owner = self.plan.get("ownerId") if self.plan["level"] == "employee" else self.ctx["people"][
                    self.plan["by"]]["id"]
                due = (self.day.replace(day=28) + dt.timedelta(days=4)).replace(day=20)
                action = ok("POST", "/performance/actions", {"goalId": g["id"], "title": remedy,
                                                             "ownerId": owner, "dueDate": str(due)}, self.plan["by"])
                if due < dt.date.today() - dt.timedelta(days=45):
                    ok("PATCH", f"/performance/actions/{action['id']}", {"status": "done", "note": "Done and kept up since."},
                       self.plan["by"])
        ok("PUT", f"{CARDS}/{self.id}/evaluation", {"version": self.read()["version"], "goals": goals, "summary":
           "Every target was met." if not goals else "Close to the targets, with clear causes for what is missing."
           if self.card["overall"] and self.card["overall"] >= 85 else "Below what was agreed. The actions are to change that."},
           self.plan["by"])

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


def main():
    if "--confirm" not in sys.argv or sys.argv[sys.argv.index("--confirm") + 1:][:1] != [ORG]:
        raise SystemExit(f"Refusing to run: pass --confirm {ORG} (the organisation this writes to)")
    if urlparse(BASE).hostname not in ("127.0.0.1", "localhost"):
        raise SystemExit("ERP_BASE must be localhost: run this on the server")
    if not ADMIN_PASSWORD or not PASSWORD or len(PASSWORD) < 8:
        raise SystemExit("Set PERF_ADMIN_PASSWORD and PERF_PASSWORD (at least 8 characters)")
    if not 1 <= MONTHS <= 6:
        raise SystemExit("PERF_MONTHS must be between 1 and 6")
    login("admin", ADMIN, ADMIN_PASSWORD)
    ctx = set_up()
    while True:
        waiting = 0
        for back in range(MONTHS, -1, -1):
            for p in plan(ctx, back):
                waiting += not Card(ctx, p, month(back)).forward()
        print(f"{dt.datetime.now():%H:%M} scorecards waiting for the hourly calculation: {waiting}", flush=True)
        if not waiting or "--wait" not in sys.argv:
            break
        time.sleep(60)
    if waiting:
        print("Run this again after 20 minutes past the hour: the finished months can be evaluated then.")
    else:
        for o in ok("GET", "/performance/trends?periodType=month", who="grace")["owners"]:
            print(f"{o['owner']['name']:24} {o['results'][-MONTHS:]} {o['trend']['direction'] or '-'}"
                  + (", consistently under target" if o["trend"]["consistentlyUnder"] else ""))
        names = ", ".join(v["email"] for v in ctx["people"].values())
        print("Done. Logins with the password you chose:", names)


if __name__ == "__main__":
    main()
