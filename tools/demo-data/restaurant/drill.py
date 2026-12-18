"""Scripted restaurant POS pilot drill (docs/runbooks/pos-restaurant-pilot.md §2-§6) through the HTTP API.

Usage (NON-PRODUCTION stack only, after run.py --restaurant-mode with server printers):

  ERP_BASE=http://127.0.0.1:3021/api/v1 DRILL_PASSWORD=... \\
    python3 drill.py --confirm DEMO [--steps 2.1,2.2,...] [--psql "docker exec <db> psql -U postgres -d erp"] \\
      [--printer-dir DIR] [--kitchen-down CMD --kitchen-up CMD] [--api-restart CMD] \\
      [--replica2 URL --replica2-start CMD --replica2-stop CMD]

Each step prints PASS / FAIL / SKIP with evidence; the exit code is 1 when any step failed. Steps that need hardware or
a person (real paper, the Android app, a browser's offline mode or update prompt) are reported as SKIP(manual).

What the optional arguments unlock:
  --psql CMD            read-only SQL checks (stock, GL, print jobs, payments). Without it those checks are skipped.
  --printer-dir DIR     where the fake ESC/POS printers save each received job (`<port>-<n>.bin`); ticket counts.
  --kitchen-down/up CMD shell commands that stop / start the kitchen printer (§2.4).
  --api-restart CMD     shell command that kills the API hard and starts it again (§2.5). The command must return
                        once the process was killed; the drill waits for /health itself.
  --slow-printer H:P    an address that accepts no connection (a stuck printer, see `serve-printer --stuck`) for §2.5.
  --replica2 URL and --replica2-start/stop CMD   the two-replica drill (§5).

The fake printers used on a drill stack can be served by this script too:
  python3 drill.py serve-printer PORT DIR           save every job to DIR/PORT-<n>.bin (numbering continues)
  python3 drill.py serve-printer PORT --stuck       listen but never accept: a connect hangs (printer stuck)

Every created record is named DRILL-*; nothing is deleted. Login is rate limited (10 per 5 minutes per address), so
access tokens are cached (0600) next to the seed state in .drill-tokens.<ORG>.json and reused while valid.
"""
import argparse
import base64
import json
import os
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
from urllib.parse import urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
ORG = os.environ.get("DRILL_ORG", "DEMO")
STATE_FILE = os.path.join(HERE, f"state.{ORG}.json")
DRILL_STATE_FILE = None  # drill-state.<ORG>.json next to the seed state (set in main)
TOKEN_FILE = None  # .drill-tokens.<ORG>.json next to the seed state, mode 0600
USERS = {"admin": "admin@demo.test", "manager": "manager@demo.test", "waiter1": "john@demo.test",
         "waiter2": "peter.okello@demo.test", "cashier": "sarah@demo.test", "kds": "chef@demo.test"}
D = Decimal


def log(*a):
    print(*a, flush=True)


# ─────────────────────────────────────────── fake printers ───────────────────────────────────────────

def serve_printer(argv):
    port = int(argv[0])
    if "--stuck" in argv:
        # Listen with a full accept queue and never accept: a client's connect() hangs until its own timeout, like a
        # printer that took the job and never answered. Two local connections fill the backlog of 0 (queue len 1).
        s = socket.socket()
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("127.0.0.1", port))
        s.listen(0)
        fillers = []
        for _ in range(3):
            c = socket.socket()
            c.setblocking(False)
            try:
                c.connect(("127.0.0.1", port))
            except (BlockingIOError, OSError):
                pass
            fillers.append(c)
        while True:
            time.sleep(3600)
    out = argv[1]
    os.makedirs(out, exist_ok=True)
    n = len([f for f in os.listdir(out) if f.startswith(f"{port}-")])
    s = socket.socket()
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("127.0.0.1", port))
    s.listen(8)
    while True:
        c, _ = s.accept()
        c.settimeout(5)
        buf = b""
        try:
            while True:
                d = c.recv(65536)
                if not d:
                    break
                buf += d
        except socket.timeout:
            pass
        finally:
            c.close()
        n += 1
        with open(os.path.join(out, "%d-%04d.bin" % (port, n)), "wb") as f:
            f.write(buf)


# ─────────────────────────────────────────── HTTP ───────────────────────────────────────────

class Res:
    def __init__(self, status, body, headers=None):
        self.status, self.body, self.headers = status, body, headers or {}

    def __repr__(self):
        return f"{self.status} {json.dumps(self.body)[:400] if not isinstance(self.body, str) else self.body[:400]}"


class Api:
    def __init__(self, base, token=None, device_token=None):
        self.base, self.token, self.device_token = base, token, device_token

    def call(self, method, path, body=None, key=None, headers=None, timeout=60):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method)
        req.add_header("Content-Type", "application/json")
        if self.token:
            req.add_header("Authorization", "Bearer " + self.token)
        if self.device_token:
            req.add_header("X-Device-Token", self.device_token)
        if key:
            req.add_header("Idempotency-Key", key)
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                text = r.read().decode()
                return Res(r.status, _json(text), dict(r.headers))
        except urllib.error.HTTPError as e:
            return Res(e.code, _json(e.read().decode()), dict(e.headers))
        except (urllib.error.URLError, ConnectionError, socket.timeout, TimeoutError) as e:
            return Res(0, str(e))

    def ok(self, method, path, body=None, key=None, expect=(200, 201)):
        r = self.call(method, path, body, key)
        if r.status not in expect:
            raise Fail(f"{method} {path} -> {r}")
        return r.body

    def keyed(self, method, path, body=None, key=None):
        return self.call(method, path, body, key or str(uuid.uuid4()))


def _json(text):
    if not text:
        return None
    try:
        return json.loads(text)
    except ValueError:
        return text


class Fail(Exception):
    pass


class Skip(Exception):
    pass


def jwt_exp(token):
    try:
        part = token.split(".")[1]
        return json.loads(base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)))["exp"]
    except Exception:
        return 0


def _save_tokens(cache):
    fd = os.open(TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(cache, f)


class Tokens:
    """Access tokens per drill user. Login is limited to 10 per 5 minutes per address and access tokens live 15 min,
    so tokens are cached (0600) and refreshed with the refresh token; a password login happens only when needed."""

    def __init__(self, base, password):
        self.base, self.password, self.lock = base, password, threading.Lock()
        self.cache = {}
        if os.path.exists(TOKEN_FILE):
            try:
                self.cache = json.load(open(TOKEN_FILE))
            except ValueError:
                self.cache = {}

    def get(self, role):
        email = USERS[role]
        with self.lock:
            c = self.cache.get(email)
            if c and jwt_exp(c["token"]) > time.time() + 120:
                return c
            if c and c.get("refresh"):
                r = Api(self.base).call("POST", "/auth/refresh", {"refreshToken": c["refresh"]})
                if r.status in (200, 201) and isinstance(r.body, dict) and r.body.get("accessToken"):
                    c = {"token": r.body["accessToken"], "refresh": r.body.get("refreshToken", c["refresh"]),
                         "id": c["id"]}
                    self.cache[email] = c
                    _save_tokens(self.cache)
                    return c
            for _ in range(3):
                r = Api(self.base).call("POST", "/auth/login", {"organizationCode": ORG, "email": email,
                                                                "password": self.password})
                if r.status == 429:
                    wait = min(int(r.headers.get("Retry-After", "60") or 60), 310)
                    log(f"  login of {email} rate limited; waiting {wait}s")
                    time.sleep(wait + 1)
                    continue
                if r.status not in (200, 201):
                    raise SystemExit(f"Login of {email} failed: {r.status}")
                break
            else:
                raise SystemExit(f"Login of {email} stayed rate limited")
            c = {"token": r.body["accessToken"], "refresh": r.body.get("refreshToken"), "id": r.body["user"]["id"]}
            self.cache[email] = c
            _save_tokens(self.cache)
            return c

    def __getitem__(self, role):
        return self.get(role)


# ─────────────────────────────────────────── SSE ───────────────────────────────────────────

class Sse:
    """One /pos/events/stream connection opened with a one-time stream ticket; events land in self.events."""

    def __init__(self, api, label, query=""):
        self.label, self.events, self.status, self.cond = label, [], None, threading.Condition()
        t = api.ok("POST", "/pos/stream-ticket")
        self.ticket = t["ticket"]
        self.url = api.base + "/pos/events/stream?ticket=" + self.ticket + (("&" + query) if query else "")
        self.closed = False
        self.resp = None
        threading.Thread(target=self._run, daemon=True).start()
        deadline = time.time() + 10
        while self.status is None and time.time() < deadline:
            time.sleep(0.05)

    def _run(self):
        req = urllib.request.Request(self.url, headers={"Accept": "text/event-stream"})
        try:
            self.resp = urllib.request.urlopen(req, timeout=600)
            self.status = self.resp.status
            while not self.closed:
                line = self.resp.readline()
                if not line:
                    break
                line = line.decode().rstrip("\r\n")
                if line.startswith("data:"):
                    ev = _json(line[5:].strip())
                    if isinstance(ev, dict):
                        ev["_at"] = time.time()
                        with self.cond:
                            self.events.append(ev)
                            self.cond.notify_all()
        except urllib.error.HTTPError as e:
            self.status = e.code
        except Exception:
            if self.status is None:
                self.status = 0
        finally:
            self.closed = True
            with self.cond:
                self.cond.notify_all()

    def wait(self, pred, seconds, since=0.0):
        """The first event after `since` matching pred, waiting up to `seconds`; None otherwise."""
        deadline = time.time() + seconds
        with self.cond:
            while True:
                for e in self.events:
                    if e["_at"] >= since and pred(e):
                        return e
                left = deadline - time.time()
                if left <= 0 or (self.closed and not any(e["_at"] >= since and pred(e) for e in self.events)):
                    if left <= 0 or self.closed:
                        return None
                self.cond.wait(min(left, 0.5))

    def close(self):
        self.closed = True
        try:
            sock = self.resp.fp.raw._sock if self.resp else None
            if sock:
                sock.shutdown(socket.SHUT_RDWR)
        except Exception:
            pass


# ─────────────────────────────────────────── drill ───────────────────────────────────────────

STEPS = []


def step(num, title):
    def deco(fn):
        STEPS.append((num, title, fn))
        return fn
    return deco


def expected_cash(d, sid):
    """The cash the drawer should hold now. Where the tills close blind the cashier is not told (the server answers
    null to a caller who cannot approve a variance); the drill then takes the manager's figure and notes it."""
    body = d.as_("cashier").ok("GET", f"/cash-sessions/{sid}/expected")
    if body.get("expectedCash") is None:
        d.ctx["blind"] = True
        body = d.as_("manager").ok("GET", f"/cash-sessions/{sid}/expected")
        if body.get("expectedCash") is None:
            raise Fail("blind close: neither the cashier nor the manager is told the expected cash")
    return D(str(body["expectedCash"]))


class Drill:
    def __init__(self, args):
        self.args = args
        self.base = args.base
        self.seed = json.load(open(args.seed_state))
        self.state = json.load(open(DRILL_STATE_FILE)) if os.path.exists(DRILL_STATE_FILE) else {}
        self.results = []
        self.ctx = {}
        self.run_started = None

    # ── helpers ──
    def save(self):
        with open(DRILL_STATE_FILE, "w") as f:
            json.dump(self.state, f, indent=1, sort_keys=True)

    def as_(self, role):
        return Api(self.base, self.tokens[role]["token"])

    def uid(self, role):
        return self.tokens[role]["id"]

    def sql(self, query, *params):
        """Read-only verification query through --psql; returns rows as lists of strings."""
        if not self.args.psql:
            raise Skip("needs --psql for the SQL check")
        q = query
        for p in params:
            q = q.replace("%s", "'" + str(p).replace("'", "''") + "'", 1)
        cmd = self.args.psql.split() + ["-At", "-F", "\t", "-v", "ON_ERROR_STOP=1", "-c",
                                       "BEGIN READ ONLY; " + q + "; COMMIT;"]
        out = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        if out.returncode != 0:
            raise Fail("SQL failed: " + out.stderr.strip()[:300])
        rows = [ln.split("\t") for ln in out.stdout.splitlines() if ln and ln not in ("BEGIN", "COMMIT")]
        return rows

    def sql1(self, query, *params):
        rows = self.sql(query, *params)
        return rows[0][0] if rows and rows[0] else None

    def sh(self, cmd, timeout=300):
        out = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout)
        if out.returncode != 0:
            raise Fail(f"command failed ({out.returncode}): {cmd}: {out.stderr.strip()[:300]}")
        return out.stdout

    def printer_files(self, port):
        d = self.args.printer_dir
        if not d:
            return None
        res = {}
        for f in os.listdir(d):
            if f.startswith(f"{port}-") and f.endswith(".bin"):
                p = os.path.join(d, f)
                st = os.stat(p)
                res[f] = (st.st_mtime_ns, st.st_size)
        return res

    def new_tickets(self, port, before, wait=3.0):
        """Contents of the jobs a fake printer received since the `before` snapshot (waits up to `wait` s)."""
        deadline = time.time() + wait
        while True:
            now = self.printer_files(port)
            new = sorted(f for f in now if before.get(f) != now[f])
            if new or time.time() > deadline:
                return [open(os.path.join(self.args.printer_dir, f), "rb").read().decode("latin-1") for f in new]
            time.sleep(0.2)

    def wait_health(self, base, seconds=300):
        deadline = time.time() + seconds
        while time.time() < deadline:
            if Api(base).call("GET", "/health", timeout=5).status == 200:
                return True
            time.sleep(2)
        return False

    def need(self, key, why):
        """A value an earlier step put in the run context, or SKIP this step."""
        if not self.ctx.get(key):
            raise Skip(why)
        return self.ctx[key]

    def session_id(self):
        s = self.ctx.get("session")
        if not s:
            raise Skip("no open drill shift (run §2.1)")
        return s

    def tab(self, table_id, role="waiter1"):
        return self.as_(role).ok("GET", f"/pos/tabs/{table_id}")

    def order_of(self, table_id):
        t = self.tab(table_id)
        o = t.get("order") if isinstance(t, dict) else None
        return o or t

    def free_table(self, preferred):
        """The preferred table if it has no open order, else the next free one of the seeded floor."""
        numbers = [preferred] + [int(k.split(".")[1]) for k in sorted(self.seed) if k.startswith("table.")]
        api = self.as_("waiter1")
        for n in numbers:
            tid = self.seed.get(f"table.{n}")
            if tid and tid not in self.ctx.get("used_tables", []):
                r = api.call("GET", f"/pos/orders/by-table/{tid}")
                if r.status == 200 and not _open_order(r.body):
                    self.ctx.setdefault("used_tables", []).append(tid)
                    return n, tid
                if r.status == 404:
                    self.ctx.setdefault("used_tables", []).append(tid)
                    return n, tid
        raise Fail("no free table on the seeded floor")

    def line(self, code, qty=1, course=None, modifiers=None, price=None, item_id=None):
        prices = {"RS-SOUP": 12000, "RS-STEAK": 45000, "RS-JUICE": 7000, "RS-SODA": 3000, "RS-BEER": 6000,
                  "RS-SAMOSA": 9000, "RS-SALAD": 14000, "RS-CAKE": 11000, "RS-COFFEE": 8000}
        names = {"RS-SOUP": "Pumpkin soup", "RS-STEAK": "Grilled sirloin steak", "RS-JUICE": "Fresh passion juice",
                 "RS-SODA": "Soda 500 ml", "RS-BEER": "Local lager 500 ml", "RS-SAMOSA": "Beef samosas (3)",
                 "RS-SALAD": "Garden salad", "RS-CAKE": "Chocolate cake", "RS-COFFEE": "Cafe latte"}
        ln = {"menuItemId": item_id or self.seed[f"item.{code}"], "description": names.get(code, code),
              "quantity": qty, "unitPrice": price if price is not None else prices[code]}
        if course is not None:
            ln["course"] = course
        if modifiers:
            ln["modifiers"] = modifiers
        return ln

    def kitchen_tickets(self, order_id):
        """KDS tickets of an order (a ticket names its order lines, not the order)."""
        o = self.as_("admin").ok("GET", f"/pos/orders/{order_id}")
        ids = {i["id"] for i in (o.get("items") or o.get("lines") or [])}
        tickets = self.as_("kds").ok("GET", "/pos/kds/tickets")
        return [t for t in tickets if any(x.get("orderItemId") in ids for x in (t.get("items") or []))]

    def jobs(self, order_id):
        return self.as_("admin").ok("GET", f"/pos/print-jobs?orderId={order_id}")

    def payments_by_tender(self, session):
        # Net of refunds paid out of the shift (the Z-report's tender figures are net).
        rows = self.sql('SELECT p."paymentMethod"::text, sum(CASE WHEN p.direction::text = \'inbound\' THEN p.amount'
                        ' ELSE -p.amount END) FROM "Payment" p WHERE p."cashSessionId" = %s AND p.direction::text IN'
                        ' (\'inbound\', \'outbound\') AND p.status::text <> \'voided\' AND p."voidedAt" IS NULL'
                        ' GROUP BY 1 ORDER BY 1', session)
        return {r[0]: D(r[1]) for r in rows}


def _open_order(body):
    if not body:
        return None
    if isinstance(body, list):
        return next((o for o in body if o.get("status") not in ("closed", "cancelled")), None)
    if isinstance(body, dict) and body.get("id") and body.get("status") not in ("closed", "cancelled", None):
        return body
    return None


def _resend(ln):
    """A saved tab line as the terminal sends it back on the next save (numbers as numbers)."""
    out = {k: v for k, v in ln.items() if k in ("productId", "menuItemId", "description", "modifiers", "note",
                                               "variantId", "taxId") and v is not None}
    for k in ("quantity", "unitPrice", "course"):
        if ln.get(k) is not None:
            out[k] = float(ln[k])
    if out.get("modifiers"):
        out["modifiers"] = [{"modifierId": m.get("modifierId"), "name": m.get("name"),
                             "priceDelta": float(m.get("priceDelta") or 0)} for m in out["modifiers"]]
    return out


def money(x):
    return D(str(x)).quantize(D("0.01"))


# ═════════════════════════════════════ setup ═════════════════════════════════════

@step("0", "setup: logins, settings, drill register, manager PIN, drill fixtures")
def s_setup(d):
    adm = d.as_("admin")
    if "service_charge_restore" in d.state:  # an interrupted §2.12 left the charge on
        _restore_service_charge(d)
    settings = adm.ok("GET", "/pos/settings")
    parked = _park_service_charge(d, settings)
    caps = settings.get("capabilities") or {}
    d.ctx["caps"] = caps
    methods = d.as_("cashier").ok("GET", "/pos/payment-methods")
    card = next((m for m in methods if m.get("kind") == "card" and m.get("accountId") and m.get("isActive")), None)
    d.ctx["card_account"] = card and card["accountId"]
    if settings.get("posMode") != "restaurant" or not caps.get("courses"):
        raise Fail(f"POS mode is {settings.get('posMode')} (courses={caps.get('courses')}); run run.py --restaurant-mode")
    # A register of our own, so the drill shift never collides with a real till.
    if "register" not in d.state:
        sfx = uuid.uuid4().hex[:4].upper()
        d.state["register"] = adm.ok("POST", "/cash-registers", {"code": "DRILL-" + sfx,
                                                                   "name": "DRILL till " + sfx})["id"]
        d.save()
    # Manager PIN for overrides (set through the API on the manager's own account).
    if "pin" not in d.state:
        d.state["pin"] = str(10_000_000 + int.from_bytes(os.urandom(4), "big") % 89_999_999)
        d.save()
    d.as_("manager").ok("POST", "/pos/override/pin", {"pin": d.state["pin"]})
    # When the manager works the till, the shift close's "not counted" approval comes from the admin.
    d.ctx["approver"] = "admin" if USERS["cashier"] == USERS["manager"] else "manager"
    if d.ctx["approver"] == "admin":
        adm.ok("POST", "/pos/override/pin", {"pin": d.state["pin"][::-1]})
    # §2.11 needs a fired dish whose waste moves stock: a tracked "DRILL steak" with a one-ingredient recipe.
    if "item.steak" not in d.state:
        ing = d.args.ingredient
        if not ing:
            raise Fail("pass --ingredient <productId> (a tracked product with stock in the POS warehouse)")
        d.state["item.steak"] = adm.ok("POST", "/pos/menu/items", {
            "code": "DRILL-STEAK-" + uuid.uuid4().hex[:4].upper(), "name": "DRILL sirloin steak (tracked)",
            "categoryId": d.seed.get("category.Mains"), "basePrice": 45000, "isInventoryTracked": True,
            "stationCode": "resto-kitchen", "preparationTime": 20,
            "ingredients": [{"productId": ing, "quantity": 1}]})["id"]
        adm.ok("POST", f"/pos/modifiers/menu-items/{d.state['item.steak']}/groups",
               {"modifierGroupId": d.seed["modgroup.Steak doneness"]})
        d.save()
    if "product.takeaway" not in d.state:
        d.state["product.takeaway"] = d.as_("admin").ok("POST", "/products", {
            "code": "DRILL-TA-" + uuid.uuid4().hex[:4].upper(), "name": "DRILL takeaway juice",
            "productType": "service", "salesPrice": 7000})["id"]
        d.save()
    return (f"mode=restaurant caps={sorted(k for k, v in caps.items() if v)} register={d.state['register'][:8]}"
            + (f"; the organisation's own service charge ({parked.get('percent')} %) is switched off for the run and"
               " put back at the end (§2.12 tests the charge)" if parked else ""))


# ═════════════════════════════════════ §2 service drill ═════════════════════════════════════

@step("2.1", "open shift as the cashier; KDS and waiter open realtime streams with stream tickets")
def s_open_shift(d):
    cash = d.as_("cashier")
    reg = d.state["register"]
    cur = cash.call("GET", f"/cash-sessions/open?registerId={reg}")
    if cur.status == 200 and isinstance(cur.body, dict) and cur.body.get("id") and cur.body.get("status") == "open":
        d.ctx["session"] = cur.body["id"]  # an earlier interrupted run: continue its shift
        d.ctx["session_note"] = "reused open shift"
    else:
        # The drawer keeps what the last shift counted (minus banking); the new count must match that ledger.
        hist = cash.ok("GET", f"/cash-sessions/history?registerId={reg}&perPage=1")
        rows = hist.get("data") or hist.get("rows") or hist.get("items") or [] if isinstance(hist, dict) else hist
        last = rows[0] if rows else {}
        carried = max(D(0), D(str(last.get("closingCounted") or 0)) - D(str(last.get("bankedAmount") or 0)))
        if d.args.psql:  # exact: what the drawer's ledger account holds (cash banked during a shift is already out)
            carried = D(d.sql1('SELECT coalesce(sum(l."baseDebit" - l."baseCredit"), 0) FROM "JournalLine" l JOIN'
                               ' "JournalEntry" e ON e.id = l."journalEntryId" WHERE e.status::text = \'posted\' AND'
                               ' l."accountId" = (SELECT "defaultAccountId" FROM "CashRegister" WHERE id = %s)', reg))
        d.ctx["session_note"] = f"opened, float={carried} (carried over)"
        r = cash.keyed("POST", "/cash-sessions/open", {"cashRegisterId": reg, "openingFloat": float(carried)})
        if r.status not in (200, 201):
            raise Fail(f"open shift: {r}")
        d.ctx["session"] = r.body["id"]
    d.run_started = time.time()
    d.ctx["since_sql"] = d.sql1("SELECT now()") if d.args.psql else None
    kds = Sse(d.as_("kds"), "kds")
    waiter = Sse(d.as_("waiter1"), "waiter")
    d.ctx["sse_kds"], d.ctx["sse_waiter"] = kds, waiter
    hello = kds.wait(lambda e: e.get("type") == "hello", 5)
    if kds.status != 200 or not hello:
        raise Fail(f"KDS stream status {kds.status}, hello={hello}")
    if not hello.get("listening"):
        raise Fail(f"KDS stream hello says listening=false (no LISTEN connection): {hello}")
    reused = Api(d.base).call("GET", "/pos/events/stream?ticket=" + kds.ticket, timeout=5)
    if reused.status != 401:
        raise Fail(f"a used stream ticket was accepted again: {reused.status}")
    return (f"session={d.ctx['session']} {d.ctx.get('session_note')}; KDS+waiter SSE 200, hello listening=true; "
            f"reused ticket -> 401")


@step("2.2", "open T101 with 4 guests: soup (c1), steak medium rare (c2), two juices (c1); nothing sent on save")
def s_open_table(d):
    n, tid = d.free_table(101)
    d.ctx["table"], d.ctx["table_no"] = tid, n
    mr = {"modifierId": d.seed["modifier.Steak doneness.Medium rare"], "name": "Medium rare", "priceDelta": 0}
    lines = [d.line("RS-SOUP", 1, 1), d.line("RS-STEAK", 1, 2, [mr], item_id=d.state["item.steak"]),
             d.line("RS-JUICE", 2, 1)]
    lines[1]["description"] = "DRILL sirloin steak (tracked)"
    tab = d.as_("waiter1").ok("POST", f"/pos/tabs/{tid}/save", {"cashSessionId": d.session_id(), "lines": lines,
                                                              "guestCount": 4, "newRound": True})
    oid = tab["id"]
    d.ctx["order"] = oid
    time.sleep(1.0)
    kt = d.kitchen_tickets(oid)
    if kt:
        raise Fail(f"restaurant mode sent {len(kt)} ticket(s) on save")
    o = d.as_("waiter1").ok("GET", f"/pos/orders/{oid}")
    items = o.get("items") or o.get("lines") or []
    steak = next((i for i in items if i.get("menuItemId") == d.state["item.steak"]), None)
    if not steak:
        raise Fail(f"steak line missing: {[i.get('description') for i in items]}")
    mods = json.dumps(steak.get("modifiers"))
    if "Medium rare" not in mods:
        raise Fail(f"doneness modifier not saved on the steak: {mods}")
    d.ctx["steak_item"] = steak["id"]
    d.ctx["soup_item"] = next(i["id"] for i in items if i.get("menuItemId") == d.seed["item.RS-SOUP"])
    return (f"table T{n} ({tid[:8]}) order={oid} total={o.get('totalAmount', o.get('total'))} guests="
            f"{o.get('guestCount')} lines={len(items)}; 0 kitchen tickets after save")


@step("2.3", "send course 1: kitchen KOT on the kitchen printer, bar KOT on the bar printer, KDS tickets, SSE < 2 s")
def s_course1(d):
    oid = d.need("order", "needs §2.2")
    kb, bb = d.printer_files(9101), d.printer_files(9102)
    kds = d.ctx["sse_kds"]
    t0 = time.time()
    r = d.as_("waiter1").ok("POST", f"/pos/orders/{oid}/fire-kitchen", {"course": 1})
    sig = kds.wait(lambda e: e.get("kind") == "kitchen", 2.0, since=t0 - 0.5)
    lat = (sig["_at"] - t0) if sig else None
    tickets = d.kitchen_tickets(oid)
    stations = sorted({t.get("station") for t in tickets})
    items = json.dumps([t.get("items") for t in tickets])
    errs = []
    if not sig:
        errs.append("no kitchen SSE signal within 2 s")
    if "Pumpkin soup" not in items or "passion juice" not in items:
        errs.append(f"KDS tickets miss soup/juice: {items[:300]}")
    if "steak" in items.lower():
        errs.append("course 2 (steak) reached the KDS with course 1")
    ev = f"fire={json.dumps({k: r.get(k) for k in ('printStatus', 'printJobIds', 'ok')})}"
    if kb is not None:
        kt, bt = d.new_tickets(9101, kb), d.new_tickets(9102, bb)
        if len(kt) != 1 or "soup" not in kt[0].lower() or "steak" in kt[0].lower() or "juice" in kt[0].lower():
            errs.append(f"kitchen printer got {len(kt)} ticket(s): {[t[:200] for t in kt]}")
        if len(bt) != 1 or "juice" not in bt[0].lower():
            errs.append(f"bar printer got {len(bt)} ticket(s)")
        ev += f"; kitchen paper={len(kt)} (soup only), bar paper={len(bt)} (juices)"
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return f"KDS tickets={len(tickets)} stations={stations}; SSE kitchen signal in {lat:.2f}s; " + ev


@step("2.4", "kitchen printer down: course 2 is queued + visible in print health; retry prints exactly once")
def s_printer_down(d):
    oid = d.need("order", "needs §2.2")
    if not (d.args.kitchen_down and d.args.kitchen_up and d.args.printer_dir):
        raise Skip("manual: needs --kitchen-down/--kitchen-up/--printer-dir to unplug the kitchen printer")
    d.sh(d.args.kitchen_down)
    time.sleep(0.5)
    try:
        r = d.as_("waiter1").ok("POST", f"/pos/orders/{oid}/fire-kitchen", {"course": 2})
        ids = r.get("printJobIds") or []
        status = r.get("printStatus")
        if status == "printed" or not ids:
            raise Fail(f"printer down but fire answered printStatus={status} ids={ids}: {json.dumps(r)[:300]}")
        jobs = {j["id"]: j for j in d.jobs(oid)}
        job = jobs.get(ids[0])
        health = d.as_("admin").ok("GET", "/pos/print-jobs/health")
        flagged = [a for a in health.get("attention", []) if a.get("id") in ids]
        if not flagged or health.get("status") != "attention":
            raise Fail(f"down-printer job not flagged in print health: status={health.get('status')} "
                       f"counts={health.get('counts')}")
        msg = f"printStatus={status} ok={r.get('ok')} message={r.get('message') or r.get('error') or ''}"
    finally:
        before = d.printer_files(9101)
        d.sh(d.args.kitchen_up)
        time.sleep(1.0)
    jid = ids[0]
    rr = d.as_("waiter1").call("POST", f"/pos/print-jobs/{jid}/retry")
    if rr.status != 201:
        # The worker may have re-sent it in the same second; accept only if it is printed now.
        time.sleep(2)
    final = {j["id"]: j for j in d.jobs(oid)}[jid]
    tk = d.new_tickets(9101, before, wait=4)
    time.sleep(6)  # a duplicate from the worker would land within one worker pass
    tk_all = d.new_tickets(9101, before, wait=0)
    errs = []
    if final.get("status") != "printed":
        errs.append(f"job {jid} is {final.get('status')} after retry ({rr})")
    if len(tk_all) != 1:
        errs.append(f"kitchen printer received {len(tk_all)} tickets after retry (want 1)")
    elif "steak" not in tk_all[0].lower() or "soup" in tk_all[0].lower():
        errs.append("the retried ticket is not the course-2 steak KOT")
    kitchen_steak = [t for t in d.kitchen_tickets(oid) if "steak" in json.dumps(t.get("items")).lower()]
    if len(kitchen_steak) != 1:
        errs.append(f"{len(kitchen_steak)} KDS tickets carry the steak (want 1)")
    ev = (f"job={jid[:8]} first status={job.get('status') if job else '?'} attempts={job.get('attempts') if job else '?'}"
          f" lastError={str(job.get('lastError'))[:60] if job else ''!r}; fire -> {msg[:110]}; health flagged; "
          f"retry -> {rr.status}, final={final.get('status')}, paper after retry={len(tk_all)}, "
          f"copy-marked={'COPY' in (tk_all[0] if tk_all else '')}")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("2.6", "KDS bumps the soup to ready; the waiter's stream gets the ready signal")
def s_ready(d):
    oid = d.need("order", "needs §2.3")
    kds = d.as_("kds")
    soup = next((t for t in d.kitchen_tickets(oid) if "soup" in json.dumps(t.get("items")).lower()), None)
    if not soup:
        raise Fail("no soup KDS ticket")
    kds.ok("POST", f"/pos/kds/tickets/{soup['id']}/transition", {"action": "start"})
    t0 = time.time()
    kds.ok("POST", f"/pos/kds/tickets/{soup['id']}/transition", {"action": "ready"})
    w = d.ctx["sse_waiter"].wait(lambda e: e.get("kind") == "kitchen" and e.get("id") == soup["id"]
                                 and e.get("status") == "ready", 3, since=t0 - 0.2)
    if not w:
        raise Fail(f"waiter stream got no ready signal for ticket {soup['id']} within 3 s")
    ev = f"ticket={soup['id'][:8]} ready signal after {w['_at'] - t0:.2f}s label={w.get('label')!r}"
    # PR #120: a table order's ticket is labelled "<table name> · <order number>", so the badge names the table.
    table = f"T{d.ctx.get('table_no')}"
    if not str(w.get("label") or "").startswith(table + " · "):
        raise Fail(f"the ready signal does not name the table {table} | " + ev)
    if not str(soup.get("label") or "").startswith(table + " · "):
        raise Fail(f"the KDS ticket label {soup.get('label')!r} does not name the table | " + ev)
    return ev


@step("2.11", "void the fired steak with manager PIN, reason 'Dropped': kitchen waste once, stock consumed once")
def s_void(d):
    oid, item = d.ctx.get("order"), d.ctx.get("steak_item")
    if not item:
        raise Skip("needs §2.2-§2.4")
    ing = d.args.ingredient
    before = D(d.sql1('SELECT coalesce(sum(quantity),0) FROM "StockItem" WHERE "productId" = %s', ing)) \
        if d.args.psql else None
    key = str(uuid.uuid4())
    body = {"reason": "Dropped", "quantity": 1, "overrideById": d.uid("manager"), "overridePin": d.state["pin"]}
    # The same supervisor without a manager PIN: a fired line needs the override.
    nopin = d.as_("waiter2").keyed("DELETE", f"/pos/orders/{oid}/items/{item}", {"reason": "Dropped", "quantity": 1})
    r1 = d.as_("waiter2").call("DELETE", f"/pos/orders/{oid}/items/{item}", body, key)
    r2 = d.as_("waiter2").call("DELETE", f"/pos/orders/{oid}/items/{item}", body, key)
    if r1.status not in (200, 201):
        raise Fail(f"void with manager PIN: {r1} (without PIN: {nopin.status})")
    ev = f"void without PIN -> {nopin.status} {(nopin.body or {}).get('message') if isinstance(nopin.body, dict) else ''!r}; void -> {r1.status}, replay same key -> {r2.status}"
    if not d.args.psql:
        return ev + " (stock not checked: no --psql)"
    time.sleep(2)
    after = D(d.sql1('SELECT coalesce(sum(quantity),0) FROM "StockItem" WHERE "productId" = %s', ing))
    waste = d.sql('SELECT "referenceId", "quantityChange" FROM "InventoryLedger" WHERE "referenceType" ='
                  ' \'pos_kitchen_waste\' AND "referenceId" LIKE %s', item + ":%")
    wasted = sum((-D(w[1]) for w in waste), D(0))
    errs = []
    if len(waste) != 1 or wasted != 1:
        errs.append(f"kitchen-waste ledger rows={len(waste)} qty={wasted} (want 1 row, 1 unit)")
    if before - after != 1:
        errs.append(f"stock consumed {before - after} (want 1)")
    if nopin.status in (200, 201):
        errs.append("a fired line was voided without a manager PIN")
    ev += f"; waste rows={len(waste)} qty={wasted}; on hand {before} -> {after}"
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    d.ctx["ingredient_after_void"] = after
    return ev


@step("2.7", "two waiters add an item to T101 at once: one saves, the other gets 409; nothing lost after reload")
def s_two_waiters(d):
    tid = d.need("table", "needs §2.2")
    oid = d.need("order", "needs §2.2")
    tab = d.tab(tid)
    version = tab.get("version") if "version" in tab else (tab.get("order") or {}).get("version")
    lines = tab.get("lines") or []
    base = [_resend(ln) for ln in lines]
    before_n = len(base)
    new = {0: d.line("RS-SODA", 1, 1), 1: d.line("RS-BEER", 1, 1)}
    go = threading.Event()

    def save(i):
        go.wait()
        return d.as_("waiter1" if i == 0 else "waiter2").call("POST", f"/pos/tabs/{tid}/save", {
            "cashSessionId": d.session_id(), "expectedVersion": version, "lines": base + [new[i]]})
    with ThreadPoolExecutor(2) as ex:
        fs = [ex.submit(save, i) for i in (0, 1)]
        go.set()
        res = [f.result() for f in fs]
    won = [i for i, r in enumerate(res) if r.status == 201]
    lost = [r for r in res if r.status != 201]
    after = d.tab(tid)
    descs = sorted(ln.get("description") for ln in (after.get("lines") or []))
    errs = []
    if len(won) != 1:
        errs.append(f"{len(won)} saves won: {res}")
    if lost and lost[0].status != 409:
        errs.append(f"the loser got {lost[0]} (documented: 409 'Order was modified by someone else')")
    has_soda, has_beer = "Soda 500 ml" in descs, "Local lager 500 ml" in descs
    if has_soda == has_beer:
        errs.append(f"expected exactly one waiter's line: {descs}")
    if len(descs) != before_n + 1:
        errs.append(f"lines before={before_n}, after={len(descs)} (want +1)")
    # The loser reloads and re-adds its item.
    if not errs:
        loser = 1 if won == [0] else 0
        fresh = d.tab(tid)
        v2 = fresh.get("version") if "version" in fresh else (fresh.get("order") or {}).get("version")
        base2 = [_resend(ln) for ln in fresh.get("lines") or []]
        rr = d.as_("waiter1" if loser == 0 else "waiter2").call("POST", f"/pos/tabs/{tid}/save", {
            "cashSessionId": d.session_id(), "expectedVersion": v2, "lines": base2 + [new[loser]]})
        final = sorted(ln.get("description") for ln in (d.tab(tid).get("lines") or []))
        if rr.status != 201 or "Soda 500 ml" not in final or "Local lager 500 ml" not in final:
            errs.append(f"re-add after reload: {rr.status}, lines={final}")
        descs = final
    ev = (f"v{version}: statuses={[r.status for r in res]} loser msg={(lost[0].body or {}).get('message') if lost and isinstance(lost[0].body, dict) else lost}; "
          f"lines after reload + re-add={len(descs)}")
    # Fired lines must not be re-sent by the waiter's save (no duplicate kitchen tickets).
    if d.args.psql:
        dup = d.sql1('SELECT count(*) FROM "OrderItem" WHERE "orderId" = %s AND NOT cancelled AND quantity > 0', oid)
        ev += f"; live order lines={dup}"
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("2.8", "split T101 equally 3 ways; 1/3 card, 2/3 cash with change; table closes; payments == bill")
def s_split(d):
    tid = d.need("table", "needs §2.2")
    oid = d.need("order", "needs §2.2")
    cash = d.as_("cashier")
    order = cash.ok("GET", f"/pos/orders/{oid}")
    total = money(order.get("totalAmount"))
    st = cash.ok("POST", f"/pos/tabs/{tid}/split/equal", {"count": 3})
    bills = st.get("bills") or []
    if len(bills) != 3:
        raise Fail(f"split equal 3 gave {len(bills)} bills: {json.dumps(st)[:300]}")
    shares = [D(str(b.get("total", b.get("totalAmount", 0)))) for b in bills]
    d.ctx["split_shares"] = shares
    decimals = int(d.sql1('SELECT c."decimalPlaces" FROM "Organization" o JOIN "Currency" c ON c.code ='
                          ' o."currencyCode" WHERE o.id = (SELECT "organizationId" FROM "CashSession" WHERE id = %s)'
                          ' LIMIT 1', d.session_id()) or 2) if d.args.psql else 2
    unit = D(1).scaleb(-decimals)
    fractional = [str(x) for x in shares if x % unit != 0]
    if sum(shares) != D(str(order.get("totalAmount"))):
        raise Fail(f"split shares {shares} sum {sum(shares)} != bill {total}")
    out = []
    for i, b in enumerate(bills):
        due = shares[i]
        if i == 0:
            body = {"cashSessionId": d.session_id(), "tenders": [{"method": "card", "amount": float(due),
                                                                  "reference": "DRILL-CARD",
                                                                  "accountId": d.ctx.get("card_account")}]}
            tendered = due
        else:
            tendered = (due / 1000).to_integral_value(rounding="ROUND_CEILING") * 1000 + 1000  # next 1000 + 1000
            body = {"cashSessionId": d.session_id(), "tenders": [{"method": "cash", "amount": float(due)}],
                    "amountTendered": float(tendered)}
        r = cash.keyed("POST", f"/pos/split-bills/{b['id']}/settle", body)
        if r.status not in (200, 201):
            raise Fail(f"settle bill {i + 1}: {r}")
        change = r.body.get("change", r.body.get("changeDue")) if isinstance(r.body, dict) else None
        out.append((b["id"], due, tendered, change, r.body.get("invoiceId") if isinstance(r.body, dict) else None))
    errs = []
    if fractional:
        errs.append(f"equal split shares {fractional} are not whole currency units ({decimals} decimals): the bills,"
                    " invoices, cash payments and change carry fractions no till can pay")
    for _, due, tendered, change, _ in out[1:]:
        if change is not None and D(str(change)) % unit != 0:
            errs.append(f"change {change} is not in whole currency units")
        if change is None or money(change) != money(tendered - due):
            errs.append(f"change {change} for due {due} tendered {tendered} (want {tendered - due})")
    fresh = cash.ok("GET", f"/pos/orders/{oid}")
    tables = {t["id"]: t for t in cash.ok("GET", "/pos/tables")}
    tstatus = tables.get(tid, {}).get("status")
    ev = (f"bill={total} shares={[str(s) for s in shares]}; change={[str(c[3]) for c in out[1:]]}; "
          f"order status={fresh.get('status')} table status={tstatus}")
    if fresh.get("status") not in ("closed", "paid", "completed"):
        errs.append(f"order still {fresh.get('status')} after all bills settled")
    if tstatus not in ("available", "cleaning", "dirty", "free"):
        errs.append(f"table still {tstatus}")
    if d.args.psql:
        inv = d.sql('SELECT id, "totalAmount", "amountPaid", status::text FROM "Invoice" WHERE "orderId" = %s'
                    ' OR id IN (SELECT "invoiceId" FROM "Order" WHERE id = %s) OR id IN (SELECT "invoiceId" FROM'
                    ' "SplitBill" WHERE "sourceOrderId" = %s)', oid, oid, oid)
        inv_total = sum((D(r[1]) for r in inv), D(0))
        ids = [r[0] for r in inv] or ["-"]
        paid = D(d.sql1('SELECT coalesce(sum(amount),0) FROM "PaymentAllocation" WHERE "invoiceId" IN (' +
                        ",".join(["%s"] * len(ids)) + ')', *ids))
        ev += f"; invoice totals={[r[1] for r in inv]}"
        ev += f"; invoices={len(inv)} sum={inv_total} allocated={paid}"
        if D(inv_total) != D(str(order.get("totalAmount"))) or D(paid) != D(str(order.get("totalAmount"))):
            errs.append(f"invoices {inv_total} / payments {paid} != bill {total}")
        d.ctx.setdefault("drill_invoices", []).extend(r[0] for r in inv)
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("2.9", "double settle: parallel settles with different keys -> one payment; same key -> one payment, replay")
def s_double_settle(d):
    d.session_id()
    cash = d.as_("cashier")
    results = []
    for mode in ("different", "same"):
        n, tid = d.free_table(102)
        tab = d.as_("waiter1").ok("POST", f"/pos/tabs/{tid}/save", {
            "cashSessionId": d.session_id(), "lines": [d.line("RS-SODA", 2, 1)], "guestCount": 2, "newRound": True})
        oid = tab["id"]
        total = money(cash.ok("GET", f"/pos/orders/{oid}")["totalAmount"])
        body = {"cashSessionId": d.session_id(), "tenders": [{"method": "cash", "amount": float(total)}]}
        same = str(uuid.uuid4())
        go = threading.Event()

        def settle(i):
            go.wait()
            api = cash  # the till and a second screen of the same cashier (shared drawer is off)
            return api.call("POST", f"/pos/tabs/{tid}/settle", body, same if mode == "same" else str(uuid.uuid4()))
        with ThreadPoolExecutor(2) as ex:
            fs = [ex.submit(settle, i) for i in (0, 1)]
            go.set()
            res = [f.result() for f in fs]
        replay = cash.call("POST", f"/pos/tabs/{tid}/settle", body, same) if mode == "same" else None
        ok = [r for r in res if r.status == 200]
        ev = f"{mode} keys on T{n}: {[r.status for r in res]}"
        pays = None
        if d.args.psql:
            pays = d.sql('SELECT p.id, p.amount FROM "Payment" p JOIN "PaymentAllocation" pa ON pa."paymentId" = p.id'
                         ' WHERE pa."invoiceId" IN (SELECT id FROM "Invoice" WHERE "orderId" = %s UNION SELECT'
                         ' "invoiceId" FROM "Order" WHERE id = %s)', oid, oid)
            invs = d.sql1('SELECT count(*) FROM "Invoice" WHERE "orderId" = %s', oid)
            ev += f", payments={len(pays)} invoices={invs}"
            d.ctx.setdefault("drill_invoices", []).extend(
                r[0] for r in d.sql('SELECT id FROM "Invoice" WHERE "orderId" = %s', oid))
        errs = []
        if mode == "different":
            if len(ok) != 1:
                errs.append(f"{len(ok)} settles succeeded with different keys: {res}")
            loser = [r for r in res if r.status != 200]
            if loser and not 400 <= loser[0].status < 500:
                errs.append(f"loser answered {loser[0]}")
            if loser:
                ev += f" loser={loser[0].status} {(loser[0].body or {}).get('message') if isinstance(loser[0].body, dict) else ''!r}"
        else:
            if len(ok) < 1 or any(r.status not in (200, 409) for r in res):
                errs.append(f"same key: {res}")
            if replay.status != 200:
                errs.append(f"replay after both returned {replay}")
            ids = {json.dumps(r.body.get("invoiceId")) for r in ok + [replay] if isinstance(r.body, dict)}
            if len(ids) != 1:
                errs.append(f"replay returned a different result: {ids}")
            ev += f", replay={replay.status} same invoice={len(ids) == 1}"
        if pays is not None and len(pays) != 1:
            errs.append(f"{len(pays)} payments recorded (want 1)")
        if errs:
            raise Fail("; ".join(errs) + " | " + ev)
        results.append(ev)
    return " ; ".join(results)


@step("2.10", "hold a walk-in takeaway order, serve another, recall and settle the held order")
def s_hold(d):
    d.session_id()
    cash = d.as_("cashier")
    hold = cash.ok("POST", "/pos/holds", {"name": "DRILL walk-in", "cashSessionId": d.session_id(), "lines": [
        {"productId": d.state["product.takeaway"], "description": "DRILL takeaway juice", "quantity": 2,
         "unitPrice": 7000}]})
    # Serve another customer meanwhile (a direct takeaway order settled at once).
    other = cash.ok("POST", "/pos/orders", {"orderType": "takeaway", "guestCount": 1, "cashSessionId": d.session_id(),
                                           "lines": [d.line("RS-SODA", 1)]})
    o_total = money(cash.ok("GET", f"/pos/orders/{other['id']}")["totalAmount"])
    r = cash.keyed("POST", f"/pos/orders/{other['id']}/settle", {"cashSessionId": d.session_id(), "tenders": [
        {"method": "cash", "amount": float(o_total)}]})
    if r.status != 200:
        raise Fail(f"settle the other customer: {r}")
    listed = [h for h in cash.ok("GET", f"/pos/holds?cashSessionId={d.session_id()}") if h.get("id") == hold["id"]]
    rec = cash.ok("POST", f"/pos/holds/{hold['id']}/recall")
    lines = rec.get("lines") or (rec.get("hold") or {}).get("lines") or []
    again = cash.call("POST", f"/pos/holds/{hold['id']}/recall")
    # The till rings the recalled cart up as a sale.
    sale = cash.keyed("POST", "/pos/checkout", {"cashSessionId": d.session_id(), "orderType": "takeaway", "lines": [
        {"description": ln.get("description"), "quantity": ln.get("quantity"), "unitPrice": ln.get("unitPrice"),
         **({"productId": ln["productId"]} if ln.get("productId") else {})} for ln in lines],
        "tenders": [{"method": "cash", "amount": 14000}], "amountTendered": 20000})
    if sale.status != 200:
        raise Fail(f"checkout of the recalled hold: {sale} (recall={json.dumps(rec)[:200]})")
    ev = (f"hold={hold['id'][:8]} listed={len(listed)}; other order settled {o_total}; recall lines={len(lines)}; "
          f"second recall -> {again.status}; sale invoice={sale.body.get('invoiceNumber') or sale.body.get('invoiceId')}"
          f" change={sale.body.get('change', sale.body.get('changeDue'))}")
    if not lines or again.status in (200, 201):
        raise Fail("recall returned no lines or a hold could be recalled twice | " + ev)
    if isinstance(sale.body, dict) and sale.body.get("invoiceId"):
        d.ctx.setdefault("drill_invoices", []).append(sale.body["invoiceId"])
    return ev


# ═════════════════════════════════════ §7 terminals readiness W3 ════════════════════════════════════════════════════

@step("7.1", "stock badge: the till's stock levels show the tracked steak's servings = ingredient left at the till")
def s_stock_badge(d):
    sid = d.session_id()
    levels = d.as_("cashier").ok("GET", f"/pos/stock-levels?cashSessionId={sid}")
    row = next((m for m in levels.get("menuItems", []) if m.get("menuItemId") == d.state["item.steak"]), None)
    untracked = [m for m in levels.get("menuItems", []) if m.get("menuItemId") == d.seed["item.RS-SOUP"]]
    ev = f"location={str(levels.get('locationId'))[:8]} steak servings={row and row.get('servings')}"
    if row is None:
        raise Fail("the tracked steak is not in the stock levels | " + ev)
    if untracked:
        raise Fail("a dish that is not stock-tracked got a stock figure | " + ev)
    if not (d.args.psql and d.args.ingredient):
        return ev + " (not compared with stock: needs --psql and --ingredient)"
    left = D(d.sql1('SELECT coalesce((SELECT sum(quantity) FROM "StockItem" WHERE "productId" = %s AND "locationId" ='
                    ' %s), 0) - coalesce((SELECT sum(quantity) FROM "StockReservation" WHERE "productId" = %s AND'
                    ' "locationId" = %s AND status::text = \'active\'), 0)', d.args.ingredient, levels["locationId"],
                    d.args.ingredient, levels["locationId"]))
    ev += f"; ingredient on hand less reserved={left} (1 per steak)"
    if D(str(row["servings"])) != left.to_integral_value(rounding="ROUND_FLOOR"):
        raise Fail("servings != whole steaks the ingredient still makes | " + ev)
    return ev


@step("7.2", "merge two tables, void a line of the merged order, settle: one invoice, payment = bill, both tables free")
def s_merge_void_settle(d):
    sid = d.session_id()
    w, cash = d.as_("waiter1"), d.as_("cashier")
    (na, ta), (nb, tb) = d.free_table(102), d.free_table(103)
    a = w.ok("POST", f"/pos/tabs/{ta}/save", {"cashSessionId": sid, "lines": [d.line("RS-SOUP", 1, 1)],
                                             "guestCount": 2, "newRound": True})
    b = w.ok("POST", f"/pos/tabs/{tb}/save", {"cashSessionId": sid, "lines": [d.line("RS-SODA", 2, 1),
                                                                             d.line("RS-CAKE", 1, 1)],
                                             "guestCount": 2, "newRound": True})
    m = None
    for role in ("waiter1", "manager", "admin"):
        m = d.as_(role).call("POST", f"/pos/orders/{a['id']}/merge", {"sourceOrderId": b["id"]})
        if m.status in (200, 201):
            break
    if m.status not in (200, 201):
        raise Fail(f"merge: {m}")
    merged = cash.ok("GET", f"/pos/orders/{a['id']}")
    items = merged.get("items") or merged.get("lines") or []
    cake = next((i for i in items if i.get("menuItemId") == d.seed["item.RS-CAKE"]), None)
    if len(items) != 3 or not cake:
        raise Fail(f"merged order has {len(items)} lines: {[i.get('description') for i in items]}")
    approver = d.ctx.get("approver", "manager")
    v = d.as_("waiter2").keyed("DELETE", f"/pos/orders/{a['id']}/items/{cake['id']}", {
        "reason": "Customer changed mind", "quantity": 1, "overrideById": d.uid(approver),
        "overridePin": d.state["pin"] if approver == "manager" else d.state["pin"][::-1]})
    if v.status not in (200, 201):
        raise Fail(f"void the cake on the merged order: {v}")
    total = money(cash.ok("GET", f"/pos/orders/{a['id']}")["totalAmount"])
    late = cash.keyed("POST", f"/pos/orders/{b['id']}/settle", {"cashSessionId": sid, "tenders": [
        {"method": "cash", "amount": 6000}]})
    r = cash.keyed("POST", f"/pos/orders/{a['id']}/settle", {"cashSessionId": sid, "tenders": [
        {"method": "cash", "amount": float(total)}]})
    if r.status != 200:
        raise Fail(f"settle the merged table: {r}")
    open_a = _open_order(w.call("GET", f"/pos/orders/by-table/{ta}").body)
    open_b = _open_order(w.call("GET", f"/pos/orders/by-table/{tb}").body)
    ev = (f"T{nb} merged into T{na} (by {role}); lines after merge=3; cake voided; total={total}; settling the "
          f"merged-away order -> {late.status}; settle -> 200; open order left on T{na}={bool(open_a)} T{nb}="
          f"{bool(open_b)}")
    errs = []
    if money(total) != money(12000 + 2 * 3000):
        errs.append("total is not soup + two sodas")
    if late.status in (200, 201):
        errs.append("the merged-away order could still be settled")
    if open_a or open_b:
        errs.append("a table still has an open order")
    if d.args.psql:
        n_inv = d.sql1('SELECT count(*) FROM "Invoice" WHERE "orderId" IN (%s, %s)', a["id"], b["id"])
        inv = r.body.get("invoiceId")
        paid = D(d.sql1('SELECT coalesce(sum(amount), 0) FROM "PaymentAllocation" WHERE "invoiceId" = %s', inv))
        lines = d.sql1('SELECT count(*) FROM "InvoiceItem" WHERE "invoiceId" = %s AND "lineKind" IS NULL', inv)
        ev += f"; invoices={n_inv} invoice lines={lines} paid={paid}"
        if n_inv != "1" or money(paid) != money(total) or lines != "2":
            errs.append("not exactly one invoice of two lines paid in full")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


@step("7.3", "safe drop (manager PIN) and bank deposit from the till: targets listed, expected cash falls by both")
def s_drop_and_bank(d):
    sid = d.session_id()
    cash, adm = d.as_("cashier"), d.as_("admin")
    for key, body in (("safe", {"code": "DRS" + uuid.uuid4().hex[:4].upper(), "name": "DRILL safe",
                                "accountType": "cash"}),
                      ("bank", {"code": "DRB" + uuid.uuid4().hex[:4].upper(), "name": "DRILL bank",
                                "accountType": "bank", "bankName": "Drill Bank"})):
        if key not in d.state:
            d.state[key] = adm.ok("POST", "/accounts/cash-flow", body)["id"]
            d.save()
    targets = cash.ok("GET", f"/cash-sessions/{sid}/drop-targets")
    safes, banks = [x["id"] for x in targets.get("safes", [])], [x["id"] for x in targets.get("banks", [])]
    expected = lambda: expected_cash(d, sid)
    exp0 = expected()
    drop, deposit = D(10000), D(20000)
    if exp0 < drop + deposit:
        raise Skip(f"the drawer holds {exp0}, less than the {drop + deposit} to drop and bank")
    approver = d.ctx.get("approver", "manager")
    nopin = cash.keyed("POST", "/cash-sessions/movement", {
        "sessionId": sid, "movementType": "pay_out", "amount": float(drop), "counterpartAccountId": d.state["safe"],
        "reason": "Safe drop"})
    mv = cash.keyed("POST", "/cash-sessions/movement", {
        "sessionId": sid, "movementType": "pay_out", "amount": float(drop), "counterpartAccountId": d.state["safe"],
        "reason": "Safe drop: DRILL bag 1", "approverEmail": USERS[approver],
        "managerPin": d.state["pin"] if approver == "manager" else d.state["pin"][::-1]})
    if mv.status not in (200, 201):
        raise Fail(f"safe drop: {mv} (without a manager: {nopin.status})")
    dep = cash.keyed("POST", f"/cash-sessions/{sid}/banking", {
        "destinationAccountId": d.state["bank"], "amount": float(deposit), "bankName": "Drill Bank",
        "reference": "DRILL-SLIP-" + uuid.uuid4().hex[:6]})
    if dep.status not in (200, 201):
        raise Fail(f"bank deposit: {dep}")
    exp1 = expected()
    d.ctx["banked"] = drop + deposit
    ev = (f"targets: safes={len(safes)} banks={len(banks)}; drop without a manager -> {nopin.status}; drop -> "
          f"{mv.status}; deposit -> {dep.status}; expected cash {exp0} -> {exp1}")
    errs = []
    if d.state["safe"] not in safes or d.state["bank"] not in banks:
        errs.append("the drill safe or bank is not among the drop targets")
    if "balance" in json.dumps(targets):
        errs.append("drop targets show a balance")
    if nopin.status in (200, 201):
        errs.append("a pay-out went through without a manager")
    if exp0 - exp1 != drop + deposit:
        errs.append("expected cash did not fall by the drop and the deposit")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


# ═════════════════════════════════════ §2.12 service charge, §2.13 tips ═════════════════════════════════════

def _credited(d, source_type, source_id, code):
    """Net credit (credit − debit, base currency) that entries of source_type/source_id put on account `code`."""
    return D(d.sql1('SELECT coalesce(sum(l."baseCredit" - l."baseDebit"), 0) FROM "JournalLine" l JOIN "JournalEntry" e'
                    ' ON e.id = l."journalEntryId" JOIN "Account" a ON a.id = l."accountId" WHERE e."sourceType" = %s'
                    ' AND e."sourceId" = %s AND a.code = %s', source_type, source_id, code))


def _account_net(d, source_type, source_id, account_id):
    return D(d.sql1('SELECT coalesce(sum(l."baseCredit" - l."baseDebit"), 0) FROM "JournalLine" l JOIN "JournalEntry" e'
                    ' ON e.id = l."journalEntryId" WHERE e."sourceType" = %s AND e."sourceId" = %s AND'
                    ' l."accountId" = %s', source_type, source_id, account_id))


def _imbalance(d, source_type, source_id):
    return D(d.sql1('SELECT coalesce(sum(l."baseDebit") - sum(l."baseCredit"), 0) FROM "JournalLine" l JOIN'
                    ' "JournalEntry" e ON e.id = l."journalEntryId" WHERE e."sourceType" = %s AND e."sourceId" = %s',
                    source_type, source_id))


def _tax_account(d, tax_id):
    return d.sql1('SELECT coalesce(t."accountId", (SELECT m."accountId" FROM "AccountMapping" m WHERE'
                  ' m."organizationId" = t."organizationId" AND m.key = \'tax_payable\' AND m."deletedAt" IS NULL))'
                  ' FROM "Tax" t WHERE t.id = %s', tax_id)


def _whole(x, unit=D(1)):
    return D(str(x)) % unit == 0


SERVICE_CHARGE_KEYS = ("enabled", "percent", "taxable", "label", "appliesTo", "taxId")


def _park_service_charge(d, settings):
    """An organisation that already adds a service charge: the steps that pay a fixed amount pay menu prices, so the
    charge is switched off for the run and put back when the run ends (§2.12 tests the charge itself). The original
    is kept on disk, so an interrupted run still puts it back the next time."""
    sc = settings.get("serviceCharge") or {}
    if "service_charge_org" not in d.state and sc.get("enabled"):
        d.state["service_charge_org"] = {k: sc.get(k) for k in SERVICE_CHARGE_KEYS}
        d.save()
    saved = d.state.get("service_charge_org")
    if saved is None:
        return None
    if sc.get("enabled"):
        body = {k: v for k, v in saved.items() if v is not None}
        body.update({"enabled": False, "taxId": saved.get("taxId") or ""})
        d.as_("admin").ok("PATCH", "/pos/settings", {"serviceCharge": body})
    return saved


def _unpark_service_charge(d):
    saved = d.state.get("service_charge_org")
    if saved is None:
        return None
    body = {k: v for k, v in saved.items() if v is not None}
    body["taxId"] = saved.get("taxId") or ""
    d.as_("admin").ok("PATCH", "/pos/settings", {"serviceCharge": body})
    d.state.pop("service_charge_org", None)
    d.save()
    return saved


def _restore_service_charge(d):
    saved = d.state.get("service_charge_restore")
    if saved is None:
        return
    body = {k: v for k, v in saved.items() if v is not None}
    body["taxId"] = saved.get("taxId") or ""
    d.as_("admin").ok("PATCH", "/pos/settings", {"serviceCharge": body})
    d.state.pop("service_charge_restore", None)
    d.save()


@step("2.12", "service charge 10 % taxable on dine-in: own line in quote, pre-bill and invoice, whole UGX; Cr 4150 +"
              " VAT; walk-in not charged; partial refund reverses its share; setting restored")
def s_service_charge(d):
    sid = d.session_id()
    if not d.args.psql:
        raise Skip("needs --psql for the GL checks")
    adm, cash = d.as_("admin"), d.as_("cashier")
    settings = adm.ok("GET", "/pos/settings")
    sc0 = settings.get("serviceCharge") or {}
    if "service_charge_restore" not in d.state:  # kept on disk so an interrupted run still restores it
        d.state["service_charge_restore"] = {k: sc0.get(k) for k in ("enabled", "percent", "taxable", "label",
                                                                     "appliesTo", "taxId")}
        d.save()
    org = d.sql1('SELECT "organizationId" FROM "CashSession" WHERE id = %s', sid)
    default_tax = d.sql1('SELECT value #>> \'{}\' FROM "Setting" WHERE "organizationId" = %s AND key ='
                         ' \'accounting.defaultSalesTaxId\' LIMIT 1', org)
    tax_id, tax_note = default_tax, "default sales tax"
    if not tax_id:
        taxes = adm.ok("GET", "/taxes")
        taxes = taxes.get("data", taxes) if isinstance(taxes, dict) else taxes
        vat = next((t for t in taxes if D(str(t.get("rate") or 0)) > 0 and t.get("isActive", True)), None)
        tax_id, tax_note = (vat or {}).get("id"), f"no default sales tax: setting taxId={(vat or {}).get('name')}"
    rate = D(d.sql1('SELECT rate FROM "Tax" WHERE id = %s', tax_id)) if tax_id else D(0)
    errs, ev = [], [tax_note]
    try:
        adm.ok("PATCH", "/pos/settings", {"serviceCharge": {"enabled": True, "percent": 10, "taxable": True,
                                                            "appliesTo": "dine_in", "taxId": tax_id or ""}})
        active = (adm.ok("GET", "/pos/settings").get("serviceCharge") or {}).get("active")
        if not active:
            raise Fail("serviceCharge.active is false after enabling it (capability off?)")
        # 1. A table bill.
        n, tid = d.free_table(105)
        lines = [d.line("RS-SALAD", 1, 1), d.line("RS-SAMOSA", 1, 1), d.line("RS-CHICKEN", 1, 2, price=28000)]
        lines[2]["description"] = "Chicken stew with matooke"
        tab = d.as_("waiter1").ok("POST", f"/pos/tabs/{tid}/save", {"cashSessionId": sid, "lines": lines,
                                                                  "guestCount": 2, "newRound": True})
        oid = tab["id"]
        net = D(14000 + 9000 + 28000)
        charge = (net * D("0.10")).quantize(D(1), rounding="ROUND_HALF_UP")
        charge_tax = (charge * rate / 100).quantize(D(1), rounding="ROUND_HALF_UP")
        q = cash.ok("POST", "/pos/orders/quote", {"orderType": "dine_in", "tableId": tid, "lines": lines})
        qsc = q.get("serviceCharge") or {}
        ev.append(f"T{n} net {net}: quote charge={qsc.get('amount')} tax={qsc.get('taxAmount')} total={q.get('total')}"
                  f" label={qsc.get('label')!r}")
        if D(str(qsc.get("amount", -1))) != charge or D(str(qsc.get("taxAmount", -1))) != charge_tax:
            errs.append(f"quote charge {qsc} != {charge} + tax {charge_tax}")
        if not all(_whole(qsc.get(k, 0)) for k in ("amount", "taxAmount", "total")) or not _whole(q.get("total")):
            errs.append("quote amounts not in whole UGX")
        prebill = cash.call("GET", f"/pos/receipts/{oid}/text")
        pre_ok = isinstance(prebill.body, str) and "Service charge 10%" in prebill.body
        ev.append(f"pre-bill row={pre_ok}")
        if not pre_ok:
            errs.append(f"pre-bill text has no 'Service charge 10%' row ({prebill.status})")
        total = D(str(q.get("total")))
        r = cash.keyed("POST", f"/pos/tabs/{tid}/settle", {
            "cashSessionId": sid, "expectedTotal": float(total),
            "tenders": [{"method": "card", "amount": float(total), "accountId": d.ctx.get("card_account")}]})
        if r.status != 200:
            raise Fail(f"settle the table bill: {r}")
        inv = r.body["invoiceId"]
        d.ctx.setdefault("drill_invoices", []).append(inv)
        svc = d.sql('SELECT ii.description, ii.subtotal, ii."taxAmount", a.code FROM "InvoiceItem" ii LEFT JOIN'
                    ' "Account" a ON a.id = ii."accountId" WHERE ii."invoiceId" = %s AND ii."lineKind" ='
                    ' \'service_charge\'', inv)
        inv_total = D(d.sql1('SELECT "totalAmount" FROM "Invoice" WHERE id = %s', inv))
        c4150 = _credited(d, "pos_invoice", inv, "4150")
        vat = _account_net(d, "pos_invoice", inv, _tax_account(d, tax_id)) if tax_id else D(0)
        imb = _imbalance(d, "pos_invoice", inv)
        ev.append(f"invoice total={inv_total} service line={svc}; GL Cr 4150={c4150} Cr VAT={vat} imbalance={imb}")
        if len(svc) != 1 or D(svc[0][1]) != charge or svc[0][3] != "4150" or D(svc[0][2]) != charge_tax:
            errs.append(f"invoice service-charge line wrong: {svc}")
        if inv_total != total or not _whole(inv_total):
            errs.append(f"invoice total {inv_total} != quote {total}")
        if c4150 != charge or vat != charge_tax or imb != 0:
            errs.append(f"GL: 4150 {c4150} (want {charge}), VAT {vat} (want {charge_tax}), imbalance {imb}")
        # 2. A walk-in takeaway sale is never charged.
        walk_lines = [{"productId": d.state["product.takeaway"], "description": "DRILL takeaway juice",
                       "quantity": 1, "unitPrice": 7000}]
        wq = cash.ok("POST", "/pos/orders/quote", {"orderType": "takeaway", "lines": walk_lines})
        w = cash.keyed("POST", "/pos/checkout", {"cashSessionId": sid, "orderType": "takeaway", "lines": walk_lines,
                                                 "tenders": [{"method": "cash", "amount": 7000}]})
        if w.status != 200:
            raise Fail(f"walk-in checkout: {w}")
        d.ctx["drill_invoices"].append(w.body["invoiceId"])
        wsvc = d.sql1('SELECT count(*) FROM "InvoiceItem" WHERE "invoiceId" = %s AND "lineKind" = \'service_charge\'',
                      w.body["invoiceId"])
        ev.append(f"walk-in quote serviceCharge={wq.get('serviceCharge')} total={wq.get('total')}, invoice lines={wsvc}")
        if wq.get("serviceCharge") or wsvc != "0" or D(str(wq.get("total"))) != 7000:
            errs.append("a takeaway walk-in was charged")
        # 3. A dine-in bill of 2 items, refund 1: half the charge (and its VAT) is reversed.
        two = [{"productId": d.state["product.takeaway"], "description": "DRILL takeaway juice", "quantity": 2,
                "unitPrice": 7000}]
        q2 = cash.ok("POST", "/pos/orders/quote", {"orderType": "dine_in", "lines": two})
        t2 = D(str(q2.get("total")))
        s2 = cash.keyed("POST", "/pos/checkout", {"cashSessionId": sid, "orderType": "dine_in", "lines": two,
                                                  "expectedTotal": float(t2),
                                                  "tenders": [{"method": "cash", "amount": float(t2)}]})
        if s2.status != 200:
            raise Fail(f"dine-in checkout for the refund: {s2}")
        inv2 = s2.body["invoiceId"]
        d.ctx["drill_invoices"].append(inv2)
        item_line = d.sql1('SELECT id FROM "InvoiceItem" WHERE "invoiceId" = %s AND "lineKind" IS NULL', inv2)
        ref = d.as_("manager").keyed("POST", f"/pos/invoices/{inv2}/refund", {
            "reason": "DRILL cold dish", "overrideById": d.uid("manager"), "overridePin": d.state["pin"],
            "stockDisposition": "no_return", "cashSessionId": sid, "lines": [{"lineId": item_line, "quantity": 1}]})
        if ref.status != 200:
            raise Fail(f"partial refund: {ref}")
        charge2 = D(str((q2.get("serviceCharge") or {}).get("amount", 0)))
        tax2 = D(str((q2.get("serviceCharge") or {}).get("taxAmount", 0)))
        rid = ref.body.get("refundId")
        rev = -_credited(d, "pos_refund", rid, "4150")
        rq = d.sql1('SELECT "refundedQty" FROM "InvoiceItem" WHERE "invoiceId" = %s AND "lineKind" ='
                    ' \'service_charge\'', inv2)
        want_rev = (charge2 / 2).quantize(D(1), rounding="ROUND_HALF_UP")
        # the item is untaxed (DRILL product); the charge's half and the VAT on that half come back with it
        want_amt = D(7000) + want_rev + (tax2 / 2).quantize(D(1), rounding="ROUND_HALF_UP")
        ev.append(f"dine-in 14,000: charge={charge2} tax={tax2} total={t2}; refund 1 of 2 amount={ref.body.get('amount')}"
                  f" 4150 reversed={rev} service refundedQty={rq}")
        if rev != want_rev or D(rq) != D("0.5") or not _whole(ref.body.get("amount")):
            errs.append(f"refund reversed {rev} of the charge (want {want_rev}), refundedQty {rq}")
        if D(str(ref.body.get("amount"))) != want_amt.quantize(D(1), rounding="ROUND_HALF_UP"):
            errs.append(f"refund amount {ref.body.get('amount')} != {want_amt}")
        d.ctx["service_charge_net"] = charge + charge2 - rev
        d.ctx["service_charge_invoices"] = [inv, inv2]
    finally:
        _restore_service_charge(d)
        after = (adm.ok("GET", "/pos/settings").get("serviceCharge") or {})
        ev.append(f"setting restored (enabled={after.get('enabled')} active={after.get('active')})")
    if errs:
        raise Fail("; ".join(errs) + " | " + "; ".join(ev))
    return "; ".join(ev)


@step("2.13", "tips: cash tip (change net of tip) + card tip + tip on a split bill; invoices exclude tips; GL Dr tender"
              " / Cr 2190; X-report tips apart from sales; same key replays the tip once")
def s_tips(d):
    sid = d.session_id()
    if not d.args.psql:
        raise Skip("needs --psql for the GL checks")
    cash, mgr = d.as_("cashier"), d.as_("manager")
    errs, ev = [], []
    expected = lambda: expected_cash(d, sid)
    x0 = mgr.ok("GET", f"/pos/reports/x-report?cashSessionId={sid}").get("totals") or {}
    tips_before = D(str(x0.get("tipsCollected") or 0))
    sales_before = D(str(x0.get("salesTotal") or 0))
    lines = [d.line("RS-SOUP", 1, 1), d.line("RS-SALAD", 1, 1)]  # 26,000, no tax on the demo menu
    bills = []

    def tab(pref):
        n, tid = d.free_table(pref)
        t = d.as_("waiter1").ok("POST", f"/pos/tabs/{tid}/save", {"cashSessionId": sid, "lines": lines,
                                                                "guestCount": 2, "newRound": True})
        return n, tid, D(str(cash.ok("GET", f"/pos/orders/{t['id']}")["totalAmount"]))
    # Cash tip: the customer hands 40,000 for a 26,000 bill and leaves 5,000 → change 9,000. Replay once.
    n, tid, total = tab(106)
    e0 = expected()
    key = str(uuid.uuid4())
    body = {"cashSessionId": sid, "expectedTotal": float(total), "tenders": [{"method": "cash", "amount": float(total)}],
            "amountTendered": 40000, "tip": {"amount": 5000, "method": "cash"}}
    r1 = cash.call("POST", f"/pos/tabs/{tid}/settle", body, key)
    if r1.status != 200:
        raise Fail(f"settle with a cash tip: {r1}")
    e1 = expected()
    r2 = cash.call("POST", f"/pos/tabs/{tid}/settle", body, key)
    e2 = expected()
    inv1 = r1.body["invoiceId"]
    bills.append(inv1)
    tips1 = d.sql('SELECT id, "cashMovementId", amount FROM "PosTip" WHERE "invoiceId" = %s AND kind = \'tip\'', inv1)
    mv = tips1[0][1] if tips1 else None
    c2190 = _credited(d, "cash_movement", mv, "2190") if mv else None
    ev.append(f"cash tip T{n}: change={r1.body.get('change')} tip={r1.body.get('tip', {}).get('amount')}; replay "
              f"{r2.status} same invoice={r2.body.get('invoiceId') == inv1 if isinstance(r2.body, dict) else False}"
              f" tips rows={len(tips1)}; drawer +{e1 - e0} (replay +{e2 - e1}); GL movement Cr 2190={c2190}")
    if D(str(r1.body.get("change"))) != 9000:
        errs.append(f"change {r1.body.get('change')} (want 9000 = 40000 − 26000 − 5000 tip)")
    if r2.status != 200 or r2.body.get("invoiceId") != inv1 or len(tips1) != 1 or e2 != e1:
        errs.append("replaying the same key posted the tip again or answered differently")
    if e1 - e0 != total + 5000:
        errs.append(f"drawer grew {e1 - e0} (want bill {total} + tip 5000)")
    if c2190 != 5000 or _imbalance(d, "cash_movement", mv) != 0:
        errs.append(f"cash tip GL Cr 2190 {c2190} (want 5000)")
    # Card tip 3,000 on a card-paid bill: Dr card account / Cr 2190, drawer unchanged.
    n, tid, total = tab(107)
    e0 = expected()
    card = d.ctx.get("card_account")
    r = cash.keyed("POST", f"/pos/tabs/{tid}/settle", {
        "cashSessionId": sid, "expectedTotal": float(total),
        "tenders": [{"method": "card", "amount": float(total), "accountId": card}],
        "tip": {"amount": 3000, "method": "card", "accountId": card}})
    if r.status != 200:
        raise Fail(f"settle with a card tip: {r}")
    inv2 = r.body["invoiceId"]
    bills.append(inv2)
    tip2 = d.sql('SELECT id FROM "PosTip" WHERE "invoiceId" = %s AND kind = \'tip\'', inv2)
    tid2 = tip2[0][0] if tip2 else "-"
    c2190 = _credited(d, "pos_tip", tid2, "2190")
    dr_card = -_account_net(d, "pos_tip", tid2, card)
    ev.append(f"card tip T{n}: GL Dr card {dr_card} / Cr 2190 {c2190}; drawer change {expected() - e0}")
    if c2190 != 3000 or dr_card != 3000 or expected() != e0:
        errs.append(f"card tip GL Dr card {dr_card} / Cr 2190 {c2190} (want 3000), drawer moved")
    # Tip on a split bill: split 2, bill 1 cash with a 1,000 cash tip, bill 2 by card.
    n, tid, total = tab(108)
    st = cash.ok("POST", f"/pos/tabs/{tid}/split/equal", {"count": 2})
    sb = st["bills"]
    p1 = cash.keyed("POST", f"/pos/split-bills/{sb[0]['id']}/settle", {
        "cashSessionId": sid, "tenders": [{"method": "cash", "amount": float(sb[0]["totalAmount"])}],
        "tip": {"amount": 1000, "method": "cash"}})
    p2 = cash.keyed("POST", f"/pos/split-bills/{sb[1]['id']}/settle", {
        "cashSessionId": sid, "tenders": [{"method": "card", "amount": float(sb[1]["totalAmount"]), "accountId": card}]})
    if p1.status != 200 or p2.status != 200:
        raise Fail(f"split-bill settles: {p1} | {p2}")
    bills += [p1.body["invoiceId"], p2.body["invoiceId"]]
    tip3 = d.sql('SELECT amount FROM "PosTip" WHERE "invoiceId" = %s AND kind = \'tip\'', p1.body["invoiceId"])
    ev.append(f"split T{n}: bills={[b['totalAmount'] for b in sb]} tip on bill 1={tip3}")
    if len(tip3) != 1 or D(tip3[0][0]) != 1000:
        errs.append(f"split-bill tip rows {tip3}")
    d.ctx.setdefault("drill_invoices", []).extend(bills)
    # Invoices exclude tips; the X-report keeps tips apart from sales.
    inv_sum = sum((D(d.sql1('SELECT "totalAmount" FROM "Invoice" WHERE id = %s', b)) for b in bills), D(0))
    x = mgr.ok("GET", f"/pos/reports/x-report?cashSessionId={sid}").get("totals") or {}
    tips_delta = D(str(x.get("tipsCollected") or 0)) - tips_before
    sales_delta = D(str(x.get("salesTotal") or 0)) - sales_before
    ev.append(f"invoices of the 3 tabs={inv_sum} (tabs 3×26,000); X tipsCollected +{tips_delta} byMethod="
              f"{x.get('tipsByMethod')} salesTotal +{sales_delta} outstanding={x.get('tipsOutstanding')}")
    if inv_sum != D(78000):
        errs.append(f"invoices of the tipped bills total {inv_sum}, not 78,000 (a tip reached the invoice?)")
    if tips_delta != 9000:
        errs.append(f"X tipsCollected grew {tips_delta} (want 9000)")
    if sales_delta != 78000:
        errs.append(f"X salesTotal grew {sales_delta} (want 78000: tips excluded)")
    d.ctx["tips_collected"] = tips_before + tips_delta
    if errs:
        raise Fail("; ".join(errs) + " | " + "; ".join(ev))
    return "; ".join(ev)


def _payout_tips(d, sid):
    """§2.14: the manager (cash_session:cash_out) pays the shift's outstanding tips out of the cashier's drawer; Tips
    Payable for the shift nets to 0. Returns (evidence, error or None); a refused pay-out does not stop the close."""
    if d.ctx.get("tips_collected") is None or not d.args.psql:
        return "no tips taken this run", None
    mgr = d.as_("manager")
    msg = lambda r: (r.body or {}).get("message") if isinstance(r.body, dict) else r.body
    ev, errs = [], []
    out = D(str(mgr.ok("GET", f"/pos/tips?cashSessionId={sid}")["outstanding"]))
    expected = lambda: expected_cash(d, sid)
    e0 = expected()
    if USERS["cashier"] != USERS["manager"]:
        own = d.as_("cashier").keyed("POST", "/pos/tips/payout", {"cashSessionId": sid, "amount": 1,
                                                                   "reason": "DRILL no permission"})
        ev.append(f"cashier pays out 1 -> {own.status} {msg(own)!r}")
        if own.status != 403:
            errs.append(f"a cashier without cash_session:cash_out got {own.status}")
    too = mgr.keyed("POST", "/pos/tips/payout", {"cashSessionId": sid, "amount": float(out + 1),
                                                   "reason": "DRILL too much"})
    ok = mgr.keyed("POST", "/pos/tips/payout", {"cashSessionId": sid, "amount": float(out),
                                                  "reason": "DRILL tips to floor staff"})
    ev.append(f"manager pays out {out + 1} -> {too.status} {msg(too)!r}; {out} -> {ok.status}"
              + ("" if ok.status == 200 else f" {msg(ok)!r}"))
    if ok.status != 200:
        return "; ".join(ev), "the manager could not pay out the cashier's tips (tips stay on 2190)"
    e1 = expected()
    mv = ok.body.get("cashMovementId")
    dr2190 = -_credited(d, "cash_movement", mv, "2190")
    net2190 = D(d.sql1('SELECT coalesce(sum(l."baseCredit" - l."baseDebit"), 0) FROM "JournalLine" l JOIN'
                       ' "JournalEntry" e ON e.id = l."journalEntryId" JOIN "Account" a ON a.id = l."accountId"'
                       ' WHERE a.code = \'2190\' AND ((e."sourceType" = \'cash_movement\' AND e."sourceId" IN'
                       ' (SELECT "cashMovementId" FROM "PosTip" WHERE "cashSessionId" = %s)) OR (e."sourceType" ='
                       ' \'pos_tip\' AND e."sourceId" IN (SELECT id FROM "PosTip" WHERE "cashSessionId" = %s)))',
                       sid, sid))
    ev.append(f"GL Dr 2190 {dr2190} / Cr drawer; drawer {e0} -> {e1}; 2190 net for the shift={net2190}")
    d.ctx["tips_paid"] = out
    if too.status != 400:
        errs.append(f"over-payout answered {too.status}")
    if dr2190 != out or e0 - e1 != out or net2190 != 0:
        errs.append("tips payout figures wrong")
    return "; ".join(ev), ("; ".join(errs) or None)


# ═════════════════════════════════════ §3 offline (API level) ═════════════════════════════════════

@step("3", "offline: enrol a device, push two sale.checkout ops with OFF-<prefix>-<seq>, replay applies once")
def s_offline(d):
    d.session_id()
    adm = d.as_("admin")
    dev = adm.ok("POST", "/sync/devices/register", {"name": "DRILL till " + uuid.uuid4().hex[:4], "platform": "web"})
    d.ctx["sync_device"] = dev["id"]
    api = Api(d.base, device_token=dev["deviceToken"])
    pull = api.call("GET", f"/sync/pull?deviceId={dev['id']}")
    prefix = (pull.body or {}).get("devicePrefix") if isinstance(pull.body, dict) else None
    if pull.status != 200 or prefix != dev.get("prefix"):
        raise Fail(f"pull devicePrefix={prefix} issued={dev.get('prefix')} ({pull.status})")
    cashier = d.uid("cashier")
    ops = []
    for i in (1, 2):
        ops.append({"opId": f"drill-{uuid.uuid4()}", "deviceSeq": i, "type": "sale.checkout", "actorUserId": cashier,
                    "occurredAt": time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime()),
                    "payload": {"clientId": f"sale-{uuid.uuid4()}", "provisionalNumber": f"OFF-{prefix}-{i:06d}",
                                "cashSessionId": d.session_id(), "orderType": "takeaway",
                                "lines": [{"productId": d.state["product.takeaway"], "description":
                                           "DRILL offline juice", "quantity": 1, "unitPrice": 7000}],
                                "tenders": [{"method": "cash", "amount": 7000}], "amountTendered": 10000}})
    first = api.call("POST", "/sync/push", {"deviceId": dev["id"], "ops": ops})
    replay = api.call("POST", "/sync/push", {"deviceId": dev["id"], "ops": ops})
    st1 = [r.get("status") for r in (first.body or {}).get("results", [])] if isinstance(first.body, dict) else first
    st2 = [r.get("status") for r in (replay.body or {}).get("results", [])] if isinstance(replay.body, dict) else replay
    ev = f"device={dev['id'][:8]} prefix={prefix}; push={st1} replay={st2}"
    if st1 != ["applied", "applied"] or st2 != ["replayed", "replayed"]:
        errs = (first.body or {}).get("results") if isinstance(first.body, dict) else first
        raise Fail(ev + f" | {json.dumps(errs)[:500]}")
    finals = [r.get("finalNumbers") for r in first.body["results"]]
    if d.args.psql:
        rows = d.sql('SELECT "provisionalNumber", "invoiceNumber", "cashSessionId" FROM "Invoice" WHERE'
                     ' "provisionalNumber" IN (%s, %s)', f"OFF-{prefix}-000001", f"OFF-{prefix}-000002")
        ev += f"; invoices={len(rows)} in shift={sum(1 for r in rows if r[2] == d.session_id())}"
        if len(rows) != 2 or any(r[2] != d.session_id() for r in rows):
            raise Fail("offline sales not exactly once in the shift | " + ev)
        d.ctx.setdefault("drill_invoices", []).extend(
            r[0] for r in d.sql('SELECT id FROM "Invoice" WHERE "provisionalNumber" IN (%s, %s)',
                                f"OFF-{prefix}-000001", f"OFF-{prefix}-000002"))
    return ev + f"; final numbers={[f.get('invoiceNumber') if isinstance(f, dict) else f for f in finals]}"


# ═════════════════════════════════════ §4 relay ═════════════════════════════════════

@step("4", "relay: branch relay pulls+acks; two relays never share a job; other branch blind; revoke -> 401")
def s_relay(d):
    d.session_id()
    adm = d.as_("admin")
    branches = adm.ok("GET", "/branches")
    branches = branches.get("data", branches) if isinstance(branches, dict) else branches
    if len(branches) < 2:
        raise Skip("DEMO has one branch; cross-branch scope is proven by PosPrintJobIT")
    br_a, br_b = branches[0]["id"], branches[1]["id"]
    printer = d.seed["printer.bar"]
    orig = next(p for p in adm.ok("GET", "/pos/printers") if p["id"] == printer)
    reg = lambda b: adm.ok("POST", "/sync/devices/register", {"name": "DRILL relay " + uuid.uuid4().hex[:4],
                                                             "platform": "android", "branchId": b})
    r1, r2, rb = reg(br_a), reg(br_a), reg(br_b)
    a1, a2, ab = (Api(d.base, device_token=x["deviceToken"]) for x in (r1, r2, rb))
    errs, ev = [], []
    adm.ok("PATCH", f"/pos/printers/{printer}", {"deliveryMode": "relay", "branchId": br_a})
    try:
        # Six bar tickets queued for the relay.
        orders = []
        for _ in range(6):
            o = d.as_("waiter1").ok("POST", "/pos/orders", {"orderType": "takeaway", "guestCount": 1,
                                                           "cashSessionId": d.session_id(),
                                                           "lines": [d.line("RS-JUICE", 1, 1)]})
            d.as_("waiter1").ok("POST", f"/pos/orders/{o['id']}/fire-kitchen", {"course": 1})
            orders.append(o["id"])
        d.ctx["relay_orders"] = orders
        other = ab.call("GET", "/pos/print-jobs/relay?limit=50")
        mine_ids = {j["id"] for o in orders for j in d.jobs(o)}
        if other.status != 200 or any(j["id"] in mine_ids for j in other.body):
            errs.append(f"branch-B relay saw branch-A jobs: {other}")
        ev.append(f"branch-B pull={len(other.body) if other.status == 200 else other.status}")
        go = threading.Event()

        def pull(api):
            go.wait()
            return api.call("GET", "/pos/print-jobs/relay?limit=4")
        with ThreadPoolExecutor(2) as ex:
            fs = [ex.submit(pull, a) for a in (a1, a2)]
            go.set()
            p1, p2 = (f.result() for f in fs)
        ids1 = [j["id"] for j in p1.body if j["id"] in mine_ids]
        ids2 = [j["id"] for j in p2.body if j["id"] in mine_ids]
        if set(ids1) & set(ids2):
            errs.append(f"the same job leased to both relays: {set(ids1) & set(ids2)}")
        ev.append(f"parallel pulls r1={len(ids1)} r2={len(ids2)} overlap={len(set(ids1) & set(ids2))}")
        if ids1:
            foreign = ab.call("POST", f"/pos/print-jobs/relay/{ids1[0]}/ack", {})
            stolen = a2.call("POST", f"/pos/print-jobs/relay/{ids1[0]}/ack", {})
            ack = a1.call("POST", f"/pos/print-jobs/relay/{ids1[0]}/ack", {})
            ev.append(f"ack by other branch={foreign.status}, by other relay={stolen.status}, by holder={ack.status}")
            if foreign.status != 404 or stolen.status != 404 or ack.status != 200:
                errs.append("ack scoping wrong")
        for j in ids2:
            a2.call("POST", f"/pos/print-jobs/relay/{j}/ack", {})
        # Revoke relay 1 while it still holds leased jobs.
        held = ids1[1:]
        adm.ok("POST", f"/sync/devices/{r1['id']}/revoke")
        after = a1.call("GET", "/pos/print-jobs/relay")
        ev.append(f"revoked relay pull={after.status}, leased jobs held={len(held)}")
        if after.status != 401:
            errs.append(f"revoked relay got {after.status}")
        if held:
            health = adm.ok("GET", "/pos/print-jobs/health")
            vis = [a for a in health.get("attention", []) if a.get("id") in held]
            ev.append(f"in print health right after revoke={len(vis)}/{len(held)}")
            # ADR-S096 C1: a revoked relay's leased jobs end uncertain when the lease (60 s) runs out, never re-sent.
            time.sleep(70)
            jobs = {j["id"]: j for o in orders for j in d.jobs(o)}
            st = sorted({jobs[h]["status"] for h in held})
            ev.append(f"after lease expiry={st}")
            if st != ["uncertain"]:
                errs.append(f"revoked relay's leased jobs are {st} (spec: uncertain)")
            health = adm.ok("GET", "/pos/print-jobs/health")
            vis2 = [a for a in health.get("attention", []) if a.get("id") in held]
            ev.append(f"in print health after expiry={len(vis2)}/{len(held)}")
            if len(vis2) != len(held):
                errs.append("revoked relay's uncertain jobs not listed in print health")
            for h in held:
                adm.ok("POST", f"/pos/print-jobs/{h}/confirm-printed")
        # Remaining queued jobs: drain with relay 2 so the drill leaves nothing behind.
        rest = a2.call("GET", "/pos/print-jobs/relay?limit=50")
        for j in rest.body if rest.status == 200 else []:
            a2.call("POST", f"/pos/print-jobs/relay/{j['id']}/ack", {})
    finally:
        adm.ok("PATCH", f"/pos/printers/{printer}", {"deliveryMode": orig.get("deliveryMode", "server"),
                                                     "branchId": orig.get("branchId"),
                                                     "connection": orig.get("connection")})
        for x in (r2, rb):
            adm.call("POST", f"/sync/devices/{x['id']}/revoke")
        for o in d.ctx.get("relay_orders", []):
            total = money(d.as_("cashier").ok("GET", f"/pos/orders/{o}")["totalAmount"])
            d.as_("cashier").keyed("POST", f"/pos/orders/{o}/settle", {"cashSessionId": d.session_id(), "tenders": [
                {"method": "cash", "amount": float(total)}]})
    if errs:
        raise Fail("; ".join(errs) + " | " + "; ".join(ev))
    return "; ".join(ev) + "; bar printer restored to server delivery"


# ═════════════════════════════════════ §2.5 API killed mid-print ═════════════════════════════════════

@step("2.5", "API killed while a job is printing: after restart the job is uncertain, never re-sent; reprint COPY")
def s_kill_mid_print(d):
    d.session_id()
    if not (d.args.api_restart and d.args.slow_printer and d.args.psql):
        raise Skip("manual: needs --api-restart, --slow-printer and --psql to kill the API mid-send")
    adm = d.as_("admin")
    if "printer.slow" not in d.state:
        d.state["printer.slow"] = adm.ok("POST", "/pos/printers", {
            "name": "DRILL stuck printer " + uuid.uuid4().hex[:4], "kind": "kitchen", "deliveryMode": "server",
            "connection": d.args.slow_printer})["id"]
        code = "drill-slow-" + uuid.uuid4().hex[:4]
        adm.ok("POST", "/pos/kitchen-stations", {"name": "DRILL slow " + code[-4:], "code": code,
                                                 "printerId": d.state["printer.slow"]})
        d.state["item.slow"] = adm.ok("POST", "/pos/menu/items", {
            "code": "DRILL-SLOW-" + code[-4:].upper(), "name": "DRILL slow dish", "basePrice": 5000,
            "isInventoryTracked": False, "stationCode": code})["id"]
        d.save()
    adm.ok("PATCH", f"/pos/printers/{d.state['printer.slow']}", {"connection": d.args.slow_printer})
    w = d.as_("waiter1")
    o = w.ok("POST", "/pos/orders", {"orderType": "takeaway", "guestCount": 1, "cashSessionId": d.session_id(),
                                     "lines": [{"menuItemId": d.state["item.slow"], "description": "DRILL slow dish",
                                                "quantity": 1, "unitPrice": 5000, "course": 1}]})
    oid = o["id"]
    threading.Thread(target=lambda: w.call("POST", f"/pos/orders/{oid}/fire-kitchen", {"course": 1}, timeout=30),
                     daemon=True).start()
    job, status = None, None
    for _ in range(40):
        time.sleep(0.1)
        row = d.sql('SELECT id, status FROM "PosPrintJob" WHERE "orderId" = %s', oid)
        if row and row[0][1] == "printing":
            job, status = row[0]
            break
    if status != "printing":
        raise Fail(f"could not catch the job printing (rows={row})")
    d.sh(d.args.api_restart, timeout=60)
    for s in ("sse_kds", "sse_waiter"):
        if d.ctx.get(s):
            d.ctx[s].close()
    t0 = time.time()
    if not d.wait_health(d.base, 400):
        raise Fail("API did not come back after the restart")
    restart = time.time() - t0
    deadline = time.time() + 120
    st = None
    while time.time() < deadline:
        st = d.sql('SELECT status, attempts FROM "PosPrintJob" WHERE id = %s', job)[0]
        if st[0] != "printing":
            break
        time.sleep(3)
    time.sleep(12)  # two worker passes: an uncertain job must not be sent again
    st2 = d.sql('SELECT status, attempts FROM "PosPrintJob" WHERE id = %s', job)[0]
    errs = []
    ev = f"job={job[:8]} caught printing; API back in {restart:.0f}s; status={st[0]} attempts={st[1]} -> {st2}"
    if st[0] != "uncertain" or st2 != st:
        errs.append("job not uncertain or re-sent by the worker")
    # W3: a ticket that may not have printed raises the pos_print_failed alert, once in its period.
    rule = adm.call("PUT", "/alerts/rules/pos_print_failed", {"enabled": True, "threshold": 0, "repeatEvery": "daily",
                                                              "channels": ["in_app"]})
    if rule.status == 404:
        ev += "; alert not checked: the alerts module is off on this stack (ENABLE_ALERTS)"
    elif rule.status != 200:
        errs.append(f"alert rule pos_print_failed: {rule}")
    else:
        alerts = lambda: int(d.sql1('SELECT count(*) FROM "AlertEvent" WHERE "subjectKey" LIKE \'print:%:uncertain\''
                                    ' AND "organizationId" = (SELECT "organizationId" FROM "CashSession" WHERE id ='
                                    ' %s)', d.session_id()))
        adm.ok("POST", "/alerts/run", {"alertType": "pos_print_failed"})
        n1 = alerts()
        adm.ok("POST", "/alerts/run", {"alertType": "pos_print_failed"})
        n2 = alerts()
        ev += f"; pos_print_failed alert events={n1}, after a second scan={n2}"
        if n1 < 1 or n2 != n1:
            errs.append("the unconfirmed ticket raised no alert, or a second scan raised it again")
    retry = adm.call("POST", f"/pos/print-jobs/{job}/retry")
    ev += f"; retry -> {retry.status}"
    if retry.status != 409:
        errs.append(f"retry of an uncertain job answered {retry}")
    # Reprint as COPY to a working printer (point the stuck printer at the kitchen printer).
    adm.ok("PATCH", f"/pos/printers/{d.state['printer.slow']}", {"connection": d.args.kitchen_address})
    before = d.printer_files(9101)
    waiter_copy = w.call("POST", f"/pos/print-jobs/{job}/reprint", {"reason": "API crashed mid-print"})
    copy = adm.call("POST", f"/pos/print-jobs/{job}/reprint", {"reason": "API crashed mid-print"})
    ev += f"; reprint by waiter -> {waiter_copy.status}, by admin -> {copy.status}"
    if copy.status != 201 or (copy.body or {}).get("copyOf") != job:
        errs.append(f"reprint: {copy}")
    if before is not None:
        tk = d.new_tickets(9101, before, wait=8)
        ev += f"; copy paper={len(tk)} marked COPY={bool(tk) and 'COPY 1' in tk[0]}"
        if len(tk) != 1 or "COPY 1" not in tk[0]:
            errs.append(f"COPY ticket not printed exactly once ({len(tk)})")
    orig = d.sql('SELECT status FROM "PosPrintJob" WHERE id = %s', job)[0][0]
    ev += f"; original now {orig}"
    if orig != "superseded":
        errs.append(f"original is {orig}, want superseded")
    adm.ok("PATCH", f"/pos/printers/{d.state['printer.slow']}", {"connection": d.args.slow_printer})
    total = money(d.as_("cashier").ok("GET", f"/pos/orders/{oid}")["totalAmount"])
    d.as_("cashier").keyed("POST", f"/pos/orders/{oid}/settle", {"cashSessionId": d.session_id(), "tenders": [
        {"method": "cash", "amount": float(total)}]})
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


# ═════════════════════════════════════ §5 two replicas ═════════════════════════════════════

@step("5", "two replicas: SSE on replica 2 sees replica 1's change < 2 s; replica 2 restart -> new ticket + resync")
def s_replicas(d):
    d.session_id()
    if not (d.args.replica2 and d.args.replica2_start and d.args.replica2_stop):
        raise Skip("manual: needs --replica2 URL with --replica2-start/--replica2-stop")
    r2 = d.args.replica2
    if not d.wait_health(r2, 5):
        d.sh(d.args.replica2_start, timeout=60)
        if not d.wait_health(r2, 400):
            raise Fail("replica 2 did not start")
    errs, ev = [], []
    try:
        kds2 = Sse(Api(r2, d.tokens["kds"]["token"]), "kds@r2")
        hello = kds2.wait(lambda e: e.get("type") == "hello", 5)
        if kds2.status != 200 or not hello or not hello.get("listening"):
            raise Fail(f"replica 2 stream {kds2.status} hello={hello}")
        w = d.as_("waiter1")
        o = w.ok("POST", "/pos/orders", {"orderType": "takeaway", "guestCount": 1, "cashSessionId": d.session_id(),
                                         "lines": [d.line("RS-SOUP", 1, 1)]})
        t0 = time.time()
        w.ok("POST", f"/pos/orders/{o['id']}/fire-kitchen", {"course": 1})
        sig = kds2.wait(lambda e: e.get("kind") == "kitchen", 2.0, since=t0 - 0.5)
        ev.append(f"fire on r1 -> r2 signal {'%.2fs' % (sig['_at'] - t0) if sig else 'NONE'}")
        if not sig:
            errs.append("replica 2 got no kitchen signal within 2 s")
        old_ticket = kds2.ticket
        # Restart replica 2: the stream drops; the client reconnects with a fresh ticket and gets hello (resync point).
        d.sh(d.args.replica2_stop, timeout=60)
        t1 = time.time()
        while not kds2.closed and time.time() - t1 < 30:
            time.sleep(0.2)
        ev.append(f"r2 stream closed on stop={kds2.closed}")
        d.sh(d.args.replica2_start, timeout=60)
        if not d.wait_health(r2, 400):
            raise Fail("replica 2 did not come back")
        stale = Api(r2).call("GET", "/pos/events/stream?ticket=" + old_ticket, timeout=5)
        kds3 = Sse(Api(r2, d.tokens["kds"]["token"]), "kds@r2b")
        hello2 = kds3.wait(lambda e: e.get("type") == "hello", 5)
        ev.append(f"old ticket -> {stale.status}; new ticket stream {kds3.status} hello listening="
                  f"{(hello2 or {}).get('listening')}")
        if stale.status != 401 or kds3.status != 200 or not hello2 or not hello2.get("listening"):
            errs.append("reconnect after replica restart failed")
        t2 = time.time()
        d.as_("kds").ok("POST", "/pos/kds/tickets/" + d.kitchen_tickets(o["id"])[0]["id"] + "/transition",
                        {"action": "start"})
        sig2 = kds3.wait(lambda e: e.get("kind") == "kitchen", 2.0, since=t2 - 0.5)
        ev.append(f"after restart r1 change -> r2 signal {'%.2fs' % (sig2['_at'] - t2) if sig2 else 'NONE'}")
        if not sig2:
            errs.append("no signal on the reconnected replica-2 stream")
        kds3.close()
        total = money(d.as_("cashier").ok("GET", f"/pos/orders/{o['id']}")["totalAmount"])
        d.as_("cashier").keyed("POST", f"/pos/orders/{o['id']}/settle", {"cashSessionId": d.session_id(),
                                                                          "tenders": [{"method": "cash",
                                                                                       "amount": float(total)}]})
    finally:
        d.sh(d.args.replica2_stop, timeout=60)
    if errs:
        raise Fail("; ".join(errs) + " | " + "; ".join(ev))
    return "; ".join(ev) + "; replica 2 stopped"


# ═════════════════════════════════════ §2.12 close, §6 reconciliation ═════════════════════════════════════

@step("2.14", "manager pays out the cashier's tips, close the shift (blind close if on): Z-report == payments by tender")
def s_close(d):
    sid = d.session_id()
    cash = d.as_("cashier")
    tips_ev, tips_err = _payout_tips(d, sid)
    expected = expected_cash(d, sid)
    body = {"sessionId": sid, "closingCounted": float(expected), "notes": "DRILL close"}
    tracked = d.sql('SELECT DISTINCT "accountId" FROM "PosPaymentMethod" WHERE "organizationId" = (SELECT'
                    ' "organizationId" FROM "CashSession" WHERE id = %s) AND "isActive" AND "deletedAt" IS NULL AND'
                    ' "trackInShift" AND "accountId" IS NOT NULL', sid) if d.args.psql else []
    if tracked:
        body["uncountedAccounts"] = {r[0]: "Card batch settled separately (drill)" for r in tracked}
        approver = d.ctx.get("approver", "manager")
        body["approvedById"] = d.uid(approver)
        body["managerPin"] = d.state["pin"] if approver == "manager" else d.state["pin"][::-1]
    r = cash.keyed("POST", "/cash-sessions/close", body)
    if r.status != 200:
        raise Fail(f"close: {r}")
    d.ctx["closed"] = True
    z = cash.call("GET", f"/pos/reports/z-report?cashSessionId={sid}")
    if z.status != 200:
        z = d.as_("manager").call("GET", f"/pos/reports/z-report?cashSessionId={sid}")
    if z.status != 200:
        raise Fail(f"z-report: {z}")
    d.ctx["z"] = z.body
    zt = _z_tenders(z.body)
    zt_tot = z.body.get("totals") or {} if isinstance(z.body, dict) else {}
    ev = (tips_ev + f"; expected cash={expected} blindClose={d.ctx['caps'].get('blindClose')}{' (cashier is not told the figure)' if d.ctx.get('blind') else ''}; "
          f"Z tenders={ {k: str(v) for k, v in zt.items()} }; Z serviceChargeTotal={zt_tot.get('serviceChargeTotal')}"
          f" tipsCollected={zt_tot.get('tipsCollected')} tipsPaidOut={zt_tot.get('tipsPaidOut')}"
          f" tipsOutstanding={zt_tot.get('tipsOutstanding')}")
    if tips_err:
        raise Fail(tips_err + " | " + ev)
    if d.ctx.get("tips_collected") is not None:
        want = d.ctx["tips_collected"]
        if (D(str(zt_tot.get("tipsCollected", 0))) != want or D(str(zt_tot.get("tipsPaidOut", 0))) != want
                or D(str(zt_tot.get("tipsOutstanding", 0))) != 0):
            raise Fail(f"Z-report tips do not show {want} collected and paid out, 0 outstanding | " + ev)
    if d.args.psql:
        lines = D(d.sql1('SELECT coalesce(sum(subtotal), 0) FROM "InvoiceItem" WHERE "lineKind" = \'service_charge\''
                         ' AND "invoiceId" IN (SELECT id FROM "Invoice" WHERE "cashSessionId" = %s)', sid))
        if D(str(zt_tot.get("serviceChargeTotal") or 0)) != lines:
            raise Fail(f"Z serviceChargeTotal != service-charge lines of the shift's invoices ({lines}) | " + ev)
    if not d.args.psql:
        return ev + " (payments not checked: no --psql)"
    pays = d.payments_by_tender(sid)
    ev += f"; payments={ {k: str(v) for k, v in pays.items()} }"
    if {k: money(v) for k, v in zt.items() if v} != {k: money(v) for k, v in pays.items() if v}:
        raise Fail("Z-report tenders != payments by tender | " + ev)
    return ev


def _z_tenders(z):
    """Tender totals from a Z-report snapshot, whatever the key names ({method: amount})."""
    for key in ("byMethod", "tenders", "paymentsByMethod", "payments", "tenderTotals"):
        v = z.get(key) if isinstance(z, dict) else None
        if isinstance(v, dict):
            return {k: D(str(x if not isinstance(x, dict) else x.get("amount", x.get("total", 0)))) for k, x in v.items()}
        if isinstance(v, list):
            return {str(x.get("method") or x.get("paymentMethod")): D(str(x.get("amount", x.get("total", 0))))
                    for x in v}
    return {"?": D(0)}


@step("6", "reconciliation: each drill invoice's GL == invoice; no failed/uncertain print jobs; no dead letters")
def s_reconcile(d):
    if not d.args.psql:
        raise Skip("needs --psql")
    sid = d.session_id()
    inv = d.sql('SELECT i.id, i."invoiceNumber", i."totalAmount", i."taxAmount", i."journalEntryId" FROM "Invoice" i'
                ' WHERE i."cashSessionId" = %s', sid)
    errs, n_ok = [], 0
    for iid, num, total, tax, je in inv:
        if not je:
            errs.append(f"{num}: no journal entry")
            continue
        dr, cr = (D(x) for x in d.sql('SELECT coalesce(sum("baseDebit"),0), coalesce(sum("baseCredit"),0) FROM'
                                      ' "JournalLine" WHERE "journalEntryId" = %s', je)[0])
        if dr != cr:
            errs.append(f"{num}: journal unbalanced {dr} != {cr}")
        elif money(dr) != money(total) and money(cr) != money(total):
            errs.append(f"{num}: journal {dr} != invoice total {total}")
        else:
            n_ok += 1
    pays = d.payments_by_tender(sid)
    paid_total = sum(pays.values(), D(0))
    inv_total = sum((D(r[2]) for r in inv), D(0))
    alloc = D(d.sql1('SELECT coalesce(sum(pa.amount),0) FROM "PaymentAllocation" pa JOIN "Invoice" i ON i.id ='
                     ' pa."invoiceId" WHERE i."cashSessionId" = %s', sid))
    if money(alloc) != money(inv_total):
        errs.append(f"session invoices {inv_total} != allocated payments {alloc}")
    z = d.ctx.get("z")
    if z is not None and {k: money(v) for k, v in _z_tenders(z).items() if v} != \
            {k: money(v) for k, v in pays.items() if v}:
        errs.append("Z-report != payments")
    since = d.ctx.get("since_sql") or "1970-01-01"
    bad = d.sql('SELECT id, status FROM "PosPrintJob" WHERE "organizationId" = (SELECT "organizationId" FROM'
                ' "CashSession" WHERE id = %s) AND "createdAt" >= %s AND status IN (\'failed\', \'uncertain\','
                ' \'printing\')', sid, since)
    if bad:
        errs.append(f"print jobs left unresolved: {bad}")
    dl = d.sql('SELECT id, "opType", status FROM "SyncOpDeadLetter" WHERE "deviceId" = %s AND status IN'
               ' (\'open\', \'investigating\')', d.ctx.get("sync_device") or "-")
    if dl:
        errs.append(f"sync dead letters open: {dl}")
    extra = []
    closed = d.sql('SELECT "closingCounted", "drawerAccountId" FROM "CashSession" WHERE id = %s AND status::text <>'
                   ' \'open\'', sid)
    if closed and closed[0][0] and closed[0][1]:
        drawer = D(d.sql1('SELECT coalesce(sum(l."baseDebit" - l."baseCredit"), 0) FROM "JournalLine" l JOIN'
                          ' "JournalEntry" e ON e.id = l."journalEntryId" WHERE l."accountId" = %s AND e.status::text ='
                          ' \'posted\'', closed[0][1]))
        extra.append(f"drawer ledger {drawer} = counted {closed[0][0]} (after {d.ctx.get('banked', 0)} dropped and"
                     f" banked)")
        if money(drawer) != money(closed[0][0]):
            errs.append("drawer ledger balance != counted cash")
    if d.sql1('SELECT count(*) FROM "InvoiceItem" WHERE "lineKind" = \'service_charge\' AND "invoiceId" IN (SELECT'
              ' id FROM "Invoice" WHERE "cashSessionId" = %s)', sid) != "0":
        sc_sql = ('SELECT coalesce(sum(l."baseCredit" - l."baseDebit"), 0) FROM "JournalLine" l JOIN "JournalEntry" e'
                  ' ON e.id = l."journalEntryId" JOIN "Account" a ON a.id = l."accountId" WHERE a.code = \'4150\' AND')
        gl_sales = D(d.sql1(sc_sql + ' e."sourceType" = \'pos_invoice\' AND e."sourceId" IN (SELECT id FROM'
                            ' "Invoice" WHERE "cashSessionId" = %s)', sid))
        gl_refunds = D(d.sql1(sc_sql + ' e."sourceType" = \'pos_refund\' AND e."sourceId" IN (SELECT id FROM'
                              ' "PosRefund" WHERE "invoiceId" IN (SELECT id FROM "Invoice" WHERE "cashSessionId" = %s))',
                              sid))
        lines4150 = D(d.sql1('SELECT coalesce(sum(subtotal), 0) FROM "InvoiceItem" WHERE "lineKind" ='
                             ' \'service_charge\' AND "invoiceId" IN (SELECT id FROM "Invoice" WHERE'
                             ' "cashSessionId" = %s)', sid))
        refunded = D(d.sql1('SELECT coalesce(sum(round(subtotal * "refundedQty")), 0) FROM "InvoiceItem" WHERE'
                            ' "lineKind" = \'service_charge\' AND "invoiceId" IN (SELECT id FROM "Invoice" WHERE'
                            ' "cashSessionId" = %s)', sid))
        zsc = D(str(((z or {}).get("totals") or {}).get("serviceChargeTotal") or 0))
        extra.append(f"service charge: invoice lines={lines4150} = GL Cr 4150 on sales {gl_sales} = Z {zsc}; refunded"
                     f" {refunded} = GL Dr 4150 on refunds {-gl_refunds}")
        if not (gl_sales == lines4150 == zsc) or -gl_refunds != refunded:
            errs.append("service charge GL 4150 / invoice lines / Z disagree")
    if d.sql1('SELECT count(*) FROM "PosTip" WHERE "cashSessionId" = %s', sid) != "0":
        coll = D(d.sql1('SELECT coalesce(sum(amount), 0) FROM "PosTip" WHERE "cashSessionId" = %s AND kind = \'tip\'',
                        sid))
        paid = D(d.sql1('SELECT coalesce(sum(amount), 0) FROM "PosTip" WHERE "cashSessionId" = %s AND kind ='
                        ' \'payout\'', sid))
        net2190 = D(d.sql1('SELECT coalesce(sum(l."baseCredit" - l."baseDebit"), 0) FROM "JournalLine" l JOIN'
                           ' "JournalEntry" e ON e.id = l."journalEntryId" JOIN "Account" a ON a.id = l."accountId"'
                           ' WHERE a.code = \'2190\' AND ((e."sourceType" = \'cash_movement\' AND e."sourceId" IN'
                           ' (SELECT "cashMovementId" FROM "PosTip" WHERE "cashSessionId" = %s)) OR (e."sourceType" ='
                           ' \'pos_tip\' AND e."sourceId" IN (SELECT id FROM "PosTip" WHERE "cashSessionId" = %s)))',
                           sid, sid))
        zt = (z or {}).get("totals") or {}
        extra.append(f"tips: collected={coll} paid out={paid} 2190 net={net2190} Z collected/paid/outstanding="
                     f"{zt.get('tipsCollected')}/{zt.get('tipsPaidOut')}/{zt.get('tipsOutstanding')}")
        if (coll != D(str(zt.get("tipsCollected") or 0)) or paid != D(str(zt.get("tipsPaidOut") or 0))
                or net2190 != coll - paid or D(str(zt.get("tipsOutstanding") or 0)) != coll - paid):
            errs.append("tips GL 2190 / PosTip / Z disagree")
    ev = ("; ".join(extra) + "; " if extra else "") + (
          f"invoices={len(inv)} GL ok={n_ok}; invoices total={inv_total} allocated={alloc} payments={paid_total}; "
          f"print jobs unresolved={len(bad)}; dead letters={len(dl)}")
    if errs:
        raise Fail("; ".join(errs) + " | " + ev)
    return ev


MANUAL = [
    ("2.3", "paper: the Kitchen paper KOT is legible and lists the soup only (fake printers only prove bytes arrive)"),
    ("2.4", "the terminal's red print banner and toast 'Kitchen ticket queued, not printed yet' (browser)"),
    ("2.6", "the waiter terminal shows 'Ready: T101 …' (browser badge)"),
    ("3.1-3.2", "a browser till with the network unplugged keeps the cart and queued sales across a reload"),
    ("3.4", "a new web build during the shift shows 'An update is ready' and never reloads mid-sale"),
    ("4", "the Android 'Kitchen print relay' and tools/print-relay printing on a real printer"),
    ("5", "a real load balancer pinning T1 and the KDS to different replicas"),
]


def main():
    import faulthandler
    import signal
    faulthandler.register(signal.SIGUSR1, all_threads=True)  # kill -USR1 <pid> dumps every thread's stack
    if len(sys.argv) > 1 and sys.argv[1] == "serve-printer":
        return serve_printer(sys.argv[2:])
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--confirm", required=True)
    ap.add_argument("--steps", help="comma list of step numbers (default: all)")
    ap.add_argument("--base", default=os.environ.get("ERP_BASE", "http://127.0.0.1:3001/api/v1"))
    ap.add_argument("--seed-state", default=STATE_FILE)
    ap.add_argument("--psql")
    ap.add_argument("--printer-dir")
    ap.add_argument("--kitchen-down")
    ap.add_argument("--kitchen-up")
    ap.add_argument("--kitchen-address", default="127.0.0.1:9101")
    ap.add_argument("--slow-printer")
    ap.add_argument("--api-restart")
    ap.add_argument("--replica2")
    ap.add_argument("--replica2-start")
    ap.add_argument("--replica2-stop")
    ap.add_argument("--cashier-email", help="the till user (default sarah@demo.test)")
    ap.add_argument("--waiter2-email", help="the second waiter (default peter.okello@demo.test); needs the Waiter"
                                              " role and pos:void (the Supervisor role), or §2.11 and §7.2 fail 403")
    ap.add_argument("--ingredient", help="product id used as the tracked steak's recipe ingredient (§2.11)")
    ap.add_argument("--i-know-this-is-not-production", action="store_true", dest="not_prod")
    args = ap.parse_args()
    if args.confirm != ORG:
        raise SystemExit(f"Pass --confirm {ORG} to run the drill against tenant {ORG}.")
    for url in filter(None, [args.base, args.replica2]):
        u = urlparse(url)
        if (u.hostname not in ("127.0.0.1", "localhost") or (u.port or 80) == 3001) and not args.not_prod:
            raise SystemExit(f"Refusing {url}: the drill writes sales, voids and shift closes. Use a non-production "
                             "stack on loopback (not port 3001), or pass --i-know-this-is-not-production.")
    password = os.environ.get("DRILL_PASSWORD")
    if not password:
        raise SystemExit("Set DRILL_PASSWORD (the drill users' password).")
    if args.cashier_email:
        USERS["cashier"] = args.cashier_email
    if args.waiter2_email:
        USERS["waiter2"] = args.waiter2_email
    global DRILL_STATE_FILE, TOKEN_FILE
    here = os.path.dirname(os.path.abspath(args.seed_state))
    DRILL_STATE_FILE = os.path.join(here, f"drill-state.{ORG}.json")
    TOKEN_FILE = os.path.join(here, f".drill-tokens.{ORG}.json")
    d = Drill(args)
    d.tokens = Tokens(args.base, password)
    for role in USERS:
        d.tokens.get(role)
    wanted = set(args.steps.split(",")) if args.steps else None
    order = ["0", "2.1", "2.2", "2.3", "2.4", "2.6", "2.11", "7.1", "2.7", "2.8", "2.9", "2.10", "7.2", "2.12", "2.13",
             "3", "4", "2.5", "5", "7.3", "2.14", "6"]
    byn = {n: (n, t, f) for n, t, f in STEPS}
    fails = 0
    for n in order:
        num, title, fn = byn[n]
        if wanted and num not in wanted and num != "0":
            continue
        t0 = time.time()
        try:
            ev = fn(d)
            res = "PASS"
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
        log(f"[{res}] §{num} {title} ({time.time() - t0:.1f}s)\n        {ev}")
    try:
        back = _unpark_service_charge(d)
        if back:
            log(f"service charge put back: enabled={back.get('enabled')} percent={back.get('percent')}")
    except Exception as e:  # never lose the run's result over the restore; the state file still holds the original
        fails += 1
        log(f"[FAIL] the organisation's service charge was NOT put back: {e!r}")
    for s in ("sse_kds", "sse_waiter"):
        if d.ctx.get(s):
            d.ctx[s].close()
    log("\nManual (needs a person or hardware):")
    for num, why in MANUAL:
        log(f"[SKIP(manual)] §{num} {why}")
    log(f"\n{sum(1 for r in d.results if r[1] == 'PASS')} passed, {fails} failed, "
        f"{sum(1 for r in d.results if r[1] == 'SKIP')} skipped")
    sys.stdout.flush()
    os._exit(1 if fails else 0)  # SSE reader threads may still block in a read


if __name__ == "__main__":
    main()
