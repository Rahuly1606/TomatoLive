# Tomato Live

**India AI Open · Round 2 · Backend**

Tomato Live takes a food order from signed mock payment to delivery. When a restaurant marks an order ready, a queue worker offers it to a nearby rider. PostgreSQL protects the rider’s last available slot. The customer can follow the delivery and ask why it is late.

**[Open Swagger](https://tomatolive-rahuly1606.onrender.com/docs) · [Check readiness](https://tomatolive-rahuly1606.onrender.com/actuator/health/readiness) · [OpenAPI JSON](https://tomatolive-rahuly1606.onrender.com/v3/api-docs) · [Scoring checklist](#checklist-for-manual-and-automated-review)**

## Choose a review path

**Live API base URL** `https://tomatolive-rahuly1606.onrender.com`

> **First request:** The free Render service can sleep. Open [readiness](https://tomatolive-rahuly1606.onrender.com/actuator/health/readiness) and wait for `{"status":"UP"}`. If the first request times out, allow a few minutes and retry. Use synthetic data only. Mock payments never move money.

| I want to… | Start here | What I need |
|---|---|---|
| Inspect the hosted API | [Swagger](https://tomatolive-rahuly1606.onrender.com/docs) or [read-only terminal check](#terminal-or-ai-agent) | No login or signing secret |
| Exercise a customer flow without signing a payment | [Customer smoke test](TESTING.md#customer-smoke-test) | Python 3.10+ |
| Verify payment, dispatch, capacity, batching and AI | [Four-order review](#terminal-or-ai-agent) | Python 3.10+ and the Round 2 mock signing secret |
| Watch a rider move and the ETA change | [One-order tracking check](#tracking-and-support) | Python and the same mock secret |
| Walk through the API by hand | [Generate test logins](#test-logins) → [place and deliver one order](#walk-through-one-order) | Swagger with Python 3.10+ or [Postman](postman/TomatoLive.postman_collection.json) for signing |
| Run locally or inspect admin operations | [Local Docker setup](#local-demo) · [Docker-only option](#docker-only-commands) | Docker Compose and internet for the first build |
| Review concurrency and throughput | [Race tests](TESTING.md#recovery-and-contract-checks) · [200-order simulator](#live-evaluation-batch) · [300-order trials](#load-test-results) | Saved results are available without running a load test |

**For automated graders** — start with `POST /api/eval/actors`. Append the path directly to the base URL. The `/docs` suffix belongs to Swagger. The deployed API runs independently of the scripts. The scripts run only while the client process is running. You can use your own simulator without cloning the repository or installing Docker.

### Terminal or AI agent

**1. Check the live contract without writing data.** Use Git and Python 3.10+ with the standard library. If you already have the repository, start at its root and skip the first two lines. On Windows, substitute `py -3` for `python` if needed.

```sh
git clone https://github.com/Rahuly1606/TomatoLive.git
cd TomatoLive
python simulator/review.py --live --check-only
```

Expect `PASS readiness UP`, `PASS public Swagger UI`, ten advertised operations, two required headers and `PASS SSE response type`. This reads the schema. Use the next check to exercise real requests.

**2. Run the four-order review.** This writes synthetic records to the shared demo. Enter the mock webhook secret supplied in the Round 2 brief at the private prompt. For unattended use, inject it as `TOMATO_REVIEW_SECRET` through the runner’s secret store. Keep secrets out of source code, screenshots, logs and chat.

```sh
python simulator/review.py --live
```

| Watch for | What it verifies |
|---|---|
| Same order ID on retry, wrong role 403, altered webhook 401, unpaid acceptance 409 | Checkout, authorization and the payment gate |
| One route, nearest stop first, no extra offer while full | Two compatible orders share one rider with capacity two |
| Four `PASS delivered` lines, route cleared, capacity released | Both pairs finish and the rider can take new work |
| Zero capacity, duplicate assignment or queue-processing failures in the report | Safety checks on these four orders |
| `PASS live Groq tool` checks for `payment`, `order_status` and `delay` | The live review requires matching provider calls without fallback |

Success exits with code 0. The [script](simulator/review.py) creates one customer, one shop and one rider. It keeps tokens out of its output and prints synthetic order IDs for an authorized operator to [inspect surge](#verify-batching-and-surge). A failed check may leave records. Use fresh actors on the next run. For the [local review](#verify-the-local-api), omit `--live`. Local support can use the built-in factual fallback.

**3. Check tracking separately.** The four-order review does not open the tracking stream. Follow the [SSE instructions](#tracking-and-support) for one additional delivery. `simulator/run.py` reads `PAYMENT_WEBHOOK_SECRET` for signing. It does not use the review script’s private prompt.

**Optional quota check.** Run `python simulator/review.py --live --rate-limit` **instead of** step 2 to include the rate-limit test. Leave at least 60 seconds without actor requests from the same address beforehand. This consumes the actor quota. Wait for the window to reset before another setup.

### Manual walkthrough

1. [Create all actors together](#test-logins). Keep the customer, restaurant and rider tokens private. Use IDs returned in that same response. Swagger’s example IDs can cause `409 Restaurant unavailable`.
2. [Create the order](#1-customer-creates-an-order) as the customer. Save `id` and `total`. [Sign the payment](#2-mock-gateway-confirms-payment) with the exact total.
3. As the restaurant, [accept and mark ready](#3-restaurant-prepares-the-food). Refresh rider GPS just before READY. As the rider, [accept the offer](#4-rider-collects-and-delivers) within 30 seconds.
4. Open the [customer stream](#tracking-and-support) in a second terminal. As the rider, pick up, send new coordinates and deliver. As the customer, confirm `DELIVERED`, `SUCCEEDED` and the assigned `rider_id`.

**Keep one environment throughout.** Local and hosted records are separate. The hosted demo uses Neon PostgreSQL for orders and payments. Redis positions and RabbitMQ queues are temporary. After a restart, refresh rider GPS and request fresh actors if tokens are invalid.

[HTTP reference](#http-reference) · [Troubleshooting](#troubleshooting) · [Configuration](#configuration) · [Architecture](ARCHITECTURE.md) · [Testing](TESTING.md) · [Operations](DEPLOYMENT.md) · [AI usage](#ai-usage-log)

## Checklist for manual and automated review

The four-order script covers one business flow. Use the checks below to test each scoring item independently. For admin-only evidence, use the [local admin setup](#test-logins) or [database checks](MIGRATIONS.md#check-delivery-invariants). The public actor endpoint never issues an admin token.

| Item | What to do | What to verify |
|---|---|---|
| M1 · Roles and errors | Call `GET /api/me` without a token. Use a customer token for restaurant acceptance. Submit quantity 0 on a new order. | 401, 403 and 400 respectively. Check `timestamp`, `status`, `error`, `message` and `path`. Admin access is separate. |
| M2 · State and retries | [Create an order](#walk-through-one-order) twice with the same key and body. Change the quantity with that key. Try accepting before payment. | The replay keeps the same ID. Both conflicts return 409. On a separate PLACED order, cancel with a reason and verify that later transitions fail. |
| M3 · Rider GPS | Post a fresh location every five seconds. Stop for over 60 seconds and read `GET /api/riders/{id}/availability`. | `online` becomes false. Send a fresh ping before dispatch. |
| M4 · Dispatch | Mark a paid order READY. Inspect offers as the rider, accept once and repeat. With two fresh riders, leave a separate offer unanswered for 30 seconds. | One assignment, 409 on repeat or late acceptance, then a new offer to another eligible rider on expiry. [Concurrency evidence](docs/render-dispatch.md) |
| M5 · Tracking | [Open the customer stream](#tracking-and-support) before pickup and move the rider toward the destination. | Snapshot, movement, updated ETA and completion. Use a streaming client to avoid response buffering. |
| M6 · Payments | [Sign the exact bytes](#2-mock-gateway-confirms-payment). Send a modified body using the original signature, then the valid event twice. | 401 for the altered body. A valid identical retry is acknowledged without a second payment. The restaurant can now accept. |
| M7 · Support | Ask why the order is late before payment. Ask where it is after delivery. Compare with order details and [operations delay categories](#questions-for-a-support-review). | The reason changes with the order. Inspect `provider`, `tool` and `fallback` to verify model use. |
| G1 · Race tests | Run `mvn -B -ntp verify` with Docker, Java 21 and Maven 3.9+. | [Integration tests](src/test/java/live/tomato/PlatformTest.java) cover concurrent acceptance, expiry, capacity and recovery. |
| G2 · Simulator | Run the [200-order scenario](#live-evaluation-batch) separately from the timed benchmark. | 100 moving riders, 200 final deliveries and zero duplicate assignments. |
| Bonus · Batching and surge | [Pair two orders, then exhaust capacity](#verify-batching-and-surge). | One route with two ordered stops. Confirm `surge=true` in the authorized attempt history. |
| Bonus · Rate limiting | Run the optional quota check above or use the [manual steps](#verify-batching-and-surge). | Fifth actor request in a fresh minute returns 429 and a positive `Retry-After`. |

Use one server throughout a scenario. A local token or order ID belongs to the local database. For automated clients, use the origin `https://tomatolive-rahuly1606.onrender.com` or `http://127.0.0.1:8080` and append the path directly. Send JSON with `Content-Type: application/json` and protected requests with `Authorization: Bearer <token>`.

## Test logins

Use **POST `/api/eval/actors` → Try it out → Execute** in Swagger. No prior token is needed on the evaluation deployment. Use the same call locally with `EVAL_ENABLED=true`.

```json
{
  "riders": 1,
  "restaurants": 1,
  "customers": 1,
  "near": {"lat": 16.5062, "lng": 80.6480},
  "rider_capacity": 2
}
```

| Test login | Copy from the response | What to try |
|---|---|---|
| Customer | `customers[0].token` | Browse, order, track and ask support |
| Restaurant | `restaurants[0].token` | Accept a paid order and mark it ready |
| Rider | `riders[0].token` | Update GPS, accept an offer, pick up and deliver |

These are fresh authenticated sessions. No shared password is required. Keep the response private. Save `restaurants[0].id`, `restaurants[0].item_id` and `riders[0].id` for the walkthrough. In **Authorize**, paste the token alone. Swagger adds `Bearer`. Use **Logout** in the authorization dialog before switching roles. Access tokens last 15 minutes. Exchange `{"refresh_token":"<refresh_token>"}` at `POST /api/auth/refresh` for a new pair.

Create all participants for one scenario in the same actor request. Each batch has an isolated restaurant catalog, checkout and rider pool. A customer can report on orders in that batch. A mixed or unknown order list returns 404. Other roles receive 403. Personal order details, tracking and support still require individual authorization. Evaluation access ends 48 hours after account creation even if tokens are rotated. Regular password accounts use a separate shared catalog and 14-day refresh sessions. The production profile disables actor setup, evaluation reports and synthetic authentication.

For an **admin review on a local stack**, set `BOOTSTRAP_ADMIN=true`, a new `ADMIN_EMAIL` and a unique `ADMIN_PASSWORD` (16 or more characters, at most 72 UTF-8 bytes) in your private `.env` before starting Compose. Sign in with `POST /api/auth/login` using `email` and `password`. Disable bootstrap after setup. This creates an admin only when the account does not already exist. Public actor generation never grants admin privileges.

## Walk through one order

**Order state** `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`

Payment success leaves the order `PLACED`. Restaurant acceptance changes it to `ACCEPTED`. Rider acceptance creates an assignment while the order remains `READY`. Use `GET /api/orders/{id}` to check the current stage after each step.

### 1. Customer creates an order

With the customer token, call `GET /api/restaurants?page=0` and `GET /api/restaurants/{id}/menu?page=0`. Select the restaurant created by the actor request so the matching restaurant token can authorize status changes. Replace both IDs below.

Open **POST `/api/orders`**. Set **Idempotency-Key** to a fresh value for this purchase, for example `lunch-demo-001`. Keep the same key and body when retrying the same purchase. A changed body with the same key returns 409.

```json
{
  "restaurant_id": "<restaurants[0].id>",
  "items": [{"item_id": "<restaurants[0].item_id>", "quantity": 1}],
  "destination": {
    "address": "Demo entrance",
    "latitude": 16.51,
    "longitude": 80.65
  }
}
```

Save the order `id` and `total`. One evaluation lunch costs ₹120 plus ₹6 tax and ₹30 delivery. The response shows `PLACED` and **15600 paise**. Check `GET /api/orders/{id}` for `payment_status`. You can try tracking and support now, even without a signing secret.

### 2. Mock gateway confirms payment

**Pay the order you created in Swagger.** Run this from the repository root in a terminal.

```sh
python simulator/sign_payment.py
```

Enter the order UUID, its integer `total` in paise and the mock signing secret for the current environment. The helper signs locally and sends no request. In **POST /api/payments/webhook → Try it out**, paste the first output line into the **X-Signature** header field and replace the entire request body with the second line. Keep the JSON on one line, leave the separate webhook authorization field empty and click **Execute**. Expect HTTP 200 with an empty body. If the signature expires, generate a fresh pair and replace both fields.

For an automated example, the [Python simulator](simulator/run.py) signs and sends its own order. For the Swagger order, import the [Postman collection](postman/TomatoLive.postman_collection.json), set `base_url` to the server origin without `/docs`, and set private environment variables `order_id`, `total` and `webhook_secret`. Run **Pay order**. Use the authorized evaluation secret for Render or your local `PAYMENT_WEBHOOK_SECRET` for Compose. Keep the secret out of exported collections.

Serialize the event once. Sign the Unix timestamp, a literal dot and those exact body bytes using HMAC-SHA256. Supply `X-Signature: t=<seconds>,v1=<hex digest>`. The JSON shape is `{"id":"unique-event","type":"payment.succeeded","data":{"order_id":"<UUID>","amount":15600}}`. Use the total returned by creation. Failed events use `payment.failed`. Event IDs are durable and a successful payment stays successful. The Python simulator includes a working sender. An identical event with a valid signature returns 200 without changing payment state again. Reusing the event ID with different data returns 409. Invalid or stale signatures return 401.

Check that `payment_status` is `SUCCEEDED`. The order remains `PLACED` until restaurant acceptance.

### 3. Restaurant prepares the food

Switch to the restaurant token. Call `POST /api/orders/{id}/status` twice, first with `{"status":"ACCEPTED"}`, then with `{"status":"READY"}`. READY queues dispatch. For a manual walkthrough, refresh the rider location just before READY.

### 4. Rider collects and delivers

1. With the rider token, POST to `/api/riders/{id}/location` using the rider ID and `{"latitude":16.5062,"longitude":80.648,"timestamp":"<current UTC time in ISO 8601>"}`. Generate a fresh timestamp with `python -c "from datetime import datetime,timezone; print(datetime.now(timezone.utc).isoformat())"`. Repeat every five seconds. GPS expires after 60 seconds.
2. GET `/api/riders/{id}/offers`. Match the order ID and POST to `/api/riders/{id}/offers/{offerId}/accept` before the 30-second deadline. Another eligible rider in the same batch may receive the offer first.
3. Start the [manual customer stream](#tracking-and-support) in a second terminal using this same order ID. The scripted check creates a different order. As the assigned rider, POST `{"status":"PICKED_UP"}` to `/api/orders/{id}/status`. Send changing coordinates toward the destination, then POST `{"status":"DELIVERED"}`.
4. As the customer, GET `/api/orders/{id}` and confirm `DELIVERED`, `SUCCEEDED` and the assigned `rider_id`.

Orders can be cancelled by the customer or restaurant while PLACED with `{"status":"CANCELLED","reason":"..."}`. Payment success and restaurant acceptance are separate actions. The mock gateway records payments without moving money or issuing refunds.

### Manual accounts

For password-based test logins, use a unique synthetic email and a 12–72 character password (at most 72 UTF-8 bytes). POST `email`, `name`, `password` and `role` to `/api/auth/register`. Public roles are CUSTOMER, RESTAURANT and RIDER. Login accepts email and password. Access tokens expire after 15 minutes. A normal refresh token lasts up to 14 days and is consumed on rotation. Evaluation sessions have a fixed 48-hour limit from account creation. POST the refresh token to rotate the session, or logout to revoke it. Authentication checks the session and account on each request.

A restaurant configures `/api/restaurants/me` with `{"place":{"address":"Kitchen","latitude":16.5,"longitude":80.6},"available":true}` and creates menu items with `{"name":"Lunch","price":12000}`. A rider sets availability with `{"available":true,"capacity":2}` and posts GPS coordinates with an ISO-8601 UTC timestamp. Redis GEO search is limited to the operational range of ±85 degrees latitude and a 15 km pickup radius.

## Tracking and support

**Scripted check (new order).** Set `PAYMENT_WEBHOOK_SECRET` in your shell to the evaluator value. Run this separately from the actor quota test and other simulations. It creates one order and checks movement, decreasing ETA and delivery completion.

```sh
python simulator/run.py --verify-tracking --url https://tomatolive-rahuly1606.onrender.com
```

Expect a `snapshot`, `rider_location`, `eta_updated` and `delivery_completed`. The final status should be `DELIVERED` with zero minutes remaining.

**Manual stream (existing order).** In a POSIX shell set `CUSTOMER_TOKEN` and `ORDER_ID` from the walkthrough. Replace the local origin with the Render origin for a live order.

```sh
curl -N -H "Authorization: Bearer $CUSTOMER_TOKEN" "http://127.0.0.1:8080/api/orders/$ORDER_ID/track"
```

In PowerShell, set the same two environment variables privately and use `curl.exe` for an unbuffered stream. Substitute the hosted origin for a Render order.

```powershell
curl.exe -N -H "Authorization: Bearer $env:CUSTOMER_TOKEN" "http://127.0.0.1:8080/api/orders/$env:ORDER_ID/track"
```

An admitted stream starts with an authorized snapshot. At 2,000 concurrent streams per instance, customers receive a `retry_later` event and should wait five seconds before reconnecting. The server samples current state every two seconds and sends changes and heartbeats. A payment, availability or delay change without a more specific event produces another `snapshot`. Each change event carries the current state. Reconnect after stream closure for a fresh snapshot. Rapid intermediate transitions are available in the order history. Streams end on delivery, cancellation or token expiry. The ETA uses Haversine distance and handling allowances. Stale assigned-rider GPS produces an unavailable ETA.

POST `{"order_id":"<UUID>","question":"Why is my order delayed?"}` to `/api/support/ask`. The model selects a read-only lookup. For unambiguous questions the server limits both providers to the matching function. "Where is my order?" uses order status and "Why is it late?" uses the delay classification. An explicit rider location request uses GPS. A mismatched tool triggers a local lookup using the same intent. The server formats facts from the authenticated order snapshot. The supported tool names are `order_status`, `rider_status`, `rider_location`, `eta`, `delay` and `payment`. [Groq](https://console.groq.com/docs/tool-use/overview) takes precedence when configured. Otherwise the backend can use [OpenAI](https://developers.openai.com/api/docs/guides/function-calling). Only matching words from a fixed English vocabulary are sent for tool selection. Keep questions free of personal information. Missing keywords, unavailable providers or exhausted budgets trigger a local lookup. Unusual phrasing and other languages can yield a general summary.

Run `python simulator/run.py --verify-tracking` on a fresh local evaluation stack. This creates one paid delivery, checks support mode, moves the rider, verifies a decreasing ETA and confirms completion.

### Questions for a support review

Admins can compare the customer explanation with `GET /api/admin/orders/{id}/delay`. Both use the same order facts. For example, an accepted order still in preparation after 15 minutes returns `PREPARATION_OVERDUE`. Normal progress also has a category, such as `PREPARING` or `IN_TRANSIT`. The admin response omits GPS coordinates.

Use the same customer's token and order ID for each question. Compare the answer with `GET /api/orders/{id}` at the same stage. A missing rider before assignment is expected.

| Question | Intended lookup |
|---|---|
| What stage is my order at? | `order_status` |
| Has a rider been assigned? | `rider_status` |
| Where is my rider now? | `rider_location` |
| How many minutes until delivery? | `eta` |
| Why is my order delayed? | `delay` |
| Has my payment succeeded? | `payment` |

Inspect `provider`, `fallback` and `tool`. A Groq call should show `groq` and `fallback=false`. With no provider configured, expect `local` and `fallback=true`. Grade the facts and authorization separately from model selection. Exact wording and tool selection may vary.

## Verify batching and surge

For a single combined check, complete the surge step **before** delivering either order in the first pair.

Use an isolated test area with one available rider of capacity two. Create two paid orders from the same restaurant, with destinations 500 m and 1 km north of pickup. Mark both ready and accept each offer before picking either up.

Call `GET /api/riders/{id}/route` with that rider's token. The two rows share a `route_id`. Follow `drop_sequence` 1 then 2. The closer stop comes first, even if its offer arrived second. Complete each order separately. Delivered stops disappear, and a rider with no paired stops gets `[]`. The suggestion uses straight-line distances, not traffic or road routing. It never blocks an ordinary pickup or delivery.

For surge, keep the first pair active. Mark two more paid orders READY at the same restaurant with no other nearby rider. The full rider must receive no extra offer. With an admin token, call `GET /api/admin/attempts?page=0` and match the waiting order IDs to `surge: true`. Complete the first pair and watch the waiting orders receive offers. [Dispatch rules](ARCHITECTURE.md#dispatch) explain the threshold. A delay by itself does not prove surge.

For rate limiting, use a fresh minute and the [actor request](#test-logins) with all three actor counts set to 0. Keep `rider_capacity` at 2. Send it five times from the same address. Four requests should succeed and the fifth should return 429. Wait for the reset before creating actors again.

## Local demo

**Start here for a local review.** Docker Compose builds Spring Boot and starts PostgreSQL, Redis and RabbitMQ on a private network. The backend listens on `127.0.0.1:8080`. Local data stays separate from the Render demo. Flyway initializes the schema on startup.

Use Docker Desktop with Linux containers or Docker Engine with a recent Compose plugin. Allow several minutes for the first build. It needs internet access to download images and dependencies. Java, Maven, a cloud account and an AI key are optional. The commands below work in PowerShell, Bash or Zsh. On Windows, use `py -3` if `python` is unavailable. If you don't have Python, use the [Docker-only commands](#docker-only-commands).

### Start a fresh checkout

Use Python 3.10 or newer. For an existing checkout, start in the folder containing `compose.yaml` and skip the first two lines. Run setup only once.

```sh
git clone https://github.com/Rahuly1606/TomatoLive.git
cd TomatoLive
docker compose version
python simulator/setup_demo.py
docker compose config --quiet
docker compose up --build -d --wait
docker compose ps
```

The setup script reads [.env.example](.env.example), generates random credentials and enables the test endpoints. It leaves an existing `.env` untouched. Keep that file private. For an existing stack, retain the original passwords and check that `EVAL_ENABLED=true`. Shell variables override values from `.env`.

Expect **four healthy services** named `backend`, `postgres`, `redis` and `rabbit`. Open [local Swagger](http://127.0.0.1:8080/docs), [readiness](http://127.0.0.1:8080/actuator/health/readiness) or [OpenAPI JSON](http://127.0.0.1:8080/v3/api-docs). Readiness should return `{"status":"UP"}`. For a manual review, follow [test logins](#test-logins) in local Swagger.

### Verify the local API

Run these commands from the repository root. Leave off `--live` so all requests go to the local stack.

```sh
python simulator/review.py --check-only
python simulator/review.py
```

The first command checks the public contract without writing data. The second creates four synthetic orders, signs mock payments, tests rider capacity and batching, and verifies delivery. Expect four `PASS delivered` lines, a cleared route and a successful exit. The client reads `PAYMENT_WEBHOOK_SECRET` from the shell or the generated `.env`. With no model key, `local` and `fallback True` are expected. This checks the order facts. To test model tool selection locally, configure `GROQ_API_KEY` in your private `.env` and run `docker compose up -d --wait` again.

### Docker-only commands

From a fresh checkout, use this sequence **instead of** the Python setup above. Docker runs the Python interpreter in temporary containers. The setup container writes the generated `.env` to the checkout. The test container mounts it read-only and shares the backend's network so that `127.0.0.1:8080` reaches the API.

```sh
docker run --rm --mount "type=bind,source=$PWD,target=/work" --workdir /work python:3.12-alpine python simulator/setup_demo.py
docker compose config --quiet
docker compose up --build -d --wait
docker compose ps
docker run --rm --network "container:$(docker compose ps -q backend)" --mount "type=bind,source=$PWD,target=/work,readonly" --workdir /work python:3.12-alpine python simulator/review.py
```

For a read-only API check, append `--check-only` to the last command before running it.

On Linux, add `--user "$(id -u):$(id -g)"` immediately after `docker run` on the setup line to create the file as your own user. If `.env` already exists, skip that line.

### Additional local checks

| Goal | Command from the repository root | Expected result |
|---|---|---|
| One delivery with a saved report | `python simulator/run.py --orders 1 --customers 1 --restaurants 1 --riders 1 --timeout 90` | In `reports/simulation.json`, one created, paid, assigned and delivered order, with `errors: []` |
| Live tracking | `python simulator/run.py --verify-tracking` | SSE snapshot, changing coordinates, decreasing ETA and completion |
| G2 simulator | `python simulator/run.py --orders 200 --riders 100 --restaurants 10 --customers 100 --timeout 420` | 200 deliveries with a pool of 100 moving riders |
| Java regression tests | `mvn -B -ntp verify` | Maven runs tests against disposable Testcontainers services. This path requires Java 21, Maven 3.9+ and Docker. |

Run simulations separately for comparable timing. Batches share infrastructure and IP quotas. The image build skips the Java test suite. Use the Maven command above to run it separately.

### Stop, restart and troubleshoot

```sh
docker compose down
docker compose up -d --wait
```

The first command stops and removes the containers. Run the second when you want to restart. PostgreSQL and RabbitMQ retain their named volumes. Redis locations are temporary, so send new GPS pings or create fresh actors. Keep the same `.env` when restarting.

| Symptom | What to check |
|---|---|
| Cannot connect to Docker | Start Docker Desktop or the Docker daemon. Run `docker info` and `docker compose version`. |
| Port 8080 is already in use | Check `docker ps`. To keep another service running, use an isolated checkout and change only the host binding in `compose.yaml` to `127.0.0.1:18080:8080`. Open [Swagger on 18080](http://127.0.0.1:18080/docs) and pass `--url http://127.0.0.1:18080` to `simulator/run.py`. The Docker-only client still uses internal port 8080. Host-side `review.py` expects 8080. |
| A service stays unhealthy | Run `docker compose ps -a` and `docker compose logs --tail 80 backend postgres redis rabbit`. Verify that the original database and broker credentials match the existing volumes. |
| Actor creation fails | Check `EVAL_ENABLED=true`, then run `docker compose up -d --wait`. For HTTP 429, wait for the quota to reset. |
| Webhook returns 401 | Use the local mock secret, check for a conflicting shell variable and verify that the system clock is accurate. |

For direct Java development, point `DATABASE_URL`, `DB_USER`, `DB_PASSWORD`, `REDIS_URL` and `RABBITMQ_URL` at reachable services. Set `JWT_SECRET` and `PAYMENT_WEBHOOK_SECRET` in the process environment before running `mvn spring-boot:run`. The default Compose file publishes only the API port.

## HTTP reference

Use `Content-Type: application/json` for JSON requests. Swagger accepts the access token alone in **Authorize**. Direct HTTP clients send `Authorization: Bearer <token>`. For the signed payment webhook, use [the signing steps](#2-mock-gateway-confirms-payment).

Swagger lists the request schemas and methods. The included Postman collection drives registration of evaluation actors, payment and restaurant transitions. Import `/v3/api-docs` into Postman to generate a collection.

| Path under /api | Methods and purpose |
|---|---|
| /auth/register, /auth/login, /auth/refresh, /auth/logout | POST session operations |
| /me, /me/addresses, /me/addresses/{id} | GET/PATCH profile, GET/POST addresses, PUT/DELETE saved address |
| /restaurants, /restaurants/{id}/menu | GET available restaurants and menus |
| /restaurants/me, /restaurants/me/menu | PUT operating details, POST menu item |
| /orders, /orders/{id}, /orders/{id}/status | POST create, GET scoped list or details, POST transition |
| /payments/webhook | POST signed raw JSON |
| /riders/{id}/availability, /riders/{id}/location | GET/PUT availability and capacity, POST/GET current location |
| /riders/{id}/offers, /riders/{id}/offers/{offerId}/accept or /reject | GET pending offers, POST decision |
| /riders/{id}/route | GET remaining stops in each paired route for the signed-in rider |
| /orders/{id}/track | GET authenticated SSE stream |
| /support/ask | POST customer question and order_id |
| /notifications, /notifications/{id}/read | GET inbox, POST read acknowledgement |
| /admin/{resource}, /admin/stats, /admin/users/{id}/enabled | GET operations, GET totals, PUT account enablement |
| /admin/orders/{id}/delay | GET the order status, delay category and reason as an admin |
| /admin/failed-jobs/{failureId}/retry | POST an audited retry for an unresolved failure, using the numeric failed-job ID |
| /admin/orders/{id}/close | POST an audited exceptional cancellation for abandoned work, with the expected status, responsible account ID and reason |
| /eval/actors, /eval/report | POST evaluation-only actor batch or aggregate order report |

**Verify an evaluation batch.** As a customer from the same actor batch, send `POST /api/eval/report` with `{"orders":["<order UUID>"]}`. After delivery, check that `duplicate_assignments`, `capacity_violations` and `queue_processing_failures` are all zero. Also check each order's status and rider ID. Zero violations alone cannot tell you how many orders finished.

Order history accepts a zero-based `page` and an optional exact `status` or `ACTIVE`. For a moving list, omit `page` and pass the previous last order UUID as `after`. The anchor must belong to the caller's visible orders. Admin attempts, failed-jobs and audit accept `before` with the previous last numeric ID instead of a page number. Offset pages can shift as data changes. Cursors keep the sort boundary stable, while membership can still change. Admin resources include users, customers, restaurants, riders, orders, payments, offers, attempts, deliveries, failed-jobs and audit. The Actuator metrics endpoint requires an admin token.

Admin closure reasons stay in the operations audit. Participants see "Closed by operations". The mock accepts signed payment successes even after cancellation. Review `GET /api/admin/payment-reviews` for paid cancellations, including late events. Each order appears once. The mock does not transfer or refund money.

### Receive offers without repeated polling

`GET /api/riders/{id}/offers` still returns immediately. With `?waitForOffer=true`, a rider can leave one request open for up to 15 seconds. The server checks pending offers before waiting and reads them again when a new offer commits or the wait expires. A second concurrent request for the same rider on that instance returns immediately. The wake-up signal is local to one application instance. PostgreSQL remains authoritative across restarts and instances.

### Profile and availability updates

- `PATCH /api/me` requires a nonblank name. Omitting `phone` or supplying null keeps the stored number. Send `{"name":"Alex","phone":""}` to clear it.
- `PUT /api/riders/{id}/availability` requires capacity from 1 to 10. Before setup, GET returns zero capacity, active, remaining and completed deliveries, with `available` and `online` false. A fresh GPS ping is also required to be online.
- Rider and restaurant updates preserve the existing `available` flag when omitted or null. A new record defaults to false. Send `"available":false` explicitly to go offline. Older builds treated omission as false.

## API failures and tracing

In Swagger, expand an operation to see its requirements. After **Execute**, read **Server response → Response body**. The examples under **Responses** describe possible outcomes.

- Registration requires a valid email (up to 254 characters), a nonblank name (up to 100 characters), a password of 12–72 characters within 72 UTF-8 bytes, and one of `CUSTOMER`, `RESTAURANT` or `RIDER`. Public registration cannot create an admin.
- A 400 response names the affected fields when available. For example, `items[0].quantity` refers to the first item in the order. Correct the indicated fields and retry. If the server cannot parse the JSON, check quotes, commas and field types.
- A 401 can indicate invalid credentials or an expired token. For a 403, check the role and ownership of the requested resource. Avoid sharing passwords or tokens when reporting failures.

Each application API response includes a server-generated `X-Request-ID`. Include it when reporting an incident and omit credentials, addresses and payment bodies. JSON failures use `timestamp`, `status`, `error`, `message` and `path`. Honor `Retry-After` on 429 and transient 503 responses. Before repeating a write, reconcile the previous outcome or use its original idempotency key. A stream that already sent headers may terminate on an error. Reconnect for a current snapshot.

The OpenAPI document uses bearer authentication by default. Registration, login, refresh and enabled evaluation actor creation require no bearer token. Webhooks use the signed `X-Signature` header. Evaluation reports require authentication.

## Configuration

| Variable | Meaning |
|---|---|
| DB_PASSWORD, RABBIT_PASSWORD | Required Compose credentials |
| JWT_SECRET | Base64 signing key, at least 32 decoded bytes |
| PAYMENT_WEBHOOK_SECRET | Secret shared only with the mock payment sender |
| WEBHOOK_TOLERANCE_SECONDS | Accepted timestamp skew, default 300 |
| EVAL_ENABLED | Enables bulk actor setup and evaluation reporting, default false |
| OPENAI_API_KEY, OPENAI_MODEL | Optional support intent selection using the Responses API |
| GROQ_API_KEY, GROQ_MODEL | Optional Groq tool calling, default model `openai/gpt-oss-20b` |
| BOOTSTRAP_ADMIN, ADMIN_EMAIL, ADMIN_PASSWORD | Create an operator on startup when explicitly enabled. Minimum password length 16 |
| ETA_SPEED_KMH | Estimated average speed, default 22 |
| DISPATCH_WORKERS, DB_POOL_SIZE | Rabbit consumer concurrency and maximum database connections, defaults 4 and 20. The Render launcher defaults to 6 workers and 10 connections with bundled PostgreSQL, or 20 connections with an external database. |
| DISPATCH_RADIUS_KM | Positive pickup search radius in kilometres, default 15 |
| OUTBOX_INTERVAL_MS | Delay between relay runs in milliseconds, default 250 |
| CORS_ORIGINS | Comma-separated browser origins. Empty by default. |
| DISPATCH_MAX_WAIT_SECONDS | Positive search window starting at READY or the latest operator retry, default 900. Existing offers keep their 30-second decision window. |

Compose forwards the radius, relay interval and CORS settings from the environment or `.env`. For direct Java launches, export them in the process environment. Configure service URLs separately as described in [local setup](#local-demo).

## Load test results

### Measured results

For a quick review, inspect the saved reports first. The [local five-trial command](docs/local-benchmarks.md#reproduction) uses isolated containers. The [hosted workload](#timed-dispatch-on-render) creates persistent records and requires authorization. The organizers control the official simulator and arrival schedule.

| Environment | Workload | Observed outcome |
|---|---|---|
| [Local Docker](docs/local-benchmarks.md) | Five trials, each with 300 orders and 100 available riders | All 1,500 orders were delivered within their respective 120-second windows. The last acceptance in each trial arrived between 89.828 and 90.047 seconds. [Trial data](docs/local-dispatch.csv) |
| [Free Render, December 2026](docs/render-dispatch.md) | Five consecutive trials after earlier misses, 300 orders per trial | Last assignment at 115.35–118.64 seconds on the database clock. All orders eventually delivered. [All 11 trials](docs/render-dispatch.csv) |

The simulator shortens travel times. The local results measure delivery and the hosted deadline measures assignment. Neither series establishes sustained production throughput.

### Timed dispatch on Render

The project’s acceptance criterion required all 300 orders to receive a rider within two minutes in five consecutive trials. Each trial used 100 moving riders and a 110-second arrival window. The [measured build](https://github.com/Rahuly1606/TomatoLive/commit/a2eb3f8b98497a5f88f5fb858f258221256e92e4) passed seven client runs. Trials 3–7 also met the database cutoff consecutively. Trial 2 had one database timestamp just past the cutoff despite all client responses arriving on time. [Full results and clock offset](docs/render-dispatch.md)

| Trial | Assigned by 120 s | Last DB assignment | Delivered by 120 s | Final deliveries |
|---|---:|---:|---:|---:|
| 3 | 300 | 118.64 s | 236 | 300 |
| 4 | 300 | 115.35 s | 256 | 300 |
| 5 | 300 | 116.46 s | 264 | 300 |
| 6 | 300 | 116.99 s | 236 | 300 |
| 7 | 300 | 117.53 s | 232 | 300 |

All five runs recorded zero duplicate assignments, capacity violations and queue processing failures. Each trial used 100 riders with capacity two. Some riders handled multiple orders and some received none. The two-minute target applies to assignment. Deliveries continued afterward.

To reproduce one trial on an authorized evaluation deployment, set `PAYMENT_WEBHOOK_SECRET` in the runner environment to the matching mock value. Use a quiet test window. This creates a warm-up order and 300 peak orders. Wait at least 67 seconds between completed trials for GPS expiry and quota reset. Remove `--url` and its value to test locally.

```sh
python -m pip install urllib3
python simulator/run.py --url https://tomatolive-rahuly1606.onrender.com --keep-alive --riders 100 --daily-target 21600 --average-seconds 4 --peak-multiplier 10 --peak-seconds 120 --order-workers 48 --peak-issue-seconds 110 --wait-for-offers --parallel-replay
```

The pacing calculation is 21,600 / 86,400 × 10 × 120 = 300 orders. They arrive over 110 seconds. In `reports/load-21600-*.json`, check top-level `passed`, the peak's `accepted_by_client_in_window`, `verified_replays` and `audit`. Raw database checks require operator access. The test does not establish sustained capacity for 50,000 orders a day.

### Earlier rate tests

50,000 orders in 24 hours averages **0.579 orders/s**. The five-times burst is a stress scenario at **2.894 orders/s**. The [Render report](docs/render-load.json) covers a warm instance on 22 December 2026 with 16 riders, 8 restaurants, 12 customers and 32 client workers. GPS updates run every five seconds and offer polling every three seconds. Both Render benchmarks below predate the move to Neon PostgreSQL.

| Render stage | Created in window | Delivered in window | Final deliveries | Extra time to finish | p95 create | Mean assignment |
|---|---:|---:|---:|---:|---:|---:|
| Average · 180 s | 105/105 | 102 | 105 | 3.56 s | 0.58 s | 2.63 s |
| 5× burst · 60 s | 167/174 | 59 | 174 | 43.00 s | 4.28 s | 22.50 s |

**Average passed. Burst missed the creation deadline.** All 279 orders were paid, assigned and delivered. Both audits recorded zero duplicate assignments, capacity violations and queue processing failures. The simulator deliberately ignores one offer and rejects another to exercise recovery. Timing includes network calls and simulated rider actions. The test does not establish 24-hour capacity. The next step is to separate persistent services from the API and measure CPU, queue depth and database waits during a longer run.

### Live evaluation batch

The [200-order Render audit](docs/render-evaluation.json) uses 100 moving riders, 10 restaurants and 100 customers. All 200 orders were created, paid, assigned once and delivered. The audit found zero capacity violations and zero queue processing failures. Twelve offers expired and one was rejected. The mean time from READY to the first offer was 2.72 seconds. Mean time to rider acceptance was 15.43 seconds, including polling and retries. This burst still has room for improvement.

To reproduce the G2 scenario on Render, install urllib3 and supply the matching `PAYMENT_WEBHOOK_SECRET` through the runner environment. Omit `--url` and its value for the local stack. Run this separately from the timed dispatch benchmark.

```sh
python simulator/run.py --url https://tomatolive-rahuly1606.onrender.com --keep-alive --riders 100 --restaurants 10 --customers 100 --orders 200 --timeout 420
```

### Reproduce locally

With Docker running, Java 21 and Maven 3.9+, run `mvn -B -ntp verify` for the integration suite. Testcontainers starts disposable dependencies. The [CI workflow](.github/workflows/test.yml) also builds the Docker image.

For the same arrival schedule, start the evaluation stack first. The optional connection pool requires urllib3. These commands target localhost by default.

```sh
python -m pip install urllib3
python simulator/run.py --keep-alive --order-workers 32 --daily-target 50000 --riders 16 --restaurants 8 --customers 12 --average-seconds 180 --peak-seconds 60 --peak-multiplier 5 --timeout 180
```

Inspect `reports/load-50000-*.json` for stage results and audit counters. A failed stage returns a nonzero exit code even when all orders eventually finish. Run large tests only on infrastructure you control.

## Troubleshooting

| Symptom | Check |
|---|---|
| Read-only check times out | Open [readiness](https://tomatolive-rahuly1606.onrender.com/actuator/health/readiness), wait for `UP`, then retry `python simulator/review.py --live --check-only`. |
| 429 after generating actors | Wait for `Retry-After` before retrying. Avoid running the quota test alongside other scenarios. |
| Live support check fails | Inspect `provider`, `fallback_reason` and the returned facts. The live script requires Groq tool selection. Local fallback can still answer from the order. |
| Demo is slow or empty | Check readiness, wait for startup and create fresh actors after a restart. Localhost and Render have separate data. |
| 401 or 403 | Check token expiry, role and ownership. For a webhook verify the exact bytes, current timestamp and correct environment secret. |
| 409 Restaurant unavailable | Use the ID of an available restaurant and an item from its own menu. Replace Swagger's example values. |
| 409 on acceptance | Check payment success, current status, offer expiry and rider capacity. |
| No offer | Check GPS freshness, availability and pickup distance. Dispatch retries after 15 seconds, or 3 seconds during surge, until the search window ends. See [operator recovery](DEPLOYMENT.md#operator-recovery). |
| Local startup fails | Check `docker compose ps` and `docker compose logs --tail 80`. Existing database volumes retain their original passwords. |

## Feature status

| Capability | Status and how to check it |
|---|---|
| Orders and pricing | Verified live. Create an order twice with one idempotency key to receive the original response. |
| Mock payments | Verified live. Invalid signatures, incorrect totals, failed payments, retries and duplicate events tested. Signing requires the evaluation secret from the brief or your own local secret. |
| Asynchronous dispatch | Verified live. The READY transaction writes an outbox record. A separate worker searches Redis GEO within 15 km, checks availability and capacity, and creates an offer. |
| Rider decisions | Verified live. Accept, reject or let an offer expire. A second acceptance cannot create another assignment. |
| Two-order routes | Accept two compatible orders before pickup. [Check the suggested stops](#verify-batching-and-surge). |
| Surge-aware dispatch | Local demand controls retry timing and breaks distance ties. Admins can inspect the surge flag on dispatch attempts. |
| Live tracking | Verified live through completion. ETA fell from 4 to 1 minute as the rider moved, then to 0 at delivery. ETA is distance-based and may be unavailable when GPS is stale. |
| Support | Check `provider`, `tool` and `fallback` to distinguish a model-selected lookup from a local answer. When fallback is active, `fallback_reason` identifies the failure category. |
| Operations | Role-scoped history, notifications, admin endpoints and evaluation reports are implemented. No public admin credentials. |
| 50,000 orders/day | [Short rate tests](#load-test-results) completed. Sustained live capacity over 24 hours remains unverified. |

See the [live Swagger walkthrough and earlier simulation results](docs/live-review.md) for observed responses and the limits of the public admin checks.

## AI usage log

**AI-assisted development.** OpenAI Codex assisted with [backend implementation](src/main/java/live/tomato), regression tests, debugging and deployment configuration.

**Automated verification and documentation.** Codex ran the [review script](simulator/review.py) and load simulations, compared results with database records and helped prepare the setup instructions, [architecture notes](ARCHITECTURE.md) and [performance report](docs/render-dispatch.md).

**Runtime support.** Groq or OpenAI selects a read-only support tool. The backend checks order ownership and formats the answer from order data. If the provider is unavailable, local rules select payment, rider status, rider location or a general summary. Ordering, payment, dispatch and tracking run independently of the model.

## Project map

- [Java modules](src/main/java/live/tomato) · [Integration tests](src/test) · [Database migrations](src/main/resources/db/migration)
- [Architecture](ARCHITECTURE.md) · [Migration notes](MIGRATIONS.md) · [Testing](TESTING.md) · [Deployment](DEPLOYMENT.md) · [Evaluator checklist](#checklist-for-manual-and-automated-review)
- [Compose](compose.yaml) runs separate local services. The [Render startup script](deploy/start.sh) bundles temporary dependencies for evaluation. For production, disable evaluation, use persistent backed-up services, manage secrets outside Git, terminate TLS and disable proxy buffering for SSE.

### Where to inspect the implementation

Java 21 · Spring Boot 4 · PostgreSQL · Redis GEO · RabbitMQ · Server-Sent Events

| Engineering decision | How to verify it |
|---|---|
| A transaction saves kitchen readiness and dispatch work together. A worker can safely receive the same job again. | [Dispatch lifecycle](ARCHITECTURE.md#order-lifecycle) and [recovery drill](TESTING.md#recovery-and-contract-checks) |
| Redis ranks nearby riders. PostgreSQL checks capacity under a lock and records the load at acceptance. | [Assignment checks](MIGRATIONS.md#check-delivery-invariants) |
| Tracking streams share short-lived samples only for the same customer and order. Each connection checks its own session. | [1,000-stream comparison](docs/local-benchmarks.md#tracking-and-query-performance) |
| Support providers choose a lookup using filtered keywords. Only the application reads order facts and writes the answer. | [Support tests](src/test/java/live/tomato/support/SupportControllerTest.java) |
