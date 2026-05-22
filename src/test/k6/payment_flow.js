/**
 * k6 load test — Payment intent + confirmation flow
 *
 * Usage:
 *   k6 run --vus 50 --duration 60s src/test/k6/payment_flow.js
 *
 * Environment variables:
 *   BASE_URL  — target base URL (default: http://localhost:8080)
 *   API_KEY   — merchant API key header value
 *   MERCHANT_ID — merchant UUID for test data
 */
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate, Trend } from 'k6/metrics';

const errorRate      = new Rate('errors');
const createDuration = new Trend('payment_create_duration_ms');
const confirmDuration = new Trend('payment_confirm_duration_ms');

export const options = {
    stages: [
        { duration: '10s', target: 10  },  // ramp up
        { duration: '40s', target: 50  },  // steady state
        { duration: '10s', target: 0   },  // ramp down
    ],
    thresholds: {
        errors:                        ['rate<0.01'],   // < 1% error rate
        http_req_duration:             ['p(95)<500'],   // 95th percentile < 500 ms
        payment_create_duration_ms:    ['p(99)<300'],
        payment_confirm_duration_ms:   ['p(99)<400'],
    },
};

const BASE_URL    = __ENV.BASE_URL    || 'http://localhost:8080';
const API_KEY     = __ENV.API_KEY     || 'test-api-key';
const MERCHANT_ID = __ENV.MERCHANT_ID || '00000000-0000-0000-0000-000000000001';

const HEADERS = {
    'Content-Type': 'application/json',
    'X-Api-Key':    API_KEY,
};

export default function () {
    const idempotencyKey = `load-test-${__VU}-${__ITER}-${Date.now()}`;

    // Step 1: Create payment intent
    const createPayload = JSON.stringify({
        merchantId:   MERCHANT_ID,
        amount:       1000,
        currency:     'USD',
        customerId:   `cust-${__VU}`,
        description:  'k6 load test payment',
    });

    const createRes = http.post(`${BASE_URL}/api/v1/payments/intents`, createPayload, {
        headers: { ...HEADERS, 'Idempotency-Key': idempotencyKey + '-create' },
    });

    createDuration.add(createRes.timings.duration);
    const createOk = check(createRes, {
        'create status 201': (r) => r.status === 201,
        'create has id':     (r) => r.json('id') !== undefined,
    });
    errorRate.add(!createOk);

    if (!createOk) { sleep(0.5); return; }

    const intentId = createRes.json('id');

    // Step 2: Confirm payment intent
    const confirmPayload = JSON.stringify({
        paymentMethodToken: 'tok_visa_test',
        returnUrl:          'https://example.com/return',
    });

    const confirmRes = http.post(
        `${BASE_URL}/api/v1/payments/intents/${intentId}/confirm`,
        confirmPayload,
        { headers: { ...HEADERS, 'Idempotency-Key': idempotencyKey + '-confirm' } }
    );

    confirmDuration.add(confirmRes.timings.duration);
    const confirmOk = check(confirmRes, {
        'confirm status 200': (r) => r.status === 200,
        'confirm succeeded':  (r) => ['SUCCEEDED', 'PROCESSING'].includes(r.json('status')),
    });
    errorRate.add(!confirmOk);

    sleep(0.1);
}
