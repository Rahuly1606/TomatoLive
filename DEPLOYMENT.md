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

1. Expect HTTP 200 and `{"status":"UP"}` after startup. If the instance is waking up, wait and retry.
2. Follow the redirect through `/docs` to the Swagger page. Check that [OpenAPI](https://tomatolive-rahuly1606.onrender.com/v3/api-docs) contains `/api/orders`.
3. Expect HTTP 401 on the anonymous profile request. Public documentation and authenticated business routes have different access rules.
4. For a write check without a signing secret, use the [customer smoke test](TESTING.md#customer-smoke-test). For signed payments and deliveries, use the [four-order review](README.md#terminal-or-ai-agent). Both create persistent test records.

### Availability during judging

The [workflow](.github/workflows/availability.yml) checks Swagger and readiness during the 09:00–19:00 IST window through 31 January 2027. Scheduled checks start at 09:00, then 09:08 and every ten minutes through 18:58. See [run history](https://github.com/Rahuly1606/TomatoLive/actions/workflows/availability.yml) for timestamps and failures. Delayed checks, cold starts and free-tier limits can interrupt availability. A green check covers public endpoints only.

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
| `JWT_SECRET` | Stable Base64 encoding of 32 random bytes to preserve sessions across restarts |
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
6. Back up PostgreSQL and broker data and test restore. Keep the JWT key and webhook secret in the recovery plan. Changing the JWT key invalidates outstanding tokens. Roll out compatible migrations before mixed-version application instances serve traffic.
7. Assign an operator to review failed jobs and unfinished orders. Follow [operator recovery](#operator-recovery) after upgrading all API and worker replicas. Before enabling V9 relays, drain and stop older workers. Older retry writers cannot clear an in-flight claim. Allow 30 seconds for abandoned claims to become eligible again, plus polling and processing time. Include index creation on assignments in the migration maintenance budget.

### Isolation and request budgets

Use dedicated synthetic infrastructure for evaluation. Drain older replicas before V10 and avoid mixed writers. Older binaries do not enforce run boundaries or understand fingerprint-only retries. Rehearse restore before rollout. Do not reuse evaluation signing keys or databases in production. Disable evaluation before releasing and verify the production OpenAPI document omits both evaluation paths.

Limit incoming bodies at the proxy as well as the application's 128 KiB request-body limit. Oversized MVC bodies return 413, including chunked webhook requests. Configure upload timeouts at ingress. Per-peer Redis windows allow 60 authentication calls, four actor calls, 1,200 payment callbacks and 30,000 other API calls per minute in separate buckets. Monitor 429s and retry callbacks with the original event ID and a fresh signature.

Provider selection allows eight simultaneous calls per instance. Redis budgets allow 12 reservations per customer and 120 across the shared deployment per minute. Clients still receive local answers under pressure. Keep provider keys unset for entirely local support.

Evaluation access expiration does not delete data. At the end of an evaluation, retire its dedicated data stores and snapshots under the agreed retention policy. Production operators must define retention for source orders, old replay payloads, event IDs, fingerprints, audit data and backups. Expiring replay records changes deduplication guarantees.

### Operator recovery

Use an admin bearer token. Inspect `GET /api/admin/failed-jobs`, `GET /api/admin/attempts`, `GET /api/orders/{id}` and `GET /api/admin/orders/{id}/delay`. The failed-jobs list shows unresolved incidents. A queue failure or expired search window produces a DISPATCH_FAILURE delay and customer notification. The next eligible search after 900 seconds escalates by default. A pending offer retains its own deadline. The window also applies to existing READY work after upgrade.

1. For QUEUE_FAILURE, restore the failed dependency. For DISPATCH_TIMEOUT, confirm a fresh eligible rider is available. A rider who already received an offer for the order remains excluded.
2. Send `POST /api/admin/failed-jobs/{failureId}/retry` with no body, using the numeric failure ID. HTTP 200 means one retry was queued. Check ADMIN_RETRY and subsequent attempts. A repeated retry returns 409. An unknown ID returns 404. A new failure gets its own ID. The original time, ID and operator are recorded in dispatch_recoveries.
3. Account disablement returns 409 while a restaurant owns PLACED or ACCEPTED orders or a rider has unfinished assignments. Let the actor finish where possible. For an already disabled actor who can return, re-enable the account and have them sign in again.
4. If fulfilment cannot continue, confirm the physical disposition of the food and any required payment follow-up before closing. Send `POST /api/admin/orders/{id}/close` with a JSON body such as `{"expected_status":"PICKED_UP","responsible_id":"<assigned rider UUID>","reason":"Delivery abandoned and reviewed"}`. Use the restaurant UUID for PLACED, ACCEPTED or archived unassigned READY work, and the assigned rider UUID for READY or PICKED_UP work. The reason is visible in customer history. Keep private incident details out of it.
5. HTTP 200 records CANCELLED, archives the prior assignment or failure in fulfilment_closures, releases any occupied slot and notifies the customer and responsible account. The mock payment stays unchanged. No refund is issued. HTTP 409 means the state or responsible account no longer matches, or the order is ineligible. Reload before another decision. Verify the order, remaining route and rider counter before retrying disablement.

Use `docker compose down` to stop the development deployment while preserving named volumes. PostgreSQL stores the durable audit trail. Redis loss temporarily removes fresh rider positions and rate-limit counters.
