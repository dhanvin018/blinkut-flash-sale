# Chaos test (brief G1)

Kills a service while orders are in flight, brings it back, and checks that nothing was lost or done twice.

```bash
python chaos/chaos.py up                       # private copy of the system + a control run (a few minutes)
python chaos/chaos.py run                      # kill the inventory consumer (about 1 min)
python chaos/chaos.py run all                  # kill six services, one after another (about 4 min)
python chaos/chaos.py down                     # remove the copy and its data
```

Needs Docker with about 4 GB free, and Python 3. It runs as its own compose project (`blinkut-chaos`: own volumes,
port 18080 on loopback), so it can't touch the normal local stack, and it can't be aimed at the live site.

**One run:** 40 customers want 30 units; the 30 winners check out. When the first order is CONFIRMED, the service gets
SIGKILL (a crash, no graceful shutdown). It stays down for at least 10 s, then starts again.

**It passes only if**
- work was visibly waiting during the outage (otherwise the kill missed, and the run proves nothing);
- every order is final, and its hold, payment and single notification agree with it;
- free + held + sold units = 30, and the catalog shows the same free units;
- a late retry of every checkout returns the original order; no event became a dead letter;
- browsing kept working throughout (except when the catalog itself is killed).

## Results, 2026-12-25 (a developer PC, one run each)

| Killed | Waiting while it was down | After the restart | Settled after restart |
|---|---|---|---|
| inventory-service | 21 paid orders, unit not confirmed | 22 CONFIRMED, 8 FAILED | 36 s |
| redpanda | 21 paid orders, event not delivered | 23 CONFIRMED, 7 FAILED | 5 s |
| checkout-service | 26 decided payments the order didn't know about | 24 CONFIRMED, 6 FAILED | 35 s |
| payment-mock | 28 payments without an outcome | 23 CONFIRMED, 7 FAILED | 9 s |
| notification-worker | 29 finished orders, customer not told | 25 CONFIRMED, 5 FAILED | 35 s |
| catalog-service | catalog 5 units behind | 24 CONFIRMED, 6 FAILED | 35 s |

Every run: 0 oversold, 0 lost, 0 done twice. FAILED is the mock's 20% payment failure; those units went back on sale.
While notification-worker or catalog-service was down, all 30 orders still finished: they are not on the order path.

**Why about 35 s for consumers?** The service is back in about 10 s, but the broker keeps the killed consumer's
partitions for its 45 s session timeout before giving them to the new one (O28). Late, not lost.

**Is the check itself any good?** Eight kinds of damage were put into a finished run's data (an extra unit, a stuck
order, a charge without a unit, a double notification, ...): all eight were reported.

**Not covered:** killing a database, two services at once, or the machine; a network split.
