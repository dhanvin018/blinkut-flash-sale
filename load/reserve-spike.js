// Open-model spike on one hot item (M5 + M6): arrivals keep coming at RATE per second whether or not
// the server keeps up (constant-arrival-rate), each from a different user. Shows the spike protection:
// sold-out answers in memory, the waiting room sheds with 429 + Retry-After, nobody gets more than
// STOCK units. Clients retry 429s after Retry-After, like the app would.
//
//   k6 run load/reserve-spike.js                         (RATE 200/s for 20 s, 4000 users, 300 units)
//   k6 run -e RATE=400 -e DURATION=30s -e USERS=10000 load/reserve-spike.js
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'https://13-234-57-88.sslip.io';
const RATE = parseInt(__ENV.RATE || '200', 10);
const DURATION = __ENV.DURATION || '20s';
const USERS = parseInt(__ENV.USERS || '4000', 10);
const STOCK = parseInt(__ENV.STOCK || '300', 10);
const P95_MS = parseInt(__ENV.P95_MS || '2000', 10);

const won = new Counter('reserved_new');
const soldOut = new Counter('sold_out');
const shed = new Counter('shed_429');
const gaveUp = new Counter('gave_up_after_429');
const errors = new Counter('server_errors_5xx');

export const options = {
    setupTimeout: '180s',
    scenarios: {
        spike: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
            preAllocatedVUs: Math.min(RATE * 2, 1500), maxVUs: 3000 },
    },
    thresholds: {
        reserved_new: [`count<=${STOCK}`],
        server_errors_5xx: ['count==0'],
        'http_req_duration{name:reserve}': [`p(95)<${P95_MS}`],
    },
    summaryTrendStats: ['min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
    const store = `spike-${Date.now()}`;
    const res = http.post(`${BASE_URL}/api/eval/setup`,
        JSON.stringify({ store_id: store, product_id: 'p1', stock: STOCK, users: USERS }),
        { headers: { 'Content-Type': 'application/json' }, timeout: '170s', tags: { name: 'eval_setup' } });
    if (res.status !== 200) throw new Error(`eval setup failed: ${res.status} ${res.body}`);
    return { store, tokens: res.json('users').map((u) => u.token) };
}

export default function (data) {
    const token = data.tokens[exec.scenario.iterationInTest % data.tokens.length];
    const call = () => http.post(`${BASE_URL}/api/cart/reserve`,
        JSON.stringify({ store_id: data.store, product_id: 'p1', qty: 1 }),
        { headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` }, tags: { name: 'reserve' } });
    let res = call();
    for (let i = 0; i < 5 && res.status === 429; i++) {
        shed.add(1);
        sleep(parseInt(res.headers['Retry-After'] || '1', 10) * (0.5 + Math.random()));
        res = call();
    }
    if (res.status === 201) won.add(1);
    else if (res.status === 409) soldOut.add(1);
    else if (res.status === 429) { shed.add(1); gaveUp.add(1); }
    else if (res.status >= 500) errors.add(1);
}

export function handleSummary(data) {
    const c = (m) => (data.metrics[m] ? data.metrics[m].values.count : 0);
    const d = data.metrics['http_req_duration{name:reserve}'];
    const ok = (m) => { const t = data.metrics[m] && data.metrics[m].thresholds; return !t || Object.values(t).every((x) => x.ok); };
    const report = {
        target: BASE_URL, arrival_rate_per_s: RATE, duration: DURATION, stock: STOCK,
        reserved_new: c('reserved_new'), oversell: Math.max(0, c('reserved_new') - STOCK), sold_out: c('sold_out'),
        shed_429: c('shed_429'), gave_up_after_429: c('gave_up_after_429'), server_errors_5xx: c('server_errors_5xx'),
        requests: data.metrics.http_reqs.values.count, rps: Math.round(data.metrics.http_reqs.values.rate),
        dropped_iterations: c('dropped_iterations'),
        reserve_ms: d ? { p50: Math.round(d.values.med), p95: Math.round(d.values['p(95)']), p99: Math.round(d.values['p(99)']), max: Math.round(d.values.max) } : null,
        correctness: ok('reserved_new') && ok('server_errors_5xx') ? 'PASS' : 'FAIL',
        latency: ok('http_req_duration{name:reserve}') ? 'PASS' : `FAIL (p95 budget ${P95_MS} ms)`,
    };
    return {
        stdout: `\n--- reserve spike (open model) ---\n${JSON.stringify(report, null, 2)}\n`,
        [`load/results/reserve-spike-${new Date().toISOString().replace(/[:.]/g, '-')}.json`]: JSON.stringify(report, null, 2),
    };
}
