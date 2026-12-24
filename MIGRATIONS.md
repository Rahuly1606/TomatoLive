# Database migrations and verification

Flyway runs versioned SQL before Hibernate validates the account mapping. Apply future changes as new forward migrations. Snapshot the PostgreSQL volume and test restore before a production upgrade.

| Version | Changes |
|---|---|
| [V1](src/main/resources/db/migration/V1__accounts.sql) | Unique email enforced by PostgreSQL after application normalization, one constrained role, revocable sessions with hashed refresh tokens |
| [V2](src/main/resources/db/migration/V2__fulfilment.sql) | Catalog, address book, price snapshots, orders, items, payment event history, idempotency keys, offers, assignments, dispatch attempts, notifications and outbox |
| [V3](src/main/resources/db/migration/V3__operations.sql) | Durable admin enablement audit |
| [V4](src/main/resources/db/migration/V4__dispatch_retries.sql) | Unique scheduled retry per order and terminal queue failure archive |
| [V5](src/main/resources/db/migration/V5__contact_details.sql) | Optional phone number for accounts of any role |
| [V6](src/main/resources/db/migration/V6__dispatch_routes.sql) | Optional route IDs and unique stop positions, indexes for unpaired assignments and ready orders, surge flag on dispatch attempts |
| [V7](src/main/resources/db/migration/V7__dispatch_recovery_indexes.sql) | Indexes for terminal failure checks, recent dispatch attempts and the oldest READY orders during recovery |
| [V8](src/main/resources/db/migration/V8__dispatch_recovery.sql) | Operator retry history, exceptional closures with assignment or failure snapshots, and open kitchen work index |
| [V9](src/main/resources/db/migration/V9__dispatch_concurrency.sql) | Outbox claim ownership, assignment workload snapshots, unfinished assignment index and wall-clock defaults for assignment and history writes |
| [V10](src/main/resources/db/migration/V10__evaluation_isolation.sql) | Synthetic account membership, legacy actor quarantine and replay fingerprints |

A deferred order foreign key allows the idempotency key to be claimed before the order is inserted. Both commit together. Concurrent duplicates wait on the primary key. A partial unique index enforces a single pending offer per order. A permanent order/rider pair prevents repeat offers. The assignment primary key prevents a second assignment for the same order. Rider capacity is checked on a conditional update and by a database constraint. Status transitions lock the order row before changing assignment or capacity state.

The accounts table is managed with JPA. Fulfilment operations use parameterized Spring JDBC against the same transaction manager for PostgreSQL row locks, conflict handling and conditional updates. GPS updates and short-lived location state live in Redis. Location history is omitted.

## Inspect the local schema

Start the [Compose demo](README.md#local-demo). From the repository root, open the database shell inside the PostgreSQL container.

```sh
docker compose exec postgres psql -U tomato -d tomato
```

In `psql`, check for ten successful migrations, V1 through V10. Flyway stores the numeric part in `version`.

V10 assigns each old session-only account its own run because prior batch membership was never recorded. Finish existing scenarios before upgrading and generate fresh actors afterward. New order keys and webhook events keep a SHA-256 fingerprint of the PostgreSQL JSONB text as a JSON string. Request key order and whitespace do not affect comparison. Legacy objects remain readable for replay. The migration does not erase historical payloads or the authoritative delivery address.

```sql
SELECT version, script, success
FROM flyway_schema_history
ORDER BY installed_rank;
```

## Check delivery invariants

After a [simulation](TESTING.md#end-to-end-simulation), run both queries in the same psql session. Each should return **zero rows**. The second query compares the current rider counter with unfinished assignments, including riders who have none.

```sql
SELECT order_id, count(*) AS assignments_per_order
FROM assignments
GROUP BY order_id
HAVING count(*) > 1;

SELECT r.id, r.capacity, r.active, count(a.order_id) AS unfinished
FROM riders r
LEFT JOIN assignments a ON a.rider_id = r.id AND a.completed_at IS NULL
GROUP BY r.id, r.capacity, r.active
HAVING r.active <> count(a.order_id) OR r.active > r.capacity OR r.active < 0;
```

These queries check the current snapshot. Since V9, assignment_load records occupied slots and capacity under the rider lock. The count includes unfinished work outside the requested report and the newly accepted order. The snapshot survives exceptional closure. Earlier assignments have no reliable capacity history, so the evaluation report retains the selected-interval estimate for those rows only. Assignment and order history wall-clock times describe writes. Commit and client receipt may be later.

To trace a specific delivery, enter its UUID when prompted.

```sql
\prompt 'Order UUID: ' oid
SELECT id, status FROM orders WHERE id = :'oid';
SELECT rider_id, assigned_at, completed_at FROM assignments WHERE order_id = :'oid';
SELECT reason, surge, at FROM dispatch_attempts WHERE order_id = :'oid' ORDER BY at, id;
\q
```

An unpaid order should have no assignment or dispatch attempts. A delivered order should have exactly one assignment with a completion timestamp. During the [surge check](README.md#verify-batching-and-surge), look for `surge = true` on a waiting order’s dispatch attempts. If an invariant fails, preserve the report and order ID for diagnosis. Leave counters and applied migrations unchanged.
