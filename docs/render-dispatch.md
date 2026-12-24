# Tomato Live · Free Render validation · 23 December 2026

[Review guide](../README.md) · [Measured build](https://github.com/Rahuly1606/TomatoLive/commit/a2eb3f8b98497a5f88f5fb858f258221256e92e4) · [CI](https://github.com/Rahuly1606/TomatoLive/actions/runs/51331087930) · [Aggregate CSV](render-dispatch.csv)

**Five consecutive trials met both assignment checks.** On build `a2eb3f8`, the client recorded 300 acceptances within two minutes in all seven trials. Trials 3–7 also met the unadjusted database cutoff consecutively. These measurements used the project simulator. The organizers control the official workload. Sustained daily capacity remains unverified.

## Setup and criteria

Each trial used 100 moving riders (capacity 2), 100 customers, 10 restaurants, a separate warm-up, 300 peak orders issued over 110 seconds, 48 order workers, 5-second location updates and a 120-second assignment cutoff. Replays, duplicate-acceptance checks, offer waiting and delivery verification remained enabled. The runner recorded extra identifiers for reconciliation without changing simulator assertions. Order counts and latencies exclude warm-up. Error counts in the tables include it. The overall pass includes warm-up.

To repeat one trial, follow the [runner setup and command](../README.md#timed-dispatch-on-render). Each run creates persistent evaluation data.

**How to read the tables.** Client counts use acceptance responses received by 120 seconds on a monotonic clock. Database (DB) counts compare stored assignment timestamps with the client’s UTC start time. Assignment rate is the DB count at the cutoff divided by 120. P50, P95 and P99 measure seconds from order creation to assignment in PostgreSQL, including late assignments. All trials below created, paid, assigned and eventually delivered 300 peak orders. No orders remained after the delivery phase.

## Earlier build · `cbbd208`

| Run | Simulator | Client ≤120 s | DB ≤120 s | Last DB (s) | Riders assigned | Delivered ≤120 s | Errors incl. warm-up | Assign/s | P50 | P95 | P99 |
|---|---|---|---|---|---|---|---|---|---|---|---|
|1|False|300|300|117.863|94|144|1|2.500|11.198|18.000|23.808|
|2|False|296|296|120.694|85|183|0|2.467|8.902|14.702|16.098|
|3|True|300|300|119.477|91|196|0|2.500|8.300|12.797|14.005|
|4|False|296|296|122.450|86|198|0|2.467|7.699|12.099|14.100|

## Updated connection pool · `a2eb3f8`

| Run | Simulator | Client ≤120 s | DB ≤120 s | Last DB (s) | Riders assigned | Delivered ≤120 s | Errors incl. warm-up | Assign/s | P50 | P95 | P99 |
|---|---|---|---|---|---|---|---|---|---|---|---|
|1|True|300|300|115.738|97|189|0|2.500|8.998|13.304|15.000|
|2|True|300|299|120.344|87|222|0|2.492|7.100|11.892|13.202|
|3|True|300|300|118.641|86|236|0|2.500|6.896|12.092|13.501|
|4|True|300|300|115.346|82|256|0|2.500|6.200|10.400|12.501|
|5|True|300|300|116.460|86|264|0|2.500|6.299|9.196|10.701|
|6|True|300|300|116.989|85|236|0|2.500|6.803|11.096|13.196|
|7|True|300|300|117.527|84|232|0|2.500|6.999|10.800|12.402|

## Results and limitations

- cbbd208 added bounded rider reselection and combined capacity release with delivery. Trial 1 had a warm-up HTTP 503 from the Redis rate check. Trials 2 and 4 had four late assignments each. A proposed 5-second Redis timeout failed the outage test locally and was reverted before deployment.
- a2eb3f8 increased Render's connection pool from 12 to 20. The Redis timeout remained 3 seconds. Local Maven passed 39 tests, with no failures or skips. GitHub Actions run 51331087930 succeeded. In 50 database samples during trial 1 there were up to 15 busy app connections and no observed lock waits.
- Trial 2 passed the simulator at 119.891 seconds but the unadjusted DB timestamp was 120.344 seconds. Five subsequent clock checks put Neon about 0.64–0.91 seconds ahead. No offsets were subtracted. Trial 2 was excluded from the five-run streak.
- Neon confirmed 100 distinct riders per final trial, capacity 2 and no outstanding rider load afterward. All assigned riders were in their trial group. Distinct assigned rider counts vary because eligibility and distance govern selection.
- Every trial ended with readiness UP, no pending offers, no remaining outbox rows for the group and no recorded failed jobs. The simulator reported zero capacity violations, duplicate assignments and queue processing failures. Private Render logs were unavailable. Missing broker samples do not establish an empty queue, worker counts or error-free logs.

## Reconcile the historical measurements

This tracked report and its CSV supersede local working copies. The earlier 23 December comparison used five trials per build. On `0cb4a3b`, 1,282 client responses and 1,279 database assignments met the deadline out of 1,500 orders. On `2ee208f`, the counts were 1,490 and 1,489. Those ten trials are separate from the eleven CSV rows above. The table error column adds warm-up and peak errors, including the single warm-up failure in the first row.

Run `python -B -m unittest discover -s simulator -p test_dispatch_reports.py` from the repository root. It reconciles all eleven CSV rows against the published counts and cutoffs and checks the final five-run sequence. The historical recording variant also kept order identifiers for SQL checks. The published aggregates cannot independently reconstruct membership or the original database events.

These runs predate migration V9. Assignment timestamps used transaction start time, which can precede the write and commit. V9 records wall-clock write time. Neither timestamp measures when the client received an acceptance. Keep the two clocks separate when comparing with the [local trials](local-benchmarks.md).

## Reading the CSV

Each row is one measured peak. The commit and run together identify it. Times and latencies are seconds, rates are orders per second. `simulator_passed` is the unchanged runner result. `passed` additionally requires all 300 assignments by the raw database cutoff, the right rider group and all 300 final deliveries. `errors` counts peak errors. `warmup_errors` counts the separate warm-up. Blank broker fields and `logs_checked=False` indicate unavailable monitoring. The counts for pending offers, failed jobs and outbox rows are scoped to the trial orders. The CSV contains aggregates only. No actor credentials, customer details or order IDs are included.
