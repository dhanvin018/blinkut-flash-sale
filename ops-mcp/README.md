# blinkut-ops-mcp: AI ops copilot (M7)

An [MCP](https://modelcontextprotocol.io) server that lets an AI assistant (Claude Code, Claude Desktop,
any MCP client) answer questions like **"why did checkout errors spike at 20:03?"** from our own
Prometheus metrics and Loki logs. The server gathers the evidence; the model writes the answer
(DECISIONS #102).

## Tools

| Tool | What it does |
|---|---|
| `explain_spike(at, window_minutes=10, service?, date?)` | Metrics around `at` vs the window before (5xx, 4xx/429, rate, p95, reserve outcomes, shedding, saga transitions, oldest order per saga state, outbox lag, catalog lag, scrape `up`), error-log patterns with example correlation ids, and **ranked hypotheses with the numbers behind them** |
| `trace_request(correlation_id)` | Every log line for one request across all services, in order |
| `service_health(at?)` | Request rate, 5xx rate, p95 and `up` per service |
| `query_metrics(promql, start, end)` / `search_logs(logql, start, end)` | Raw queries for anything else |

Times like `20:03` are Asia/Kolkata (today; yesterday if that is still in the future).

## Run it

Needs [uv](https://docs.astral.sh/uv/). Point it at Prometheus and Loki:

```bash
# Local stack: docker compose --profile apps --profile obs up -d
claude mcp add blinkut-ops -e PROMETHEUS_URL=http://localhost:9090 -e LOKI_URL=http://localhost:3100 \
  -- uv run --directory ops-mcp blinkut-ops-mcp
```

On the VM, Prometheus and Loki listen on the VM's loopback only. Forward them with SSM (no SSH, no open ports):

```bash
aws ssm start-session --target i-0261142c3933462db --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["9090"],"localPortNumber":["9090"]}'
aws ssm start-session --target i-0261142c3933462db --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["3100"],"localPortNumber":["3100"]}'
# Grafana: same with 3000 → http://localhost:3000
```

Then ask: *"Why did checkout errors spike at 20:03?"*

## Example (local chaos run, 2026-12-24)

Inventory stopped while 40 users checked out (all got 503), then started again. `explain_spike` at that time:

```
symptom: gateway /api/checkout returned server errors (5xx): peak 0.99/s at 05:09:02, baseline avg 0/s
H1 inventory slow or unavailable: checkout's reservation lookup failed or timed out
   evidence: 40 related log lines; inventory p95 peak 0.07s           score 6.07
H2 a service was down, restarting or not scraped for part of the window   (gateway was rebuilt minutes earlier)
LOG checkout-service ×40 "checkout deferred reservation=<id> reason=inventory unreachable"  e.g. f30e38de-…
```

`trace_request` on a correlation id shows one order's full story: payment created → settled → webhook
accepted → PAID → inventory ReservationConfirmed → CONFIRMED → notification sent.

## Tests

`uv run pytest` (fake Prometheus and Loki; no network).
