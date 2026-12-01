"""An authenticated local page of recent alerts, for staff on site while the ERP is out of reach (AI-3, ADR-S102).

The agent keeps the last alerts in memory (:class:`AlertRing`): gaps (a camera without a usable picture) and
observations its profiles flagged with a clip. ``GET /`` shows them as HTML, ``GET /alerts.json`` as JSON, with the
number of observations still waiting to be sent. Nothing on the page is a camera address or a secret.

* It listens on 127.0.0.1 by default (``LP_EDGE_ALERTS_BIND``), or on an address inside the camera subnets; a
  wildcard (0.0.0.0, ::) or public address is refused. ``LP_EDGE_ALERTS_PORT`` turns it on (0, the default: off).
* Every request needs the page token (``<data>/keys/alerts.token``, mode 0600, made at enrolment or on first start):
  ``Authorization: Bearer <token>``, or ``?token=<token>`` once, which answers a redirect setting an HttpOnly,
  SameSite=Strict session cookie (so the token leaves the address bar). Tokens are compared in constant time.
* Everything shown is HTML-escaped, and the page forbids scripts, frames and referrers.
"""

from __future__ import annotations

import hmac
import html
import ipaddress
import json
import logging
import secrets
import threading
import time
from collections import deque
from collections.abc import Callable
from http.cookies import CookieError, SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, urlsplit

from lp_edge.events import GAP, Observation
from lp_edge.files import write_private
from lp_edge.network import AllowList

log = logging.getLogger(__name__)

DEFAULT_BIND = "127.0.0.1"
COOKIE = "lp_edge_alerts"
SESSION_SECONDS = 12 * 3600
MAX_SESSIONS = 64
MAX_ALERTS = 200
SECURITY_HEADERS = {
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Referrer-Policy": "no-referrer",
    "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'",
}


class BindRefused(ValueError):
    """An address the alert page must not listen on."""


def is_alert(observation: Observation) -> bool:
    """A gap, or an observation flagged with a clip, is worth a look on site."""
    return observation.type == GAP or observation.clip is not None


class AlertRing:
    """The most recent alerts, newest first, at most ``size`` of them (memory only)."""

    def __init__(self, size: int = MAX_ALERTS) -> None:
        self._items: deque[dict[str, Any]] = deque(maxlen=size)
        self._lock = threading.Lock()

    def add(self, event: dict[str, Any]) -> None:
        """Keep what the page shows of a ledger event: no address, no secret."""
        payload = event.get("payload") or {}
        item = {
            "eventId": event.get("eventId"),
            "type": event.get("type"),
            "occurredAt": event.get("occurredAt"),
            "zoneId": event.get("deviceId"),
            "cameraId": payload.get("cameraId"),
            "status": event.get("observationStatus"),
            "reason": payload.get("reason"),
            "clipId": payload.get("clipId"),
        }
        with self._lock:
            self._items.appendleft(item)

    def items(self) -> list[dict[str, Any]]:
        with self._lock:
            return list(self._items)


def load_or_create_token(path: Path) -> str:
    """The page token in ``path`` (0600), made when it is missing."""
    try:
        token = path.read_text(encoding="ascii").strip()
        if len(token) >= 32:
            return token
    except (FileNotFoundError, UnicodeDecodeError):
        pass
    token = secrets.token_urlsafe(32)
    write_private(path, token.encode("ascii") + b"\n")
    return token


def check_bind(bind: str, allow: AllowList) -> str:
    """``bind`` when the page may listen there: loopback, or an address inside the camera subnets."""
    try:
        address = ipaddress.ip_address(bind.strip())
    except ValueError as exc:
        raise BindRefused("the alert page binds to an IP address, such as 127.0.0.1") from exc
    if address.is_unspecified:
        raise BindRefused("the alert page never listens on every interface (0.0.0.0 or ::)")
    if address.is_loopback:
        return str(address)
    if address.is_global or not allow.address_allowed(address):
        raise BindRefused("the alert page listens on 127.0.0.1 or on an address inside the camera subnets only")
    return str(address)


def render_html(alerts: list[dict[str, Any]], status: dict[str, Any]) -> str:
    """The page; every value is escaped."""

    def cell(value: Any) -> str:
        return f"<td>{html.escape('' if value is None else str(value), quote=True)}</td>"

    rows = "".join(
        "<tr>" + "".join(cell(a.get(k)) for k in ("occurredAt", "type", "zoneId", "cameraId", "status", "reason"))
        + "</tr>"
        for a in alerts
    ) or '<tr><td colspan="6">No alerts since the agent started.</td></tr>'
    facts = "".join(
        f"<li>{html.escape(str(key))}: {html.escape(str(value))}</li>" for key, value in sorted(status.items())
    )
    return (
        "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        "<title>lp-edge alerts</title>"
        "<style>body{font:14px system-ui,sans-serif;margin:16px;color:#111;background:#fff}"
        "table{border-collapse:collapse;width:100%}td,th{border-bottom:1px solid #ddd;padding:4px 6px;"
        "text-align:left}th{background:#f4f4f4}</style></head><body>"
        "<h1>Recent alerts on this box</h1>"
        f"<ul>{facts}</ul>"
        "<table><thead><tr><th>When (UTC)</th><th>Type</th><th>Zone</th><th>Camera</th><th>Status</th>"
        f"<th>Reason</th></tr></thead><tbody>{rows}</tbody></table></body></html>"
    )


class LocalAlertServer:
    def __init__(
        self,
        port: int,
        token: str,
        alerts: Callable[[], list[dict[str, Any]]],
        *,
        allow: AllowList,
        bind: str = DEFAULT_BIND,
        status: Callable[[], dict[str, Any]] | None = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        if len(token) < 32:
            raise ValueError("the alert page token is too short")
        self._bind = check_bind(bind, allow)
        self._port = port
        self._token = token.encode("utf-8")
        self._alerts = alerts
        self._status = status or (lambda: {})
        self._clock = clock
        self._sessions: dict[str, float] = {}
        self._lock = threading.Lock()
        self._server: ThreadingHTTPServer | None = None
        self._thread: threading.Thread | None = None

    @property
    def port(self) -> int:
        return self._server.server_address[1] if self._server else self._port

    @property
    def bind(self) -> str:
        return self._bind

    # -- authentication ----------------------------------------------------------------------------------------------

    def token_ok(self, token: str | None) -> bool:
        return bool(token) and hmac.compare_digest(token.encode("utf-8"), self._token)

    def new_session(self) -> str:
        session = secrets.token_urlsafe(32)
        now = self._clock()
        with self._lock:
            self._sessions = {s: exp for s, exp in self._sessions.items() if exp > now}
            while len(self._sessions) >= MAX_SESSIONS:
                self._sessions.pop(min(self._sessions, key=self._sessions.__getitem__))
            self._sessions[session] = now + SESSION_SECONDS
        return session

    def session_ok(self, session: str | None) -> bool:
        if not session:
            return False
        now = self._clock()
        with self._lock:
            for known, expires in self._sessions.items():
                if hmac.compare_digest(known.encode("utf-8"), session.encode("utf-8")) and expires > now:
                    return True
        return False

    # -- serving -----------------------------------------------------------------------------------------------------

    def start(self) -> None:
        server = self

        class Handler(BaseHTTPRequestHandler):
            server_version = "lp-edge"
            sys_version = ""

            def do_GET(self) -> None:  # noqa: N802 - http.server API
                try:
                    self._get()
                except Exception:  # noqa: BLE001
                    log.exception("alert page failed")
                    self._send(500, "text/plain; charset=utf-8", b"internal error")

            def _get(self) -> None:
                parts = urlsplit(self.path)
                if parts.path not in ("/", "/alerts.json"):
                    self._send(404, "text/plain; charset=utf-8", b"not found")
                    return
                query = parse_qs(parts.query)
                if "token" in query:
                    if server.token_ok(query["token"][0]):
                        cookie = (f"{COOKIE}={server.new_session()}; HttpOnly; SameSite=Strict; Path=/; "
                                  f"Max-Age={SESSION_SECONDS}")
                        self._send(303, "text/plain; charset=utf-8", b"", {"Location": parts.path,
                                                                            "Set-Cookie": cookie})
                    else:
                        self._unauthorized()
                    return
                if not self._authorized():
                    self._unauthorized()
                    return
                alerts, status = server._alerts(), server._status()
                if parts.path == "/alerts.json":
                    body = json.dumps({"alerts": alerts, "status": status}, default=str).encode("utf-8")
                    self._send(200, "application/json", body)
                else:
                    self._send(200, "text/html; charset=utf-8", render_html(alerts, status).encode("utf-8"))

            def _authorized(self) -> bool:
                header = self.headers.get("Authorization") or ""
                scheme, _, value = header.partition(" ")
                if scheme.lower() == "bearer" and server.token_ok(value.strip()):
                    return True
                try:
                    cookie = SimpleCookie(self.headers.get("Cookie") or "")
                except CookieError:
                    return False
                morsel = cookie.get(COOKIE)
                return server.session_ok(morsel.value if morsel else None)

            def _unauthorized(self) -> None:
                self._send(401, "text/plain; charset=utf-8", b"a token is required",
                           {"WWW-Authenticate": 'Bearer realm="lp-edge"'})

            def _send(self, code: int, content_type: str, body: bytes, extra: dict[str, str] | None = None) -> None:
                self.send_response(code)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(body)))
                for name, value in {**SECURITY_HEADERS, **(extra or {})}.items():
                    self.send_header(name, value)
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002 - never log the token
                pass

        family_server = ThreadingHTTPServer
        if ":" in self._bind:
            import socket  # noqa: PLC0415

            class _V6(ThreadingHTTPServer):
                address_family = socket.AF_INET6

            family_server = _V6
        self._server = family_server((self._bind, self._port), Handler)
        self._server.daemon_threads = True
        self._thread = threading.Thread(target=self._server.serve_forever, name="alerts", daemon=True)
        self._thread.start()
        log.info("local alert page on http://%s:%d/ (token in the keys directory)", self._bind, self.port)

    def stop(self) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
            self._server = None
