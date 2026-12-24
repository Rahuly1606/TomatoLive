# Five local dispatch trials

All 1,500 measured orders were created, paid, assigned and delivered within their respective 120-second windows. The [recorded measurements](phase6-dispatch.json) include the separate warm-ups and database checks.

| Trial | Distinct assigned riders out of 100 | Accepted by 120 s | Last acceptance response (s) | Delivered by 120 s | Lifecycle p95 (s) | Lifecycle p99 (s) |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 20 | 300 | 89.984 | 300 | 0.468 | 0.525 |
| 2 | 22 | 300 | 90.093 | 300 | 0.768 | 3.334 |
| 3 | 19 | 300 | 90.187 | 300 | 0.562 | 0.609 |
| 4 | 26 | 300 | 89.875 | 300 | 0.788 | 0.844 |
| 5 | 44 | 300 | 90.140 | 300 | 9.512 | 11.443 |

Each trial used 100 moving riders with capacity two, 100 customers and 10 restaurants. A preliminary order exercised expiry and rejection. The simulator then scheduled 300 orders over 90 seconds and allowed another 30 seconds for assignment. Client timing starts at the beginning of each peak. Lifecycle latency runs from the scheduled arrival to observed completion. The simulator requires all assignments by the deadline and checks eventual delivery separately. All five runs also finished delivery within the deadline.

Each database check excluded the first order of the trial. All five found 300 completed assignments, zero failed dispatch jobs and no remaining outbox rows for those orders. The simulator reported zero unexpected errors, capacity violations, duplicate assignments or queue processing failures. It verified 301 duplicate acceptance rejections per run including warm-up.

## Interpretation

The simulator completes trips quickly and riders can serve many orders. Each trial made 100 riders available, with 19 to 44 receiving assignments. The fifth trial had substantially higher tail latency. Other local Docker builds, tests and inventory work overlapped parts of the run. The measurements do not establish a cause for the increase. These results cover a short synthetic workload on one machine. They do not establish sustained production capacity or hosted response times.

## Reproduce

Use Docker, JDK 21, Maven and Python 3.12 with urllib3. The original measurements used urllib3 2.5.0. The optional CI job uses the version pinned in `ci/requirements.txt`. The application and simulator code matched revision `1e7105f`. One disposable Spring Boot instance with PostgreSQL 16, RabbitMQ 3.13 and Redis 7 ran five consecutive trials with fresh evaluation identities.

```sh
python -m pip install -r ci/requirements.txt
mvn -B -ntp "-Ddispatch.trials=true" "-Dtest=LocalPerformanceBenchmark#fiveDispatchTrials" test
```

The runner writes per-trial database summaries and simulator reports under `target/measurements/trials-*`. The same test is available through the manual **Backend verification** workflow with **Run five 300-order dispatch trials** selected.
