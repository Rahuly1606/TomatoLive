# Engineering review

[Project overview](../README.md) · [Failure scenarios](../PHASES.md#reproduce-the-hard-cases) · [Run the tests](../TESTING.md) · [Recovery procedures](../DEPLOYMENT.md#operator-recovery)

The original review examined revision `35bde80`. The identifiers below connect each finding to the changes and the evidence available in this repository. Deployment decisions still require the operational checks at the end.

## Follow one failure

Suppose a restaurant commits READY and the broker goes offline. PostgreSQL retains an outbox row. Once the broker recovers, the relay can reclaim the work. A confirmation arriving late cannot remove a newer retry. If a rider accepts while another worker handles a duplicate, the order lock and capacity check protect the assignment.

Start with [the relay](../src/main/java/live/tomato/dispatch/DispatchQueue.java), follow [selection and acceptance](../src/main/java/live/tomato/dispatch/DispatchService.java), then run the broker outage test and the two-order capacity race in the [failure guide](../PHASES.md#reproduce-the-hard-cases). For a failed delivery that exhausts retries, inspect [controlled redrive](../DEPLOYMENT.md#controlled-redrive).

## Findings and evidence

| Review IDs | Change | Evidence and limits |
|---|---|---|
| H01–H03 | Prevent disabling responsible accounts, limit search duration and record operator retry or closure. | [Recovery transitions](../src/main/java/live/tomato/admin/DispatchRecoveryController.java) retain incident history. Closing an order does not refund a payment. |
| H04, M02–M03, M14 | Separate relay and sweep schedulers, capture assignment load, read order details consistently and serialize session issuance with disablement. | [Concurrency tests](../src/test/java/live/tomato/PlatformTest.java) and [migration notes](../MIGRATIONS.md) describe the historical limits of capacity data. |
| H05, M01, M15 | Bound bodies and provider usage, isolate evaluation batches and store fingerprints for new replay entries. | [Isolation and budgets](../DEPLOYMENT.md#isolation-and-request-budgets). Historical payloads and backups need a retention policy. |
| H06 | Five short local trials covered 1,500 orders. | [Trial results](phase6-dispatch.md). The 24-hour workload remains unverified. |
| M04–M06 | Sweep stale GEO entries, bound the initial search and share authorized tracking samples. Emit a new snapshot for independent changes. | [Before and after measurements](phase4-performance.md). Benefits depend on fleet density and the number of viewers per order. |
| M07–M09, M13 | Park failed deliveries, bound the bundled pool, log committed outcomes and rehearse a database restore. | [Recovery test](../src/test/java/live/tomato/RecoveryTest.java) and [monitoring guidance](../DEPLOYMENT.md#monitoring-and-response). The drill uses synthetic records. |
| M10–M12 | Test both API profiles, separate outage fixtures and exercise both deployment images with software inventories. | [Workflow](../.github/workflows/test.yml) and [test isolation](../TESTING.md#test-isolation-and-ci). The Compose compatibility suite retains RabbitMQ 3.13. |
| L01–L03 | Align bootstrap validation with login, add unique page ordering and distinguish pickup from transit. | [Bootstrap tests](../src/test/java/live/tomato/auth/AdminBootstrapTest.java) and [API tests](../src/test/java/live/tomato/PlatformTest.java). Offset pages may shift during concurrent writes. |
| L04 | Share the address value type, isolate session maintenance and separate provider protocols from customer-facing support. | [Place](../src/main/java/live/tomato/common/Place.java), [session maintenance](../src/main/java/live/tomato/auth/SessionMaintenance.java) and [provider protocols](../src/main/java/live/tomato/support/ToolProtocol.java). |
| L05–L06 | Keep simulator checks active under optimized Python and define profile and availability update semantics. | [Simulator tests](../simulator/test_simulation_checks.py) and [request examples](../README.md#profile-and-availability-updates). |

## Phase 8 follow-up

| Re-audit item | Implementation and proof | Remaining boundary |
|---|---|---|
| R1 | Independent database deadline sweep under the order lock. InfrastructureTest stops RabbitMQ and PlatformTest replays delayed deliveries after closure. | Pending offers retain their existing expiry. Backlog and lock contention can delay a sweep. |
| R2 | RecoveryTest fences the first app, backs up V10 and restores on three replacement services. It checks four orders, migration, session continuity and natural claim expiry. | The replacement containers are already running. Rehearse with actual backups, provisioning and production fencing. |
| R3 | [Local dispatch trials and independent tracking](phase8-validation.md) | A short trial does not certify continuous load or real travel times. |
| R4 | [V11 and V12](../MIGRATIONS.md#evaluation-retirement) minimize historical replay bodies and restrict retirement to explicitly selected expired runs. | Retention schedules and backup disposal require an operator. |
| R5 | Redis group ceilings, limited simultaneous actor setup, separate GPS seeding and explicit proxy trust. | Verify ingress address handling, shared users and upload timeouts in deployment. |
| R6–R7 | Progressive distance search, coalesced SQL and session checks before each stream tick. PlatformTest checks logout, disablement and refresh on live streams. | Exact surge and unavailable fleets can still require the full radius. A check cannot recall in-flight frames. |
| R8 | Separate incident and active search age. Correlate publish results and async completion with IDs. | [Configure and rehearse external paging](../DEPLOYMENT.md#monitoring-and-response). |
| R9 | Explicit availability and event data schemas with tests in both profiles. | Clients must still parse SSE framing and reconnect. |
| R10 | [CI](../.github/workflows/test.yml) retains tested images on main. [Release verification](../ci/verify_release.py) compares the archive, commit and running image ID. | Check the trusted build origin, deployed artifact and persistent broker upgrade path. |
| R11 | Optional order and incident cursors preserve existing offset parameters. | Filters can change membership during a scan. |
| R12 | Free text stays in the closure record. Participants receive a fixed explanation. | Restrict audit access and retention. |
| R13 | The admin payment review view derives one row per paid cancellation across webhook arrival orders. | Mock scope only. No provider reversal is initiated. |

## Before a production rollout

- The service owner should agree on workload, latency, retention and data-loss limits. The [historical hosted runs](render-dispatch.md) and [local trials](phase6-dispatch.md) use different clocks and environments.
- The operator should configure external alerts, verify ingress limits and rehearse a restore against a representative backup with durable services. Record measured recovery time and discrepancies.
- Test a supported broker upgrade against a copy of retained queue data before replacing a legacy installation. Review the inventory for the exact image being released.
- The evaluation environment uses synthetic accounts and mock payments. A real payment system would need separate settlement, reversal and reconciliation procedures.
