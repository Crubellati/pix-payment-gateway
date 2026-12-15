import http from 'k6/http';
import { check, sleep } from 'k6';
import { randomUUID } from 'https://jslib.k6.io/k6-utils/1.4.0/index.js';

/**
 * k6 load test for the Pix Payment Gateway.
 *
 * Usage (against a running gateway, e.g. docker compose up -d):
 *   k6 run load-tests/pix-flow.js
 *   BASE_URL=http://localhost:8080 k6 run load-tests/pix-flow.js
 *
 * Each VU uses its own pool of merchants (created in setup) so the default per-merchant
 * rate limit (120 req/min) does not become the bottleneck. The flow is:
 *   create charge (Idempotency-Key) -> [replay same request] -> simulate PSP payment -> read charge
 */
const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const MERCHANT_POOL_SIZE = Number(__ENV.MERCHANT_POOL_SIZE || 60);

export const options = {
  setupTimeout: '180s',
  scenarios: {
    pix_flow: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '20s', target: 20 },
        { duration: '20s', target: 50 },
        { duration: '60s', target: 50 },
        { duration: '10s', target: 0 },
      ],
      gracefulRampDown: '10s',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<1000', 'p(99)<2000'],
    checks: ['rate>0.99'],
  },
};

function jsonHeaders(token, extra = {}) {
  return Object.assign(
    { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
    extra,
  );
}

export function setup() {
  const tokens = [];
  const suffix = Date.now().toString(36);
  for (let i = 0; i < MERCHANT_POOL_SIZE; i++) {
    const email = `k6-${suffix}-${i}@loadtest.dev`;
    const registered = http.post(
      `${BASE_URL}/api/v1/auth/register`,
      JSON.stringify({ name: `k6 merchant ${i}`, email, password: 'password123', pixKey: email }),
      { headers: { 'Content-Type': 'application/json' } },
    );
    if (registered.status !== 201) {
      console.warn(`register failed for ${email}: ${registered.status}`);
      continue;
    }
    const login = http.post(
      `${BASE_URL}/api/v1/auth/login`,
      JSON.stringify({ email, password: 'password123' }),
      { headers: { 'Content-Type': 'application/json' } },
    );
    if (login.status === 200) {
      tokens.push(login.json('accessToken'));
    }
  }
  if (tokens.length === 0) {
    throw new Error('Could not create any load-test merchant');
  }
  if (tokens.length < MERCHANT_POOL_SIZE) {
    console.warn(`Only ${tokens.length}/${MERCHANT_POOL_SIZE} load-test merchants were created (auth rate limit?). ` +
      'For load tests, run the gateway with relaxed limits: ' +
      'APP_RATELIMIT_AUTHCAPACITY=1000 APP_RATELIMIT_CAPACITY=100000');
  }
  return { tokens };
}

export default function (data) {
  const token = data.tokens[(__VU * 7 + __ITER) % data.tokens.length];
  const idempotencyKey = `k6-${__VU}-${__ITER}-${randomUUID()}`;
  const amountCents = 1000 + Math.floor(Math.random() * 9000);
  const payload = JSON.stringify({ amountCents, description: `k6 charge VU ${__VU}` });

  // 1. Create Pix charge (idempotent)
  const created = http.post(`${BASE_URL}/api/v1/charges`, payload, {
    headers: jsonHeaders(token, { 'Idempotency-Key': idempotencyKey }),
    tags: { name: 'create_charge' },
  });
  const createdOk = check(created, {
    'create charge -> 201': (r) => r.status === 201,
    'charge has Pix payload': (r) => typeof r.json('pixCopiaECola') === 'string' && r.json('pixCopiaECola').startsWith('000201'),
  });
  if (!createdOk) {
    sleep(0.2);
    return;
  }
  const txid = created.json('txid');

  // 2. Every 4th iteration replays the exact same request (network retry simulation)
  if (__ITER % 4 === 0) {
    const replay = http.post(`${BASE_URL}/api/v1/charges`, payload, {
      headers: jsonHeaders(token, { 'Idempotency-Key': idempotencyKey }),
      tags: { name: 'replay_charge' },
    });
    check(replay, {
      'replay -> 201 same txid': (r) => r.status === 201 && r.json('txid') === txid,
      'replay flagged Idempotent-Replayed': (r) => r.headers['Idempotent-Replayed'] === 'true',
    });
  }

  // 3. Simulate the PSP confirming the payment (asynchronous settlement + webhook outbox)
  const paid = http.post(`${BASE_URL}/api/v1/demo/psp/${txid}/pay`, null, {
    headers: jsonHeaders(token),
    tags: { name: 'simulate_psp' },
  });
  check(paid, { 'simulate PSP -> 202': (r) => r.status === 202 });

  // 4. Read the charge back (may still be PENDING right after the async 202)
  const read = http.get(`${BASE_URL}/api/v1/charges/${txid}`, {
    headers: jsonHeaders(token),
    tags: { name: 'get_charge' },
  });
  check(read, { 'get charge -> 200': (r) => r.status === 200 });

  sleep(0.2);
}
