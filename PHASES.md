# Implementation and verification by phase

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

The test commands, infrastructure prerequisites and scope are in TESTING.md. Detailed runtime data is available in the simulator report and Maven Surefire output. Live provider validation and sustained production load qualification require their respective environments.


## Local evaluation measurements

The second 200-order run delivered every order. PostgreSQL measured a mean of 1.05 seconds from READY to the first offer and 17.25 seconds from READY to assignment. Six offers expired and one was rejected. The simulator observed 200 duplicate acceptances rejected, zero orders without riders, zero duplicate assignments, zero capacity violations and zero terminal queue failures. Polling begins after the order-creation burst, which contributes to the measured assignment delay. These measurements describe this local run.
