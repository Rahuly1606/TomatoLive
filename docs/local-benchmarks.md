# Local benchmark results

## Five dispatch trials

On 24 December 2026, revision `6a544b6` completed five local trials using PostgreSQL 16, Redis 7 and RabbitMQ 3.13 in disposable containers. [Aggregate results](local-dispatch.csv) include the database cross-check. For hosted measurements see [Render dispatch](render-dispatch.md).

Each trial started with fresh evaluation identities, 100 moving riders with capacity two, 100 customers and 10 restaurants. One preliminary order exercised offer expiry and rejection. Then 48 order workers issued 300 orders over 90 seconds. The client measured acceptance responses and completed deliveries by 120 seconds from the start of each peak. The warm-up is excluded.

| Trial | Distinct assigned riders | Last acceptance (s) | Mean READY to assignment (s) | Delivered within 120 s |
|---|---:|---:|---:|---:|
| 1 | 22 | 89.969 | 0.2155 | 300 |
| 2 | 18 | 90.047 | 0.2041 | 300 |
| 3 | 21 | 90.047 | 0.2102 | 300 |
| 4 | 19 | 89.828 | 0.2032 | 300 |
| 5 | 21 | 90.0 | 0.19 | 300 |

All 1,500 measured orders had one assignment and one load record. Each trial ended with zero duplicate assignments, capacity violations, unexpected simulator errors, queue failures and remaining outbox rows for the cohort. The database span measures first order creation to last assignment. The client clock includes the wait for the acceptance response.

Simulated trips were short. Peak occupied load was one per rider. To see two simultaneous deliveries and competition for the last slot, use the [four-order walkthrough](../README.md#verify-batching-and-surge) and `PlatformTest.concurrentOrdersCannotConsumeSameCapacitySlot`. The saved run logged test shutdown errors after trial five. These measurements precede the benchmark cleanup change. Neither the short trials nor the historical hosted tests establish sustained daily throughput.

## Earlier measurements

- [Phase 6](phase6-dispatch.json) used application and simulator code matching `1e7105f`. Five local trials delivered 300 orders each by 120 seconds. The fifth trial had higher lifecycle p95 at 9.512 seconds. Other local work overlapped parts of the run.
- [Phase 8](phase8-dispatch.json) used a development build with the same 90-second issuance window. Five trials again delivered 300 orders each by the deadline. Last client acceptance ranged from 90.078 to 90.375 seconds.

## Tracking and query performance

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

### Phase 4 workloads

- **Tracking.** Ten customers watched 100 orders across 1,000 concurrent subscriptions. Both runs recorded 1,000 initial snapshots, 1,000 heartbeats, 1,000 terminal events and zero errors. PostgreSQL `pg_stat_statements` counted the tracking query, excluding session checks. Shared samples help when several connections follow the same order on one instance. A unique order per connection will see less benefit. Reuse can delay a change until the next two-second tick.
- **Checkout and delivery.** The simulator used 20 riders, 20 customers, four restaurants, persistent HTTP connections and parallel idempotency replays. One preliminary order exercised expiry and rejection. Both runs then delivered 60 of 60 orders in 30 seconds and verified all 60 replays with zero unexpected errors, duplicate assignments, capacity violations or queue failures.
- **Dispatch and order history.** The fixture placed 1,000 fresh, available riders near one restaurant and added 30,000 unrelated historical orders. After 20 warmups the harness timed 100 sequential dispatch and list calls each, including database and Redis round trips where applicable. Both runs produced 120 pending offers. Dispatch timing measures the whole service call. It does not isolate Redis latency. A search that exhausts the nearest 64 entries or detects possible surge can incur a second full search.

These are short local comparisons. Host load, cache state and scheduling affect timings. They do not establish production capacity, sustained throughput or the cost of 2,000 distinct tracking sessions.

### Phase 8 workloads

The distinct-order probe opened 1,000 simultaneous subscriptions across 1,000 orders belonging to 100 customers. All 1,000 received a matching snapshot, heartbeat and terminal cancellation event with zero client errors. PostgreSQL recorded 1,801 order snapshot queries including initial reads, and 815 batched session queries. These counts exclude initial HTTP authentication. The Phase 4 shared-order experiment used a different distribution.

Concurrent local test and build work overlapped the first dense benchmark. It measured 142.096 ms p95 for dispatch, 14.579 ms for order listing and 421.863 ms for the all-unavailable path. This is a stress observation. The timing includes all calls inside each timed service method.

A standalone repeat with 1,000 riders and 30,000 unrelated historical orders measured 34.192 ms dispatch p95 and 4.444 ms listing p95 across 100 timed iterations after 20 warm-ups. The 30 unavailable-fleet searches all recorded NO_ELIGIBLE_RIDER and measured 81.158 ms p95. The full-radius path remains expensive. Both ordinary timings exceed the earlier Phase 4 measurements. These runs lack a simultaneous baseline, so they cannot isolate a regression from differences in machine load.

## Reproduction

Use JDK 21, Maven, Docker, Python 3.12 and Node 22. Run these from the repository root, one at a time. The opt-in tests create isolated services. The dispatch test writes reports under `target/measurements/trials-*`.

```sh
python -m pip install --require-hashes -r ci/requirements.txt
mvn -B -ntp "-Ddispatch.trials=true" "-Dtest=LocalPerformanceBenchmark#fiveDispatchTrials" test
mvn -B -ntp "-Dtest=LocalPerformanceBenchmark#localWorkloads" test
mvn -B -ntp "-Ddense.only=true" "-Dtest=LocalPerformanceBenchmark#denseOnly" test
```

See [testing](../TESTING.md), [database checks](../MIGRATIONS.md#check-delivery-invariants) and [release checks](../DEPLOYMENT.md#rollout-and-rollback-checks).
