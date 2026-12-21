# System diagrams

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
  App --> AI[OpenAI Responses API]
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
  ORDERS ||--o{ OUTBOX : schedules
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
```

## Dispatch

```mermaid
flowchart TD
  Ready[Commit READY and outbox row] --> Relay[Claim due rows using SKIP LOCKED]
  Relay --> Publish[Publish persistent job and wait for broker confirmation]
  Publish --> Lock[Worker locks order]
  Lock --> GEO[Search by increasing pickup distance]
  GEO --> Eligible{Fresh available rider with room?}
  Eligible -->|yes| Offer[Insert offer and notification]
  Eligible -->|no| Retry[Schedule retry in 15 seconds]
  Retry --> Relay
  Offer -->|expired or rejected| Relay
  Offer -->|accepted| Assign[Reserve capacity and insert assignment atomically]
```

Broker redelivery rechecks order status, pending offers and assignment before issuing another offer. Repeated worker failures route to the dead-letter queue for archival and investigation.

## Payment

```mermaid
flowchart LR
  Raw[Timestamp and raw bytes] --> Verify[Verify HMAC and timestamp]
  Verify --> Validate[Lock order and check total]
  Validate --> Dedupe[Claim event ID]
  Dedupe --> Payment[Update payment status]
  Payment --> Accept[Restaurant may accept]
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
