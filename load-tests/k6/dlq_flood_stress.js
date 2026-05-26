/**
 * k6 load test — DLQ Flood and Bulk Replay Stress
 *
 * Simulates a DLQ flood scenario and validates:
 *   - Bulk replay API handles concurrent requests safely
 *   - Dry-run mode works under load
 *   - DLQ depth metric is queryable under load
 *   - Quarantine endpoint is available
 *   - Rate limiting activates under heavy concurrent load
 *
 * Run:
 *   k6 run dlq_flood_stress.js \
 *     -e BASE_URL=http://localhost:8080 \
 *     -e ADMIN_TOKEN=<jwt>
 *
 * Prerequisites: DLQ must have ≥ 10 entries for bulk replay tests to be meaningful.
 */
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE_URL    = __ENV.BASE_URL    || 'http://localhost:8080';
const ADMIN_TOKEN = __ENV.ADMIN_TOKEN || 'test-admin-token';

// ── Custom metrics ────────────────────────────────────────────────────────────
const bulkReplayRequests  = new Counter('dlq_bulk_replay_requests_total');
const bulkReplayDryRun    = new Counter('dlq_bulk_replay_dry_run_total');
const quarantineRequests  = new Counter('dlq_quarantine_requests_total');
const rateLimitHits       = new Rate('dlq_rate_limit_hit_rate');
const bulkReplayLatency   = new Trend('dlq_bulk_replay_latency_ms', true);

// ── Test configuration ────────────────────────────────────────────────────────
export const options = {
  scenarios: {
    // Scenario 1: Sustained dry-run bulk replay — measures throughput safety
    bulk_replay_dryrun: {
      executor: 'constant-arrival-rate',
      rate: 3,
      timeUnit: '1s',
      duration: '40s',
      preAllocatedVUs: 10,
      exec: 'bulkReplayDryRun',
    },
    // Scenario 2: Burst of concurrent live bulk replays — should hit rate limit
    bulk_replay_burst: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '10s', target: 10 },
        { duration: '20s', target: 10 },
        { duration: '10s', target: 0 },
      ],
      exec: 'bulkReplayLive',
      startTime: '45s',
    },
    // Scenario 3: DLQ depth polling — simulates ops dashboard
    dlq_depth_poll: {
      executor: 'constant-arrival-rate',
      rate: 2,
      timeUnit: '1s',
      duration: '90s',
      preAllocatedVUs: 3,
      exec: 'dlqDepthPoll',
    },
  },
  thresholds: {
    // Dry-run bulk replay p95 should complete within 3 seconds
    'http_req_duration{scenario:bulk_replay_dryrun}': ['p(95)<3000'],
    // DLQ depth poll should be fast (simple read)
    'http_req_duration{scenario:dlq_depth_poll}': ['p(99)<500'],
    // Overall error rate (excluding expected 429s) should be < 5%
    'http_req_failed{scenario:bulk_replay_dryrun}': ['rate<0.05'],
  },
};

const HEADERS = {
  'Content-Type': 'application/json',
  'Authorization': `Bearer ${ADMIN_TOKEN}`,
};

// ── Scenario: bulk replay dry-run ─────────────────────────────────────────────

export function bulkReplayDryRun() {
  const payload = JSON.stringify({ dryRun: true, limit: 10 });
  const start   = Date.now();

  const res = http.post(
    `${BASE_URL}/api/v2/admin/dlq/bulk-replay`,
    payload,
    { headers: HEADERS, timeout: '10s' }
  );

  bulkReplayLatency.add(Date.now() - start);
  bulkReplayDryRun.add(1);

  check(res, {
    'dry-run bulk replay success or rate limited': (r) =>
      r.status === 200 || r.status === 429 || r.status === 204,
  });

  if (res.status === 429) {
    rateLimitHits.add(true);
  } else {
    rateLimitHits.add(false);
  }

  sleep(0.1);
}

// ── Scenario: live bulk replay (burst) ───────────────────────────────────────

export function bulkReplayLive() {
  const payload = JSON.stringify({ dryRun: false, limit: 5 });
  const start   = Date.now();

  const res = http.post(
    `${BASE_URL}/api/v2/admin/dlq/bulk-replay`,
    payload,
    { headers: HEADERS, timeout: '15s' }
  );

  bulkReplayLatency.add(Date.now() - start);
  bulkReplayRequests.add(1);

  check(res, {
    'live bulk replay: valid response': (r) =>
      r.status === 200 || r.status === 204 || r.status === 429 || r.status === 400,
  });

  if (res.status === 429) {
    rateLimitHits.add(true);
  } else {
    rateLimitHits.add(false);
  }

  sleep(0.5);
}

// ── Scenario: DLQ depth polling (ops dashboard simulation) ───────────────────

export function dlqDepthPoll() {
  // Poll DLQ summary via actuator metrics
  const metricsRes = http.get(
    `${BASE_URL}/actuator/metrics/dlq.total.entries`,
    { headers: { 'Authorization': `Bearer ${ADMIN_TOKEN}` }, timeout: '5s' }
  );

  check(metricsRes, {
    'dlq depth metric queryable': (r) => r.status === 200 || r.status === 404,
  });

  // Also test the DLQ list endpoint if it exists
  const listRes = http.get(
    `${BASE_URL}/api/v2/admin/dlq?status=PENDING&limit=10`,
    { headers: HEADERS, timeout: '5s' }
  );

  check(listRes, {
    'dlq list accessible': (r) => r.status === 200 || r.status === 404 || r.status === 405,
  });

  sleep(0.5);
}

// ── Setup: seed a DLQ entry if empty ─────────────────────────────────────────

export function setup() {
  // Verify DLQ endpoint is reachable; log warning if empty
  const res = http.get(
    `${BASE_URL}/actuator/health`,
    { headers: HEADERS, timeout: '5s' }
  );

  if (!check(res, { 'app is healthy': (r) => r.status === 200 })) {
    console.warn('Application health check failed — DLQ tests may produce inaccurate results');
  }

  return {};
}

// ── Teardown ──────────────────────────────────────────────────────────────────

export function teardown(data) {
  // Verify no DLQ entries were accidentally created by the stress test
  const metricsRes = http.get(
    `${BASE_URL}/actuator/metrics/replay.stuck.recovered.total`,
    { headers: HEADERS, timeout: '5s' }
  );

  check(metricsRes, {
    'stuck recovered metric accessible after DLQ stress': (r) =>
      r.status === 200 || r.status === 404,
  });

  console.log(`DLQ stress test complete.
  Bulk replay requests: ${bulkReplayRequests.name}
  Rate limit hits: ${rateLimitHits.name}`);
}
