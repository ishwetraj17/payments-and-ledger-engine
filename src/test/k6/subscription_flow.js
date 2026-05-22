/**
 * k6 load test — Subscription lifecycle flow
 *
 * Usage:
 *   k6 run --vus 20 --duration 60s src/test/k6/subscription_flow.js
 */
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Rate, Trend } from 'k6/metrics';

const errorRate      = new Rate('errors');
const createDuration = new Trend('subscription_create_duration_ms');

export const options = {
    stages: [
        { duration: '10s', target: 5  },
        { duration: '40s', target: 20 },
        { duration: '10s', target: 0  },
    ],
    thresholds: {
        errors:                          ['rate<0.01'],
        http_req_duration:               ['p(95)<600'],
        subscription_create_duration_ms: ['p(99)<500'],
    },
};

const BASE_URL    = __ENV.BASE_URL    || 'http://localhost:8080';
const API_KEY     = __ENV.API_KEY     || 'test-api-key';
const MERCHANT_ID = __ENV.MERCHANT_ID || '00000000-0000-0000-0000-000000000001';
const PLAN_ID     = __ENV.PLAN_ID     || '00000000-0000-0000-0000-000000000099';

const HEADERS = {
    'Content-Type': 'application/json',
    'X-Api-Key':    API_KEY,
};

export default function () {
    const idempotencyKey = `sub-load-${__VU}-${__ITER}`;

    const createPayload = JSON.stringify({
        merchantId:  MERCHANT_ID,
        planId:      PLAN_ID,
        customerId:  `cust-sub-${__VU}`,
        startDate:   new Date().toISOString().slice(0, 10),
        paymentMethodToken: 'tok_visa_test',
    });

    const res = http.post(`${BASE_URL}/api/v1/subscriptions`, createPayload, {
        headers: { ...HEADERS, 'Idempotency-Key': idempotencyKey },
    });

    createDuration.add(res.timings.duration);
    const ok = check(res, {
        'create status 201': (r) => r.status === 201,
        'has subscription id': (r) => r.json('id') !== undefined,
    });
    errorRate.add(!ok);

    sleep(0.2);
}
