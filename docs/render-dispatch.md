# Tomato Live · Free Render validation · 23 December 2026

[Review guide](../README.md) · [Final build](https://github.com/Rahuly1606/TomatoLive/commit/a2eb3f8b98497a5f88f5fb858f258221256e92e4) · [CI](https://github.com/Rahuly1606/TomatoLive/actions/runs/51331087930)

Runs 3–7 of a2eb3f8 passed five consecutive times using both the original simulator and the additional Neon cutoff check. All seven simulator runs passed. This is a burst test with the project's simulator, not the organizers' private harness or a daily endurance test.

## Setup and criteria

Each trial used 100 moving riders (capacity 2), 100 customers, 10 restaurants, a separate warm-up, 300 peak orders issued over 110 seconds, 48 order workers, 5-second location updates and a 120-second assignment cutoff. Replays, duplicate-acceptance checks, offer waiting and delivery verification remained enabled. The runner recorded extra identifiers for reconciliation without changing simulator assertions. Order counts and latencies exclude warm-up. Error counts in the tables include it. The overall pass includes warm-up.

    python simulator/run.py --url https://tomatolive-rahuly1606.onrender.com --keep-alive --riders 100 --daily-target 21600 --average-seconds 4 --peak-multiplier 10 --peak-seconds 120 --order-workers 48 --peak-issue-seconds 110 --wait-for-offers --parallel-replay

Client timing uses monotonic response times. DB timing uses the recorded assignment timestamp against the client UTC start. Assignment rate is DB assignments by 120 seconds divided by 120. P50, P95 and P99 are seconds from database creation to assignment, including late orders. The [aggregate CSV](render-dispatch.csv) includes additional phase latencies and delivery rates. All peak trials below created, paid, assigned and eventually delivered 300 orders. Final remaining count was zero in each.

## cbbd208af0c455f467ef99aeaf89900d881ef59f

|Run|Simulator|Client by 120|DB by 120|Last DB s|Distinct assigned riders|Delivered by 120|Errors incl. warm-up|Assign/s|P50|P95|P99|
|---|---|---|---|---|---|---|---|---|---|---|---|
|1|False|300|300|117.863|94|144|1|2.500|11.198|18.000|23.808|
|2|False|296|296|120.694|85|183|0|2.467|8.902|14.702|16.098|
|3|True|300|300|119.477|91|196|0|2.500|8.300|12.797|14.005|
|4|False|296|296|122.450|86|198|0|2.467|7.699|12.099|14.100|

## a2eb3f8b98497a5f88f5fb858f258221256e92e4

|Run|Simulator|Client by 120|DB by 120|Last DB s|Distinct assigned riders|Delivered by 120|Errors incl. warm-up|Assign/s|P50|P95|P99|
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


## Reading the CSV

Each row is one measured peak. The commit and run together identify it. Times and latencies are seconds, rates are orders per second. `simulator_passed` is the unchanged runner result. `passed` additionally requires all 300 assignments by the raw database cutoff, the right rider group and all 300 final deliveries. `errors` counts peak errors. `warmup_errors` counts the separate warm-up. Blank broker fields and `logs_checked=False` indicate unavailable monitoring. The counts for pending offers, failed jobs and outbox rows are scoped to the trial orders. The CSV contains aggregates only. No actor credentials, customer details or order IDs are included.
