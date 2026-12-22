# Deployment

For local setup use the [local setup commands](README.md#local-demo). The local Compose project publishes only port 8080 on loopback. Database and broker credentials must remain consistent with their persistent volumes. Updating an environment variable alone does not rotate a stored PostgreSQL or RabbitMQ password.

## Check a running service

Open [Swagger](https://tomatolive-rahuly1606.onrender.com/) in a private browser window. For a repeatable read-only check, run these commands with curl. Use `curl.exe` in Windows PowerShell. Replace the origin with `http://localhost:8080` for Compose.

```sh
curl -i https://tomatolive-rahuly1606.onrender.com/actuator/health/readiness
curl -IL https://tomatolive-rahuly1606.onrender.com/
curl -i https://tomatolive-rahuly1606.onrender.com/api/me
```

1. Expect HTTP 200 and `{"status":"UP"}` after startup. If the instance is waking up, wait and retry.
2. Follow the redirect through `/docs` to the Swagger page. Check that [OpenAPI](https://tomatolive-rahuly1606.onrender.com/v3/api-docs) contains `/api/orders`.
3. Expect HTTP 401 on the anonymous profile request. Public documentation and authenticated business routes have different access rules.
4. For a write check, run the [customer smoke test](TESTING.md#customer-smoke-test). Verify payment and dispatch separately with a trusted signing secret.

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

Use the Docker runtime with `deploy/Dockerfile`, the Free instance and the readiness path in [render.yaml](render.yaml). Bundled Redis, AMQP and the optional temporary PostgreSQL instance listen on the container's private loopback address `127.0.0.2`. The startup script generates new Redis and RabbitMQ credentials on each start. No extra dashboard variables are required. Without `DATABASE_URL` the temporary database is discarded on redeploy.

To keep HTTP discovery away from the private protocols, set both `REDIS_URL` and `RABBITMQ_URL` in the Render environment. Use the private connection URL for a dedicated same-region Redis-compatible service and the full `amqps://` URL including the virtual host for hosted RabbitMQ. Keep both URLs secret. Each configured endpoint replaces the corresponding local listener. Verify both external-service startup messages, readiness, a rider ping and a completed dispatch. Check provider quotas before load testing. Removing a URL restores its temporary local service on restart. Drain pending jobs before changing brokers and refresh rider locations after changing caches.

While Java starts, Render may report that it has not yet found an HTTP port. Check for readiness before treating this as a failure. A fresh temporary broker can rebuild its message index at startup. Swagger and OpenAPI stay enabled for judging. During Render port discovery, local HTTP checks can reach the private listeners. RabbitMQ rejects `HEAD / H` as an invalid AMQP header and Redis may report `Possible SECURITY ATTACK` when it rejects HTTP headers. Check the source address and timing. If these continue after startup, come from outside loopback, or coincide with failed orders, investigate the traffic and broker connectivity. Keep these warnings enabled.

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
7. Inspect terminal failures with `GET /api/admin/failed-jobs` and `GET /api/admin/attempts`. Restore the failed dependency first. An operator with database access can requeue a still-READY, unassigned order by inserting its ID into the outbox with `ON CONFLICT DO NOTHING`. The consumer checks live order and offer state again.

Use `docker compose down` to stop the development deployment while preserving named volumes. PostgreSQL stores the durable audit trail. Redis loss temporarily removes fresh rider positions and rate-limit counters.
