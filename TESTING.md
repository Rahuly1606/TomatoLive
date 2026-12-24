# Testing Tomato Live

For the hosted service, start with `python simulator/review.py --live --check-only`. It sends public GET requests and checks ten selected operations, two required headers and the tracking media type. Use the Maven suite for the full route inventory. To check behavior, follow the [four-order walkthrough](README.md#terminal-or-ai-agent).

For the newest [Phase 8 validation](docs/phase8-validation.md), see the short trials, independent tracking measurements and reproduction commands. For earlier timed dispatch, see the [five local Phase 6 trials](docs/phase6-dispatch.md) and [earlier Render results](docs/render-dispatch.md). The older timing comparisons below are retained to show what changed.

See the [Phase 4 benchmarks](docs/phase4-performance.md) for local dispatch, order listing and SSE measurements and reproduction steps.

## Recovery and contract checks

Run `mvn -B -ntp verify` with Docker. `RecoveryTest` restores a V10 backup into a separate PostgreSQL container, applies the latest migrations, starts the production profile with new Redis and RabbitMQ instances and verifies the 37 production operations, session continuity, order replay, payment state, active assignments and resumed dispatch. It lets a relay lease expire naturally and checks a historical replay key. It holds a database lock through listener retries and replays a parked incident twice. `PlatformTest` checks 39 evaluation operations, security metadata and protocol errors. `InfrastructureTest` runs the broker, database and Redis disruptions, malformed deliveries and quota scenarios in a separate disposable stack. No real provider credentials are required.

Run `python -B -m unittest discover -s simulator` and `python -B -O -m unittest discover -s simulator` to check that optimization cannot remove acceptance checks. Missing audit counters fail the run.

## Test isolation and CI

The [verification workflow](.github/workflows/test.yml) runs two shuffled suites. One uses PostgreSQL 16 and RabbitMQ 3.13 for existing Compose compatibility. The other exercises PostgreSQL 17 and RabbitMQ 4 with IPv6 preferred. Both use Redis 7. The bundled and standalone image smoke tests use RabbitMQ 4. The Compose compatibility run does not require upgrading an existing broker volume.

Run `mvn -B -ntp verify` with JDK 21 and Docker. Add `-Dtomato.test.parity=true -Djava.net.preferIPv6Addresses=true` for the second configuration. The workflow sets a reproducible random test order for each job. Platform and infrastructure tests run serially within their own Spring contexts and override provider keys and bootstrap settings. A mock HTTP client fails verification if the backend attempts a support provider request. The tests still need Docker and access to uncached build dependencies.

Each image job builds one pinned base-image chain, records the local image ID and starts a disposable application on a random loopback port. Run these steps from the repository root to reproduce the checks. Python 3.10 or newer is required.

```sh
docker build -t tomato-phase6:api .
python -B ci/smoke.py api
docker build -f deploy/Dockerfile -t tomato-phase6:bundled .
python -B ci/smoke.py bundled
```

Smoke checks require readiness, the evaluation API and a signed synthetic order through delivery with tracking. CI generates a CycloneDX inventory from the tested image archive and fails on critical advisories with a known fix. Inspect inventory artifacts and advisory output before a release. Inventory retention is 14 days. Base image digests identify the starting layers. Alpine package upgrades and runtime test service tags can still change. Review automated dependency updates and refresh the inline CI tool digests alongside version changes. This workflow builds and verifies locally on the runner. Hosting provider deployment settings remain separate.

## Customer smoke test

Use this test to verify order creation without a payment secret. Save the example as `smoke.py` outside the repository and run it with Python 3.10+ and assertions enabled. Each invocation creates synthetic accounts and one unpaid order. For a check without writes, use the [public API checks](DEPLOYMENT.md#check-a-running-service).

| Target | Command |
|---|---|
| [Local stack](README.md#local-demo) | `python smoke.py` |
| Render | `python smoke.py https://tomatolive-rahuly1606.onrender.com` |

```python
import json
import sys
import uuid
from urllib.request import Request, urlopen

base = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080").rstrip("/")

def call(path, body=None, token=None, key=None):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode()
    with urlopen(Request(base + path, data=data, headers=headers), timeout=180) as response:
        return json.load(response)

assert call("/actuator/health/readiness")["status"] == "UP"
actors = call("/api/eval/actors", {
    "customers": 1, "restaurants": 1, "riders": 1, "rider_capacity": 2,
    "near": {"lat": 16.5062, "lng": 80.648}
})
token = actors["customers"][0]["token"]
shop = actors["restaurants"][0]
body = {
    "restaurant_id": shop["id"],
    "items": [{"item_id": shop["item_id"], "quantity": 1}],
    "destination": {"address": "Demo entrance", "latitude": 16.51, "longitude": 80.65}
}
key = str(uuid.uuid4())
order = call("/api/orders", body, token, key)
retry = call("/api/orders", body, token, key)
assert retry["id"] == order["id"]
assert order["total"] == 15600
current = call("/api/orders/" + order["id"], token=token)
assert current["status"] == "PLACED"
support = call("/api/support/ask", {
    "order_id": order["id"], "question": "Has my payment succeeded?"
}, token)
print(order["id"], current["status"], current["payment_status"])
print(support["provider"], support["fallback"], support.get("tool"))
```

A passing run prints one UUID, `PLACED`, the payment state and support metadata. A local fallback is valid for this check. The test does not exercise a payment or prove provider availability. For a failure, record the failing path, HTTP status and time. Omit tokens and actor responses from logs. See [common errors](README.md#troubleshooting).

## Pick the right test

| Scope | Run from the repository root | Inspect |
|---|---|---|
| Public API contract | `python simulator/review.py --live --check-only` | Readiness, Swagger, required methods, headers and SSE media type |
| Four hosted deliveries | [Review command and credentials](README.md#terminal-or-ai-agent) | Mock payments, route order, capacity, final deliveries and support tools |
| Transaction and outage tests | `mvn -B -ntp verify` | `target/surefire-reports/` |
| One signed delivery | [Compose walkthrough](README.md#local-demo) | `reports/simulation.json` |
| Moving rider and SSE | `python simulator/run.py --verify-tracking` | Movement, lower ETA and terminal state |
| Throughput and saturation | [Paced scenario](#paced-daily-volume-test) | Arrivals within each window and drain time separately |

Use an isolated local stack for simulations and load tests. Let previous GPS samples expire for over 60 seconds before reusing a pickup area. Copy reports before another run overwrites them.

## Automated checks

Run `mvn -B -ntp clean verify` from the repository root with JDK 21, Maven 3.9+ and Docker running. This builds the executable JAR and runs the full test suite. The integration tests override provider keys and disable bootstrap even when credentials are inherited. Surefire writes results to `target/surefire-reports/`. The evaluation contract test also exports `target/openapi.json`. Ignore the random server port when comparing runs.

For tests alone, run `mvn -B -ntp test`. Testcontainers creates disposable PostgreSQL, RabbitMQ and Redis services. The tests pause Redis, restart RabbitMQ, disconnect database clients and restore a dump into a separate database. The SSE test holds 50 authenticated subscriptions open until each receives a snapshot. The first run requires network access for dependencies and container images.

| Test | Coverage |
|---|---|
| PlatformTest | HTTP authentication, session rotation and revocation, role checks, order pricing and replay, ownership, cancellation, paid status transitions, RabbitMQ dispatch, offer deadline, rejection and retry, duplicate acceptance, simultaneous orders competing for one slot, Redis expiry, tracking and local support |
| InfrastructureTest | Deliberate dependency outages, durable parking, quota exhaustion and database restoration |
| RecoveryTest | Production restart on restored data, session continuity, replay and incident redelivery |
| StreamSamplesTest | Concurrent sample reuse, expiry and customer isolation |
| ApiRequestsTest | Error sanitization, request IDs and retry headers |
| WebhookServiceTest | Exact raw bytes, invalid MAC, timestamp windows, malformed signature |
| SupportControllerTest | Tool routing, provider outage, ownership checks and exclusion of model-generated delivery facts |
| TrackingServiceTest | Haversine units and zero distance |
| AdminBootstrapTest | Invalid administrative emails, blank passwords and UTF-8 byte limits |
| TrackingAdmissionTest | Stream saturation before order lookup and permit release on authorization failure |

Phase 3 also exercises cross-batch reports, menus, checkout and dispatch, synthetic session expiry, UTF-8 login limits, fixed-size and chunked webhook requests, separate webhook quotas, replay across the V10 transition and stale GEO cleanup in PlatformTest. SupportControllerTest checks keyword filtering and local fallback when the provider budget is exhausted. Model calls use mocks. A successful suite does not measure provider availability or ingress limits.

The cross-order race deliberately creates two pending offers for a single-capacity rider. Both transactions can enter the service concurrently. The test requires exactly one commit. The expiry test advances a persisted offer deadline, while the simulator also leaves an actual offer unanswered for 30 seconds.

## End-to-end simulation

Start the [Compose stack](README.md#local-demo) with evaluation enabled. From the repository root, run the G2 scenario with 200 orders, 100 moving riders, 10 restaurants and 100 customers.

```sh
python simulator/run.py
```

The runner uses Python's standard library. It reads the signing secret from the process environment or the project-local `.env`. It creates actors through the public evaluation endpoint. It sends GPS updates, repeats order requests, signs each payment, drives restaurant transitions, polls riders, rejects an offer, lets another expire and tries to accept each successful assignment twice. It retrieves SSE snapshots and verifies each final rider against the customer-visible order. The evaluation report checks workload at acceptance using [V9 snapshots](MIGRATIONS.md#check-delivery-invariants). Counts refer to the order IDs in that run.

The run exits nonzero on incomplete delivery, duplicate assignments, capacity violations or unexpected HTTP errors. The terminal report is also stored in `reports/simulation.json`. Client-observed latencies include polling cadence and the initial burst of order creation. Database intervals measure READY to first offer and READY to acceptance. Run the simulator in a dedicated evaluation environment because it creates persistent accounts and order history.

## Paced daily-volume test

Run `python -u simulator/run.py --daily-target 50000` in an evaluation-enabled local deployment. The command schedules arrivals against a monotonic clock while separate workers move riders and handle offers. By default it runs 180 seconds at 50,000/86,400 orders per second and 120 seconds at five times that rate. Each stage drains before the next begins. Setup time is excluded. Options include `--average-seconds`, `--peak-seconds`, `--peak-multiplier` and `--timeout` (maximum drain time per stage). Keep the run within the actors' access-token lifetime. Each stage can audit up to 1,000 orders.

The timestamped JSON in `reports/` gives scheduled arrivals, creations and completions inside each window, eventual completions, drain time and a database audit scoped to the stage. Launch lag measures time from the scheduled arrival to worker entry. Create latency includes client-side request preparation and the create HTTP call. Lifecycle latency runs from scheduled arrival through a customer GET confirming delivery. Percentiles use nearest ranks. Each stage requires all scheduled orders to complete, at most one creation to cross the window boundary, zero unexpected errors and zero audited assignment, capacity or queue failures.

The runner uses 100 riders with capacity two, five-second GPS cycles, three-second offer polling cycles, ten restaurants and 100 customers by default. It exercises idempotent requests, signed payments, the restaurant lifecycle, asynchronous dispatch, duplicate acceptance protection and sampled SSE snapshots. Restaurant preparation and rider travel are accelerated. Run results characterize short-window service throughput with this actor mix. A full-day endurance test, long-lived tracking connections and representative pickup and travel durations require separate workloads.

For container telemetry on Windows, run `./simulator/sample-resources.ps1` from the project root in a second shell during actor setup. It writes timestamped Docker CPU and memory readings to `reports/resources-*.csv`. Compare samples within the JSON stage timestamps to exclude actor provisioning. Separate evaluation batches use distinct rider pools even at the same coordinates.

### Timed rider assignment

On revision `a2eb3f8`, trials 3–7 each reached 300 assignments by 120 seconds on both the client and database measures, with no duplicate assignments. [Reproduce the 110-second arrival schedule](README.md#timed-dispatch-on-render) or inspect the [per-trial CSV](docs/render-dispatch.csv). This benchmark uses long polling and concurrent idempotency checks. The official simulator may use different arrival and polling patterns.

#### Earlier 90-second schedule

Use an isolated evaluation instance. This run creates one warm-up order followed by 300 orders for 100 riders. It schedules arrivals over the first 90 seconds of a 120-second window. The remaining 30 seconds are inside the deadline. The simulator waits for deliveries afterward and counts late acceptances separately.

```sh
python -u simulator/run.py --keep-alive --riders 100 --daily-target 21600 --average-seconds 4 --peak-multiplier 10 --peak-seconds 120 --peak-issue-seconds 90 --order-workers 48 --wait-for-offers
```

The rate parameters select 300 orders (21,600 / 86,400 × 10 × 120). The optional `--wait-for-offers` flag uses one waiting GET per rider. Omit it to compare ordinary polling. With `--peak-issue-seconds`, the peak stage requires all acceptance responses within the window, along with completed deliveries and clean audits. The client clock includes network delay. This is a project simulation, and the organizer controls the official workload.

The [Render timing report](docs/render-assignment.json) records a 90-second arrival run with 300 orders assigned to 100 distinct riders in 108.80 seconds. Neon timestamps were matched to the exact order IDs. All deliveries eventually finished. The deadline applies to assignment. Server and client measurements use different clocks and observation points. An earlier 90-second run reached 300 assignments in 117.99 seconds with five read timeouts. The final client allows 45 seconds for a waiting GET, including the intentional 15-second wait. This does not extend the assignment deadline.

Results depend on arrival timing and polling mode. With arrivals spread over 110 seconds, the long-poll run assigned 255 by the deadline and a conventional polling run on the preceding build assigned 224. The successful run does not establish a guarantee for other traffic patterns.

### 110-second arrival comparison

These [five earlier Render runs](docs/render-assignment-110.json) predate the worker and pool changes. They used 100 riders, 300 orders spread over 110 seconds, a separate warm-up order and the same 120-second assignment deadline. To reproduce the last configuration on an isolated local instance, run the following command.

```sh
python -u simulator/run.py --keep-alive --riders 100 --daily-target 21600 --average-seconds 4 --peak-multiplier 10 --peak-seconds 120 --peak-issue-seconds 110 --order-workers 48 --wait-for-offers --parallel-replay
```

By default each customer checks an idempotent retry before starting payment. With `--parallel-replay`, the client submits the same check alongside payment and requires all 300 matching responses. Both modes require explicit rider acceptance.

| Backend | Replay | Client acceptances by 120 s | Neon assignments by 120 s | Last Neon assignment (s) |
|---|---|---:|---:|---:|
| 5b6f877 | Sequential | 281 | 280 | 124.30 |
| 32fd0b4 | Sequential | 298 | 297 | 121.12 |
| 32fd0b4 | Sequential | 285 | 284 | 122.82 |
| 32fd0b4 | Parallel | 300 | 299 | 120.33 |
| 32fd0b4 | Parallel | 300 | 300 | 119.53 |

The independent database audit matched each run's order IDs and compared PostgreSQL assignment timestamps to the client UTC start. The simulator measures elapsed time on a monotonic clock. Small clock offsets can change near-deadline counts. Only the last run passed both checks, with 93 distinct riders receiving orders. All deliveries eventually finished. The results show a narrow margin and do not establish repeatable performance on the free instance.

### Local result for 50,000 orders per day

The December 22 evaluation completed all 453 scheduled orders. The corrected run used the two default windows. An earlier attempt stopped during report aggregation and is excluded.

| Metric | Daily average, 180 seconds | Five-times peak, 120 seconds |
|---|---:|---:|
| Scheduled / created in window | 105 / 105 | 348 / 348 |
| Delivered within window / after drain (total) | 103 / 105 | 337 / 348 |
| Drain time | 0.75 s | 3.39 s |
| Order creation latency, p95 | 47 ms | 78 ms |
| Mean READY to first offer | 138 ms | 156 ms |
| Scheduled arrival to confirmed delivery, p95 | 3.22 s | 3.35 s |

Both database audits reported zero duplicate assignments, capacity violations and terminal queue failures. All 453 deliberate duplicate acceptance attempts were blocked. The final readiness check returned UP. The original JSON and Docker samples were local artifacts under the ignored `reports/` directory. They are absent from a fresh clone. During the peak stage the nine backend samples averaged 33.6% CPU and reached 728 MiB of memory. RabbitMQ had the largest sampled CPU spikes, reaching 510% (about 5.1 cores). Sampling covers the whole container, including health checks.

## Dispatch recovery

Phase 2 regression tests in PlatformTest block the relay scheduler while an expired offer supersedes a claim, recover an abandoned claim, pause a detail request during cancellation, race login and refresh against account disablement, and verify that a later capacity reduction does not change a recorded workload. The blocking tests require disposable PostgreSQL containers. They use explicit database locks and observe waiting connections.

PlatformTest checks account disablement during kitchen and rider work, operator closure at three stages, search timeout with a previously offered rider, concurrent retries of one failure, stale dead letters and RabbitMQ delivery after recovery. The OpenAPI test checks the original 37 operations and two admin actions, required headers and tracking response media type. The timeout fixture ages the READY timestamp so the test does not wait for the full production window.

The dispatch recovery test starts with an aged READY order without an outbox entry. It checks for two unsuccessful searches before adding a rider and verifying that one offer arrives. The recovery scheduler runs every 30 seconds. Orders with a recent attempt, pending offer, assignment, scheduled job or archived terminal failure are excluded.

## Postman collection import

The collection checks HTTP 200 on each request and verifies the order is paid and READY. The payment script uses the Newman 6 sandbox's built-in crypto-js module. The collection ends after the support request. Use the simulator for automatic rider acceptance and delivery. Each collection execution creates persistent local fixtures, including a READY order that will keep retrying until a rider accepts it.

Import `postman/TomatoLive.postman_collection.json`. Set a Postman environment variable named `webhook_secret` to the evaluation deployment's signing secret. Run the collection in order to create actors, place and pay for an order, advance the restaurant state and query support. Collection variables hold the actor tokens for the local session. Import the OpenAPI JSON from `/v3/api-docs` for additional endpoints.

## Provider and infrastructure boundaries

Use `node simulator/streams.mjs 1000 --distinct` for 1,000 different orders across 100 customers. The opt-in `LocalPerformanceBenchmark#localWorkloads` uses this distribution and counts both order and session queries. Run `node simulator/streams.mjs 2000` against the loopback evaluation API with Node 22+. The client ramps up in groups of 25 with 300 ms pauses to reach 2,000 concurrent subscriptions across 100 orders and ten customer accounts. It checks order IDs, heartbeat delivery and the status change after cancellation. The result is saved in `reports/streams-*.json`.

The historical endurance attempts were interrupted. The five two-minute trials do not establish a 24-hour result.

Run `python -u simulator/run.py --endurance --orders 50000` from the repository root for the 24-hour test. It creates persistent evaluation accounts, rotates refresh tokens in memory on a staggered schedule, and sends an order every 1.728 seconds. Keep the host and Docker running. Each run has its own `reports/endurance-*/progress.json` checkpoint updated every ten scheduled orders. Only a final passed state indicates completion. The runner stops on a scheduling gap above 60 seconds. Its final audits use groups of 1,000 orders. V9 workload snapshots include active work across group boundaries. Legacy rows still require separate reconciliation.

Provider quota exhaustion triggers a cooldown of at least 15 minutes per application instance. For a transient HTTP 429, the service uses a numeric `Retry-After` value or defaults to 60 seconds. During the cooldown, support checks ownership and returns current order facts through the local fallback.

The automated suite covers local fallback, mocked tool selection and outages without provider credentials. The [hosted review](docs/live-review.md) separately verifies Groq tool selection. Testing OpenAI requires a configured API key and a tool-capable Responses API model.
