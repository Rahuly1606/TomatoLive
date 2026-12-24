# Phase 4 local performance measurements

The same benchmark ran once on the Phase 3 backend (`9d67d14`) and once on Phase 4. Each run used a fresh Spring Boot process and disposable PostgreSQL 16, Redis 7 and RabbitMQ 3.13 containers on the same Windows host. Lower values are better for every row.

| Measurement | Phase 3 | Phase 4 |
|---|---:|---:|
| Tracking snapshot SQL calls | 12,765 | 3,440 |
| Dense dispatch p50 | 24.405 ms | 13.890 ms |
| Dense dispatch p95 | 31.970 ms | 16.788 ms |
| Customer order list p50 | 5.838 ms | 1.480 ms |
| Customer order list p95 | 7.920 ms | 1.949 ms |
| Peak order creation p95 | 31 ms | 31 ms |
| Peak order lifecycle p95 | 485 ms | 406 ms |

## Workloads

- **Tracking.** Ten customers watched 100 orders across 1,000 concurrent subscriptions. Both runs recorded 1,000 initial snapshots, 1,000 heartbeats, 1,000 terminal events and zero errors. PostgreSQL `pg_stat_statements` counted the tracking query, excluding session checks. Shared samples help when several connections follow the same order on one instance. A unique order per connection will see less benefit. Reuse can delay a change until the next two-second tick.
- **Checkout and delivery.** The simulator used 20 riders, 20 customers, four restaurants, persistent HTTP connections and parallel idempotency replays. One preliminary order exercised expiry and rejection. Both runs then delivered 60 of 60 orders in 30 seconds and verified all 60 replays with zero unexpected errors, duplicate assignments, capacity violations or queue failures.
- **Dispatch and order history.** The fixture placed 1,000 fresh, available riders near one restaurant and added 30,000 unrelated historical orders. After 20 warmups the harness timed 100 sequential dispatch and list calls each, including database and Redis round trips where applicable. Both runs produced 120 pending offers. Dispatch timing measures the whole service call. It does not isolate Redis latency. A search that exhausts the nearest 64 entries or detects possible surge can incur a second full search.

These are short local comparisons. Host load, cache state and scheduling affect timings. They do not establish production capacity, sustained throughput or the cost of 2,000 distinct tracking sessions.

## Reproduce

Run from the repository root with Docker, JDK 21, Maven, Node.js and Python with `urllib3` available. The recorded runs used Node.js 26 and Python 3.12. The test starts its own server on a random port and uses synthetic accounts and local services.

```sh
mvn -B -ntp "-Dtest=LocalPerformanceBenchmark" test
```

Read the `BENCH` lines and the simulator reports under `target/measurements`. For a baseline comparison use the same benchmark and simulator with `src/main` from `9d67d14` in a separate working directory with its original tests. The benchmark runs only when explicitly selected. The regular regression suite runs with `mvn -B -ntp verify`.
