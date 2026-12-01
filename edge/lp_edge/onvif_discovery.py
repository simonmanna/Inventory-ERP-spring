"""ONVIF WS-Discovery: find the cameras and recorders on the camera subnets (AI-3, ADR-S102).

A ``Probe`` for ``dn:NetworkVideoTransmitter`` is sent (by default to the WS-Discovery multicast group
239.255.255.250:3702) and every ``ProbeMatch`` answered within the timeout is read into a :class:`DiscoveredDevice`.
Only devices whose service addresses (``XAddrs``) lie inside the camera subnets are kept; addresses outside them are
dropped, and a device left with none is dropped. A device answering twice is listed once.

Answers come from the local network and are untrusted: one with a DOCTYPE or ENTITY declaration (an XML external
entity or entity-expansion attack), a NUL byte (a non-UTF-8 encoding hiding one), or more than 64 KiB is ignored.
Discovery only lists devices; nothing is sent to the ERP, and nothing is saved until an installer adds a stream or
an NVR by hand.
"""

from __future__ import annotations

import logging
import re
import socket
import time
import uuid
import xml.etree.ElementTree as ET  # noqa: S405 - DOCTYPE/ENTITY are refused before parsing
from collections.abc import Iterable
from dataclasses import dataclass
from typing import Protocol
from urllib.parse import unquote, urlsplit

from lp_edge.network import AllowList, NetworkNotAllowed

log = logging.getLogger(__name__)

MULTICAST_GROUP = "239.255.255.250"
PORT = 3702
MAX_RESPONSE_BYTES = 65_536
MAX_DEVICES = 1024

NS_SOAP = "http://www.w3.org/2003/05/soap-envelope"
NS_WSA = "http://schemas.xmlsoap.org/ws/2004/08/addressing"
NS_WSD = "http://schemas.xmlsoap.org/ws/2005/04/discovery"
NS_DN = "http://www.onvif.org/ver10/network/wsdl"
PROBE_ACTION = NS_WSD + "/Probe"
TO_DISCOVERY = "urn:schemas-xmlsoap-org:ws:2005:04:discovery"

_SCOPE_PREFIX = "onvif://www.onvif.org/"
_UNSAFE_XML = re.compile(rb"<!\s*(DOCTYPE|ENTITY)", re.IGNORECASE)


@dataclass(frozen=True)
class DiscoveredDevice:
    """One device that answered the probe."""

    address: str  # endpoint reference, e.g. urn:uuid:...
    xaddrs: tuple[str, ...]  # service URLs inside the camera subnets
    scopes: tuple[str, ...]
    name: str | None = None
    hardware: str | None = None


class Transport(Protocol):
    """Sends one datagram and collects the answers: ``[(data, (host, port)), ...]``."""

    def exchange(self, message: bytes, target: tuple[str, int], timeout: float) -> list[tuple[bytes, tuple[str, int]]]:
        ...


class UdpTransport:
    """A UDP socket: send the probe once, read answers until ``timeout`` seconds have passed."""

    def __init__(self, ttl: int = 1) -> None:
        self._ttl = ttl

    def exchange(self, message: bytes, target: tuple[str, int], timeout: float) -> list[tuple[bytes, tuple[str, int]]]:
        answers: list[tuple[bytes, tuple[str, int]]] = []
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP) as sock:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, self._ttl)
            sock.sendto(message, target)
            deadline = time.monotonic() + timeout
            while len(answers) < MAX_DEVICES:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                sock.settimeout(remaining)
                try:
                    data, sender = sock.recvfrom(MAX_RESPONSE_BYTES + 1)
                except TimeoutError:
                    break
                except OSError as exc:
                    log.debug("discovery receive failed: %s", type(exc).__name__)
                    break
                answers.append((data, (str(sender[0]), int(sender[1]))))
        return answers


def probe_message(message_id: str | None = None) -> bytes:
    """A WS-Discovery Probe for ONVIF network video transmitters."""
    message_id = message_id or f"urn:uuid:{uuid.uuid4()}"
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        f'<s:Envelope xmlns:s="{NS_SOAP}" xmlns:a="{NS_WSA}" xmlns:d="{NS_WSD}" xmlns:dn="{NS_DN}">'
        "<s:Header>"
        f"<a:Action s:mustUnderstand=\"1\">{PROBE_ACTION}</a:Action>"
        f"<a:MessageID>{message_id}</a:MessageID>"
        "<a:ReplyTo><a:Address>http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous</a:Address></a:ReplyTo>"
        f"<a:To s:mustUnderstand=\"1\">{TO_DISCOVERY}</a:To>"
        "</s:Header>"
        "<s:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></s:Body>"
        "</s:Envelope>"
    ).encode("utf-8")


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def _printable(value: str) -> str:
    """``value`` with control characters as spaces (answers are printed on an installer's terminal)."""
    return "".join(ch if ch.isprintable() else " " for ch in value)[:8192]


def _child_text(element: ET.Element, *path: str) -> str | None:
    """The text of the descendant reached by local names ``path`` (namespaces ignored: vendors vary)."""
    current: ET.Element | None = element
    for name in path:
        if current is None:
            return None
        current = next((child for child in current if _local(child.tag) == name), None)
    if current is None or current.text is None:
        return None
    return _printable(current.text).strip() or None


def _scope_value(scopes: Iterable[str], kind: str) -> str | None:
    prefix = f"{_SCOPE_PREFIX}{kind}/"
    for scope in scopes:
        if scope.lower().startswith(prefix):
            value = "".join(ch for ch in unquote(scope[len(prefix):]) if ch.isprintable()).strip()
            if value:
                return value[:200]
    return None


def parse_probe_matches(data: bytes) -> list[DiscoveredDevice]:
    """The devices in one ProbeMatches answer (no allow-list applied). An unsafe or malformed answer gives none."""
    if len(data) > MAX_RESPONSE_BYTES or b"\x00" in data or _UNSAFE_XML.search(data):
        log.warning("a discovery answer was ignored: it is too large or declares a DOCTYPE/ENTITY")
        return []
    try:
        root = ET.fromstring(data)  # noqa: S314 - checked above: no DTD, no entities
    except ET.ParseError:
        log.debug("a discovery answer is not XML")
        return []
    devices: list[DiscoveredDevice] = []
    for match in root.iter():
        if _local(match.tag) != "ProbeMatch":
            continue
        address = _child_text(match, "EndpointReference", "Address")
        if not address:
            continue
        xaddrs = tuple((_child_text(match, "XAddrs") or "").split())
        scopes = tuple((_child_text(match, "Scopes") or "").split())
        devices.append(
            DiscoveredDevice(
                address=address,
                xaddrs=xaddrs,
                scopes=scopes,
                name=_scope_value(scopes, "name"),
                hardware=_scope_value(scopes, "hardware"),
            )
        )
    return devices


def _xaddr_allowed(xaddr: str, allow: AllowList) -> bool:
    try:
        parts = urlsplit(xaddr)
        return parts.scheme.lower() in ("http", "https") and allow.allowed(parts.hostname)
    except ValueError:
        return False


def discover(
    allow: AllowList,
    *,
    transport: Transport | None = None,
    timeout: float = 3.0,
    target: str | None = None,
) -> list[DiscoveredDevice]:
    """Probe for ONVIF devices and list those inside the camera subnets, sorted by name then address.

    ``target`` probes one host by unicast instead of the multicast group; it must lie inside the camera subnets.
    Answers from a sender outside them are ignored.
    """
    if target is not None:
        destination = (allow.check(target, "the discovery target"), PORT)
    else:
        destination = (MULTICAST_GROUP, PORT)
    transport = transport or UdpTransport()
    found: dict[str, DiscoveredDevice] = {}
    for data, sender in transport.exchange(probe_message(), destination, timeout):
        if not allow.allowed(sender[0]):
            log.info("a discovery answer from outside the camera subnets was ignored")
            continue
        for device in parse_probe_matches(data):
            xaddrs = tuple(x for x in device.xaddrs if _xaddr_allowed(x, allow))
            if not xaddrs:
                continue
            if device.address in found:
                previous = found[device.address]
                xaddrs = tuple(dict.fromkeys(previous.xaddrs + xaddrs))
            found[device.address] = DiscoveredDevice(device.address, xaddrs, device.scopes, device.name,
                                                     device.hardware)
    return sorted(found.values(), key=lambda d: ((d.name or "").lower(), d.address))


__all__ = [
    "DiscoveredDevice",
    "NetworkNotAllowed",
    "Transport",
    "UdpTransport",
    "discover",
    "parse_probe_matches",
    "probe_message",
]
