"""AI-3: the camera-subnet allow-list and ONVIF WS-Discovery against a simulated network."""

import pytest

from lp_edge.network import AllowList, NetworkNotAllowed, network_allowed, parse_subnets
from lp_edge.onvif_discovery import MULTICAST_GROUP, PORT, discover, parse_probe_matches, probe_message
from lp_edge.settings import Settings


def resolver(table):
    return lambda host: table.get(host, [])


# -- allow-list ------------------------------------------------------------------------------------------------------


def test_without_subnets_only_rfc1918_is_allowed():
    for host in ("10.1.2.3", "172.16.0.9", "172.31.255.1", "192.168.1.20"):
        assert network_allowed(host)
    for host in ("8.8.8.8", "1.1.1.1", "172.32.0.1", "127.0.0.1", "0.0.0.0", "239.255.255.250", "", None,
                 "2001:4860:4860::8888", "::ffff:8.8.8.8"):
        assert not network_allowed(host)
    assert network_allowed("::ffff:192.168.1.5")


def test_configured_subnets_replace_the_default():
    allow = AllowList(["192.168.50.0/24"])
    assert allow.allowed("192.168.50.7")
    assert not allow.allowed("192.168.1.7")
    assert not allow.allowed("10.0.0.1")
    with pytest.raises(NetworkNotAllowed, match="LP_EDGE_CAMERA_SUBNETS"):
        allow.check("10.0.0.1", "the NVR host")


def test_public_or_malformed_subnets_are_refused():
    for bad in ("0.0.0.0/0", "8.8.8.0/24", "not-a-cidr", "192.168.1.0/33"):
        with pytest.raises(ValueError):
            parse_subnets([bad])
    with pytest.raises(ValueError, match="LP_EDGE_CAMERA_SUBNETS"):
        Settings.from_env({"LP_EDGE_DATA_DIR": "/tmp/x", "LP_EDGE_TMP_DIR": "/tmp/x",
                           "LP_EDGE_CAMERA_SUBNETS": "0.0.0.0/0"})
    settings = Settings.from_env({"LP_EDGE_DATA_DIR": "/tmp/x", "LP_EDGE_TMP_DIR": "/tmp/x",
                                  "LP_EDGE_CAMERA_SUBNETS": "10.20.0.0/16, 192.168.7.0/24"})
    assert settings.camera_subnets == ("10.20.0.0/16", "192.168.7.0/24")
    assert settings.allow_list().allowed("10.20.3.4") and not settings.allow_list().allowed("10.21.3.4")


def test_hostnames_resolve_through_the_injected_resolver_and_all_addresses_must_be_allowed():
    table = {"nvr.local": ["192.168.1.30"], "mixed.example": ["192.168.1.31", "93.184.216.34"],
             "public.example": ["93.184.216.34"]}
    allow = AllowList(resolver=resolver(table))
    assert allow.allowed("nvr.local")
    assert not allow.allowed("mixed.example")
    assert not allow.allowed("public.example")
    assert not allow.allowed("unknown.local")
    assert allow.check_url("rtsp://u:p@nvr.local:554/x") == "rtsp://u:p@nvr.local:554/x"
    assert allow.check_url("file:///var/lib/lp-edge/sample.mp4")
    with pytest.raises(NetworkNotAllowed):
        allow.check_url("rtsp://public.example/stream")


# -- WS-Discovery ----------------------------------------------------------------------------------------------------


def probe_match(address, xaddrs, scopes):
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<SOAP-ENV:Envelope xmlns:SOAP-ENV="http://www.w3.org/2003/05/soap-envelope"
  xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing"
  xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery">
 <SOAP-ENV:Header>
  <wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</wsa:Action>
 </SOAP-ENV:Header>
 <SOAP-ENV:Body><d:ProbeMatches><d:ProbeMatch>
  <wsa:EndpointReference><wsa:Address>{address}</wsa:Address></wsa:EndpointReference>
  <d:Types>dn:NetworkVideoTransmitter</d:Types>
  <d:Scopes>{scopes}</d:Scopes>
  <d:XAddrs>{xaddrs}</d:XAddrs>
  <d:MetadataVersion>1</d:MetadataVersion>
 </d:ProbeMatch></d:ProbeMatches></SOAP-ENV:Body></SOAP-ENV:Envelope>""".encode()


CAM_SCOPES = ("onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/Front%20Door "
              "onvif://www.onvif.org/hardware/DS-2CD2143G2-I onvif://www.onvif.org/location/country/uganda")


class FakeTransport:
    def __init__(self, answers):
        self.answers = answers
        self.sent = []

    def exchange(self, message, target, timeout):
        self.sent.append((message, target, timeout))
        return self.answers


def test_the_probe_asks_for_network_video_transmitters():
    message = probe_message("urn:uuid:1").decode()
    assert "dn:NetworkVideoTransmitter" in message and "urn:uuid:1" in message
    assert "http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe" in message


def test_probe_matches_are_parsed_deduplicated_and_filtered():
    cam = probe_match("urn:uuid:cam-1", "http://192.168.1.20/onvif/device_service", CAM_SCOPES)
    again = probe_match("urn:uuid:cam-1", "http://192.168.1.20/onvif/device_service http://[fe80::1]/onvif",
                        CAM_SCOPES)
    outside = probe_match("urn:uuid:cam-2", "http://8.8.8.8/onvif/device_service",
                          "onvif://www.onvif.org/name/Outside")
    mixed = probe_match("urn:uuid:nvr-1", "http://192.168.1.40/onvif/device_service http://203.0.113.9/onvif",
                        "onvif://www.onvif.org/name/NVR onvif://www.onvif.org/hardware/DHI-NVR4108")
    transport = FakeTransport([(cam, ("192.168.1.20", PORT)), (again, ("192.168.1.20", PORT)),
                               (outside, ("192.168.1.21", PORT)), (mixed, ("192.168.1.40", PORT)),
                               (cam, ("8.8.4.4", PORT)), (b"not xml", ("192.168.1.22", PORT))])
    devices = discover(AllowList(), transport=transport, timeout=0.5)
    assert transport.sent[0][1] == (MULTICAST_GROUP, PORT) and transport.sent[0][2] == 0.5
    assert [d.address for d in devices] == ["urn:uuid:cam-1", "urn:uuid:nvr-1"]
    front, nvr = devices
    assert front.name == "Front Door" and front.hardware == "DS-2CD2143G2-I"
    assert front.xaddrs == ("http://192.168.1.20/onvif/device_service",)
    assert nvr.xaddrs == ("http://192.168.1.40/onvif/device_service",)
    assert nvr.hardware == "DHI-NVR4108"


def test_a_unicast_target_must_be_inside_the_subnets():
    transport = FakeTransport([])
    assert discover(AllowList(), transport=transport, target="192.168.1.20") == []
    assert transport.sent[0][1] == ("192.168.1.20", PORT)
    with pytest.raises(NetworkNotAllowed):
        discover(AllowList(), transport=transport, target="8.8.8.8")


def test_doctype_and_entity_payloads_are_ignored():
    xxe = (b'<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>'
           + probe_match("urn:uuid:&xxe;", "http://192.168.1.20/onvif", "onvif://www.onvif.org/name/x")
           .split(b"?>", 1)[1])
    laughs = b'<!doctype lol [<!entity a "aaaa">]><x>&a;</x>'
    utf16 = probe_match("urn:uuid:u", "http://192.168.1.20/onvif", "").decode().encode("utf-16")
    assert parse_probe_matches(xxe) == []
    assert parse_probe_matches(laughs) == []
    assert parse_probe_matches(utf16) == []
    assert parse_probe_matches(b"x" * 70_000) == []
    transport = FakeTransport([(xxe, ("192.168.1.20", PORT))])
    assert discover(AllowList(), transport=transport) == []


def test_control_characters_in_names_are_removed():
    scopes = "onvif://www.onvif.org/name/Evil%1B%5B2JCam"
    [device] = parse_probe_matches(probe_match("urn:uuid:e", "http://192.168.1.20/onvif", scopes))
    assert device.name == "Evil[2JCam"
