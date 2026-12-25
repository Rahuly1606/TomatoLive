# Live API checks

[Reviewer guide](../README.md) · [Four-order script](../simulator/review.py) · [Dispatch measurements](render-dispatch.md)

## Swagger walkthrough · 25 December 2026

Browser checks on Render revision `5df4d73` covered all 39 operations in Swagger. The 33 non-admin operations returned HTTP 200 for valid requests. The six admin operations returned HTTP 403 with a customer token. These checks verify the live access boundary only. Use the [local administrator setup](../README.md#test-logins) for privileged actions.

| Area | Observed behavior |
|---|---|
| Authentication and profile | Registration and login used HTTPS. Refresh rotated the token. After logout the same bearer token returned 401. Profile edits and address creation, listing, editing and deletion succeeded. |
| Catalog and checkout | One evaluation batch contained a customer, a restaurant and two riders. Restaurant updates and menu creation succeeded. Repeating checkout with the same key returned the same order ID. |
| Payment and support | Swagger accepted the signed mock webhook and its exact replay. Order details showed `SUCCEEDED`. Groq selected the payment tool without fallback. |
| Dispatch | The first rider rejected the offer. The second accepted it and appeared in the order details. A single unbatched order returned an empty route. The evaluation report recorded one rejection and zero duplicate assignments, capacity violations or queue processing failures. |
| Tracking and notifications | The restaurant marked its notification read. The customer stream returned a snapshot, order changes, rider location, ETA updates and `delivery_completed`. Swagger displayed the buffered response after delivery. |

## Four-order simulation · 23 December 2026

The [four-order review](../README.md#terminal-or-ai-agent) ran against backend revision `a2eb3f8` on free Render. One rider with capacity two accepted the first pair of orders. The second pair became ready while both slots were occupied. A read-only PostgreSQL check matched the four synthetic order IDs to the payment, assignment and dispatch records.

## Evidence sources

The script checks public HTTP behavior and aggregate counters. The surge flag, database row counts and assignment history came from separate database inspection. Quota resets and validation probes were separate manual checks. These historical observations have not been repeated on the current deployment.

## Four-order review

| Check | Observed result |
|---|---|
| Order authorization | A customer attempting restaurant acceptance received HTTP 403. |
| Order identity | Reusing the original key and request returned the original creation response. |
| Mock payment | Changing a signed body by one space returned 401. Unpaid acceptance returned 409. The valid event and its identical replay were acknowledged. Four orders produced four stored events and four successful payments. |
| Batching | The first two orders shared a route, with the closer destination first despite being submitted second. The database recorded two distinct routes across four deliveries by one rider. |
| Capacity and surge | At two active orders the rider had no new offer. The database recorded two no-rider attempts and one offer with the surge flag set. The first pair completed, the remaining orders were assigned, and the route and active count cleared. |
| Final audit | Four completed deliveries. Duplicate acceptance returned 409. The evaluation report counted zero duplicate assignments, capacity violations and queue processing failures. |

## Separate checks

| Check | Observed result |
|---|---|
| Authentication and validation | Missing authentication returned 401, a customer calling admin stats received 403, and a quantity of zero returned 400. All three responses contained timestamp, status, error, message and path. |
| Rate limiting | In a fresh quota window, four actor requests succeeded and the fifth returned 429 with a positive `Retry-After`. Only the first request created actors. A separate request succeeded after reset. |
| Location expiry | A separate rider was online initially and offline after 62 seconds without a ping. |
| Live tracking | A separate delivery emitted a pickup snapshot, location changes, ETA updates and delivery completion. The observed ETA went from 4 to 1 to 0 minutes. |

## Groq tool calls

All four responses reported provider `groq` and `fallback=false`. The same customer asked about the same order before and after payment. The model selected the tool and the application supplied the order facts.

| Stage | Question | Tool | Observed fact |
|---|---|---|---|
| Unpaid | Why is my order late? | `delay` | Awaiting successful payment |
| Delivered | What is my payment status? | `payment` | SUCCEEDED |
| Delivered | Where is my order? | `order_status` | DELIVERED, 0 minutes remaining |
| Delivered | Why is my order late? | `delay` | Order closed |

## Reproduction notes

An early script run omitted the customer token for the report and received 401. The corrected script authenticates that request. Another attempt started during an existing quota window and received an early 429. The reported boundary check ran after the window reset.

The actor endpoint creates customer, restaurant and rider accounts. To inspect surge locally, follow the [admin setup](../README.md#test-logins) and match the review script’s printed order IDs to `GET /api/admin/attempts`. The [local SQL checks](../MIGRATIONS.md#check-delivery-invariants) show the same flag. The hosted admin delay endpoint was not verified with an admin token.
