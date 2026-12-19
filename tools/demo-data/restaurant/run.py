"""Restaurant POS demo for one organisation, through the running API only (no SQL).

Usage:  RESTO_ADMIN_PASSWORD=... python3 run.py --confirm DEMO [--restaurant-mode]

POS remediation W6. Builds a small table-service restaurant on top of the existing tenant: floor zones and tables,
Kitchen and Bar stations each with its own printer, a menu with categories, station-routed dishes and drinks with
courses in mind, and modifier groups (doneness, extras). With --restaurant-mode it also switches the POS to the
restaurant capability profile (courses on, kitchen held until a course is sent); without it the POS mode is untouched.

Without a printer address a station gets no printer record (nothing is sent over the network). Set
RESTO_KITCHEN_PRINTER / RESTO_BAR_PRINTER to host:port for server delivery to a real ESC/POS printer.

Safe to re-run: every step is recorded in state.<ORG>.json and not repeated; delete that file only together with the
data. No stock moves, no GL postings, no sales. Back up the database first.
"""
import json
import os
import sys
import urllib.error
import urllib.request
from urllib.parse import urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
BASE = os.environ.get("ERP_BASE", "http://127.0.0.1:3001/api/v1")
ORG = os.environ.get("RESTO_ORG", "DEMO")
ADMIN_EMAIL = os.environ.get("RESTO_ADMIN_EMAIL", "admin@demo.test")
ADMIN_PASSWORD = os.environ.get("RESTO_ADMIN_PASSWORD", "Admin@123")
KITCHEN_PRINTER = os.environ.get("RESTO_KITCHEN_PRINTER")
BAR_PRINTER = os.environ.get("RESTO_BAR_PRINTER")
STATE_FILE = os.path.join(HERE, f"state.{ORG}.json")
STATE = json.load(open(STATE_FILE)) if os.path.exists(STATE_FILE) else {}

ZONES = [("main", "Main hall", "#2563eb"), ("terrace", "Terrace", "#16a34a"), ("bar", "Bar counter", "#9333ea")]
# zone key, first table number, count, seats, shape
TABLES = [("main", 101, 8, 4, "square"), ("terrace", 201, 6, 2, "circle"), ("bar", 301, 4, 2, "rectangle")]
# code, name, colour, printer env, printer kind
STATIONS = [("kitchen", "Kitchen", "#ea580c", KITCHEN_PRINTER, "kitchen"), ("bar", "Bar", "#7c3aed", BAR_PRINTER, "bar")]
# category, [(code, name, price UGX, station, prep minutes)]
MENU = {
    "Starters": [("RS-SOUP", "Pumpkin soup", 12000, "kitchen", 8), ("RS-SAMOSA", "Beef samosas (3)", 9000, "kitchen", 6),
                 ("RS-SALAD", "Garden salad", 14000, "kitchen", 5)],
    "Mains": [("RS-STEAK", "Grilled sirloin steak", 45000, "kitchen", 20),
              ("RS-TILAPIA", "Whole fried tilapia", 38000, "kitchen", 18),
              ("RS-CHICKEN", "Chicken stew with matooke", 28000, "kitchen", 15),
              ("RS-VEG", "Vegetable curry with rice", 22000, "kitchen", 12)],
    "Desserts": [("RS-CAKE", "Chocolate cake", 11000, "kitchen", 4), ("RS-FRUIT", "Fruit platter", 9000, "kitchen", 4)],
    "Drinks": [("RS-JUICE", "Fresh passion juice", 7000, "bar", 3), ("RS-SODA", "Soda 500 ml", 3000, "bar", 1),
               ("RS-BEER", "Local lager 500 ml", 6000, "bar", 1), ("RS-WINE", "House red, glass", 15000, "bar", 1),
               ("RS-COFFEE", "Cafe latte", 8000, "bar", 4)],
}
# group name, type, min, max, [(option, price delta)], menu item codes
MODIFIERS = [
    ("Steak doneness", "MODIFIER", 1, 1, [("Rare", 0), ("Medium rare", 0), ("Medium", 0), ("Well done", 0)], ["RS-STEAK"]),
    ("Main extras", "ADD_ON", 0, 3, [("Extra chips", 4000), ("Avocado", 3000), ("Extra sauce", 2000)],
     ["RS-STEAK", "RS-TILAPIA", "RS-CHICKEN", "RS-VEG"]),
    ("Coffee milk", "MODIFIER", 0, 1, [("Oat milk", 1500), ("No sugar", 0)], ["RS-COFFEE"]),
]


def log(*a):
    print(*a, flush=True)


def save():
    with open(STATE_FILE, "w") as f:
        json.dump(STATE, f, indent=1, sort_keys=True)


def once(key, fn):
    if key not in STATE:
        STATE[key] = fn()
        save()
    return STATE[key]


class Api:
    def __init__(self, email, password):
        self.token = None
        res = self.call("POST", "/auth/login", {"organizationCode": ORG, "email": email, "password": password})
        if not res or not res.get("accessToken"):
            raise SystemExit(f"Login of {email} returned no access token.")
        self.token = res["accessToken"]

    def call(self, method, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(BASE + path, data=data, method=method)
        req.add_header("Content-Type", "application/json")
        if self.token:
            req.add_header("Authorization", "Bearer " + self.token)
        try:
            with urllib.request.urlopen(req, timeout=120) as res:
                text = res.read().decode()
                return json.loads(text) if text else None
        except urllib.error.HTTPError as e:
            raise SystemExit(f"{method} {path} -> {e.code}: {e.read().decode()[:700]}")

    def try_call(self, method, path, body=None):
        """Like call(), but a 409 (already exists) answers None instead of stopping the run."""
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(BASE + path, data=data, method=method)
        req.add_header("Content-Type", "application/json")
        req.add_header("Authorization", "Bearer " + self.token)
        try:
            with urllib.request.urlopen(req, timeout=120) as res:
                text = res.read().decode()
                return json.loads(text) if text else None
        except urllib.error.HTTPError as e:
            if e.code == 409:
                return None
            raise SystemExit(f"{method} {path} -> {e.code}: {e.read().decode()[:700]}")


def floor(api):
    # #113 review: table numbers and zone keys are unique per organisation, so an existing tenant may already have
    # them. Adopt what exists instead of failing halfway; skip a number held by a deleted table (still unique).
    zones = {z.get("key"): z["id"] for z in (api.call("GET", "/pos/tables/zones") or [])}
    tables = {int(t["number"]): t["id"] for t in (api.call("GET", "/pos/tables") or []) if t.get("number") is not None}
    for key, name, colour in ZONES:
        once(f"zone.{key}", lambda: zones.get(key) or api.call("POST", "/pos/tables/zones", {
            "key": key, "name": name, "color": colour})["id"])
    skipped = []
    for zone, first, count, seats, shape in TABLES:
        for i in range(count):
            n = first + i
            if f"table.{n}" in STATE:
                continue
            if n in tables:
                once(f"table.{n}", lambda: tables[n])
                continue
            created = api.try_call("POST", "/pos/tables", {
                "name": f"T{n}", "number": n, "seats": seats, "zone": zone, "shape": shape,
                "posX": 40 + (i % 4) * 140, "posY": 40 + (i // 4) * 140})
            if created is None:
                skipped.append(n)
            else:
                once(f"table.{n}", lambda: created["id"])
    log("floor: zones", len(ZONES), "tables", sum(t[2] for t in TABLES) - len(skipped),
        f"(skipped numbers held by deleted tables: {skipped})" if skipped else "")


def stations(api):
    for code, name, colour, connection, kind in STATIONS:
        # The API has no browser delivery for a printer record ("Browser printing is not available yet"), so a
        # station gets a printer only when an address is given; without one its tickets show on the kitchen screen
        # and print from the till's browser.
        body = {"name": name, "code": "resto-" + code, "color": colour}
        if connection:
            body["printerId"] = once(f"printer.{code}", lambda: api.call("POST", "/pos/printers", {
                "name": f"{name} printer", "kind": kind, "deliveryMode": "server", "connection": connection})["id"])
        once(f"station.{code}", lambda: api.call("POST", "/pos/kitchen-stations", body)["id"])
    log("stations: Kitchen and Bar" + (", each with its own printer" if all(s[3] for s in STATIONS) else
                                       " (no printer address given: no printer record)"))


def menu(api):
    items = {}
    for order, (category, dishes) in enumerate(MENU.items()):
        cat = once(f"category.{category}", lambda: api.call("POST", "/pos/menu/categories", {
            "name": category, "displayOrder": order})["id"])
        for pos, (code, name, price, station, prep) in enumerate(dishes):
            items[code] = once(f"item.{code}", lambda: api.call("POST", "/pos/menu/items", {
                "code": code, "name": name, "categoryId": cat, "basePrice": price, "isInventoryTracked": False,
                "stationCode": "resto-" + station, "preparationTime": prep, "displayOrder": pos})["id"])
    log("menu:", len(items), "items in", len(MENU), "categories")
    return items


def modifiers(api, items):
    for name, kind, lo, hi, options, codes in MODIFIERS:
        group = once(f"modgroup.{name}", lambda: api.call("POST", "/pos/modifiers/groups", {
            "name": name, "groupType": kind, "minSelect": lo, "maxSelect": hi})["id"])
        for pos, (option, delta) in enumerate(options):
            once(f"modifier.{name}.{option}", lambda: api.call("POST", "/pos/modifiers/modifiers", {
                "groupId": group, "name": option, "priceDelta": delta, "sortOrder": pos})["id"])
        for code in codes:
            once(f"modlink.{name}.{code}", lambda: bool(api.call(
                "POST", f"/pos/modifiers/menu-items/{items[code]}/groups", {"modifierGroupId": group})) or True)
    log("modifiers:", len(MODIFIERS), "groups")


def main():
    if urlparse(BASE).hostname not in ("localhost", "127.0.0.1"):
        raise SystemExit(f"Refusing non-local target {BASE}. Run on the server itself.")
    args = sys.argv[1:]
    if len(args) < 2 or args[0] != "--confirm" or args[1] != ORG:
        raise SystemExit(f"Pass --confirm {ORG} to write to tenant {ORG} on {BASE}.")
    api = Api(ADMIN_EMAIL, ADMIN_PASSWORD)
    floor(api)
    stations(api)
    items = menu(api)
    modifiers(api, items)
    if "--restaurant-mode" in args:
        api.call("PATCH", "/pos/settings", {"posMode": "restaurant"})
        log("POS mode: restaurant (courses on, kitchen held until a course is sent)")
    log("done")


if __name__ == "__main__":
    main()
