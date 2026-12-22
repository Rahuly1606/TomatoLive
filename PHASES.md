# Evaluator guide and implementation map

Start with the [live API](README.md#choose-a-review-path). Use the [OpenAPI schema](https://tomatolive-rahuly1606.onrender.com/v3/api-docs) for request fields and [test actors](README.md#test-logins) for credentials. For an unattended run, use the [Python example](TESTING.md#customer-smoke-test). The table below separates behavior a reviewer can observe directly from concurrency and recovery checks that need isolated services.

## What to verify

| Requirement | Action | Expected evidence |
|---|---|---|
| Public entry and protected data | [Check the deployment](DEPLOYMENT.md#check-a-running-service) | Swagger loads, anonymous profile returns 401 |
| Role boundaries | Create actors with `POST /api/eval/actors`. Call `GET /api/admin/stats` as a customer | 403. Use only your own generated accounts |
| Safe retries | Repeat `POST /api/orders` with one key and body, then change quantity under the same key | One UUID across identical requests, 409 for the change |
| Signed payment | [Submit the webhook](README.md#walk-through-one-order) through `POST /api/payments/webhook`. Repeat the signed event within tolerance | `GET /api/orders/{id}` shows one successful payment. The restaurant can now accept |
| Asynchronous assignment | Post ACCEPTED then READY to `POST /api/orders/{id}/status`. Maintain fresh GPS with `POST /api/riders/{id}/location` | An eligible rider sees a pending offer at `GET /api/riders/{id}/offers` |
| Single winner | Submit `POST /api/riders/{id}/offers/{offerId}/accept` twice | A second acceptance cannot add an assignment. Check [database invariants](MIGRATIONS.md#check-delivery-invariants) |
| Live ETA | Open `GET /api/orders/{id}/track` as the customer, then move the assigned rider toward delivery | SSE snapshot, changing position and ETA, then a terminal event. Use [tracking verification](README.md#tracking-and-support) for repeatability |
| Grounded support | Ask `POST /api/support/ask` about [payment and delivery](README.md#questions-for-a-support-review) | Compare facts with order detail. Record fallback separately |
| Daily volume | Read the [rate results](README.md#load-test-results) and [load report](docs/render-load.json) | Average window passed, burst missed deadline. Neither establishes sustained live capacity |

## Reproduce the hard cases

Run the [automated suite](TESTING.md#automated-checks) with Docker available. To isolate one case, run `mvn -B -ntp "-Dtest=PlatformTest#concurrentOrdersCannotConsumeSameCapacitySlot" test`. Substitute any method below from [PlatformTest.java](src/test/java/live/tomato/PlatformTest.java).

| Failure being tested | Method |
|---|---|
| Duplicate customer requests overlap | `concurrentOrderRetriesShareOneCommittedResponse` |
| Two acceptances race for one order | `paidOrderDispatchAndConcurrentAcceptance` |
| Two orders compete for the last slot | `concurrentOrdersCannotConsumeSameCapacitySlot` |
| A nearby rider ignores an offer | `nearestEligibleRiderAndExpiryRedispatch` |
| All riders are initially unavailable | `unavailableRiderSchedulesRepeatedSearchUntilOneComesOnline` |
| A stale location might win selection | `locationFreshnessUsesDeviceTimeAndRedisExpiry` |
| Queue is unavailable at dispatch | `brokerOutagePreservesDispatchUntilRecovery` |
| Redis stops responding | `redisTimeoutReturnsRetryableResponseAndRecovers` |
| Database connections drop | `postgresConnectionLossAndBackupRestore` |

For smaller checks, inspect [payment signatures](src/test/java/live/tomato/payment/WebhookServiceTest.java), [support authorization and routing](src/test/java/live/tomato/support/SupportControllerTest.java) and [distance calculations](src/test/java/live/tomato/tracking/TrackingServiceTest.java).

## Source map by phase

| Phase | Implementation and files | API and persistence | Verification |
|---|---|---|---|
| 1. Foundation | pom.xml, TomatoApplication, auth, common, config | Session APIs and profile. V1 accounts and sessions, V5 contact details | Registration, login, duplicate email, token rotation, access denial and signature validation |
| 2. Order and restaurant | CatalogController, OrderService, OrderController | Catalog, addresses, orders, status and history. V2 price snapshots, idempotency constraints and transitions | Creation, replay, payload conflict, customer ownership, unpaid acceptance and cancellation |
| 3. Payment | WebhookService, WebhookController | Signed webhook. V2 payments and unique payment events | Raw body signature, timestamp tolerance and duplicate successful payment |
| 4. Rider and location | Locations, RiderController | Rider availability and location APIs. V2 capacity counters and Redis GEO plus expiring GPS hashes | Stale location rejection and automatic expiry using Redis |
| 5. Dispatch | DispatchService, DispatchQueue, OfferController, DispatchMetrics | Offers, decisions, durable jobs, retries, pending/expired offers and atomic assignments. V2 and V4 | Nearest eligible selection, deadline, expiry retry, simultaneous acceptance and cross-order capacity competition |
| 6. Tracking and ETA | TrackingService, TrackingController | Authorized SSE and customer order ETA. Reads current assignment, order and ephemeral location | Distance units, SSE snapshots, live location, status and ETA events, reconnection and delivery completion |
| 7. AI support | SupportController | Read-only support endpoint. Database and Redis facts scoped to the customer | Local fallback, mocked tool selection and outage, ownership denial and factual delivered status. Live provider requires credentials |
| 8. Notifications and admin | OperationsController, AdminBootstrap and transactional domain writes | Inbox, operational lists, aggregate stats and account enablement. V2 notifications and V3 admin audit | Customer access to admin routes is denied |
| 9. Evaluation | EvaluationController, simulator/run.py, Postman collection and src/test | Environment-gated actor creation and per-run reports | 100 riders, 10 restaurants, 100 customers, 200 completed orders, one expired offer, one rejected offer, zero duplicate assignments in the baseline run |
| 10. Deployment | Dockerfile, compose.yaml, application profiles, deployment guide, GitHub Actions | Health, readiness, Swagger and protected metrics | Local Compose build and readiness, Swagger and OpenAPI retrieval, simulator and Maven tests |

Use the [architecture diagrams](ARCHITECTURE.md) to follow transaction boundaries. The following local figures are historical observations. The [hosted batch report](docs/render-evaluation.json) describes a separate environment.

## Local evaluation measurements

The second 200-order run delivered every order. PostgreSQL measured a mean of 1.05 seconds from READY to the first offer and 17.25 seconds from READY to assignment. Six offers expired and one was rejected. The simulator observed 200 duplicate acceptances rejected, zero orders without riders, zero duplicate assignments, zero capacity violations and zero terminal queue failures. Polling begins after the order-creation burst, which contributes to the measured assignment delay. These measurements describe this local run.
