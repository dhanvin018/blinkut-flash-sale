"""MCP server (stdio) exposing the ops tools. Configure with PROMETHEUS_URL and LOKI_URL.

Run: uv run --directory ops-mcp blinkut-ops-mcp   (see ops-mcp/README.md for client setup)
"""

from __future__ import annotations

import json
import os
from datetime import datetime, timedelta, timezone

from mcp.server.fastmcp import FastMCP

from . import core

mcp = FastMCP(
    "blinkut-ops",
    instructions=(
        "Ops copilot for the Blinkut flash-sale system (gateway, catalog, inventory, checkout, payment-mock, "
        "notification). For 'why did X spike at HH:MM?' call explain_spike first, then trace_request on an "
        "example correlation id. Answer from the returned evidence and quote the numbers; say when the "
        "evidence is missing. Times are Asia/Kolkata unless the user says otherwise."
    ),
)


def _backends() -> core.Backends:
    return core.Backends(os.environ.get("PROMETHEUS_URL", "http://localhost:9090"),
                         os.environ.get("LOKI_URL", "http://localhost:3100"))


def _dump(x) -> str:
    return json.dumps(x, indent=1, default=str)


@mcp.tool()
def explain_spike(at: str, window_minutes: int = 10, service: str | None = None,
                  date: str | None = None, timezone_name: str = "Asia/Kolkata") -> str:
    """Evidence for 'why did errors spike at <at>?': error/latency/traffic metrics in the window around
    <at> vs the window before, shedding (429), saga and outbox health, top error-log patterns with
    example correlation ids, and ranked hypotheses with the numbers behind them.
    at: '20:03', '2026-12-26 20:03' or ISO-8601. service: optional compose service name, e.g. checkout-service."""
    return _dump(core.explain_spike(_backends(), at, window_minutes, service, timezone_name, date))


@mcp.tool()
def trace_request(correlation_id: str, around: str | None = None, minutes: int = 30) -> str:
    """All log lines for one correlation id across every service, in time order (follow one request:
    gateway → checkout → payment → webhook → events → inventory → notification)."""
    center = core.parse_when(around) if around else datetime.now(timezone.utc)
    return _dump(core.trace_request(_backends(), correlation_id,
                                    center - timedelta(minutes=minutes), center + timedelta(minutes=minutes)))


@mcp.tool()
def service_health(at: str | None = None) -> str:
    """Request rate, 5xx rate, p95 latency and scrape status per service, now or at a given time."""
    return _dump(core.service_health(_backends(), core.parse_when(at) if at else datetime.now(timezone.utc)))


@mcp.tool()
def query_metrics(promql: str, start: str, end: str, step: str = "30s") -> str:
    """Raw PromQL range query (Prometheus). start/end: '20:00', ISO-8601. Metric names: http_server_requests_seconds_*,
    reserve_outcome_total, reserve_shed_total, gateway_rate_limited_total, saga_transitions_total,
    saga_oldest_age_seconds, outbox_oldest_unpublished_age_seconds, catalog_event_lag_seconds_*."""
    b = _backends()
    return _dump(b.prom_range(promql, core.parse_when(start), core.parse_when(end), step))


@mcp.tool()
def search_logs(logql: str, start: str, end: str, limit: int = 200) -> str:
    """Raw LogQL query (Loki). Labels: service (compose service name), level. Lines are JSON:
    | json | correlation_id="..." filters by request."""
    b = _backends()
    lines = b.loki_range(logql, core.parse_when(start), core.parse_when(end), min(limit, 1000))
    return _dump([{"service": l["labels"].get("service"), "line": l["line"][:1000]} for l in lines])


def main() -> None:
    mcp.run()


if __name__ == "__main__":
    main()
