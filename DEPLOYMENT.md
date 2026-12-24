# Deployment

For local evaluation, follow the [Docker setup guide](README.md#local-demo). Compose exposes only the API on loopback port 8080. PostgreSQL and RabbitMQ retain credentials in their named volumes. Changing an environment variable alone does not rotate those passwords.

## Check a running service

For a read-only check from the repository root, run `python simulator/review.py --live --check-only`. This checks readiness, Swagger, required paths, headers and the SSE media type without creating test data.

To inspect individual HTTP responses, open [Swagger](https://tomatolive-rahuly1606.onrender.com/) in a private browser window or run the following commands. Use `curl.exe` in Windows PowerShell. Substitute `http://localhost:8080` for the local Compose stack.

```sh
curl -i https://tomatolive-rahuly1606.onrender.com/actuator/health/readiness
curl -IL https://tomatolive-rahuly1606.onrender.com/
curl -i https://tomatolive-rahuly1606.onrender.com/api/me
```

The hosted image extracts the Spring Boot JAR and trains a Java 21 dynamic class archive in a disposable build stage with external networking disabled. Only the archive passes to the serving stage. The JVM uses the same class path at runtime and can fall back to ordinary class loading. The bundled smoke test checks that the archive actually maps and reports elapsed time to readiness. The free service can still sleep. Always check readiness before a timed evaluation.

1. Expect HTTP 200 and `{"status":"UP"}` after startup. If the instance is waking up, wait and retry.
2. Follow the redirect through `/docs` to the Swagger page. Check that [OpenAPI](https://tomatolive-rahuly1606.onrender.com/v3/api-docs) contains `/api/orders`.
3. Expect HTTP 401 on the anonymous profile request. Public documentation and authenticated business routes have different access rules.
4. For a write check without a signing secret, use the [customer smoke test](TESTING.md#customer-smoke-test). For signed payments and deliveries, use the [four-order review](README.md#terminal-or-ai-agent). Both create persistent test records.

### Availability during judging

Render and the [availability workflow](.github/workflows/availability.yml) both use `/actuator/health/liveness`. GitHub Actions schedules a check every ten minutes, day and night, from 25 December 2026 through 31 January 2027 IST. Jobs send no requests outside that window. Scheduled runs can be delayed or skipped, so cold starts remain possible. Check [run history](https://github.com/Rahuly1606/TomatoLive/actions/workflows/availability.yml) for actual execution times and failures.

The workflow retries failed liveness checks three times and never starts a build. Use `/actuator/health/readiness` for an explicit check of PostgreSQL, RabbitMQ and Redis. This wakes a suspended database. Frequent readiness probes, including an HTTP health check configured in Render, can prevent suspension.

### Idle dispatch on a single Neon-backed instance

The bundled launcher enables `TOMATO_IDLE_ENABLED=true` for Neon JDBC hosts. Local Compose and other PostgreSQL hosts keep continuous polling by default. Set `TOMATO_IDLE_ENABLED=false` for multiple instances or to restore continuous polling. Each instance keeps its own wake signal.

- Workers start active. Every 30 seconds while active, the scheduler checks for outbox rows, pending offers and unresolved READY orders. A failed check leaves workers running.
- Once the backlog clears, scheduled SQL stops and idle pool connections retire after about a minute. RabbitMQ listeners and broker monitoring continue. Database gauges retain their last sample. Check `tomato.dispatch.database.sample.timestamp` for freshness.
- Committing READY or an admin retry wakes the scheduler. An hourly reconciliation catches out-of-band database changes alongside session cleanup. The first SQL request after suspension can take longer.
- Verify suspension in the Neon console after at least five quiet minutes. Avoid readiness requests during this check. Monitor compute, storage and outbound traffic. At 0.25 CU, 100 CU-hours cover 400 active hours per month. A continuously active January would need 186 CU-hours. Hourly maintenance alone can use roughly 17 CU-hours over 31 days if each wake lasts 5.5 minutes. Traffic, external probes and restarts add usage.
- Run `mvn "-Dtest=IdleDispatchTest,DispatchActivityTest" test` with Docker running to verify pool shutdown, wake-up, retry and expiry behavior.

### Diagnose a failed deployment

| Symptom | First check |
|---|---|
| Startup fails after changing databases | Verify the JDBC hostname, database, role and password together. Inspect Flyway logs before altering any schema. |
| Duplicate environment key | Edit the existing value in Render. Keep one row per key and save related settings together. |
| Actors work but support falls back | Inspect `fallback_reason` and provider quota. Keep credentials in server settings. |
| Tracking opens but does not move | Confirm assignment, recent rider pings and proxy streaming. Reconnect with a valid customer token. |
| Existing tokens fail after redeploy | Verify stable signing key and database selection. Check token expiry before generating fresh actors. |

## Free Render evaluation

Use the Free instance, [Render Dockerfile](deploy/Dockerfile) and readiness path in [render.yaml](render.yaml). Set `PAYMENT_WEBHOOK_SECRET` to the mock signing value supplied in the brief and enable `EVAL_ENABLED` for judging. The [startup script](deploy/start.sh) generates credentials for bundled Redis and RabbitMQ. These services and the optional temporary PostgreSQL instance listen on private loopback address `127.0.0.2`. Without `DATABASE_URL`, a redeploy discards the temporary database.

**Optional external services.** Set `REDIS_URL` or `RABBITMQ_URL` to replace the corresponding local service. Use private connections where available and include the virtual host in a hosted RabbitMQ URL. Verify the startup messages, readiness, a rider ping and a completed dispatch after switching. Drain pending jobs before changing brokers. Refresh rider locations after changing caches.

**Startup diagnostics.** Render may report that it is waiting for an HTTP port while Java starts. Check readiness after startup. HTTP probes reaching a private listener can produce an invalid AMQP header such as `HEAD / H` or a Redis warning about HTTP headers. Check the source address and timing before attributing a warning to port discovery. Investigate persistent warnings, non-loopback sources or failed deliveries.

For persistent evaluation data, configure these variables together in Render's environment settings before deploying. Use a dedicated empty database on a verified free plan in a nearby region.

| Setting | Value |
|---|---|
| `DATABASE_URL` | Direct JDBC endpoint, e.g. `jdbc:postgresql://HOST/neondb?sslmode=verify-full`. Omit credentials from the URL. |
| `DB_USER`, `DB_PASSWORD` | Database role and its actual password, replacing the demo password |
| `JWT_SECRET` | Stable Base64 encoding of 32 random bytes for access tokens. Without this setting the bundled launcher generates a fresh signing key at each startup |
| `PAYMENT_WEBHOOK_SECRET` | Private evaluation signer secret |
| `EVAL_ENABLED` | `true` for the judging environment only |
| `GROQ_API_KEY` | Optional private free-tier key for model-selected tools |

Flyway applies the schema on startup. This switches databases without copying existing demo records. Check readiness, create a test actor, redeploy and confirm that its still-valid token works against `GET /api/me`. Redis and RabbitMQ remain ephemeral. Wait for pending deliveries to finish before restarting. Monitor the provider's free compute, storage and transfer allowances. A sleeping service can take several minutes to respond.

## Production deployment

1. Provide a reachable PostgreSQL database, Redis instance and RabbitMQ broker on private networks. Supply connection credentials using the platform secret manager. Isolate Redis from untrusted clients.
2. Build the Dockerfile with BuildKit. The final image runs the Java application as UID 10001. Set `SPRING_PROFILES_ACTIVE=production` to disable evaluation routes, and set the required environment variables listed in [Configuration](README.md#configuration).
3. Provision an administrator through `BOOTSTRAP_ADMIN=true`, a fresh `ADMIN_EMAIL` and a strong `ADMIN_PASSWORD`. Remove the bootstrap credentials and restart after account creation. Disablement invalidates sessions. Never bootstrap over an existing non-admin identity.
4. Terminate HTTPS at a trusted reverse proxy. Forward bearer credentials. Configure a streaming response timeout greater than 130 seconds and turn off response buffering for the tracking endpoint. Set `CORS_ORIGINS` to a comma-separated list if browser clients on other origins require access.
5. Use `/actuator/health/readiness` for traffic admission and `/actuator/health/liveness` for process checks. Record HTTP metrics, outbox backlog, Rabbit queue depth, failed jobs and connection pool utilization. IP rate limiting keys on the actual peer address. A shared ingress needs corresponding edge limits or trusted proxy configuration.
6. Back up PostgreSQL and broker data and test restore. Keep the JWT key and webhook secret in the recovery plan. Changing the JWT key invalidates access tokens. Refresh tokens are stored independently as hashes and remain usable while the session is valid. Revoke affected sessions separately after a compromise. Roll out compatible migrations before mixed-version application instances serve traffic.
7. Assign an operator to review failed jobs and unfinished orders. Follow [operator recovery](#operator-recovery) after upgrading all API and worker replicas. Before enabling V9 relays, drain and stop older workers. Older retry writers cannot clear an in-flight claim. Allow 30 seconds for abandoned claims to become eligible again, plus polling and processing time. Include index creation on assignments in the migration maintenance budget.

### Isolation and request budgets

Use dedicated synthetic infrastructure for evaluation. Drain older replicas before V10 and avoid mixed writers. Older binaries do not enforce run boundaries or understand fingerprint-only retries. Rehearse restore before rollout. Do not reuse evaluation signing keys or databases in production. Disable evaluation before releasing and verify the production OpenAPI document omits both evaluation paths.

Limit incoming bodies at the proxy as well as the application's 128 KiB request-body limit. Oversized MVC bodies return 413, including chunked webhook requests. Configure upload timeouts at ingress. Per-peer Redis windows allow 60 authentication calls, four actor calls, 1,200 payment callbacks and 30,000 other API calls per minute in separate buckets. The corresponding Redis group ceilings across peers are 600, 12, 6,000 and 120,000 per minute. Evaluation setup admits two batches per process, returning 503 with Retry-After when busy. It releases the SQL connection before seeding GPS. A failed GPS write after commit can leave an inaccessible synthetic batch for later retirement. Monitor 429s and retry callbacks with the original event ID and a fresh signature.

Provider selection allows eight simultaneous calls per instance. Redis budgets allow 12 reservations per customer and 120 across the shared deployment per minute. For a single allowed Groq tool, the backend requests it by name with an empty JSON object. If Groq returns HTTP 400 with `tool_use_failed`, one retry can use the remaining six-second request window and a second budget reservation. Clients still receive local answers under pressure. Keep provider keys unset for entirely local support.

The bundled launcher defaults to ignoring forwarded headers. Set `SERVER_FORWARD_HEADERS_STRATEGY=framework` only behind an ingress that strips untrusted headers, supplies a verified address and prevents direct backend access. Check two real clients and spoofed forwarding headers against the peer buckets before enabling. A proxy without trusted forwarding shares a peer budget.

Evaluation access expiration does not delete data. [Retire an expired run](MIGRATIONS.md#evaluation-retirement) on fenced synthetic infrastructure. At the end of an evaluation, retire its dedicated data stores and snapshots under the agreed retention policy. Production operators must define retention for source orders, old replay payloads, event IDs, fingerprints, audit data and backups. Expiring replay records changes deduplication guarantees.

### Rollout and rollback checks

Successful main pushes retain each scanned Docker archive for seven days as `tested-<kind>-<commit>`. Use only artifacts from the expected repository and successful verification run. Confirm the artifact digest against GitHub before extraction. From the extracted directory check `sha256sum -c evidence/SHA256SUMS` before loading `image.tar`. Start an isolated candidate using the exact image ID in `evidence/image-id.txt`. Run `python ci/verify_release.py <extracted-directory> <full-commit> <container>` from the checkout with Python 3.11+. Keep traffic fenced on mismatch. The comparison trusts the selected evidence. A hosted Dockerfile rebuild needs its own provenance check. Building the same commit can produce different package versions.

The V10 restore test uses replacement containers with a fresh broker. Before upgrading retained broker volumes, rehearse the vendor-supported upgrade path against a snapshot, drain pending messages and verify dead-letter bindings, consumers and parked counts. Restore the matched prior image and volume snapshot on rollback. Do not point an older broker at upgraded files.

Check the effective database and broker URLs and available connections before rollout. Bundled storage under the launcher's temporary directory is disposable. For a managed database, validate a restore in an isolated environment and record a recovery point. Stop if the schema, available connection budget or signing keys differ from the rollout plan.

Drain streams and workers before rolling back. Keep the previous image digest and compare its writers with the active migrations. Older binaries that ignore relay claims or evaluation boundaries must stay offline. When the prior application cannot read current rows, deploy a compatible forward fix or restore the complete isolated stack and reconcile later writes before serving traffic.

### Monitoring and response

The backend on-call engineer owns dispatch alerts and initiates restore with the database operator. Configure the monitoring system to read authenticated `/actuator/metrics/{name}` on each instance every 30 seconds. The thresholds below are proposed starting points for a rehearsal. External paging must be configured separately.

| Signal | Response |
|---|---|
| `tomato.dispatch.database.sample.up` or `tomato.dispatch.broker.sample.up` is zero for two samples, or the corresponding `.sample.timestamp` is older than 90 seconds in Unix seconds | Check the dependency and scheduler. A depth of -1 means unknown. Treat missing telemetry as a monitoring failure. |
| `tomato.dispatch.parked.depth` above zero or any increase in `tomato.dispatch.archive.errors` | Page on-call. Preserve the parked deliveries and follow the controlled redrive below. |
| Rising `tomato.dispatch.rejections` or `tomato.dispatch.failed.depth` | Inspect consumer availability and database health, then reconcile `tomato.dispatch.failures` with failed jobs. |
| `tomato.dispatch.oldest.ready.seconds` exceeds the search budget or `tomato.outbox.depth` grows for five minutes | Review unassigned READY work. The age excludes archived incidents and starts again on retry. Check publisher confirms, available riders and the relay. |
| `tomato.dispatch.failures` is positive | Review open incidents by ID and track `tomato.dispatch.oldest.incident.seconds`. Confirm operator ownership and the next action. |
| `hikaricp.connections.pending` positive for a minute | Check lock waits and connection limits before increasing concurrency. |

The bundled PostgreSQL server allows 16 connections. The launcher accepts a pool of 1 through 10, leaving six slots including reserved connections. External deployments must budget the sum of all replica pools, rolling deployment overlap, migrations and operator access against the database limit. Keep signing keys stable across replicas and restarts.

Use the response request ID to find the HTTP log, then the order ID and publish ID to follow a dispatch attempt. Match the publish result to the attempt and require ack true with returned false. An absent result is unknown. For streaming requests correlate the initial handoff with the async completion record by request ID. Dispatch outcomes and processed webhooks are logged after database commit.

### Controlled redrive

Only the incident operator should consume `dispatch.parked`. Use manual acknowledgements. Record the incident ID, order ID, generation, timestamp and disposition in the restricted incident log. Quarantine malformed messages for investigation. Never send an unvalidated payload back to a worker.

1. Restore the failing dependency. Check the current order, pending offers, assignment, outbox, failed job and latest recovery generation.
2. For a matching unresolved READY order with no active dispatch work, publish **one** persistent copy to `dispatch.failed` with its original body, content type and `dispatch-generation`. Require mandatory routing and a positive publisher confirm. Keep the parked message unacknowledged on failure.
3. Confirm the archived incident or a superseding outcome before acknowledging the parked copy. For stale or duplicate deliveries record the evidence and acknowledge without replay. Use the admin retry endpoint below for a verified archived failure. Never bulk replay or purge the queue.

### Restore rehearsal

Proposed rehearsal targets are a recovery point within five minutes and service restoration within 30 minutes. Confirm these with the service owner before deployment. The disposable bundled topology cannot guarantee either target. Production requires continuous database log archiving, tested backups, durable broker storage and independently recoverable secrets.

1. Record the incident time, last durable database position and in-flight order counts. Stop admission, allow streams to close for up to 130 seconds, then drain publishers and consumers. Fence the old writers.
2. Restore the database to an isolated destination, verify migrations and start a single production-profile replica with the intended signing keys. Revoke sessions if the backup predates revocations or the keys may be compromised. Require new GPS pings.
3. Compare order and payment totals with the payment source. Replay missing signed events with original IDs only after reconciliation. Verify pending offers and their expiry, assignment counts against rider active slots, failed jobs, parked deliveries and outbox progress after leases expire. Do not create a second delivery for an assigned order.
4. Verify readiness, authentication, replay of a known checkout key, tracking reconnect and a synthetic delivery before reopening traffic. Record actual data loss, time to recovery, discrepancies and operator approval. Pause rollout if any balance differs.

### Operator recovery

Use an admin bearer token. Inspect `GET /api/admin/failed-jobs`, `GET /api/admin/attempts`, `GET /api/orders/{id}` and `GET /api/admin/orders/{id}/delay`. The failed-jobs list shows unresolved incidents. A queue failure or expired search window produces a DISPATCH_FAILURE delay and customer notification. The next eligible search after 900 seconds escalates by default. A pending offer retains its own deadline. The window also applies to existing READY work after upgrade.

1. For QUEUE_FAILURE, restore the failed dependency. For DISPATCH_TIMEOUT, confirm a fresh eligible rider is available. A rider who already received an offer for the order remains excluded.
2. Send `POST /api/admin/failed-jobs/{failureId}/retry` with no body, using the numeric failure ID. HTTP 200 means one retry was queued. Check ADMIN_RETRY and subsequent attempts. A repeated retry returns 409. An unknown ID returns 404. A new failure gets its own ID. The original time, ID and operator are recorded in dispatch_recoveries.
3. Account disablement returns 409 while a restaurant owns PLACED or ACCEPTED orders or a rider has unfinished assignments. Let the actor finish where possible. For an already disabled actor who can return, re-enable the account and have them sign in again.
4. If fulfilment cannot continue, confirm the physical disposition of the food and any required payment follow-up before closing. Send `POST /api/admin/orders/{id}/close` with a JSON body such as `{"expected_status":"PICKED_UP","responsible_id":"<assigned rider UUID>","reason":"Delivery abandoned and reviewed"}`. Use the restaurant UUID for PLACED, ACCEPTED or archived unassigned READY work, and the assigned rider UUID for READY or PICKED_UP work. The reason stays in the operations audit. Customer and restaurant histories use the fixed text "Closed by operations". Check `GET /api/admin/payment-reviews` for paid cancellations. This view tracks mock successes in either arrival order. Real settlement requires an independently reconciled, idempotent reversal workflow.
5. HTTP 200 records CANCELLED, archives the prior assignment or failure in fulfilment_closures, releases any occupied slot and notifies the customer and responsible account. The mock payment stays unchanged. No refund is issued. HTTP 409 means the state or responsible account no longer matches, or the order is ineligible. Reload before another decision. Verify the order, remaining route and rider counter before retrying disablement.

Use `docker compose down` to stop the development deployment while preserving named volumes. PostgreSQL stores the durable audit trail. Redis loss temporarily removes fresh rider positions and rate-limit counters.
