# Migrations

Flyway runs versioned SQL before Hibernate validates the account mapping. Apply future changes as new forward migrations. Snapshot the PostgreSQL volume and test restore before a production upgrade.

| Version | Changes |
|---|---|
| V1 | Accounts with unique normalized email, one constrained role, revocable sessions with hashed refresh tokens |
| V2 | Catalog, address book, price snapshots, orders, items, payment event history, idempotency keys, offers, assignments, dispatch attempts, notifications and outbox |
| V3 | Durable admin enablement audit |
| V4 | Unique scheduled retry per order and terminal queue failure archive |
| V5 | Optional customer contact phone number |

A deferred order foreign key allows the idempotency key to be claimed before the order is inserted. Both commit together. Concurrent duplicates wait on the primary key. A partial unique index enforces a single pending offer per order. A permanent order/rider pair prevents repeat offers. The assignment primary key prevents a second assignment for the same order. Rider capacity is checked on a conditional update and by a database constraint. Status transitions lock the order row before changing assignment or capacity state.

The accounts table is managed with JPA. Fulfilment operations use parameterized Spring JDBC against the same transaction manager for PostgreSQL row locks, conflict handling and conditional updates. GPS updates and short-lived location state live in Redis. Location history is omitted.

