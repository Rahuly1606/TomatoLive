# Tomato Live architecture

## Follow one order through the code

Use the order UUID to correlate the [HTTP walkthrough](README.md#walk-through-one-order), database rows and simulator results. The API and workers run in the same Spring Boot process. A broker message crosses the transaction boundary between kitchen readiness and rider selection.

| Boundary | Owner | What becomes durable |
|---|---|---|
| Customer submits a cart | [Order service](src/main/java/live/tomato/order/OrderService.java) | One response per customer and idempotency key, item prices and initial status |
| Gateway signs payment | [Payment module](src/main/java/live/tomato/payment) | Event identity and payment outcome, independent of food preparation |
| Restaurant marks READY | [Order module](src/main/java/live/tomato/order) | Status history and intent to dispatch in the same commit |
| Worker searches | [Dispatch module](src/main/java/live/tomato/dispatch) | A pending offer or a scheduled retry |
| Rider accepts | [Dispatch service](src/main/java/live/tomato/dispatch/DispatchService.java) | Acceptance increments the active count and creates the assignment in one transaction. Pending offers reduce available slots during selection but leave the active count unchanged. |
| Customer watches | [Tracking module](src/main/java/live/tomato/tracking) | The stream reads current state. GPS and stream connections are temporary |

### Why two races require different checks

**Two responses to one order.** Both can arrive before either client sees the other's result. Order locking serializes the decision. A unique assignment key also prevents a second committed rider for the same order.

**Two orders competing for one rider.** The orders have different locks. Both workers may observe the last free slot. The conditional rider update at acceptance decides which transaction can reserve it. A failed reservation cannot commit an assignment. Completion releases capacity. [Inspect these invariants locally](MIGRATIONS.md#check-delivery-invariants).

### How support obtains facts

The [support controller](src/main/java/live/tomato/support/SupportController.java) checks customer ownership before answering. The [selector](src/main/java/live/tomato/support/ToolSelector.java) filters intent words and applies budgets and cooldowns. The [protocol adapters](src/main/java/live/tomato/support/ToolProtocol.java) build provider requests and accept only a known lookup name. A configured provider selects a lookup from the [six supported tools](README.md#questions-for-a-support-review). The application formats the response using authorized state. Provider failures fall back to local selection. No model call is needed to accept a payment or dispatch an order.

## Design trade-offs

V10 isolates actor batches with a server-generated UUID on accounts. Normal accounts have a null run. Discovery, menu reads, checkout and dispatch match the restaurant's run using null-safe comparisons. Reports authorize the complete order set against the authenticated customer's identity or batch before aggregation. This does not broaden customer access to individual orders.

Redis still expires each GPS hash 60 seconds after the device timestamp. Every five seconds a maintenance task scans a page of the GEO index, with a requested count of 256. A Lua script checks the hash and removes stale members atomically with respect to pings. Physical removal can lag freshness expiry by a scan cycle, especially for large fleets or during Redis outages.

| Decision | Benefit | Cost or failure mode |
|---|---|---|
| One Spring Boot application with separate HTTP and RabbitMQ workers | A single build can run the entire lifecycle. The READY request commits before asynchronous selection. Riders can opt into a 15-second offer wait. | The API, tracking and workers compete for CPU and database connections. Independent scaling would require separating these roles. |
| PostgreSQL outbox and confirmed queue publish | READY and the dispatch intent commit together. A broker outage leaves work available for retry. | A crash after publication can produce a duplicate job. The worker locks the order and rechecks eligibility before issuing an offer. |
| Redis GEO with expiring GPS, PostgreSQL for reservations | Proximity search stays fast. An assignment depends on a transactional capacity check at acceptance. | An old GEO member can remain after its GPS expires. Search filters stale locations. A Redis restart requires fresh pings. |
| Customer SSE with two-second sampling | A reconnect can start from current authorized state without maintaining a replay log. | Cost grows with open connections. Brief intermediate changes may be missed. Distance-based ETA does not account for traffic. |
| Single free Render container for evaluation | Judges can exercise the API without local infrastructure. | Cold starts, shared CPU and temporary Redis and RabbitMQ state. Production needs persistent storage, independent resource budgets and a sustained load test. |

The [README](README.md#load-test-results) records measured throughput and limitations. The [Flyway migrations](src/main/resources/db/migration) define the database constraints.

## Runtime

```mermaid
flowchart LR
  API[REST and SSE clients] --> App[Spring Boot]
  App --> PG[(PostgreSQL)]
  App --> Redis[(Redis GEO and expiring GPS)]
  PG --> Relay[Outbox relay]
  Relay --> MQ[RabbitMQ dispatch]
  MQ --> Worker[Dispatch worker]
  Worker --> PG
  Worker --> Redis
  App --> AI[Groq or OpenAI tool selection]
```

## Database

```mermaid
erDiagram
  ACCOUNTS ||--o{ SESSIONS : owns
  ACCOUNTS ||--o{ ADDRESSES : saves
  ACCOUNTS ||--o| RESTAURANTS : operates
  ACCOUNTS ||--o| RIDERS : delivers
  RESTAURANTS ||--o{ MENU_ITEMS : lists
  RESTAURANTS ||--o{ ORDERS : prepares
  ACCOUNTS ||--o{ ORDERS : places
  ORDERS ||--|{ ORDER_ITEMS : contains
  ORDERS ||--|| PAYMENTS : bills
  ORDERS ||--o{ WEBHOOK_EVENTS : records
  ORDERS ||--o{ ORDER_HISTORY : records
  ORDERS ||--o{ OFFERS : receives
  RIDERS ||--o{ OFFERS : receives
  ORDERS ||--o| ASSIGNMENTS : reserves
  ACCOUNTS ||--o{ ORDER_KEYS : submits
  ORDERS ||--o{ ORDER_KEYS : identifies
  ACCOUNTS ||--o{ ADMIN_AUDIT : acts
  ORDERS ||--o| OUTBOX : schedules
  ORDERS ||--o{ FAILED_DISPATCH_JOBS : escalates
  ORDERS ||--o{ DISPATCH_RECOVERIES : retries
  ORDERS ||--o| FULFILMENT_CLOSURES : closes
  ORDERS ||--o| ASSIGNMENT_LOAD : records
  ORDERS ||--o{ DISPATCH_ATTEMPTS : records
  RIDERS ||--o{ ASSIGNMENTS : handles
  ORDERS ||--o{ NOTIFICATIONS : generates
```

## Order lifecycle

```mermaid
stateDiagram-v2
  [*] --> PLACED
  PLACED --> ACCEPTED: paid and restaurant accepts
  PLACED --> CANCELLED: customer or restaurant supplies reason
  ACCEPTED --> READY
  READY --> PICKED_UP: assigned rider
  PICKED_UP --> DELIVERED: release slot
  ACCEPTED --> CANCELLED: operator closure
  READY --> CANCELLED: operator closure of assigned or archived work
  PICKED_UP --> CANCELLED: operator closure and slot release
```

## Dispatch

**Selection.** Redis GEO ranks riders within the configured pickup radius (15 km by default). Dispatch starts with the nearest 64 entries and uses one extra result to detect truncation. If that group has no eligible rider or suggests surge, dispatch expands the prefix to 256, 1,024 and 4,096 as needed, then checks the full radius if still inconclusive. Additional supply can only reduce pressure. PostgreSQL counts pending reservations per candidate using the existing rider and expiry index. The search excludes expired GPS records, unavailable riders, disabled accounts and riders already offered this order. Each active delivery and each unexpired pending offer uses one potential slot. Workers skip locked rider rows and recheck GPS and capacity after selection. If the first pass saw spare slots but could not create an offer, the worker refreshes the candidates once before scheduling a retry.

**Surge.** Demand counts the restaurant’s READY orders without an assignment, pending offer or terminal failure. Surge begins when at least two orders are waiting and demand exceeds nearby supply. Distance remains the primary ranking criterion. During surge, equal distances favor the rider with more free slots. A failed search retries after 3 seconds during surge and 15 seconds otherwise.

**Offer expiry.** A rider has 30 seconds to accept. The service checks the deadline again after acquiring capacity. A late or duplicate acceptance returns 409 and the transaction rolls back. The expiry sweep queues another search, which excludes riders already offered the order.

**Batching.** During acceptance, the rider lock serializes pairing. The service looks for another accepted, unpaired READY order with the same restaurant and pickup coordinates. It skips locked orders. Destinations must be within 2 km of each other, and the combined trip may add at most 1 km over the longer direct trip. The pair with the shortest extra distance wins. Both assignments receive the same route ID in one transaction. Stop order is advisory. Each delivery releases its own slot.

```mermaid
flowchart TD
  Ready[Commit READY and outbox row] --> Relay[Claim due rows using SKIP LOCKED]
  Relay --> Publish[Publish persistent job after claim commits]
  Publish --> Confirm[Confirm and delete only rows still owned by the claim]
  Publish --> Lock[Worker locks order]
  Lock --> Deadline{Search window expired?}
  Deadline -->|yes| Archive[Archive incident and notify customer]
  Deadline -->|no| GEO[Search by increasing pickup distance]
  Ready --> Sweep[Database sweep every five seconds]
  Sweep -->|overdue and still eligible| Archive
  Archive -->|operator retry| Relay
  Archive -->|operator closure| Closed[Cancel with audit record]
  GEO --> Eligible{Fresh available rider with room?}
  Eligible -->|yes| Offer[Insert offer and notification]
  Eligible -->|no| Retry[Retry after 3 seconds in surge or 15 seconds otherwise]
  Retry --> Relay
  Offer -->|expired or rejected| Relay
  Offer -->|accepted| Assign[Reserve capacity and insert assignment atomically]
```

The broker can deliver the message before the publisher receives confirmation. A retry clears the old claim so that a late confirmation cannot delete the new job. On redelivery, the worker locks the order and checks its status, pending offers, assignment and archived failures. Repeated processing failures route to the dead-letter queue. The failure handler checks for a successful or scheduled dispatch before archiving a failure.

The relay has a dedicated scheduler thread. Expiry and stranded-order recovery share two other threads. Broker probes, metrics and session cleanup use the two maintenance threads. All three pools still share the application's database connections. Fixed delays are measured from completion, so a slow job does not overlap its next invocation.

One PostgreSQL statement claims up to 32 due outbox rows using a batch UUID and sets their next eligible time 30 seconds ahead. The statement commits before publication. After sending, the relay waits up to three seconds for the batch of confirms together. This budget excludes the send calls. An acknowledged, routed batch deletes only matching claims. A publish failure makes rows still owned by that batch due after two seconds. Retry and expiry replace the due time and clear ownership, so late confirmation cannot erase a new retry. A crash or a send lasting beyond the lease can cause another publication. Consumers must remain idempotent.

If archival exhausts its retries, the listener publishes a persistent copy to `dispatch.parked`. It preserves the body, content type and recovery generation. A missing route, negative acknowledgement or confirm timeout requests requeue of the original delivery. Delivery is at least once. The queue has no automatic consumer. See [operator recovery](DEPLOYMENT.md#operator-recovery).

The search window defaults to 900 seconds from READY or the last operator retry. The first eligible search or independent database sweep after the deadline archives DISPATCH_TIMEOUT. Every five seconds the sweep locks up to 100 overdue orders, skipping locked rows. It rechecks assignments, pending offers, retries and failures before removing any outbox claim and recording the incident. Broker downtime cannot suppress this check. A live offer can still be accepted until expiry. Operators can [retry or close an incident](DEPLOYMENT.md#operator-recovery). Retry moves the failed row into dispatch_recoveries and commits an outbox entry under the order lock. The relay includes the most recent resolved failure ID in the dispatch-generation header so an older dead letter cannot close the new search window. The message body remains the order UUID.

Account disablement serializes with checkout and rider acceptance through account locks. A restaurant with PLACED or ACCEPTED work or a rider with an unfinished assignment cannot be disabled. Exceptional closure records the prior state and assignment or incident in fulfilment_closures. A cancelled assignment leaves the active assignments table and does not count as a delivery. Its historical interval is therefore outside assignment-only evaluation reports.

## Payment

```mermaid
flowchart LR
  Raw[Timestamp and raw bytes] --> Verify[Verify HMAC and timestamp]
  Verify --> Validate[Lock order and check total]
  Validate --> Dedupe[Claim event ID]
  Dedupe -->|Same ID and payload| Replay[Acknowledge without a second update]
  Dedupe -->|Same ID with different payload| Conflict[Return HTTP 409]
  Dedupe -->|New ID| Payment[Record outcome and preserve any prior success]
  Payment -->|Payment succeeded| Accept[Restaurant may accept]
```

## Offer lifecycle

```mermaid
stateDiagram-v2
  [*] --> PENDING
  PENDING --> ACCEPTED: before deadline and capacity available
  PENDING --> REJECTED: rider declines
  PENDING --> EXPIRED: 30 second deadline
```

## Tracking

The order detail endpoint reads the order, payment, assignment, items and history in one read-only repeatable-read transaction. Customer ETA uses that same order and assignment after the transaction ends. GPS remains an independent Redis sample. Each SSE connection gets its own fresh, authorized snapshot. On subsequent two-second ticks, streams on the same instance for the same customer and order can reuse a sample less than one second old. On each tick the server checks token expiry and current session ownership after reading the snapshot, before emitting frames. Revocation takes effect at that check. In-flight bytes can still arrive. Concurrent periodic reads and session checks use separate batches of up to 128 keys collected over approximately 8 ms. Each reader checks its own account against the result. The final disconnect drops the sample.

```mermaid
sequenceDiagram
  Customer->>API: Authenticated GET track
  API->>PostgreSQL: Check ownership and read order
  API->>Redis: Read current assigned rider location
  API-->>Customer: SSE snapshot
  loop Every two seconds
    API->>PostgreSQL: Read committed delivery state
    API->>Redis: Read fresh location
    API-->>Customer: Changed status, assignment, location or ETA
  end
  API-->>Customer: Terminal event or reconnect
```
