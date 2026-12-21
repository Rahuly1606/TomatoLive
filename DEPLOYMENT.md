# Deployment

For local setup use the commands in README. The local Compose project publishes only port 8080 on loopback. Database and broker credentials must remain consistent with their persistent volumes. Updating an environment variable alone does not rotate a stored PostgreSQL or RabbitMQ password.

For a hosted deployment:

1. Provide a reachable PostgreSQL database, Redis instance and RabbitMQ broker on private networks. Supply connection credentials using the platform secret manager. Isolate Redis from untrusted clients.
2. Build the Dockerfile with BuildKit. The final image runs the Java application as UID 10001. Set `SPRING_PROFILES_ACTIVE=production` to disable evaluation routes, and set the required environment variables listed in README.
3. Provision an administrator through `BOOTSTRAP_ADMIN=true`, a fresh `ADMIN_EMAIL` and a strong `ADMIN_PASSWORD`. Remove the bootstrap credentials and restart after account creation. Disablement invalidates sessions. Never bootstrap over an existing non-admin identity.
4. Terminate HTTPS at a trusted reverse proxy. Forward bearer credentials. Configure a streaming response timeout greater than 130 seconds and turn off response buffering for the tracking endpoint. Set `CORS_ORIGINS` to a comma-separated list if browser clients on other origins require access.
5. Use `/actuator/health/readiness` for traffic admission and `/actuator/health/liveness` for process checks. Record HTTP metrics, outbox backlog, Rabbit queue depth, failed jobs and connection pool utilization. IP rate limiting keys on the actual peer address. A shared ingress needs corresponding edge limits or trusted proxy configuration.
6. Back up PostgreSQL and broker data and test restore. Keep the JWT key and webhook secret in the recovery plan. Changing the JWT key invalidates outstanding tokens. Roll out compatible migrations before mixed-version application instances serve traffic.
7. Inspect terminal failures with `GET /api/admin/failed-jobs` and `GET /api/admin/attempts`. Restore the failed dependency first. An operator with database access can requeue a still-READY, unassigned order by inserting its ID into the outbox with `ON CONFLICT DO NOTHING`. The consumer checks live order and offer state again.

Use `docker compose down` to stop the development deployment while preserving named volumes. PostgreSQL stores the durable audit trail. Redis loss temporarily removes fresh rider positions and rate-limit counters.
