"""API client for the Liquor Store demo company: guarded target, per-user logins, idempotency keys, state file."""
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import date, timedelta
from urllib.parse import urlencode, urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
BASE = os.environ.get("ERP_BASE", "http://127.0.0.1:3001/api/v1")
ORG = os.environ.get("LIQUOR_ORG", "LIQUOR")
PASSWORD = os.environ.get("LIQUOR_PASSWORD", "")
IMAGES = os.path.join(HERE, "images")
STATE_FILE = os.path.join(HERE, f"state.{ORG}.json")
STATE = json.load(open(STATE_FILE)) if os.path.exists(STATE_FILE) else {}


def save():
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(STATE, f, indent=1, sort_keys=True)
    os.replace(tmp, STATE_FILE)


def ids(kind):
    return STATE.setdefault(kind, {})


def done(step):
    return step in STATE.setdefault("done", [])


def mark(step):
    STATE.setdefault("done", []).append(step)
    save()


def day(offset):
    return (date.today() + timedelta(days=offset)).isoformat()


def log(*a):
    print(*a, file=sys.stdout, flush=True)


def guard(argv):
    if urlparse(BASE).hostname not in ("localhost", "127.0.0.1"):
        raise SystemExit(f"Refusing non-local target {BASE}. Run on the server itself.")
    if len(argv) < 3 or argv[1] != "--confirm" or argv[2] != ORG:
        raise SystemExit(f"Pass --confirm {ORG} [steps...] to write to tenant {ORG} on {BASE}.")
    if len(PASSWORD) < 10:
        raise SystemExit("Set LIQUOR_PASSWORD (10+ characters): the demo users' password.")


class ApiError(Exception):
    def __init__(self, method, path, status, body):
        super().__init__(f"{method} {path} -> {status}: {str(body)[:900]}")
        self.status, self.body = status, body


def rows(data):
    if isinstance(data, list):
        return data
    if not isinstance(data, dict):
        return []
    for k in ("data", "rows", "items", "results"):
        if isinstance(data.get(k), list):
            return data[k]
    return []


class Api:
    """One signed-in user. Writes carry an Idempotency-Key derived from the call, so a re-run replays."""

    def __init__(self, email=None):
        self.email, self.token, self.user = email, None, {}

    def login(self):
        """Access tokens live 15 minutes and login is limited to 10 per 5 minutes, so tokens are reused for 10."""
        path = os.path.join(HERE, f".tokens.{ORG}.json")
        cache = json.load(open(path)) if os.path.exists(path) else {}
        hit = cache.get(self.email)
        if hit and time.time() - hit["at"] < 600:
            self.token, self.user = hit["token"], hit["user"]
            return self
        res = self.call("POST", "/auth/login", {"organizationCode": ORG, "email": self.email, "password": PASSWORD})
        self.token, self.user = res["accessToken"], res.get("user") or {}
        cache[self.email] = {"token": self.token, "user": self.user, "at": time.time()}
        with open(path, "w") as f:
            json.dump(cache, f)
        os.chmod(path, 0o600)
        return self

    def call(self, method, path, body=None, params=None, key=None, raw=None, ctype="application/json"):
        url = BASE + path + ("?" + urlencode({k: v for k, v in params.items() if v is not None}) if params else "")
        data = raw if raw is not None else (None if body is None else json.dumps(body).encode())
        req = urllib.request.Request(url, data=data, method=method)
        req.add_header("Content-Type", ctype)
        req.add_header("Accept", "application/json")
        if self.token:
            req.add_header("Authorization", "Bearer " + self.token)
        if method != "GET" and raw is None and path != "/auth/login":
            seed = f"{ORG}|{self.email}|" + (key or (method + path + json.dumps(body, sort_keys=True, default=str)))
            req.add_header("Idempotency-Key", "liquor-" + hashlib.sha1(seed.encode()).hexdigest()[:32])
        elif raw is not None:
            req.add_header("Idempotency-Key", str(uuid.uuid4()))
        for attempt in range(8):
            try:
                with urllib.request.urlopen(req, timeout=180) as r:
                    txt = r.read().decode()
                    return json.loads(txt) if txt else None
            except urllib.error.HTTPError as e:
                txt = e.read().decode()
                if e.code == 429 and attempt < 7:
                    wait = int(e.headers.get("Retry-After") or e.headers.get("Retry-After-default") or 30)
                    log(f"  rate limited, waiting {wait + 2} s")
                    time.sleep(min(wait + 2, 330))
                    continue
                try:
                    body_out = json.loads(txt)
                except ValueError:
                    body_out = txt
                raise ApiError(method, path, e.code, body_out)

    def get(self, path, **params):
        return self.call("GET", path, params=params or None)

    def post(self, path, body=None, key=None):
        return self.call("POST", path, body if body is not None else {}, key=key)

    def put(self, path, body):
        return self.call("PUT", path, body)

    def patch(self, path, body):
        return self.call("PATCH", path, body)

    def upload(self, path, owner="product"):
        b = uuid.uuid4().hex
        name = os.path.basename(path)
        body = b"".join([
            f'--{b}\r\nContent-Disposition: form-data; name="ownerType"\r\n\r\n{owner}\r\n'.encode(),
            f'--{b}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
            f'Content-Type: image/jpeg\r\n\r\n'.encode(), open(path, "rb").read(), f"\r\n--{b}--\r\n".encode()])
        return self.call("POST", "/files/upload", raw=body, ctype=f"multipart/form-data; boundary={b}")
