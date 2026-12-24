# Evaluator guide and implementation map

Start with the [review options](README.md#choose-a-review-path). The [OpenAPI schema](https://tomatolive-rahuly1606.onrender.com/v3/api-docs) defines the HTTP interface. The [live review](docs/live-review.md) records observed results. Use the [local Docker stack](README.md#local-demo) for repeatable tests that require admin access or an isolated environment.

## What to verify

| Requirement | Action | Expected evidence |
|---|---|---|
| Public entry and protected data | [Check the deployment](DEPLOYMENT.md#check-a-running-service) | Swagger loads, anonymous profile returns 401 |
| M1 · Role boundaries | Create [test actors](README.md#test-logins) and call `GET /api/admin/stats` as a customer | HTTP 403. An unauthenticated request returns 401. |
| M2 · Order retries | Repeat `POST /api/orders` with one key and body, then change the quantity under that key | Identical requests return the same order ID. The changed request returns 409. |
| M3 · Rider location | Post fresh GPS data, then stop for more than 60 seconds and read rider availability | The rider goes offline until a fresh ping arrives. |
| M4 · Dispatch | Mark a paid order ACCEPTED, then READY. Keep rider locations current. | The nearest eligible rider whose row can be locked receives an offer through `GET /api/riders/{id}/offers`. |
| M4 · Acceptance | Submit `POST /api/riders/{id}/offers/{offerId}/accept` twice | The second request returns 409. Check the [assignment and capacity queries](MIGRATIONS.md#check-delivery-invariants). |
| M5 · Tracking | Open `GET /api/orders/{id}/track` as the customer and move the assigned rider toward the destination | [SSE events](README.md#tracking-and-support) show a snapshot, changing position, ETA and completion. |
| M6 · Signed payment | [Submit a signed webhook](README.md#2-mock-gateway-confirms-payment), repeat it and then alter the body without signing again | An identical replay has no second effect. The altered request returns 401. |
| M7 · Support | Ask about payment and delivery through `POST /api/support/ask`. Compare the answer with the same customer’s order. | Check the selected tool, provider and fallback flag. An admin can inspect the [delay category](README.md#questions-for-a-support-review). |
| G1 · Integration tests | Run the [concurrency and recovery cases](#reproduce-the-hard-cases) | No order receives two assignments and no rider exceeds capacity. |
| G2 · Simulator | Run the [200-order scenario](README.md#live-evaluation-batch) | 100 moving riders and 200 completed deliveries. |
| Timed dispatch | Inspect [300-order trials](docs/render-dispatch.md) and the [aggregate CSV](docs/render-dispatch.csv) | Five consecutive trials met the assignment deadline. Delivery completion is reported separately. |
| Bonus features | Follow the [batching, surge and rate-limit checks](README.md#verify-batching-and-surge) | Two ordered stops, a surge-marked attempt and HTTP 429 with `Retry-After`. |
| Daily volume | Compare the [short rate tests](README.md#earlier-rate-tests) with the [endurance procedure](TESTING.md#provider-and-infrastructure-boundaries) | Sustained throughput of 50,000 orders over 24 hours remains unverified. |

## Reproduce the hard cases

Run the [automated suite](TESTING.md#automated-checks) with Docker available. To isolate one case, run `mvn -B -ntp "-Dtest=PlatformTest#concurrentOrdersCannotConsumeSameCapacitySlot" test`. The first ten cases use [PlatformTest](src/test/java/live/tomato/PlatformTest.java). For the final three use [InfrastructureTest](src/test/java/live/tomato/InfrastructureTest.java), for example `mvn -B -ntp "-Dtest=InfrastructureTest#brokerOutagePreservesDispatchUntilRecovery" test`.

| Failure being tested | Method |
|---|---|
| Duplicate customer requests overlap | `concurrentOrderRetriesShareOneCommittedResponse` |
| Two acceptances race for one order | `paidOrderDispatchAndConcurrentAcceptance` |
| Two orders compete for the last slot | `concurrentOrdersCannotConsumeSameCapacitySlot` |
| A nearby rider ignores an offer | `nearestEligibleRiderAndExpiryRedispatch` |
| All riders are initially unavailable | `unavailableRiderSchedulesRepeatedSearchUntilOneComesOnline` |
| GPS expires before the final eligibility check | `staleSelectionUsesNextFreshRiderWithoutBackoff` |
| Two expiry sweeps overlap | `concurrentSweepersOnlyExpireEachOfferOnce` |
| A lost broker delivery is followed by a late failure | `lostDispatchRecoversAndLateFailureIsIgnored` |
| Concurrent acceptances form a route | `concurrentAcceptancesShareOneOrderedRouteVisibleOnlyToItsRider` |
| Surge changes the ranking of equally distant riders | `surgeBreaksDistanceTiesByFreeSlotsAndKeepsNearestFirst` |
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
| 5. Dispatch | DispatchService, DispatchQueue, OfferController, DispatchMetrics | V2 offers and assignments, V4 retries, V6 routes and surge, V7 recovery indexes, V8 operator recovery and V9 claims | Proximity, expiry, concurrent acceptance, capacity, route pairing and recovery |
| 6. Tracking and ETA | TrackingService, TrackingController | Authorized SSE and customer order ETA. Reads current assignment, order and ephemeral location | Distance units, SSE snapshots, live location, status and ETA events, a new snapshot on reconnect and delivery completion. Missed frames are not replayed |
| 7. AI support | SupportController, ToolSelector, ToolProtocol | Read-only support endpoint. Database and Redis facts scoped to the customer | Local fallback, mocked tool selection and outage, ownership denial and factual delivered status. Live provider requires credentials |
| 8. Notifications and admin | OperationsController, AdminBootstrap and transactional domain writes | Inbox, operational lists, aggregate stats and account enablement. V2 notifications and V3 admin audit | Customer access to admin routes is denied |
| 9. Evaluation | EvaluationController, simulator/review.py, simulator/run.py and the Postman collection | Environment-gated actors and per-run reports | [Four-order review](docs/live-review.md), [200-order simulation](docs/render-evaluation.json) and [timed dispatch](docs/render-dispatch.md) |
| 10. Deployment | Dockerfile, compose.yaml, application profiles, deployment guide, GitHub Actions | Health, readiness, Swagger and protected metrics | Local Compose build and readiness, Swagger and OpenAPI retrieval, simulator and Maven tests |

Use the [architecture diagrams](ARCHITECTURE.md) to follow transaction boundaries. The following local figures are historical observations. The [hosted batch report](docs/render-evaluation.json) describes a separate environment.

## Local evaluation measurements

The second 200-order run delivered every order. PostgreSQL measured a mean of 1.05 seconds from READY to the first offer and 17.25 seconds from READY to assignment. Six offers expired and one was rejected. The simulator observed 200 duplicate acceptances rejected, zero orders without riders, zero duplicate assignments, zero capacity violations and zero terminal queue failures. The original simulator revision was not recorded. The current runner starts polling before submitting orders. Use the [five local trials](docs/phase6-dispatch.md) for reproducible recent evidence.
