// Full flash-sale flow on the deployment (M6): USERS users each reserve the hot item, the winners check
// out, the payment mock settles (1-8 s, 20% fail, signed webhooks), and each order is polled until it is
// final. Then the catalog read model must agree with the outcome:
//     catalog available  ==  STOCK - CONFIRMED orders        (and CONFIRMED <= STOCK: no oversell)
//
//   k6 run load/flash-sale-flow.js
//   k6 run -e USERS=500 -e STOCK=100 load/flash-sale-flow.js
//   k6 run -e BASE_URL=http://localhost:8080 load/flash-sale-flow.js
//
// Thresholds make k6 exit non-zero on: oversell, a 5xx, a double charge (two orders for one hold), or a
// catalog that disagrees with the orders. Latency (p95 per step) is reported, budgeted separately.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend, Gauge } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'https://13-234-57-88.sslip.io';
const USERS = parseInt(__ENV.USERS || '300', 10);
const STOCK = parseInt(__ENV.STOCK || '100', 10);
const PRODUCT = __ENV.PRODUCT || 'p1';
const MAX_RETRIES = parseInt(__ENV.MAX_RETRIES || '8', 10);
const ORDER_WAIT_S = parseInt(__ENV.ORDER_WAIT_S || '90', 10);
const P95_MS = parseInt(__ENV.P95_MS || '3000', 10);

const reservedNew = new Counter('reserved_new');
const soldOut = new Counter('sold_out');
const shed = new Counter('shed_429');
const checkouts = new Counter('checkouts');
const sameOrderOnRetry = new Counter('checkout_retry_same_order');
const doubleOrder = new Counter('double_order');
const confirmed = new Counter('orders_confirmed');
const failed = new Counter('orders_failed');
const expired = new Counter('orders_expired_or_cancelled');
const stuck = new Counter('orders_not_final');
const server5xx = new Counter('server_errors_5xx');
const unexpected = new Counter('unexpected_status');
const timeToConfirm = new Trend('time_to_final_ms', true);
const catalogAvailable = new Gauge('catalog_available_after');

export const options = {
    setupTimeout: '120s',
    teardownTimeout: '120s',
    scenarios: {
        buyers: { executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '5m' },
    },
    thresholds: {
        reserved_new: [`count<=${STOCK}`],
        orders_confirmed: [`count<=${STOCK}`],
        double_order: ['count==0'],
        server_errors_5xx: ['count==0'],
        unexpected_status: ['count==0'],
        'http_req_duration{name:reserve}': [`p(95)<${P95_MS}`],
        'http_req_duration{name:checkout}': [`p(95)<${P95_MS}`],
    },
    summaryTrendStats: ['min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const json = { 'Content-Type': 'application/json' };

function note(res) {
    if (res.status >= 500) {
        server5xx.add(1);
        console.warn(`${res.request.method} ${res.url} → ${res.status} ${String(res.body).slice(0, 160)}`);
    }
}

export function setup() {
    const store = __ENV.STORE || `flow-${Date.now()}`;
    const res = http.post(`${BASE_URL}/api/eval/setup`,
        JSON.stringify({ store_id: store, product_id: PRODUCT, stock: STOCK, users: USERS }),
        { headers: json, tags: { name: 'eval_setup' }, timeout: '110s' });
    if (res.status !== 200) throw new Error(`eval setup failed: ${res.status} ${res.body}`);
    console.log(`seeded ${store}/${PRODUCT}: ${STOCK} units, ${USERS} users, ${BASE_URL}`);
    return { store, tokens: res.json('users').map((u) => u.token) };
}

function post(path, body, token, name, extra = {}) {
    const res = http.post(`${BASE_URL}${path}`, JSON.stringify(body),
        { headers: { ...json, Authorization: `Bearer ${token}`, ...extra }, tags: { name } });
    note(res);
    return res;
}

function withBackoff(call) {
    let res = call();
    for (let i = 0; i < MAX_RETRIES && res.status === 429; i++) {
        shed.add(1);
        sleep(parseInt(res.headers['Retry-After'] || '1', 10) * (0.5 + Math.random()));
        res = call();
    }
    if (res.status === 429) shed.add(1);
    return res;
}

export default function (data) {
    const token = data.tokens[__VU - 1];
    const r = withBackoff(() => post('/api/cart/reserve', { store_id: data.store, product_id: PRODUCT, qty: 1 }, token, 'reserve'));
    if (r.status === 409) { soldOut.add(1); return; }
    if (r.status === 429) return; // gave up
    if (r.status !== 201) { unexpected.add(1); return; }
    reservedNew.add(1);
    const reservation = r.json('reservation_id');

    // Checkout, then the same request again (a client retry with the same key): same order back.
    const key = `k6-${data.store}-${__VU}`;
    const started = Date.now();
    const c = withBackoff(() => post('/api/checkout', { reservation_id: reservation }, token, 'checkout', { 'Idempotency-Key': key }));
    if (c.status !== 201) { unexpected.add(1); console.warn(`checkout ${c.status} ${String(c.body).slice(0, 160)}`); return; }
    checkouts.add(1);
    const orderId = c.json('id');
    const again = withBackoff(() => post('/api/checkout', { reservation_id: reservation }, token, 'checkout_retry', { 'Idempotency-Key': key }));
    (again.status < 300 && again.json('id') === orderId ? sameOrderOnRetry : doubleOrder).add(1);
    // A different key for the same reservation must also return the same order (one order per hold).
    const other = withBackoff(() => post('/api/checkout', { reservation_id: reservation }, token, 'checkout_other_key', { 'Idempotency-Key': `${key}-b` }));
    if (other.status < 300 && other.json('id') !== orderId) doubleOrder.add(1);

    // Poll until final.
    let status = c.json('status');
    for (let i = 0; i < ORDER_WAIT_S && !['CONFIRMED', 'FAILED', 'EXPIRED', 'CANCELLED'].includes(status); i++) {
        sleep(1);
        const g = http.get(`${BASE_URL}/api/orders/${orderId}`, { headers: { Authorization: `Bearer ${token}` }, tags: { name: 'order_status' } });
        note(g);
        if (g.status === 200) status = g.json('status');
    }
    timeToConfirm.add(Date.now() - started);
    if (status === 'CONFIRMED') confirmed.add(1);
    else if (status === 'FAILED') failed.add(1);
    else if (status === 'EXPIRED' || status === 'CANCELLED') expired.add(1);
    else { stuck.add(1); console.warn(`order ${orderId} still ${status}`); }
    check(status, { 'order reached a final state': (s) => ['CONFIRMED', 'FAILED', 'EXPIRED', 'CANCELLED'].includes(s) });
}

export function teardown(data) {
    // Released units come back through events; wait until the catalog stops changing.
    let last = -1;
    let stable = 0;
    for (let i = 0; i < 60 && stable < 3; i++) {
        const g = http.get(`${BASE_URL}/api/stores/${data.store}/products`, { tags: { name: 'catalog' } });
        const p = g.status === 200 ? (g.json('products') || []).find((x) => x.product_id === PRODUCT) : null;
        const now = p ? p.available : -1;
        stable = now === last ? stable + 1 : 0;
        last = now;
        sleep(2);
    }
    catalogAvailable.add(last);
}

const count = (d, m) => (d.metrics[m] ? d.metrics[m].values.count : 0);
const trend = (d, m) => {
    const t = d.metrics[m];
    return t ? { p50: Math.round(t.values.med), p95: Math.round(t.values['p(95)']), p99: Math.round(t.values['p(99)']), max: Math.round(t.values.max) } : null;
};

export function handleSummary(data) {
    const ok = (m) => { const t = data.metrics[m] && data.metrics[m].thresholds; return !t || Object.values(t).every((x) => x.ok); };
    const conf = count(data, 'orders_confirmed');
    const avail = data.metrics.catalog_available_after ? data.metrics.catalog_available_after.values.value : null;
    const consistent = avail === STOCK - conf;
    const reqs = data.metrics.http_reqs;
    const correctness = ['reserved_new', 'orders_confirmed', 'double_order', 'server_errors_5xx', 'unexpected_status'].every(ok) && consistent;
    const report = {
        target: BASE_URL, item: `${data.setup_data ? data.setup_data.store : ''}/${PRODUCT}`, users: USERS, stock: STOCK,
        reserved_new: count(data, 'reserved_new'), sold_out: count(data, 'sold_out'), shed_429: count(data, 'shed_429'),
        checkouts: count(data, 'checkouts'), retry_same_order: count(data, 'checkout_retry_same_order'), double_order: count(data, 'double_order'),
        orders: { confirmed: conf, failed: count(data, 'orders_failed'), expired_or_cancelled: count(data, 'orders_expired_or_cancelled'), not_final: count(data, 'orders_not_final') },
        oversell: Math.max(0, conf - STOCK),
        catalog_available_after: avail, catalog_expected: STOCK - conf, catalog_consistent: consistent,
        server_errors_5xx: count(data, 'server_errors_5xx'), unexpected_status: count(data, 'unexpected_status'),
        error_rate: reqs ? +((count(data, 'server_errors_5xx') + count(data, 'unexpected_status')) / reqs.values.count).toFixed(4) : 0,
        requests: reqs ? reqs.values.count : 0, rps: reqs ? Math.round(reqs.values.rate) : 0,
        reserve_ms: trend(data, 'http_req_duration{name:reserve}'), checkout_ms: trend(data, 'http_req_duration{name:checkout}'),
        order_status_ms: trend(data, 'http_req_duration{name:order_status}'), time_to_final_ms: trend(data, 'time_to_final_ms'),
        correctness: correctness ? 'PASS' : 'FAIL',
        latency: ok('http_req_duration{name:reserve}') && ok('http_req_duration{name:checkout}') ? 'PASS' : `FAIL (p95 budget ${P95_MS} ms)`,
    };
    return {
        stdout: `\n--- flash-sale flow ---\n${JSON.stringify(report, null, 2)}\n`,
        [`load/results/flash-sale-flow-${new Date().toISOString().replace(/[:.]/g, '-')}.json`]: JSON.stringify(report, null, 2),
    };
}
