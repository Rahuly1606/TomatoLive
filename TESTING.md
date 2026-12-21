# Testing Tomato Live

## Automated checks

Run `mvn -B -ntp test` from the project root with JDK 21, Maven 3.9 and Docker running. Docker needs sufficient capacity for RabbitMQ, PostgreSQL, Redis and the Testcontainers cleanup service alongside any local deployment. Tests create isolated containers. First-run image downloads and dependency resolution require network access. Surefire writes details under `target/surefire-reports/`.

| Test | Coverage |
|---|---|
| PlatformTest | HTTP authentication, session rotation and revocation, role checks, order pricing and replay, ownership, cancellation, paid status transitions, RabbitMQ dispatch, offer deadline, rejection and retry, duplicate acceptance, simultaneous orders competing for one slot, Redis expiry, tracking and local support |
| WebhookServiceTest | Exact raw bytes, invalid MAC, timestamp windows, malformed signature |
| SupportControllerTest | Tool routing, provider outage, ownership checks and exclusion of model-generated delivery facts |
| TrackingServiceTest | Haversine units and zero distance |

The cross-order race deliberately creates two pending offers for a single-capacity rider. Both transactions can enter the service concurrently. The test requires exactly one commit. The expiry test advances a persisted offer deadline, while the simulator also leaves an actual offer unanswered for 30 seconds.

## End-to-end simulation

Start the Compose stack with evaluation enabled. From the project root, run:

```sh
python simulator/run.py
```

The runner uses Python's standard library. It reads the signing secret from the process environment or the project-local `.env`. It creates actors through the public evaluation endpoint. It sends GPS updates, repeats order requests, signs each payment, drives restaurant transitions, polls riders, rejects an offer, lets another expire and tries to accept each successful assignment twice. It retrieves SSE snapshots and verifies each final rider against the customer-visible order. The evaluation report checks historical concurrency using assignment and completion timestamps. Counts refer to the order IDs in that run.

The run exits nonzero on incomplete delivery, duplicate assignments, capacity violations or unexpected HTTP errors. The terminal report is also stored in `reports/simulation.json`. Client-observed latencies include polling cadence and the initial burst of order creation. Database intervals measure READY to first offer and READY to acceptance. Run the simulator in a dedicated evaluation environment because it creates persistent accounts and order history.

## Postman

Import `postman/TomatoLive.postman_collection.json`. Set a Postman environment variable named `webhook_secret` to the evaluation deployment's signing secret. Run the collection in order to create actors, place and pay for an order, advance the restaurant state and query support. Collection variables hold the actor tokens for the local session. Import the OpenAPI JSON from `/v3/api-docs` for additional endpoints.

## Provider and infrastructure boundaries

The automated suite covers local fallback and mocked provider tool selection and outages. It requires no paid provider credentials. A live OpenAI check requires a configured API key and a tool-capable Responses API model. The single-city daily volume target requires sustained and peak-load tests with production-like database, queue, network and SSE connection limits.

