"""Which camera-side addresses this box may talk to (AI-3, ADR-S102).

Discovery probes, NVR adapters and stream addresses typed on the command line only reach hosts inside the
**camera subnets** (``LP_EDGE_CAMERA_SUBNETS``, comma-separated CIDRs). Left empty, only the RFC 1918 private ranges
are allowed. A public address is never allowed: a configured subnet must itself be a private range.

A host name is resolved through a resolver that can be replaced (tests never touch DNS); every address it resolves to
must be allowed, so a name that resolves to one private and one public address is refused.
"""

from __future__ import annotations

import ipaddress
import socket
from collections.abc import Callable, Iterable
from urllib.parse import urlsplit

IpNetwork = ipaddress.IPv4Network | ipaddress.IPv6Network
IpAddress = ipaddress.IPv4Address | ipaddress.IPv6Address
Resolver = Callable[[str], list[str]]

#: RFC 1918: what is allowed when no camera subnet is configured.
RFC1918: tuple[IpNetwork, ...] = (
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
)


class NetworkNotAllowed(ValueError):
    """A host outside the camera subnets."""


def system_resolver(host: str) -> list[str]:
    """The addresses ``host`` resolves to, from the operating system."""
    try:
        infos = socket.getaddrinfo(host, None, proto=socket.IPPROTO_TCP)
    except (OSError, UnicodeError):
        return []
    return sorted({str(info[4][0]) for info in infos})


def parse_subnets(values: Iterable[str]) -> tuple[IpNetwork, ...]:
    """CIDRs as networks; :class:`ValueError` for a malformed or non-private one."""
    networks: list[IpNetwork] = []
    for raw in values:
        text = raw.strip()
        if not text:
            continue
        try:
            network = ipaddress.ip_network(text, strict=False)
        except ValueError as exc:
            raise ValueError(f"camera subnet {text!r} is not a CIDR such as 192.168.1.0/24") from exc
        if not network.is_private or network.is_global or network.network_address.is_unspecified:
            raise ValueError(f"camera subnet {text} is not a private range")
        networks.append(network)
    return tuple(networks)


def _literal(host: str) -> IpAddress | None:
    try:
        return ipaddress.ip_address(host.strip("[]"))
    except ValueError:
        return None


class AllowList:
    """The camera subnets of this box."""

    def __init__(self, subnets: Iterable[str] = (), resolver: Resolver | None = None) -> None:
        self.subnets = parse_subnets(subnets)
        self._networks = self.subnets or RFC1918
        self._resolver = resolver or system_resolver

    def address_allowed(self, address: IpAddress) -> bool:
        if address.is_unspecified or address.is_multicast or address.is_global:
            return False
        if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped is not None:
            address = address.ipv4_mapped
        return any(address.version == net.version and address in net for net in self._networks)

    def allowed(self, host: str | None) -> bool:
        """True when ``host`` (an address or a name) lies inside the camera subnets."""
        if not host or not host.strip():
            return False
        host = host.strip()
        literal = _literal(host)
        if literal is not None:
            return self.address_allowed(literal)
        addresses = [_literal(a) for a in self._resolver(host)]
        if not addresses or any(a is None for a in addresses):
            return False
        return all(self.address_allowed(a) for a in addresses if a is not None)

    def check(self, host: str | None, what: str = "the address") -> str:
        """``host`` when it is allowed, else :class:`NetworkNotAllowed` with a message an installer can act on."""
        if not self.allowed(host):
            ranges = ", ".join(str(n) for n in self._networks)
            raise NetworkNotAllowed(
                f"{what} is outside the camera subnets ({ranges}); set LP_EDGE_CAMERA_SUBNETS to allow it"
            )
        return str(host).strip()

    def check_url(self, url: str, what: str = "the address") -> str:
        """``url`` when its host is allowed. A ``file:`` address (a recording on this box) needs no network."""
        parts = urlsplit(url.strip())
        if parts.scheme.lower() == "file":
            return url
        try:
            host = parts.hostname
        except ValueError:
            host = None
        self.check(host, what)
        return url


def network_allowed(host: str | None, subnets: Iterable[str] = (), resolver: Resolver | None = None) -> bool:
    """True when ``host`` lies inside ``subnets`` (empty: the RFC 1918 ranges). Public addresses never do."""
    return AllowList(subnets, resolver).allowed(host)
