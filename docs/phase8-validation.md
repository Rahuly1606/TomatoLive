# Phase 8 verification

Local measurements on 24 December 2026 used disposable services and synthetic credentials. The short dispatch trials ran on the Phase 8 development build during regression work. Later edits included schema metadata, an extra stream session eligibility check, the operator-only retirement function and test refinements. They did not change dispatch selection or the relay. These results characterize short bursts with simulated journeys. Production capacity and recovery targets remain open.

## Dispatch

PostgreSQL 16, Redis 7 and RabbitMQ 3.13. Each trial had one separate warm-up order, then 300 arrivals over 90 seconds with a 120-second cutoff. Each batch had 100 available riders, 100 customers and 10 restaurants. A rider could complete multiple deliveries. Other local tests shared this machine.

| Trial | Delivered by cutoff | Distinct assigned riders | Last acceptance response (s) | Lifecycle p95 (s) |
|---|---:|---:|---:|---:|
| 1 | 300 | 30 | 90.375 | 0.784 |
| 2 | 300 | 27 | 90.157 | 0.644 |
| 3 | 300 | 34 | 90.078 | 1.078 |
| 4 | 300 | 28 | 90.110 | 0.869 |
| 5 | 300 | 35 | 90.156 | 1.347 |

All five [trial records](phase8-dispatch.json) show zero duplicate assignments, capacity violations, unexpected errors and queue processing failures. The post-run database queries found no failed jobs or remaining outbox entries for the measured cohorts. The simulator measures the deadline and the database verifies final state after drain.

## Tracking and dispatch profiling

The distinct-order probe opened 1,000 simultaneous subscriptions across 1,000 orders belonging to 100 customers. All 1,000 received a matching snapshot, heartbeat and terminal cancellation event with zero client errors. PostgreSQL recorded 1,801 order snapshot queries including initial reads, and 815 batched session queries. These counts exclude initial HTTP authentication. The Phase 4 shared-order experiment used a different distribution.

Concurrent local test and build work overlapped the first dense benchmark. It measured 142.096 ms p95 for dispatch, 14.579 ms for order listing and 421.863 ms for the all-unavailable path. This is a stress observation. The timing includes all calls inside each timed service method.

A standalone repeat with 1,000 riders and 30,000 unrelated historical orders measured 34.192 ms dispatch p95 and 4.444 ms listing p95 across 100 timed iterations after 20 warm-ups. The 30 unavailable-fleet searches all recorded NO_ELIGIBLE_RIDER and measured 81.158 ms p95. The full-radius path remains expensive. Both ordinary timings exceed the earlier Phase 4 measurements. These runs lack a simultaneous baseline, so they cannot isolate a regression from differences in machine load.

## Regression and delivery checks

Both shuffled Maven suites passed 80 tests with no failures, errors or skips. PostgreSQL 16 with RabbitMQ 3.13 used seed 8803. PostgreSQL 17 with RabbitMQ 4 used seed 8802 with IPv6 preferred. Both used Redis 7. The final compatibility pass includes an extra admin cursor assertion added after the parity run. Each recovery drill observed 29 seconds from the fenced dump through a resumed offer on already running replacement services. All four order fixtures survived. The source app used the current code with migrations limited to V10. The exercise did not simulate provisioning time or lost live traffic.

The evaluation exports contained 39 operations and matching component schemas across both dependency sets. Compared with the Phase 7 export, the two added query parameters are optional. Only the availability and tracking success schemas changed. Existing component schemas, security requirements, request bodies and error responses matched. The restored production profile exposed 37 operations. Internal closure notes now stay private. Existing participant history fields carry a fixed reason.

Both locally built images passed revision and image identity checks, readiness, OpenAPI, payment, dispatch, tracking and delivery. This used a local build label. The release workflow must still pass for the pushed commit. The Python release check and four simulator tests passed, including an optimized simulator test run. Workflow and launcher syntax checks passed.

## Reproduction

Run each command separately from the repository root with Docker, JDK 21, Maven, Node 22 and the [simulator dependencies](../ci/requirements.txt). Keep raw reports in the ignored target directory.

```sh
mvn -B -ntp verify
mvn -B -ntp "-Dtomato.test.parity=true" "-Djava.net.preferIPv6Addresses=true" verify
mvn -B -ntp "-Ddispatch.trials=true" "-Dtest=LocalPerformanceBenchmark#fiveDispatchTrials" test
mvn -B -ntp "-Dtest=LocalPerformanceBenchmark#localWorkloads" test
mvn -B -ntp "-Ddense.only=true" "-Dtest=LocalPerformanceBenchmark#denseOnly" test
```

Read the [re-audit dispositions](engineering-review.md#phase-8-follow-up) and [release checks](../DEPLOYMENT.md#rollout-and-rollback-checks) before using this evidence for a deployment decision.
