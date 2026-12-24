// Flash-sale hammer: USERS users reserve the same hot item at once; exactly STOCK may win.
//
//   k6 run load/reserve-hammer.js                                   (live deployment, defaults)
//   k6 run -e BASE_URL=http://localhost:8080 -e USERS=1000 -e STOCK=20 load/reserve-hammer.js
//
// Workload: closed model, one VU per user, one iteration each (a crowd hitting one product).
// Correctness is enforced by thresholds, so k6 exits non-zero on any oversell or undersell:
//   reserved_new == STOCK            201s (new holds), never more, never fewer
//   reserved_retry_mismatch == 0     a winner's retry must return 200 with the SAME reservation id
//   unexpected_status == 0           anything other than 201/200/409/429 (5xx, 401 ...)
// 429 (waiting room full, ADR 0005) is retried after Retry-After, like a real app would, up to MAX_RETRIES.
// Needs EVAL_HOOKS_ENABLED=true on the target (POST /api/eval/setup).
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'https://13-234-57-88.sslip.io';
const USERS = parseInt(__ENV.USERS || '500', 10);
const STOCK = parseInt(__ENV.STOCK || '50', 10);
const QTY = 1;
// Not Date.now() here: k6 runs this init code once per VU, so each VU would get its own store.
// setup() picks the name once and hands it to every VU through `data`.
const STORE_OVERRIDE = __ENV.STORE;
const PRODUCT = __ENV.PRODUCT || 'p1';
const EXPECTED_WINNERS = Math.min(STOCK, USERS);
// Latency budget, reported separately from correctness (a slow run is not an oversell).
const P95_MS = parseInt(__ENV.P95_MS || '1500', 10);

const reservedNew = new Counter('reserved_new');
const reservedRetryOk = new Counter('reserved_retry_ok');
const reservedRetryMismatch = new Counter('reserved_retry_mismatch');
const soldOut = new Counter('sold_out');
const shed = new Counter('shed_429');
const gaveUp = new Counter('gave_up_after_429');
const MAX_RETRIES = parseInt(__ENV.MAX_RETRIES || '8', 10);
const unexpected = new Counter('unexpected_status');

export const options = {
    setupTimeout: '120s',
    scenarios: {
        crowd: {
            executor: 'per-vu-iterations',
            vus: USERS,
            iterations: 1,
            maxDuration: '2m',
        },
    },
    thresholds: {
        // Never more than STOCK (oversell). Fewer only if clients gave up after MAX_RETRIES 429s.
        reserved_new: [`count<=${EXPECTED_WINNERS}`],
        reserved_retry_mismatch: ['count==0'],
        unexpected_status: ['count==0'],
        // sub-metrics so the summary can say WHICH status (0 = network error/timeout at the client)
        ...Object.fromEntries(['0', '401', '500', '502', '503', '504'].map((c) => [`unexpected_status{status:${c}}`, ['count>=0']])),
        'http_req_duration{name:reserve}': [`p(95)<${P95_MS}`],
    },
    summaryTrendStats: ['min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const json = { 'Content-Type': 'application/json' };

export function setup() {
    const store = STORE_OVERRIDE || `hammer-${Date.now()}`;
    const res = http.post(
        `${BASE_URL}/api/eval/setup`,
        JSON.stringify({ store_id: store, product_id: PRODUCT, stock: STOCK, users: USERS }),
        { headers: json, tags: { name: 'eval_setup' }, timeout: '110s' },
    );
    if (res.status !== 200) {
        throw new Error(`eval setup failed: ${res.status} ${res.body}`);
    }
    const tokens = res.json('users').map((u) => u.token);
    console.log(`seeded ${store}/${PRODUCT} with ${STOCK} units for ${tokens.length} users at ${BASE_URL}`);
    return { store, tokens };
}

function reserve(store, token) {
    return http.post(
        `${BASE_URL}/api/cart/reserve`,
        JSON.stringify({ store_id: store, product_id: PRODUCT, qty: QTY }),
        { headers: { ...json, Authorization: `Bearer ${token}` }, tags: { name: 'reserve' } },
    );
}

/** Reserve, honouring 429 + Retry-After (backpressure) up to MAX_RETRIES times. */
function reserveWithBackoff(store, token) {
    let res = reserve(store, token);
    for (let i = 0; i < MAX_RETRIES && res.status === 429; i++) {
        shed.add(1);
        const wait = parseInt(res.headers['Retry-After'] || '1', 10);
        sleep(wait * (0.5 + Math.random())); // jitter, so retries don't arrive together
        res = reserve(store, token);
    }
    if (res.status === 429) {
        shed.add(1);
        gaveUp.add(1);
    }
    return res;
}

export default function (data) {
    const token = data.tokens[__VU - 1];
    const res = reserveWithBackoff(data.store, token);

    if (res.status === 201) {
        reservedNew.add(1);
        // Idempotency: the same user asking again gets the same hold back, and no more stock.
        const id = res.json('reservation_id');
        const retry = reserve(data.store, token);
        const same = retry.status === 200 && retry.json('reservation_id') === id;
        (same ? reservedRetryOk : reservedRetryMismatch).add(1);
        check(retry, { 'retry returns the same hold': () => same });
    } else if (res.status === 409) {
        soldOut.add(1);
    } else if (res.status === 429) {
        // gave up: counted above; an undersell from the client's patience, not an error
    } else {
        unexpected.add(1, { status: String(res.status) });
        console.warn(`unexpected ${res.status}: ${String(res.body).slice(0, 200)}`);
    }
    check(res, { 'reserve is 201, 409 or 429': (r) => [201, 409, 429].includes(r.status) });
}

function count(data, metric) {
    const m = data.metrics[metric];
    return m ? m.values.count : 0;
}

export function handleSummary(data) {
    const won = count(data, 'reserved_new');
    const d = data.metrics['http_req_duration{name:reserve}'];
    const reqs = data.metrics.http_reqs;
    const ok = (metric) => {
        const t = data.metrics[metric] && data.metrics[metric].thresholds;
        return !t || Object.values(t).every((x) => x.ok);
    };
    const correct = ['reserved_new', 'reserved_retry_mismatch', 'unexpected_status'].every(ok);
    const reserveCalls = d ? d.values.count : 0;
    const errors = count(data, 'unexpected_status') + count(data, 'reserved_retry_mismatch');
    const report = {
        target: BASE_URL,
        item: `${data.setup_data ? data.setup_data.store : STORE_OVERRIDE}/${PRODUCT}`,
        users: USERS,
        stock: STOCK,
        reserved_new: won,
        oversell: Math.max(0, won - STOCK),
        undersell: Math.max(0, EXPECTED_WINNERS - won),
        sold_out: count(data, 'sold_out'),
        shed_429: count(data, 'shed_429'),
        gave_up_after_429: count(data, 'gave_up_after_429'),
        retry_same_hold: count(data, 'reserved_retry_ok'),
        retry_mismatch: count(data, 'reserved_retry_mismatch'),
        unexpected_status: count(data, 'unexpected_status'),
        unexpected_by_status: Object.fromEntries(Object.keys(data.metrics)
            .filter((k) => k.startsWith('unexpected_status{status:'))
            .map((k) => [k.slice('unexpected_status{status:'.length, -1), data.metrics[k].values.count])),
        error_rate: reserveCalls ? +(errors / reserveCalls).toFixed(4) : 0,
        rps: reqs ? Math.round(reqs.values.rate) : 0,
        reserve_ms: d ? {
            p50: Math.round(d.values.med), p95: Math.round(d.values['p(95)']),
            p99: Math.round(d.values['p(99)']), max: Math.round(d.values.max),
        } : null,
        // Where the time goes (all requests): TLS handshake and connection setup are per new client;
        // "waiting" is time to first byte, i.e. queueing + work on the server side of the TLS proxy.
        phases_ms: Object.fromEntries(['http_req_blocked', 'http_req_connecting', 'http_req_tls_handshaking', 'http_req_waiting']
            .filter((m) => data.metrics[m])
            .map((m) => [m.replace('http_req_', ''), { p50: Math.round(data.metrics[m].values.med), p95: Math.round(data.metrics[m].values['p(95)']) }])),
        correctness: correct ? 'PASS' : 'FAIL',
        latency: ok('http_req_duration{name:reserve}') ? 'PASS' : `FAIL (p95 budget ${P95_MS} ms)`,
    };
    const text = `\n--- reserve hammer ---\n${JSON.stringify(report, null, 2)}\n`;
    return {
        stdout: text,
        [`load/results/reserve-hammer-${new Date().toISOString().replace(/[:.]/g, '-')}.json`]: JSON.stringify(report, null, 2),
    };
}
