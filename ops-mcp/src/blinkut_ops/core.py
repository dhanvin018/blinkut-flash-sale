"""Evidence gathering for incident questions (M7, DECISIONS #102).

The MCP client's model does the explaining; this module makes sure it explains from *evidence*:
it runs a fixed set of Prometheus and Loki queries around the time asked about, compares the spike
window with the window before it, groups error logs into patterns, and lists hypotheses that the
evidence supports, each with the numbers behind it. Pure functions over an httpx.Client, so the
tests can replace both backends.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from datetime import date, datetime, time, timedelta, timezone
from typing import Any
from zoneinfo import ZoneInfo

import httpx

UUID_RE = re.compile(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
NUM_RE = re.compile(r"\b\d+(\.\d+)?\b")


def parse_when(at: str, tz: str = "Asia/Kolkata", on: str | None = None, now: datetime | None = None) -> datetime:
    """'20:03' (today, or `on`, in tz), '2026-12-26 20:03', or full ISO-8601 → aware UTC datetime.
    A bare time later than now means yesterday: people ask about the past."""
    zone = ZoneInfo(tz)
    now = now or datetime.now(timezone.utc)
    text = at.strip()
    m = re.fullmatch(r"(\d{1,2}):(\d{2})(?::(\d{2}))?", text)
    if m:
        day = date.fromisoformat(on) if on else now.astimezone(zone).date()
        local = datetime.combine(day, time(int(m[1]), int(m[2]), int(m[3] or 0)), zone)
        if not on and local > now.astimezone(zone):
            local -= timedelta(days=1)
        return local.astimezone(timezone.utc)
    parsed = datetime.fromisoformat(text.replace(" ", "T"))
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=zone)
    return parsed.astimezone(timezone.utc)


def normalize(message: str) -> str:
    """Group log lines that differ only in ids and numbers."""
    return NUM_RE.sub("<n>", UUID_RE.sub("<id>", message)).strip()[:200]


@dataclass
class Backends:
    prometheus_url: str
    loki_url: str
    client: httpx.Client = field(default_factory=lambda: httpx.Client(timeout=10))

    # --- Prometheus -------------------------------------------------------------------------------
    def prom_range(self, query: str, start: datetime, end: datetime, step: str = "30s") -> list[dict]:
        r = self.client.get(f"{self.prometheus_url}/api/v1/query_range",
                            params={"query": query, "start": start.timestamp(), "end": end.timestamp(), "step": step})
        r.raise_for_status()
        return r.json()["data"]["result"]

    def prom_instant(self, query: str, at: datetime) -> list[dict]:
        r = self.client.get(f"{self.prometheus_url}/api/v1/query", params={"query": query, "time": at.timestamp()})
        r.raise_for_status()
        return r.json()["data"]["result"]

    # --- Loki ---------------------------------------------------------------------------------------
    def loki_range(self, query: str, start: datetime, end: datetime, limit: int = 500) -> list[dict]:
        r = self.client.get(f"{self.loki_url}/loki/api/v1/query_range",
                            params={"query": query, "start": int(start.timestamp() * 1e9),
                                    "end": int(end.timestamp() * 1e9), "limit": limit, "direction": "forward"})
        r.raise_for_status()
        lines = []
        for stream in r.json()["data"]["result"]:
            labels = stream.get("stream", {})
            for ts, line in stream.get("values", []):
                lines.append({"ts": int(ts), "labels": labels, "line": line})
        lines.sort(key=lambda x: x["ts"])
        return lines


def _series_stats(result: list[dict], label: str) -> dict[str, dict[str, float]]:
    """Per series: peak value, when, and average (values are rates, e.g. errors/s)."""
    out: dict[str, dict[str, float]] = {}
    for s in result:
        name = " ".join(f"{v}" for k, v in sorted(s["metric"].items()) if k in label.split(",")) or "all"
        vals = [(float(t), float(v)) for t, v in s.get("values", []) if v not in ("NaN", "+Inf", "-Inf")]
        if not vals:
            continue
        peak_t, peak_v = max(vals, key=lambda x: x[1])
        out[name] = {"peak": round(peak_v, 4), "peak_at": peak_t, "avg": round(sum(v for _, v in vals) / len(vals), 4)}
    return out


def _fmt_ts(epoch: float, tz: str) -> str:
    return datetime.fromtimestamp(epoch, timezone.utc).astimezone(ZoneInfo(tz)).strftime("%H:%M:%S")


def _parse_json_line(line: str) -> dict[str, Any]:
    import json
    try:
        return json.loads(line)
    except ValueError:
        return {"message": line}


# Queries the report always runs. Names are what the hypotheses below refer to.
QUERIES = {
    "http_5xx": 'sum by (service, uri) (rate(http_server_requests_seconds_count{status=~"5.."}[1m]))',
    "http_4xx": 'sum by (service, uri, status) (rate(http_server_requests_seconds_count{status=~"4..",uri!~"/actuator.*"}[1m]))',
    "http_rate": 'sum by (service) (rate(http_server_requests_seconds_count{uri!~"/actuator.*"}[1m]))',
    "http_p95": 'histogram_quantile(0.95, sum by (le, service) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))',
    "reserve_outcomes": "sum by (result) (rate(reserve_outcome_total[1m]))",
    "shed": "sum by (reason) (rate(reserve_shed_total[1m]))",
    "rate_limited": "sum by (route) (rate(gateway_rate_limited_total[1m]))",
    "saga_transitions": "sum by (to) (rate(saga_transitions_total[1m]))",
    "saga_oldest_age": "max by (status) (saga_oldest_age_seconds)",
    "outbox_age": "max by (service) (outbox_oldest_unpublished_age_seconds)",
    "catalog_lag": "max(catalog_event_lag_seconds_max)",
    "up": "min by (instance) (up)",
}

LABELS = {
    "http_5xx": "service,uri", "http_4xx": "service,uri,status", "http_rate": "service", "http_p95": "service",
    "reserve_outcomes": "result", "shed": "reason", "rate_limited": "route", "saga_transitions": "to",
    "saga_oldest_age": "status", "outbox_age": "service", "catalog_lag": "", "up": "instance",
}


def explain_spike(b: Backends, at: str, window_minutes: int = 10, service: str | None = None,
                  tz: str = "Asia/Kolkata", on: str | None = None, now: datetime | None = None) -> dict[str, Any]:
    """Collects the evidence for 'why did <service> errors spike at <at>?'."""
    center = parse_when(at, tz, on, now)
    half = timedelta(minutes=window_minutes) / 2
    start, end = center - half, center + half
    base_start, base_end = start - timedelta(minutes=window_minutes), start

    report: dict[str, Any] = {
        "question_time": center.astimezone(ZoneInfo(tz)).isoformat(),
        "window": [start.astimezone(ZoneInfo(tz)).strftime("%H:%M"), end.astimezone(ZoneInfo(tz)).strftime("%H:%M")],
        "baseline_window": [base_start.astimezone(ZoneInfo(tz)).strftime("%H:%M"), base_end.astimezone(ZoneInfo(tz)).strftime("%H:%M")],
        "metrics": {}, "baseline": {}, "logs": {}, "hypotheses": [], "next_steps": [],
    }
    for name, q in QUERIES.items():
        try:
            report["metrics"][name] = _series_stats(b.prom_range(q, start, end), LABELS[name])
            report["baseline"][name] = _series_stats(b.prom_range(q, base_start, base_end), LABELS[name])
        except httpx.HTTPError as e:
            report["metrics"][name] = {"error": str(e)}
    for series in report["metrics"].get("http_5xx", {}).values():
        if isinstance(series, dict) and "peak_at" in series:
            series["peak_at"] = _fmt_ts(series["peak_at"], tz)

    # Logs: errors and warnings in the window, grouped into patterns, with example correlation ids.
    selector = '{level=~"ERROR|WARN"' + (f', service="{service}"' if service else "") + "}"
    patterns: dict[tuple[str, str, str], dict[str, Any]] = {}
    try:
        for entry in b.loki_range(selector, start, end, limit=2000):
            j = _parse_json_line(entry["line"])
            svc = entry["labels"].get("service", "?")
            key = (svc, j.get("level", entry["labels"].get("level", "?")), normalize(str(j.get("message", ""))))
            p = patterns.setdefault(key, {"service": svc, "level": key[1], "pattern": key[2], "count": 0,
                                          "first": entry["ts"], "examples": []})
            p["count"] += 1
            cid = j.get("correlation_id")
            if cid and len(p["examples"]) < 3 and cid not in p["examples"]:
                p["examples"].append(cid)
        top = sorted(patterns.values(), key=lambda p: -p["count"])[:10]
        for p in top:
            p["first"] = _fmt_ts(p["first"] / 1e9, tz)
        report["logs"]["top_patterns"] = top
    except httpx.HTTPError as e:
        report["logs"]["error"] = str(e)

    report["symptom"] = symptom(report)
    report["hypotheses"] = hypotheses(report)
    report["next_steps"] = [
        "trace_request(<correlation id from logs.top_patterns[].examples>) to follow one failing request across services",
        "query_metrics / search_logs for anything the hypotheses don't explain",
    ]
    return report


def _peak(report: dict, name: str, match: str = "") -> float:
    m = report["metrics"].get(name, {})
    return max((v["peak"] for k, v in m.items() if isinstance(v, dict) and "peak" in v and match in k), default=0.0)


def _avg(report: dict, name: str, match: str = "", where: str = "baseline") -> float:
    m = report[where].get(name, {})
    return max((v["avg"] for k, v in m.items() if isinstance(v, dict) and "avg" in v and match in k), default=0.0)


def _log_count(report: dict, *needles: str) -> int:
    return sum(p["count"] for p in report["logs"].get("top_patterns", [])
               if any(n.lower() in (p["pattern"] + " " + p["service"]).lower() for n in needles))


def symptom(report: dict) -> list[str]:
    """What happened (the 'what'), kept apart from the causes (the 'why')."""
    out = []
    for name, s in sorted(report["metrics"].get("http_5xx", {}).items(), key=lambda kv: -kv[1].get("peak", 0)
                          if isinstance(kv[1], dict) else 0):
        if isinstance(s, dict) and s.get("peak", 0) > 0:
            base = report["baseline"].get("http_5xx", {}).get(name, {}).get("avg", 0)
            out.append(f"{name} returned server errors (5xx): peak {s['peak']}/s at {s.get('peak_at')}, "
                       f"baseline avg {base}/s")
    return out or ["no 5xx responses in this window"]


def hypotheses(report: dict) -> list[dict[str, Any]]:
    """Rules that map evidence to likely causes. Each states the numbers it used, so the answer can be
    checked; none is asserted without evidence."""
    out: list[dict[str, Any]] = []

    def add(cause: str, evidence: str, weight: float):
        out.append({"cause": cause, "evidence": evidence, "score": round(weight, 2)})

    inv_err = _log_count(report, "inventory", "UpstreamUnavailable inventory", "reservation lookup")
    inv_p95 = _peak(report, "http_p95", "inventory")
    if inv_err or inv_p95 > 1:
        add("inventory slow or unavailable: checkout's reservation lookup failed or timed out",
            f"{inv_err} related log lines; inventory p95 peak {inv_p95}s", 2 + inv_err / 10 + inv_p95)

    pay = _log_count(report, "payment", "provider")
    if pay:
        add("payment provider errors (payment-mock down, slow or failing)", f"{pay} payment/provider log lines", 1.5 + pay / 10)

    four29 = sum(v["peak"] for k, v in report["metrics"].get("http_4xx", {}).items()
                 if isinstance(v, dict) and k.endswith("429"))
    shed = _peak(report, "shed") + _peak(report, "rate_limited")
    if four29 > 0 or shed > 0:
        add("load shedding, not a failure: the waiting room or the per-user rate limit answered 429",
            f"429 peak {round(four29, 3)}/s; shed+rate-limited peak {round(shed, 3)}/s", 1 + shed)

    conflicts = sum(v["peak"] for k, v in report["metrics"].get("http_4xx", {}).items()
                    if isinstance(v, dict) and k.endswith("409"))
    sold = _peak(report, "reserve_outcomes", "sold_out")
    if conflicts > 0 and sold > 0:
        add("sold out: 409s are the expected answer once stock is gone", f"409 peak {conflicts}/s, sold_out peak {sold}/s", 0.8)

    outbox = _peak(report, "outbox_age")
    if outbox > 5:
        add("event pipeline stalled: the outbox relay or the broker is behind", f"oldest unpublished event {outbox}s", 1 + outbox / 10)

    for status, limit in (("PAYMENT_PENDING", 150), ("PAID", 90), ("REFUNDING", 120)):
        age = _peak(report, "saga_oldest_age", status)
        if age > limit:
            add(f"saga stuck in {status}: a timer or consumer is not moving orders", f"oldest {status} order {age}s (limit {limit}s)", 1 + age / limit)

    down = [k for k, v in report["metrics"].get("up", {}).items() if isinstance(v, dict) and v.get("avg", 1) < 1]
    if down:
        add("a service was down, restarting or not scraped for part of the window", "up < 1 for: " + ", ".join(down), 3)

    if not out:
        add("no anomaly found in this window", "no 5xx, shedding, lag or stuck saga; check the time and time zone", 0)
    return sorted(out, key=lambda h: -h["score"])


def trace_request(b: Backends, correlation_id: str, start: datetime, end: datetime) -> list[dict[str, Any]]:
    """Every log line carrying this correlation id, across all services, in time order."""
    safe = re.sub(r"[^A-Za-z0-9._:-]", "", correlation_id)[:64]
    out = []
    for e in b.loki_range(f'{{service=~".+"}} |= "{safe}"', start, end, limit=1000):
        j = _parse_json_line(e["line"])
        out.append({"time": datetime.fromtimestamp(e["ts"] / 1e9, timezone.utc).isoformat(),
                    "service": e["labels"].get("service"), "level": j.get("level"),
                    "message": j.get("message"), "event_type": j.get("event_type")})
    return out


def service_health(b: Backends, at: datetime) -> dict[str, Any]:
    """Right now (or at `at`): request rate, 5xx rate and p95 per service, and scrape status."""
    def by(q: str, label: str) -> dict[str, float]:
        return {r["metric"].get(label, "?"): round(float(r["value"][1]), 4) for r in b.prom_instant(q, at)}
    return {
        "requests_per_s": by(QUERIES["http_rate"], "service"),
        "errors_5xx_per_s": by('sum by (service) (rate(http_server_requests_seconds_count{status=~"5.."}[5m]))', "service"),
        "p95_seconds": by(QUERIES["http_p95"], "service"),
        "up": by(QUERIES["up"], "instance"),
    }
