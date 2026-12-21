# Tomato Live

Tomato Live is a Java 21 and Spring Boot 3 modular monolith for a single-city food delivery service. A customer pays, a restaurant prepares the order, and an asynchronous worker offers it to nearby riders. Customers can follow delivery through an authenticated SSE stream.

## Start locally

Install Docker with Compose v2. Copy `.env.example` to `.env`, set distinct random database and broker passwords, set a Base64-encoded 32-byte random JWT signing secret, and set a webhook secret. Use the evaluation webhook value supplied in the project brief only for the evaluation deployment. In PowerShell, generate the JWT secret with `[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))`.

```sh
docker compose up --build -d --wait
docker compose ps
```

Open [Swagger UI](http://localhost:8080/docs), [OpenAPI JSON](http://localhost:8080/v3/api-docs), or [readiness](http://localhost:8080/actuator/health/readiness). Compose publishes the backend on loopback. The application runs Flyway migrations on startup. PostgreSQL and RabbitMQ use named volumes. A Redis restart requires riders to send fresh GPS updates. Stop the stack with `docker compose down`.

For local Java development point `DATABASE_URL`, `DB_USER`, `DB_PASSWORD`, `REDIS_URL`, and `RABBITMQ_URL` at reachable services. Set `JWT_SECRET` and `PAYMENT_WEBHOOK_SECRET` in the process environment. Run `mvn spring-boot:run` with Maven 3.9 and JDK 21. Compose reads its own environment file.

## Configuration

| Variable | Meaning |
|---|---|
| DB_PASSWORD, RABBIT_PASSWORD | Required Compose credentials |
| JWT_SECRET | Base64 signing key, at least 32 decoded bytes |
| PAYMENT_WEBHOOK_SECRET | Secret shared only with the mock payment sender |
| WEBHOOK_TOLERANCE_SECONDS | Accepted timestamp skew, default 300 |
| EVAL_ENABLED | Enables bulk actor setup and evaluation reporting, default false |
| OPENAI_API_KEY, OPENAI_MODEL | Optional support intent selection using the Responses API |
| BOOTSTRAP_ADMIN, ADMIN_EMAIL, ADMIN_PASSWORD | Create an operator on startup when explicitly enabled. Minimum password length 16 |
| ETA_SPEED_KMH | Estimated average speed, default 22 |
| DISPATCH_WORKERS, DB_POOL_SIZE | Rabbit consumer concurrency and maximum database connections, defaults 4 and 20 |

## Try an order

Set `EVAL_ENABLED=true` in the local environment and run Compose again. POST the following JSON to `/api/eval/actors`. The response includes actor IDs and bearer tokens plus an orderable menu item ID per restaurant.

```json
{"riders":3,"restaurants":1,"customers":1,"near":{"lat":16.5062,"lng":80.6480},"rider_capacity":2}
```

1. Authenticate in Swagger using the customer token. POST `/api/orders` with a unique `Idempotency-Key` header and the body below. Reusing the same key and request returns the original creation response. A different payload under the same customer and key returns HTTP 409.
2. Sign and send the payment webhook. Amounts are integer paise. The server snapshots menu prices, adds 5% tax rounded to the nearest paise and a 3,000-paise delivery charge.
3. As the restaurant, POST `{"status":"ACCEPTED"}`, then `{"status":"READY"}`, to `/api/orders/{id}/status`.
4. As a rider, send a fresh location every five seconds and poll offers. Accept one, then POST `PICKED_UP` and `DELIVERED` to the status endpoint.
5. As the customer, GET the order or open the tracking stream. Ask support a question about the same order.

```json
{"restaurant_id":"<restaurant UUID>","items":[{"item_id":"<menu item UUID>","quantity":1}],"destination":{"address":"Delivery entrance","latitude":16.51,"longitude":80.65}}
```

Orders can be cancelled by the customer or restaurant while PLACED with `{"status":"CANCELLED","reason":"..."}`. Payment success and restaurant acceptance are separate actions. The mock gateway records payments without moving money or issuing refunds.

### Payment sender

Serialize the event once. Sign the Unix timestamp, a literal dot and those exact body bytes using HMAC-SHA256. Supply `X-Signature: t=<seconds>,v1=<hex digest>`. The JSON shape is `{"id":"unique-event","type":"payment.succeeded","data":{"order_id":"<UUID>","amount":15600}}`. Use the total returned by creation. Failed events use `payment.failed`. Event IDs are durable and a successful payment stays successful. The Python simulator includes a working sender.

### Manual accounts

POST `email`, `name`, `password` and `role` to `/api/auth/register`. Public roles are CUSTOMER, RESTAURANT and RIDER. Login accepts email and password. Access tokens expire after 15 minutes. POST the refresh token to rotate the session, or logout to revoke it. Authentication checks the session and account on each request.

A restaurant configures `/api/restaurants/me` with `{"place":{"address":"Kitchen","latitude":16.5,"longitude":80.6},"available":true}` and creates menu items with `{"name":"Lunch","price":12000}`. A rider sets availability with `{"available":true,"capacity":2}` and posts GPS coordinates with an ISO-8601 UTC timestamp. Redis GEO search is limited to the operational range of ±85 degrees latitude and a 15 km pickup radius.

## HTTP reference

Swagger lists the request schemas and methods. The included Postman collection drives registration of evaluation actors, payment and restaurant transitions. Import `/v3/api-docs` into Postman to generate a collection.

| Path under /api | Methods and purpose |
|---|---|
| /auth/register, /auth/login, /auth/refresh, /auth/logout | POST session operations |
| /me, /me/addresses, /me/addresses/{id} | GET/PATCH profile, GET/POST addresses, PUT/DELETE saved address |
| /restaurants, /restaurants/{id}/menu | GET available restaurants and menus |
| /restaurants/me, /restaurants/me/menu | PUT operating details, POST menu item |
| /orders, /orders/{id}, /orders/{id}/status | POST create, GET scoped list or details, POST transition |
| /payments/webhook | POST signed raw JSON |
| /riders/{id}/availability, /riders/{id}/location | PUT availability and capacity, POST/GET current location |
| /riders/{id}/offers, /riders/{id}/offers/{offerId}/accept or /reject | GET pending offers, POST decision |
| /orders/{id}/track | GET authenticated SSE stream |
| /support/ask | POST customer question and order_id |
| /notifications, /notifications/{id}/read | GET inbox, POST read acknowledgement |
| /admin/{resource}, /admin/stats, /admin/users/{id}/enabled | GET operations, GET totals, PUT account enablement |
| /eval/actors, /eval/report | POST evaluation-only actor batch or aggregate order report |

Order history accepts a zero-based `page` and an optional exact `status` or `ACTIVE`. Admin resources include users, customers, restaurants, riders, orders, payments, offers, attempts, deliveries, failed-jobs and audit. The Actuator metrics endpoint requires an admin token.

## Tracking and support

```sh
curl -N -H "Authorization: Bearer $CUSTOMER_TOKEN" "http://localhost:8080/api/orders/$ORDER_ID/track"
```

Every connection receives an authorized snapshot. The server samples current state every two seconds and sends changes and heartbeats. Reconnect after stream closure for a fresh snapshot. Rapid intermediate transitions are available in the order history. Streams end on delivery, cancellation or token expiry. The ETA uses Haversine distance and handling allowances. Stale assigned-rider GPS produces an unavailable ETA.

POST `{"order_id":"<UUID>","question":"Why is my order delayed?"}` to `/api/support/ask`. With provider credentials configured, the model selects a read-only lookup. The server formats facts from the authenticated order snapshot. During a provider outage it returns the local summary. The provider receives the question, so keep personal information out of the question field. [OpenAI function calling](https://developers.openai.com/api/docs/guides/function-calling)

## Verification and deployment

Run `mvn -B -ntp test` with Docker running for JUnit and Testcontainers. The tests create disposable services on random ports. Run `python simulator/run.py` from this directory against an evaluation-enabled deployment. Defaults are 100 riders, 10 restaurants, 100 customers and 200 orders. Use `--orders`, `--customers`, `--restaurants`, `--riders` and `--timeout` for smaller runs. The script writes observed latency, assignments, expired and rejected offers, duplicate attempts, capacity checks and API errors to `reports/simulation.json`.

The GitHub Actions workflow runs Maven verification and builds the container. For a hosted deployment keep evaluation disabled, use a secret manager, terminate TLS at the ingress, disable SSE response buffering, and back up the database and broker. Liveness and readiness are under `/actuator/health`. ECS JSON logs and Micrometer metrics are available. Bootstrap the first administrator explicitly and remove the bootstrap credentials after creation.

## Structure and operating limits

Java modules are under `src/main/java/live/tomato`. Flyway SQL lives under `src/main/resources/db/migration`. See [architecture and sequence diagrams](ARCHITECTURE.md) and [migration notes](MIGRATIONS.md).

The 50,000-order daily target averages 0.58 orders per second. Peak arrival rate, riders per search radius, broker latency and concurrent SSE subscribers determine capacity. SSE polling adds one tracking query per connection every two seconds and Redis reads for active assignments. Redis GEO keeps last-known rider members and current locations expire separately. Size the pool and validate peak traffic before deployment. A short simulation does not establish sustained production capacity.

See [testing](TESTING.md), [deployment](DEPLOYMENT.md) and [implementation phases](PHASES.md) for the verification scope and operating procedures.

