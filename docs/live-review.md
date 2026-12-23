# Live API checks · 23 December 2026

[Reviewer guide](../README.md) · [Four-order script](../simulator/review.py) · [Dispatch measurements](render-dispatch.md)

These checks used synthetic actors on the free Render service running backend revision `a2eb3f8`. The four-order run was separate from the 300-order trials. The rider had two slots. The first pair stayed active while the second pair became ready. PostgreSQL checks used only the four order IDs from that run.

| Check | Observed result |
|---|---|
| Authentication and validation | Missing authentication returned 401, a customer calling admin stats returned 403, and a quantity of zero returned 400. All three responses contained timestamp, status, error, message and path. |
| Order identity | Reusing the original key and request returned the original creation response. A customer could not perform restaurant acceptance. |
| Mock payment | Changing a signed body by one space returned 401. Unpaid acceptance returned 409. The valid event and its identical replay were acknowledged. Four orders produced four stored events and four successful payments. |
| Batching | The first two orders shared a route, with the closer destination first despite being submitted second. The database recorded two distinct routes across four deliveries by one rider. |
| Capacity and surge | At two active orders the rider had no new offer. The database recorded two no-rider attempts and one offer with the surge flag set. The first pair completed, the remaining orders were assigned, and the route and active count cleared. |
| Rate limiting | After a fresh window, four actor requests succeeded. The fifth returned 429 with a positive Retry-After. A separate request succeeded after reset. Only the first request in the quota check created actors. |
| Final audit | Four completed deliveries. Duplicate acceptance returned 409. The evaluation report counted zero duplicate assignments, capacity violations and queue processing failures. |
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

The public API does not grant admin credentials. The surge counts above came from a read-only database check. For independent inspection, use the local admin setup in the [test login instructions](../README.md#test-logins) and match the printed synthetic IDs to the attempts history. The live admin delay endpoint was not tested with an admin token. No private Render logs, tokens, order identifiers or webhook secrets are included here.
