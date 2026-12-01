"""NVR playback adapters and their credentials, kept on this box only (AI-3, ADR-S102).

An NVR is known by a local **alias** (``front-nvr``), configured with ``lp-edge nvr add``; the ERP never sends an
address or a URL, only an alias, a channel and a time range. Each adapter

* builds the RTSP playback address of a channel and time range (:meth:`NvrAdapter.playback_url`). The address
  never carries the user name or password: those come separately (:attr:`NvrAdapter.auth`) for the RTSP client;
* checks the NVR (:meth:`NvrAdapter.check`) through an HTTP session that can be replaced (tests never touch a
  network), answering an :class:`NvrStatus` (``auth_failed``, ``timeout``, ``unreachable``, ``bad_response``...).

Built in: ``hikvision`` (ISAPI), ``dahua`` (CGI) and ``generic`` (an RTSP template). Every host is checked against
the camera subnets. They are tested against simulated devices only; real NVR validation awaits the pilot site.

Credentials live in ``<data>/nvr.yaml`` (mode 0600). Passwords are sealed with AES-256-GCM
(:class:`~lp_edge.crypto.Cipher`) under ``<data>/keys/nvr.key`` (0600, created on first use), with the alias as
associated data so a sealed password cannot be moved to another alias.
"""

from __future__ import annotations

import base64
import binascii
import re
import threading
import xml.etree.ElementTree as ET  # noqa: S405 - DOCTYPE/ENTITY are refused before parsing
from dataclasses import dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Protocol
from urllib.parse import urlsplit

import yaml

from lp_edge.crypto import Cipher, IntegrityError, load_or_create_key
from lp_edge.files import write_private
from lp_edge.network import AllowList
from lp_edge.streams import check_alias

KINDS = ("hikvision", "dahua", "generic")
SEALED_PREFIX = "enc:v1:"
MAX_CHANNEL = 512
MAX_BODY_BYTES = 262_144
DEFAULT_TIMEOUT = 10.0

_LABEL = r"[A-Za-z0-9][A-Za-z0-9-]{0,62}"
_HOST = re.compile(rf"^(?:{_LABEL}(?:\.{_LABEL})*|\[?[0-9A-Fa-f:.]+\]?)$")
_UNSAFE_XML = re.compile(rb"<!\s*(DOCTYPE|ENTITY)", re.IGNORECASE)


class NvrError(ValueError):
    """An NVR that cannot be configured or used as asked."""


@dataclass(frozen=True)
class NvrAuth:
    """What the RTSP client (or the HTTP check) authenticates with. Never part of a URL, never printed."""

    username: str
    password: str = field(repr=False)


@dataclass(frozen=True)
class NvrStatus:
    ok: bool
    reason: str | None = None
    model: str | None = None
    serial: str | None = None
    firmware: str | None = None


class NvrAdapter(Protocol):
    kind: str
    host: str
    auth: NvrAuth | None

    def playback_url(self, channel: int, start: datetime, end: datetime) -> str:
        """The RTSP playback address of ``channel`` from ``start`` to ``end``, without credentials."""
        ...

    def check(self, session: Any, timeout: float = DEFAULT_TIMEOUT) -> NvrStatus:
        """Whether the NVR answers and accepts the credentials."""
        ...


# -- helpers ---------------------------------------------------------------------------------------------------------


def check_host(host: str, allow: AllowList) -> str:
    host = (host or "").strip()
    if not host or not _HOST.match(host):
        raise NvrError("the NVR host must be an IP address or a host name (no scheme, port, path or user)")
    return allow.check(host.strip("[]"), "the NVR host")


def _url_host(host: str) -> str:
    return f"[{host}]" if ":" in host else host


def _channel(channel: int) -> int:
    if isinstance(channel, bool) or not isinstance(channel, int) or not 1 <= channel <= MAX_CHANNEL:
        raise NvrError(f"the channel must be a number from 1 to {MAX_CHANNEL}")
    return channel


def _range(start: datetime, end: datetime) -> tuple[datetime, datetime]:
    if start.tzinfo is None or end.tzinfo is None:
        raise NvrError("playback times must carry a time zone")
    start, end = start.astimezone(UTC), end.astimezone(UTC)
    if end <= start:
        raise NvrError("the playback end is not after its start")
    return start, end


def _digest_auth(auth: NvrAuth | None) -> Any:
    if auth is None:
        return None
    from requests.auth import HTTPDigestAuth  # noqa: PLC0415

    return HTTPDigestAuth(auth.username, auth.password)


def _http_get(session: Any, url: str, auth: NvrAuth | None, timeout: float) -> tuple[NvrStatus | None, bytes]:
    """GET ``url``; a failed status (or None and the body)."""
    import requests  # noqa: PLC0415

    try:
        response = session.request("GET", url, auth=_digest_auth(auth), timeout=timeout, allow_redirects=False)
    except requests.Timeout:
        return NvrStatus(ok=False, reason="timeout"), b""
    except (requests.RequestException, OSError):
        return NvrStatus(ok=False, reason="unreachable"), b""
    status = int(getattr(response, "status_code", 0))
    if status == 401:
        return NvrStatus(ok=False, reason="auth_failed"), b""
    if status == 403:
        return NvrStatus(ok=False, reason="forbidden"), b""
    if not 200 <= status < 300:
        return NvrStatus(ok=False, reason=f"http_{status}"), b""
    body = getattr(response, "content", None)
    if body is None:
        body = str(getattr(response, "text", "") or "").encode("utf-8")
    if len(body) > MAX_BODY_BYTES:
        return NvrStatus(ok=False, reason="bad_response"), b""
    return None, bytes(body)


def _xml_fields(body: bytes, names: tuple[str, ...]) -> dict[str, str] | None:
    if b"\x00" in body or _UNSAFE_XML.search(body):
        return None
    try:
        root = ET.fromstring(body)  # noqa: S314 - checked above: no DTD, no entities
    except ET.ParseError:
        return None
    found: dict[str, str] = {}
    for element in root.iter():
        name = element.tag.rsplit("}", 1)[-1]
        if name in names and name not in found and element.text and element.text.strip():
            found[name] = element.text.strip()[:200]
    return found


# -- adapters --------------------------------------------------------------------------------------------------------


class _Base:
    kind = ""

    def __init__(
        self,
        host: str,
        allow: AllowList,
        auth: NvrAuth | None = None,
        *,
        rtsp_port: int = 554,
        http_port: int | None = None,
        https: bool = False,
    ) -> None:
        self.host = check_host(host, allow)
        self.auth = auth
        self.rtsp_port = _port(rtsp_port)
        self.https = https
        self.http_port = _port(http_port) if http_port is not None else (443 if https else 80)

    def _http(self, path: str) -> str:
        scheme = "https" if self.https else "http"
        default = 443 if self.https else 80
        port = "" if self.http_port == default else f":{self.http_port}"
        return f"{scheme}://{_url_host(self.host)}{port}{path}"

    def _rtsp(self, path: str) -> str:
        return f"rtsp://{_url_host(self.host)}:{self.rtsp_port}{path}"


def _port(port: int | None) -> int:
    if isinstance(port, bool) or not isinstance(port, int) or not 1 <= port <= 65535:
        raise NvrError("a port is a number from 1 to 65535")
    return port


class HikvisionIsapi(_Base):
    """Hikvision NVRs: RTSP ``/Streaming/tracks/<channel>01`` playback, ``/ISAPI/System/deviceInfo`` check."""

    kind = "hikvision"

    def playback_url(self, channel: int, start: datetime, end: datetime) -> str:
        start, end = _range(start, end)
        fmt = "%Y%m%dT%H%M%SZ"
        return self._rtsp(
            f"/Streaming/tracks/{_channel(channel)}01?starttime={start.strftime(fmt)}&endtime={end.strftime(fmt)}"
        )

    def check(self, session: Any, timeout: float = DEFAULT_TIMEOUT) -> NvrStatus:
        failed, body = _http_get(session, self._http("/ISAPI/System/deviceInfo"), self.auth, timeout)
        if failed is not None:
            return failed
        fields = _xml_fields(body, ("model", "serialNumber", "firmwareVersion"))
        if fields is None:
            return NvrStatus(ok=False, reason="bad_response")
        return NvrStatus(ok=True, model=fields.get("model"), serial=fields.get("serialNumber"),
                         firmware=fields.get("firmwareVersion"))


class DahuaPlayback(_Base):
    """Dahua NVRs: RTSP ``/cam/playback`` playback, ``magicBox.cgi?action=getSystemInfo`` check."""

    kind = "dahua"

    def playback_url(self, channel: int, start: datetime, end: datetime) -> str:
        start, end = _range(start, end)
        fmt = "%Y_%m_%d_%H_%M_%S"
        return self._rtsp(
            f"/cam/playback?channel={_channel(channel)}&starttime={start.strftime(fmt)}&endtime={end.strftime(fmt)}"
        )

    def check(self, session: Any, timeout: float = DEFAULT_TIMEOUT) -> NvrStatus:
        failed, body = _http_get(session, self._http("/cgi-bin/magicBox.cgi?action=getSystemInfo"), self.auth, timeout)
        if failed is not None:
            return failed
        try:
            text = body.decode("utf-8")
        except UnicodeDecodeError:
            return NvrStatus(ok=False, reason="bad_response")
        values: dict[str, str] = {}
        for line in text.splitlines():
            key, sep, value = line.partition("=")
            if sep and key.strip():
                values[key.strip()] = value.strip()[:200]
        if not values:
            return NvrStatus(ok=False, reason="bad_response")
        return NvrStatus(ok=True, model=values.get("deviceType") or values.get("updateSerial"),
                         serial=values.get("serialNumber"), firmware=values.get("hardwareVersion"))


class GenericRtspPlayback(_Base):
    """Any recorder with an RTSP playback address: a template with ``{host}``, ``{channel}``, ``{start}``, ``{end}``.

    Times are UTC, formatted with ``time_format`` (strftime). The template must not carry a user name or password,
    and its host must be the NVR's host.
    """

    kind = "generic"

    def __init__(
        self,
        host: str,
        allow: AllowList,
        auth: NvrAuth | None = None,
        *,
        template: str,
        time_format: str = "%Y%m%dT%H%M%SZ",
        **kwargs: Any,
    ) -> None:
        super().__init__(host, allow, auth, **kwargs)
        self.template = (template or "").strip()
        self.time_format = time_format or "%Y%m%dT%H%M%SZ"
        sample = self._format(1, "20270101T000000Z", "20270101T000100Z")
        try:
            parts = urlsplit(sample)
            sample_host = parts.hostname
        except ValueError as exc:
            raise NvrError("the template is not a URL") from exc
        if parts.scheme.lower() not in ("rtsp", "rtsps"):
            raise NvrError("the template must start with rtsp:// or rtsps://")
        if parts.username or parts.password:
            raise NvrError("the template must not contain a user name or password; use --user")
        if (sample_host or "").lower() != self.host.lower():
            raise NvrError("the template's host must be the NVR host (use {host})")

    def _format(self, channel: int, start: str, end: str) -> str:
        try:
            return self.template.format(host=_url_host(self.host), channel=channel, start=start, end=end)
        except (KeyError, IndexError, ValueError) as exc:
            raise NvrError("the template may only use {host}, {channel}, {start} and {end}") from exc

    def playback_url(self, channel: int, start: datetime, end: datetime) -> str:
        start, end = _range(start, end)
        return self._format(_channel(channel), start.strftime(self.time_format), end.strftime(self.time_format))

    def check(self, session: Any, timeout: float = DEFAULT_TIMEOUT) -> NvrStatus:
        return NvrStatus(ok=False, reason="check_not_supported")


# -- configuration ---------------------------------------------------------------------------------------------------


@dataclass(frozen=True)
class NvrEntry:
    """One configured NVR. ``password`` is the sealed form, never the password."""

    alias: str
    kind: str
    host: str
    username: str | None = None
    password: str | None = field(default=None, repr=False)
    template: str | None = None
    time_format: str | None = None
    rtsp_port: int = 554
    http_port: int | None = None
    https: bool = False

    def as_dict(self) -> dict[str, Any]:
        data: dict[str, Any] = {"kind": self.kind, "host": self.host, "rtspPort": self.rtsp_port}
        for key, value in (("username", self.username), ("password", self.password), ("template", self.template),
                           ("timeFormat", self.time_format), ("httpPort", self.http_port)):
            if value is not None:
                data[key] = value
        if self.https:
            data["https"] = True
        return data

    @classmethod
    def parse(cls, alias: str, data: dict[str, Any]) -> NvrEntry:
        kind = str(data.get("kind") or "")
        if kind not in KINDS:
            raise NvrError("kind must be one of " + ", ".join(KINDS))
        http_port = data.get("httpPort")
        return cls(
            alias=check_alias(alias),
            kind=kind,
            host=str(data.get("host") or ""),
            username=str(data["username"]) if data.get("username") else None,
            password=str(data["password"]) if data.get("password") else None,
            template=str(data["template"]) if data.get("template") else None,
            time_format=str(data["timeFormat"]) if data.get("timeFormat") else None,
            rtsp_port=int(data.get("rtspPort") or 554),
            http_port=int(http_port) if http_port else None,
            https=bool(data.get("https")),
        )


def build_adapter(entry: NvrEntry, allow: AllowList, auth: NvrAuth | None) -> NvrAdapter:
    common: dict[str, Any] = {"rtsp_port": entry.rtsp_port, "http_port": entry.http_port, "https": entry.https}
    if entry.kind == "hikvision":
        return HikvisionIsapi(entry.host, allow, auth, **common)
    if entry.kind == "dahua":
        return DahuaPlayback(entry.host, allow, auth, **common)
    if entry.kind == "generic":
        if not entry.template:
            raise NvrError("a generic NVR needs --template")
        return GenericRtspPlayback(entry.host, allow, auth, template=entry.template,
                                   time_format=entry.time_format or "%Y%m%dT%H%M%SZ", **common)
    raise NvrError("kind must be one of " + ", ".join(KINDS))


class NvrRegistry:
    """``<data>/nvr.yaml``: NVRs by alias, passwords sealed under ``<data>/keys/nvr.key``."""

    def __init__(self, path: Path, key_path: Path, allow: AllowList) -> None:
        self._path = path
        self._key_path = key_path
        self._allow = allow
        self._lock = threading.Lock()
        self._cipher: Cipher | None = None

    def _seal(self, alias: str, password: str) -> str:
        blob = self._key().seal(password.encode("utf-8"), aad=_aad(alias))
        return SEALED_PREFIX + base64.b64encode(blob).decode("ascii")

    def _open(self, alias: str, sealed: str) -> str:
        if not sealed.startswith(SEALED_PREFIX):
            raise NvrError(f"the password of {alias} is not sealed; set it again with `lp-edge nvr rotate-password`")
        try:
            blob = base64.b64decode(sealed[len(SEALED_PREFIX):], validate=True)
            return self._key().open(blob, aad=_aad(alias)).decode("utf-8")
        except (binascii.Error, ValueError, IntegrityError) as exc:
            raise NvrError(f"the password of {alias} cannot be opened with this box's key") from exc

    def _key(self) -> Cipher:
        if self._cipher is None:
            self._cipher = Cipher(load_or_create_key(self._key_path))
        return self._cipher

    def entries(self) -> list[NvrEntry]:
        with self._lock:
            entries = self._read()
        return [entries[alias] for alias in sorted(entries)]

    def get(self, alias: str) -> NvrEntry | None:
        with self._lock:
            return self._read().get(alias)

    def add(self, entry: NvrEntry, password: str | None) -> NvrEntry:
        check_alias(entry.alias)
        if entry.kind in ("hikvision", "dahua") and not entry.username:
            raise NvrError(f"a {entry.kind} NVR needs --user")
        if password is not None and not password:
            raise NvrError("the password is empty")
        sealed = self._seal(entry.alias, password) if password else None
        entry = NvrEntry(**{**entry.__dict__, "password": sealed})
        build_adapter(entry, self._allow, None)  # validates host, template and ports before anything is saved
        with self._lock:
            entries = self._read()
            entries[entry.alias] = entry
            self._write(entries)
        return entry

    def rotate_password(self, alias: str, password: str) -> None:
        if not password:
            raise NvrError("the password is empty")
        with self._lock:
            entries = self._read()
            if alias not in entries:
                raise NvrError(f"no NVR {alias}")
            entries[alias] = NvrEntry(**{**entries[alias].__dict__, "password": self._seal(alias, password)})
            self._write(entries)

    def remove(self, alias: str) -> bool:
        with self._lock:
            entries = self._read()
            if entries.pop(alias, None) is None:
                return False
            self._write(entries)
            return True

    def adapter(self, alias: str) -> NvrAdapter:
        """The adapter of ``alias``, with its password opened. The only way the ERP names an NVR is by alias."""
        entry = self.get(alias)
        if entry is None:
            raise NvrError(f"no NVR {alias}")
        auth = None
        if entry.username:
            auth = NvrAuth(entry.username, self._open(alias, entry.password) if entry.password else "")
        return build_adapter(entry, self._allow, auth)

    def _read(self) -> dict[str, NvrEntry]:
        try:
            raw = yaml.safe_load(self._path.read_text(encoding="utf-8")) or {}
        except FileNotFoundError:
            return {}
        items = raw.get("nvrs") if isinstance(raw, dict) else None
        entries: dict[str, NvrEntry] = {}
        for alias, data in (items or {}).items():
            if isinstance(data, dict):
                try:
                    entries[str(alias)] = NvrEntry.parse(str(alias), data)
                except (ValueError, TypeError):
                    continue
        return entries

    def _write(self, entries: dict[str, NvrEntry]) -> None:
        header = "# NVRs of this box. Passwords are sealed with keys/nvr.key. Managed with `lp-edge nvr`.\n"
        body = yaml.safe_dump({"nvrs": {a: e.as_dict() for a, e in sorted(entries.items())}},
                              default_flow_style=False, sort_keys=True)
        write_private(self._path, (header + body).encode("utf-8"))


def _aad(alias: str) -> bytes:
    return b"lp-edge:nvr:" + alias.encode("utf-8")


def describe(entry: NvrEntry) -> str:
    """What may be printed about an NVR: never the user name, the password or its sealed form."""
    credentials = "credentials stored" if entry.password else ("user only" if entry.username else "no credentials")
    return f"{entry.alias}\t{entry.kind}\t{entry.host}\t{credentials}"
