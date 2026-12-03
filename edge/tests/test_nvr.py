"""AI-3: NVR playback adapters against simulated devices, sealed credentials and the ``lp-edge nvr`` commands."""

import io
import stat
import sys
from datetime import UTC, datetime, timedelta, timezone

import pytest
import requests
from fakes import FakeSession

from lp_edge import cli
from lp_edge.network import AllowList, NetworkNotAllowed
from lp_edge.nvr import (
    DahuaPlayback,
    GenericRtspPlayback,
    HikvisionIsapi,
    NvrAuth,
    NvrEntry,
    NvrError,
    NvrRegistry,
)

START = datetime(2027, 1, 15, 8, 0, 5, tzinfo=UTC)
END = START + timedelta(minutes=2)
ALLOW = AllowList()
AUTH = NvrAuth("viewer", "pa55word")


class Response:
    def __init__(self, status=200, content=b""):
        self.status_code = status
        self.content = content


def session(answer):
    def responder(method, url, kwargs):
        if isinstance(answer, BaseException):
            raise answer
        return answer

    return FakeSession(responder)


# -- URLs ------------------------------------------------------------------------------------------------------------


def test_hikvision_playback_url_is_utc_and_carries_no_credentials():
    nvr = HikvisionIsapi("192.168.1.40", ALLOW, AUTH)
    url = nvr.playback_url(3, START.astimezone(timezone(timedelta(hours=3))), END)
    assert url == ("rtsp://192.168.1.40:554/Streaming/tracks/301?starttime=20270115T080005Z"
                   "&endtime=20270115T080205Z")
    assert "viewer" not in url and "pa55word" not in url
    assert nvr.auth == AUTH and "pa55word" not in repr(nvr.auth)


def test_dahua_playback_url():
    nvr = DahuaPlayback("192.168.1.41", ALLOW, AUTH, rtsp_port=10554)
    assert nvr.playback_url(2, START, END) == (
        "rtsp://192.168.1.41:10554/cam/playback?channel=2&starttime=2027_01_15_08_00_05&endtime=2027_01_15_08_02_05")


def test_generic_template_and_its_checks():
    nvr = GenericRtspPlayback("192.168.1.42", ALLOW, AUTH,
                              template="rtsp://{host}:554/playback/ch{channel}?from={start}&to={end}",
                              time_format="%Y-%m-%dT%H:%M:%SZ")
    assert nvr.playback_url(1, START, END) == (
        "rtsp://192.168.1.42:554/playback/ch1?from=2027-01-15T08:00:05Z&to=2027-01-15T08:02:05Z")
    assert nvr.check(session(Response())).reason == "check_not_supported"
    for template in ("rtsp://user:pw@{host}/x", "rtsp://192.168.1.99/{channel}", "http://{host}/x",
                     "rtsp://{host}/{nope}"):
        with pytest.raises(NvrError):
            GenericRtspPlayback("192.168.1.42", ALLOW, template=template)


def test_bad_ranges_channels_and_hosts_are_refused():
    nvr = HikvisionIsapi("192.168.1.40", ALLOW, AUTH)
    with pytest.raises(NvrError):
        nvr.playback_url(1, END, START)
    with pytest.raises(NvrError):
        nvr.playback_url(1, START.replace(tzinfo=None), END.replace(tzinfo=None))
    for channel in (0, 513, True, "1"):
        with pytest.raises(NvrError):
            nvr.playback_url(channel, START, END)
    with pytest.raises(NetworkNotAllowed):
        HikvisionIsapi("8.8.8.8", ALLOW)
    for host in ("http://192.168.1.40", "u@192.168.1.40", "192.168.1.40/x", ""):
        with pytest.raises(ValueError):
            DahuaPlayback(host, ALLOW)


# -- checks ----------------------------------------------------------------------------------------------------------

DEVICE_INFO = b"""<?xml version="1.0" encoding="UTF-8"?>
<DeviceInfo version="2.0" xmlns="http://www.hikvision.com/ver20/XMLSchema">
<deviceName>NVR</deviceName><model>DS-7608NI-K2</model><serialNumber>DS-7608NI-K20820201234</serialNumber>
<firmwareVersion>V4.30.085</firmwareVersion></DeviceInfo>"""


def test_hikvision_check_uses_digest_auth_and_reads_model_and_serial():
    fake = session(Response(200, DEVICE_INFO))
    status = HikvisionIsapi("192.168.1.40", ALLOW, AUTH).check(fake, timeout=4)
    assert status.ok and status.model == "DS-7608NI-K2" and status.serial == "DS-7608NI-K20820201234"
    method, url, kwargs = fake.calls[0]
    assert (method, url) == ("GET", "http://192.168.1.40/ISAPI/System/deviceInfo")
    assert isinstance(kwargs["auth"], requests.auth.HTTPDigestAuth) and kwargs["timeout"] == 4
    assert kwargs["allow_redirects"] is False


def test_check_failures_are_classified():
    nvr = HikvisionIsapi("192.168.1.40", ALLOW, AUTH)
    assert nvr.check(session(Response(401))).reason == "auth_failed"
    assert nvr.check(session(Response(500))).reason == "http_500"
    assert nvr.check(session(requests.Timeout())).reason == "timeout"
    assert nvr.check(session(requests.ConnectionError())).reason == "unreachable"
    assert nvr.check(session(Response(200, b"<html>login</ht"))).reason == "bad_response"
    xxe = b'<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><DeviceInfo><model>&e;</model></DeviceInfo>'
    assert nvr.check(session(Response(200, xxe))).reason == "bad_response"


def test_dahua_check_reads_key_value_lines():
    fake = session(Response(200, b"deviceType=DHI-NVR4108HS\r\nhardwareVersion=1.00\r\nserialNumber=6J0123PAZ\r\n"))
    status = DahuaPlayback("192.168.1.41", ALLOW, AUTH, http_port=8080).check(fake)
    assert status.ok and status.model == "DHI-NVR4108HS" and status.serial == "6J0123PAZ"
    assert fake.calls[0][1] == "http://192.168.1.41:8080/cgi-bin/magicBox.cgi?action=getSystemInfo"
    assert DahuaPlayback("192.168.1.41", ALLOW, AUTH).check(session(Response(401))).reason == "auth_failed"
    assert DahuaPlayback("192.168.1.41", ALLOW, AUTH).check(session(Response(200, b"garbage"))).reason == \
        "bad_response"


# -- sealed credentials ----------------------------------------------------------------------------------------------


def test_passwords_are_sealed_and_rotation_changes_the_ciphertext(tmp_path):
    path, key = tmp_path / "nvr.yaml", tmp_path / "keys" / "nvr.key"
    registry = NvrRegistry(path, key, ALLOW)
    registry.add(NvrEntry("front-nvr", "hikvision", "192.168.1.40", username="viewer"), "pa55word")
    text = path.read_text()
    assert "pa55word" not in text and "enc:v1:" in text
    assert stat.S_IMODE(path.stat().st_mode) == 0o600 and stat.S_IMODE(key.stat().st_mode) == 0o600
    assert registry.adapter("front-nvr").auth == NvrAuth("viewer", "pa55word")
    sealed = registry.get("front-nvr").password
    registry.rotate_password("front-nvr", "n3w-pass")
    assert registry.get("front-nvr").password != sealed
    assert "n3w-pass" not in path.read_text()
    assert NvrRegistry(path, key, ALLOW).adapter("front-nvr").auth.password == "n3w-pass"
    # a sealed password moved to another alias does not open
    path.write_text(path.read_text().replace("front-nvr:", "other:"))
    with pytest.raises(NvrError, match="cannot be opened"):
        NvrRegistry(path, key, ALLOW).adapter("other")


def test_the_registry_refuses_hosts_outside_the_subnets_and_missing_users(tmp_path):
    registry = NvrRegistry(tmp_path / "nvr.yaml", tmp_path / "nvr.key", AllowList(["192.168.9.0/24"]))
    with pytest.raises(NetworkNotAllowed):
        registry.add(NvrEntry("a", "dahua", "192.168.1.41", username="u"), "p")
    with pytest.raises(NvrError, match="--user"):
        registry.add(NvrEntry("a", "dahua", "192.168.9.41"), None)
    assert not (tmp_path / "nvr.yaml").exists()


# -- command line ----------------------------------------------------------------------------------------------------


@pytest.fixture
def data_dir(tmp_path, monkeypatch):
    monkeypatch.setenv("LP_EDGE_DATA_DIR", str(tmp_path))
    monkeypatch.setenv("LP_EDGE_TMP_DIR", str(tmp_path / "tmp"))
    monkeypatch.delenv("LP_EDGE_CAMERA_SUBNETS", raising=False)
    return tmp_path


def test_nvr_commands(data_dir, monkeypatch, capsys):
    monkeypatch.setattr(sys, "stdin", io.StringIO("pa55word\n"))
    assert cli.main(["nvr", "add", "front-nvr", "--kind", "hikvision", "--host", "192.168.1.40", "--user", "viewer",
                     "--password-stdin"]) == 0
    assert "pa55word" not in (data_dir / "nvr.yaml").read_text()
    capsys.readouterr()
    assert cli.main(["nvr", "list"]) == 0
    out = capsys.readouterr().out
    assert "front-nvr\thikvision\t192.168.1.40\tcredentials stored" in out
    assert "pa55word" not in out and "viewer" not in out and "enc:v1" not in out

    seen = []

    def fake_session():
        def responder(method, url, kwargs):
            seen.append((url, kwargs["auth"].username, kwargs["auth"].password))
            return Response(200, DEVICE_INFO)

        return FakeSession(responder)

    monkeypatch.setattr(cli, "_http_session", fake_session)
    assert cli.main(["nvr", "check", "front-nvr"]) == 0
    assert "front-nvr: ok (model DS-7608NI-K2" in capsys.readouterr().out
    assert seen == [("http://192.168.1.40/ISAPI/System/deviceInfo", "viewer", "pa55word")]

    before = (data_dir / "nvr.yaml").read_text()
    monkeypatch.setattr(sys, "stdin", io.StringIO("n3w-pass\n"))
    assert cli.main(["nvr", "rotate-password", "front-nvr", "--password-stdin"]) == 0
    assert (data_dir / "nvr.yaml").read_text() != before
    assert cli.main(["nvr", "check", "front-nvr"]) == 0
    assert seen[-1][2] == "n3w-pass"

    monkeypatch.setattr(sys, "stdin", io.StringIO("x\n"))
    assert cli.main(["nvr", "add", "cloud", "--kind", "dahua", "--host", "8.8.8.8", "--user", "u",
                     "--password-stdin"]) == 2
    assert "camera subnets" in capsys.readouterr().err
    assert cli.main(["nvr", "check", "missing"]) == 2
    assert cli.main(["nvr", "remove", "front-nvr"]) == 0
    assert cli.main(["nvr", "remove", "front-nvr"]) == 1


def test_stream_addresses_outside_the_subnets_are_refused(data_dir, monkeypatch, capsys):
    monkeypatch.setattr(sys, "stdin", io.StringIO("rtsp://viewer:pw@203.0.113.5:554/stream1\n"))
    assert cli.main(["streams", "set", "till-1", "-"]) == 2
    assert "camera subnets" in capsys.readouterr().err
    assert not (data_dir / "streams.yaml").exists()
    monkeypatch.setenv("LP_EDGE_CAMERA_SUBNETS", "10.9.0.0/16")
    monkeypatch.setattr(sys, "stdin", io.StringIO("rtsp://viewer:pw@192.168.1.5:554/stream1\n"))
    assert cli.main(["streams", "set", "till-1", "-"]) == 2
    monkeypatch.setattr(sys, "stdin", io.StringIO("rtsp://viewer:pw@10.9.1.5:554/stream1\n"))
    assert cli.main(["streams", "set", "till-1", "-"]) == 0
