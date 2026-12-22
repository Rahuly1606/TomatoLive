# Deployment

For local setup use the commands in README. The local Compose project publishes only port 8080 on loopback. Database and broker credentials must remain consistent with their persistent volumes. Updating an environment variable alone does not rotate a stored PostgreSQL or RabbitMQ password.

## Free Render evaluation

Use the Docker runtime with `deploy/Dockerfile`, the Free instance and the readiness path in [render.yaml](render.yaml). The evaluation stack binds its dependencies to loopback. Without `DATABASE_URL` it starts a temporary database. A redeploy discards that database.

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
2. Build the Dockerfile with BuildKit. The final image runs the Java application as UID 10001. Set `SPRING_PROFILES_ACTIVE=production` to disable evaluation routes, and set the required environment variables listed in README.
3. Provision an administrator through `BOOTSTRAP_ADMIN=true`, a fresh `ADMIN_EMAIL` and a strong `ADMIN_PASSWORD`. Remove the bootstrap credentials and restart after account creation. Disablement invalidates sessions. Never bootstrap over an existing non-admin identity.
4. Terminate HTTPS at a trusted reverse proxy. Forward bearer credentials. Configure a streaming response timeout greater than 130 seconds and turn off response buffering for the tracking endpoint. Set `CORS_ORIGINS` to a comma-separated list if browser clients on other origins require access.
5. Use `/actuator/health/readiness` for traffic admission and `/actuator/health/liveness` for process checks. Record HTTP metrics, outbox backlog, Rabbit queue depth, failed jobs and connection pool utilization. IP rate limiting keys on the actual peer address. A shared ingress needs corresponding edge limits or trusted proxy configuration.
6. Back up PostgreSQL and broker data and test restore. Keep the JWT key and webhook secret in the recovery plan. Changing the JWT key invalidates outstanding tokens. Roll out compatible migrations before mixed-version application instances serve traffic.
7. Inspect terminal failures with `GET /api/admin/failed-jobs` and `GET /api/admin/attempts`. Restore the failed dependency first. An operator with database access can requeue a still-READY, unassigned order by inserting its ID into the outbox with `ON CONFLICT DO NOTHING`. The consumer checks live order and offer state again.

Use `docker compose down` to stop the development deployment while preserving named volumes. PostgreSQL stores the durable audit trail. Redis loss temporarily removes fresh rider positions and rate-limit counters.
