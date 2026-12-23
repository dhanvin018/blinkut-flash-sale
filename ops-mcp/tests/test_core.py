"""The copilot's evidence logic against fake Prometheus and Loki (no network)."""

import json
from datetime import datetime, timezone
from urllib.parse import parse_qs

import httpx

from blinkut_ops import core

NOW = datetime(2026, 12, 26, 15, 0, tzinfo=timezone.utc)  # 20:30 IST
SPIKE = datetime(2026, 12, 26, 14, 33, tzinfo=timezone.utc).timestamp()  # 20:03 IST


def series(metric: dict, points: list[tuple[float, float]]) -> dict:
    return {"metric": metric, "values": [[t, str(v)] for t, v in points]}


def fake_backends(inventory_down: bool) -> core.Backends:
    def handler(request: httpx.Request) -> httpx.Response:
        q = parse_qs(request.url.query.decode())
        if request.url.host == "prom" and request.url.path.endswith("/api/v1/query_range"):
            query, start = q["query"][0], float(q["start"][0])
            in_spike = start < SPIKE < float(q["end"][0])
            result = []
            if 'status=~"5.."' in query and inventory_down and in_spike:
                result = [series({"service": "checkout-service", "uri": "/api/checkout"},
                                 [(SPIKE - 60, 0.1), (SPIKE, 12.5), (SPIKE + 60, 3.0)])]
            elif "status=~\"4..\"" in query and in_spike:
                result = [series({"service": "inventory-service", "uri": "/api/cart/reserve", "status": "409"},
                                 [(SPIKE, 4.0)])]
            elif query.startswith("min by (instance) (up)"):
                result = [series({"instance": "inventory-service:8082"},
                                 [(SPIKE, 0.0 if (inventory_down and in_spike) else 1.0)])]
            return httpx.Response(200, json={"status": "success", "data": {"result": result}})
        if request.url.path.endswith("/loki/api/v1/query_range"):
            values = []
            if inventory_down:
                for i in range(30):
                    values.append([str(int((SPIKE + i) * 1e9)), json.dumps({
                        "level": "WARN", "correlation_id": f"req-{i}",
                        "message": f"checkout deferred reservation=0a1b2c3d-0000-0000-0000-00000000000{i % 10} "
                                   f"reason=inventory unreachable"})])
            return httpx.Response(200, json={"status": "success", "data": {"result": [
                {"stream": {"service": "checkout-service", "level": "WARN"}, "values": values}]}})
        return httpx.Response(404)

    return core.Backends("http://prom", "http://loki", httpx.Client(transport=httpx.MockTransport(handler)))


def test_parse_when_bare_time_is_today_in_ist_or_yesterday_if_future():
    assert core.parse_when("20:03", now=NOW) == datetime(2026, 12, 26, 14, 33, tzinfo=timezone.utc)
    assert core.parse_when("23:00", now=NOW).day == 25  # later than now → yesterday
    assert core.parse_when("2026-12-26T20:03:00+05:30") == datetime(2026, 12, 26, 14, 33, tzinfo=timezone.utc)


def test_normalize_groups_lines_that_differ_only_in_ids():
    a = core.normalize("order 3f2c1a9e-1111-2222-3333-444455556666 retry 3")
    b = core.normalize("order 00000000-0000-0000-0000-000000000000 retry 7")
    assert a == b == "order <id> retry <n>"


def test_inventory_outage_is_the_top_hypothesis_with_numbers():
    report = core.explain_spike(fake_backends(inventory_down=True), "20:03", now=NOW)
    top = report["hypotheses"][0]
    assert "inventory" in top["cause"] or "down" in top["cause"]
    causes = " | ".join(h["cause"] for h in report["hypotheses"])
    assert "checkout-service /api/checkout returned server errors" in report["symptom"][0]
    assert "inventory slow or unavailable" in causes
    assert report["metrics"]["http_5xx"]["checkout-service /api/checkout"]["peak"] == 12.5
    pattern = report["logs"]["top_patterns"][0]
    assert pattern["count"] == 30 and "<id>" in pattern["pattern"]
    assert len(pattern["examples"]) == 3  # correlation ids to trace


def test_quiet_window_says_so_instead_of_inventing_a_cause():
    report = core.explain_spike(fake_backends(inventory_down=False), "20:03", now=NOW)
    causes = [h["cause"] for h in report["hypotheses"]]
    assert all("inventory" not in c for c in causes)
    assert any("sold out" in c or "no anomaly" in c for c in causes)


def test_trace_request_strips_unsafe_characters_from_the_query():
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["q"] = parse_qs(request.url.query.decode())["query"][0]
        return httpx.Response(200, json={"data": {"result": []}})

    b = core.Backends("http://prom", "http://loki", httpx.Client(transport=httpx.MockTransport(handler)))
    core.trace_request(b, 'abc"} |= "x', NOW, NOW)
    assert seen["q"] == '{service=~".+"} |= "abcx"'
