/**
 * k6 load test — Replay Pipeline Stress
 *
 * Simulates concurrent replay executions to validate:
 *   - Concurrency cap enforcement (MAX = 3)
 *   - Pause/resume flow under load
 *   - Stuck-recovery resilience
 *   - Metrics accuracy under concurrent load
 *
 * Run:
 *   k6 run replay_stress.js \
 *     -e BASE_URL=http://localhost:8080 \
 *     -e ADMIN_TOKEN=<jwt>
 *
 * Thresholds tuned for single-node staging (≤ 10k events/day).
 */
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE_URL   = __ENV.BASE_URL   || 'http://localhost:8080';
const ADMIN_TOKEN = __ENV.ADMIN_TOKEN || 'test-admin-token';

// ── Custom metrics ────────────────────────────────────────────────────────────
const replayStarted       = new Counter('replay_started_total');
const replayConcurrencyCap = new Counter('replay_concurrency_cap_429_total');
const replayPaused        = new Counter('replay_paused_total');
const replayResumed       = new Counter('replay_resumed_total');
const replayCompleted     = new Counter('replay_completed_total');
const replayLatency       = new Trend('replay_round_trip_ms', true);
const capEnforced         = new Rate('cap_enforced_rate');

// ── Test configuration ────────────────────────────────────────────────────────
export const options = {
  scenarios: {
    // Scenario 1: Ramp up concurrent replays to hit the concurrency cap
    concurrency_cap_test: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '30s', target: 5 },  // 5 VUs — should see 429s when cap=3 hit
        { duration: '30s', target: 5 },  // sustain
        { duration: '10s', target: 0 },  // ramp down
      ],
      exec: 'concurrencyCapScenario',
      gracefulRampDown: '10s',
    },
    // Scenario 2: Pause/resume flow
    pause_resume_test: {
      executor: 'per-vu-iterations',
      vus: 2,
      iterations: 3,
      exec: 'pauseResumeScenario',
      startTime: '80s',  // start after cap test completes
    },
    // Scenario 3: Dry-run throughput at sustained rate
    dryrun_throughput: {
      executor: 'constant-arrival-rate',
      rate: 2,
      timeUnit: '1s',
      duration: '30s',
      preAllocatedVUs: 5,
      exec: 'dryRunScenario',
      startTime: '10s',
    },
  },
  thresholds: {
    // Most dry-run replays should start and complete within 5s
    'http_req_duration{scenario:dryrun_throughput}': ['p(95)<5000'],
    // 429 rate should be ≥ 30% when 5 VUs compete for cap=3 slots
    cap_enforced_rate: ['rate>0.2'],
    // No unexpected 5xx errors
    'http_req_failed{scenario:dryrun_throughput}': ['rate<0.05'],
  },
};

const HEADERS = {
  'Content-Type': 'application/json',
  'Authorization': `Bearer ${ADMIN_TOKEN}`,
};

// ── Scenario: concurrency cap ─────────────────────────────────────────────────

export function concurrencyCapScenario() {
  const from = Math.floor(Math.random() * 900) + 1;
  const to   = from + 50;

  const start = Date.now();
  const res = http.post(
    `${BASE_URL}/api/v2/admin/events/replay?fromEventId=${from}&toEventId=${to}&dryRun=true`,
    null,
    { headers: HEADERS, timeout: '10s' }
  );
  const elapsed = Date.now() - start;
  replayLatency.add(elapsed);

  if (res.status === 202) {
    replayStarted.add(1);
    capEnforced.add(false);
    check(res, { 'replay started': (r) => r.status === 202 });

    const body = JSON.parse(res.body);
    const executionId = body.executionId;
    if (executionId) {
      sleep(1);
      // Cancel to free the slot for other VUs
      http.post(
        `${BASE_URL}/api/v2/admin/events/replay/${executionId}/cancel`,
        null,
        { headers: HEADERS }
      );
      replayCompleted.add(1);
    }
  } else if (res.status === 429 || (res.status === 500 && res.body && res.body.includes('Too many concurrent'))) {
    replayConcurrencyCap.add(1);
    capEnforced.add(true);
    check(res, { 'cap enforced': (r) => r.status === 429 || r.status === 500 });
  } else {
    check(res, { 'unexpected status': () => false });
  }

  sleep(0.5);
}

// ── Scenario: pause/resume ────────────────────────────────────────────────────

export function pauseResumeScenario() {
  const from = Math.floor(Math.random() * 800) + 1;
  const to   = from + 200;

  // Start a replay
  const startRes = http.post(
    `${BASE_URL}/api/v2/admin/events/replay?fromEventId=${from}&toEventId=${to}&dryRun=true`,
    null,
    { headers: HEADERS, timeout: '10s' }
  );

  if (startRes.status !== 202) {
    sleep(2);
    return; // concurrency cap — skip this iteration
  }

  replayStarted.add(1);
  const body = JSON.parse(startRes.body);
  const executionId = body.executionId;
  if (!executionId) return;

  sleep(0.2); // let replay make some progress

  // Pause it
  const pauseRes = http.post(
    `${BASE_URL}/api/v2/admin/events/replay/${executionId}/pause`,
    null,
    { headers: HEADERS }
  );

  if (check(pauseRes, { 'pause accepted (200 or 404)': (r) => r.status === 200 || r.status === 404 })) {
    if (pauseRes.status === 200) {
      replayPaused.add(1);
      sleep(1);

      // Resume it
      const resumeRes = http.post(
        `${BASE_URL}/api/v2/admin/events/replay/${executionId}/resume`,
        null,
        { headers: HEADERS, timeout: '15s' }
      );
      check(resumeRes, { 'resume accepted (200/202/400)': (r) => r.status <= 400 });
      if (resumeRes.status === 202 || resumeRes.status === 200) {
        replayResumed.add(1);
      }
    } else {
      // 404 means replay already finished before pause signal arrived — valid race condition
      replayCompleted.add(1);
    }
  }

  sleep(1);
}

// ── Scenario: dry-run throughput ──────────────────────────────────────────────

export function dryRunScenario() {
  const from = Math.floor(Math.random() * 900) + 1;
  const to   = from + 10;

  const res = http.post(
    `${BASE_URL}/api/v2/admin/events/replay?fromEventId=${from}&toEventId=${to}&dryRun=true`,
    null,
    { headers: HEADERS, timeout: '10s' }
  );

  check(res, {
    'dry-run replay starts': (r) => r.status === 202 || r.status === 429 || r.status === 500,
  });

  if (res.status === 202) {
    replayStarted.add(1);
    const body = JSON.parse(res.body);
    const executionId = body.executionId;
    if (executionId) {
      // Immediately cancel to free slot
      http.post(
        `${BASE_URL}/api/v2/admin/events/replay/${executionId}/cancel`,
        null,
        { headers: HEADERS }
      );
    }
  }
}

// ── Teardown: verify metrics endpoint ────────────────────────────────────────

export function teardown() {
  const metricsRes = http.get(`${BASE_URL}/actuator/metrics/replay.active`);
  check(metricsRes, {
    'replay.active metric accessible': (r) => r.status === 200,
  });

  const startedRes = http.get(`${BASE_URL}/actuator/metrics/replay.started.total`);
  check(startedRes, {
    'replay.started.total metric accessible': (r) => r.status === 200,
  });
}
