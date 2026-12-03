"""AI-3: the authenticated local alert page, and the detector model on every vision event."""

import json
import stat
import urllib.error
import urllib.request

import pytest
from fakes import T0
from test_agent import agents, make_agent  # noqa: F401 - the fixture is used by name

from lp_edge.events import GAP, ClipPlan, Observation, envelope, validate
from lp_edge.local_alerts import AlertRing, BindRefused, LocalAlertServer, check_bind, load_or_create_token
from lp_edge.network import AllowList

TOKEN = "t" * 43


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def get(url, headers=None):
    opener = urllib.request.build_opener(NoRedirect)
    request = urllib.request.Request(url, headers=headers or {})
    try:
        with opener.open(request, timeout=5) as response:
            return response.status, dict(response.headers), response.read().decode()
    except urllib.error.HTTPError as exc:
        return exc.code, dict(exc.headers), exc.read().decode()


@pytest.fixture
def page():
    ring = AlertRing()
    ring.add({"eventId": "e1", "type": "vision.gap", "occurredAt": "2027-01-15T08:00:00.000Z",
              "deviceId": "<script>alert(1)</script>", "observationStatus": "unavailable",
              "payload": {"cameraId": "cam-1", "reason": "stream_lost", "from": "x", "to": "y"}})
    server = LocalAlertServer(0, TOKEN, ring.items, allow=AllowList(), status=lambda: {"unsentObservations": 3})
    server.start()
    yield f"http://127.0.0.1:{server.port}"
    server.stop()


def test_requests_without_or_with_a_wrong_token_are_refused(page):
    assert get(page + "/")[0] == 401
    assert get(page + "/alerts.json", {"Authorization": "Bearer wrong"})[0] == 401
    assert get(page + "/?token=wrong")[0] == 401
    assert get(page + "/", {"Cookie": "lp_edge_alerts=forged"})[0] == 401
    assert get(page + "/nothing", {"Authorization": f"Bearer {TOKEN}"})[0] == 404


def test_a_bearer_token_opens_the_json_and_the_escaped_page(page):
    status, headers, body = get(page + "/alerts.json", {"Authorization": f"Bearer {TOKEN}"})
    assert status == 200 and headers["Cache-Control"] == "no-store"
    data = json.loads(body)
    assert data["status"] == {"unsentObservations": 3}
    assert data["alerts"][0]["reason"] == "stream_lost"
    status, headers, body = get(page + "/", {"Authorization": f"Bearer {TOKEN}"})
    assert status == 200 and "default-src 'none'" in headers["Content-Security-Policy"]
    assert "<script>" not in body and "&lt;script&gt;alert(1)&lt;/script&gt;" in body


def test_the_query_token_is_exchanged_for_an_http_only_cookie(page):
    status, headers, _ = get(page + f"/?token={TOKEN}")
    assert status == 303 and headers["Location"] == "/"
    cookie = headers["Set-Cookie"]
    assert "HttpOnly" in cookie and "SameSite=Strict" in cookie and TOKEN not in cookie
    session = cookie.split(";", 1)[0]
    assert get(page + "/", {"Cookie": session})[0] == 200


def test_wildcard_and_public_binds_are_refused():
    allow = AllowList()
    assert check_bind("127.0.0.1", allow) == "127.0.0.1"
    assert check_bind("::1", allow) == "::1"
    assert check_bind("192.168.1.10", allow) == "192.168.1.10"
    for bad in ("0.0.0.0", "::", "8.8.8.8", "localhost", "192.168.1.10/24"):
        with pytest.raises(BindRefused):
            check_bind(bad, allow)
    with pytest.raises(BindRefused):
        check_bind("192.168.1.10", AllowList(["10.0.0.0/8"]))
    with pytest.raises(BindRefused):
        LocalAlertServer(0, TOKEN, list, allow=allow, bind="0.0.0.0")


def test_the_token_is_private_and_stable(tmp_path):
    path = tmp_path / "keys" / "alerts.token"
    token = load_or_create_token(path)
    assert len(token) >= 32 and stat.S_IMODE(path.stat().st_mode) == 0o600
    assert load_or_create_token(path) == token


# -- model version on vision events ----------------------------------------------------------------------------------


class FakeDetector:
    version = "people-2027.01"
    classes = ("person",)

    def detect(self, frame):
        return []


def test_vision_events_carry_the_loaded_model(tmp_path, agents):  # noqa: F811
    agent = make_agent(tmp_path)
    agents.append(agent)
    agent.refresh_config()
    agent.emit("cam-1", [Observation("vision.occupancy", "zone-2", "cam-1", T0, {"count": 1}, 0.9)])
    [without] = [item.body for item in agent.outbox.batch()]
    assert "model" not in without["payload"]
    agent._set_detector(FakeDetector(), "yolox")
    assert agent.model_identity() == {"version": "people-2027.01", "detector": "yolox"}
    agent.emit("cam-1", [
        Observation("vision.occupancy", "zone-2", "cam-1", T0 + 1, {"count": 2}, 0.9),
        Observation(GAP, "zone-2", "cam-1", T0 + 2, {"from": "2027-01-15T08:00:02.000Z",
                                                     "to": "2027-01-15T08:00:03.000Z", "reason": "stream_lost"},
                    1.0, status="unavailable"),
        Observation("vision.dwell", "zone-2", "cam-1", T0 + 3, {"class": "person",
                                                                "startedAt": "2027-01-15T08:00:00.000Z",
                                                                "endedAt": "2027-01-15T08:00:03.000Z"},
                    0.8, clip=ClipPlan("clip-1", T0, T0 + 3)),
    ])
    events = [item.body for item in agent.outbox.batch()][1:]
    assert [e["payload"]["model"] for e in events] == [{"version": "people-2027.01", "detector": "yolox"}] * 3
    # the gap and the clip-flagged dwell are alerts for the local page; the plain occupancy is not
    assert [a["type"] for a in agent.alerts.items()] == ["vision.dwell", "vision.gap"]


def test_validate_accepts_the_model_object_and_refuses_bad_ones():
    base = {"cameraId": "cam-1", "count": 1}
    validate("vision.occupancy", {**base, "model": {"version": "v1", "detector": "yolox"}})
    validate("vision.occupancy", {**base, "model": {"version": "v1"}})
    for bad in ("v1", {"detector": "yolox"}, {"version": 3}, {"version": "v1", "extra": "x"}, {"version": ""}):
        with pytest.raises(ValueError):
            validate("vision.occupancy", {**base, "model": bad})
    event = envelope(Observation("vision.occupancy", "z", "cam-1", T0, {"count": 1}), agent_id="a", branch_id="b",
                     model={"version": "v1", "detector": "yolox"})
    assert event["payload"]["model"] == {"version": "v1", "detector": "yolox"}
