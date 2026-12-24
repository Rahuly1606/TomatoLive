"""Drive a complete evaluation through the public HTTP API (Python 3.10+, standard library)."""
import argparse
import concurrent.futures as futures
import datetime as dt
import hashlib
import hmac
from http.client import HTTPMessage
import json
import math
import os
import random
import statistics
import threading
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from simulation_checks import audit_ok, require

parser = argparse.ArgumentParser()
parser.add_argument("--url", default="http://127.0.0.1:8080")
parser.add_argument("--keep-alive", action="store_true", help="Reuse HTTP connections on remote runs (requires urllib3)")
parser.add_argument("--orders", type=int, default=200)
parser.add_argument("--verify-tracking", action="store_true", help="Drive one delivery through GPS, ETA and completion events")
parser.add_argument("--riders", type=int, default=100)
parser.add_argument("--restaurants", type=int, default=10)
parser.add_argument("--customers", type=int, default=100)
parser.add_argument("--timeout", type=int, default=300)
parser.add_argument("--daily-target", type=int, help="Run paced average and peak arrival stages")
parser.add_argument("--endurance", action="store_true", help="Spread --orders over 24 hours with renewable sessions")
parser.add_argument("--average-seconds", type=int, default=180)
parser.add_argument("--peak-seconds", type=int, default=120)
parser.add_argument("--peak-issue-seconds", type=int, help="Spread peak arrivals over this part of the measurement window")
parser.add_argument("--wait-for-offers", action="store_true", help="Use one long poll per rider in paced tests")
parser.add_argument("--parallel-replay", action="store_true", help="In paced stages, verify each idempotent replay alongside payment")
parser.add_argument("--peak-multiplier", type=float, default=5)
parser.add_argument("--order-workers", type=int, default=12, help="Concurrent order workflows in paced stages")
args = parser.parse_args()
if args.parallel_replay and not args.daily_target:
    parser.error("Parallel replay requires a paced run")
if args.wait_for_offers and (not args.daily_target or not 1 <= args.riders <= 100):
    parser.error("Offer waits require a paced run with 1 to 100 riders")
if args.peak_issue_seconds is not None and (not args.daily_target or not 1 <= args.peak_issue_seconds <= args.peak_seconds):
    parser.error("Peak arrivals must fit inside the paced measurement window")
if args.verify_tracking:
    if args.daily_target or args.endurance:
        parser.error("Tracking verification runs separately")
    args.orders = args.customers = args.riders = args.restaurants = 1
if not 1 <= args.order_workers <= 64:
    parser.error("Order workers must be between 1 and 64")
if args.endurance and os.name == "nt":
    import ctypes
    import atexit
    # ES_CONTINUOUS | ES_SYSTEM_REQUIRED. Windows releases this when the thread exits.
    execution_state = ctypes.windll.kernel32.SetThreadExecutionState
    execution_state.argtypes = [ctypes.c_uint]
    execution_state.restype = ctypes.c_uint
    if not execution_state(0x80000001):
        raise OSError("Could not request continuous execution for the endurance test")
    atexit.register(execution_state, 0x80000000)
if args.endurance and (args.daily_target or args.orders < 1 or min(args.riders,args.customers,args.restaurants)<1):
    parser.error("Endurance requires positive actor and order counts and runs separately from --daily-target")
if args.daily_target is not None:
    if min(args.daily_target, args.average_seconds, args.peak_seconds, args.peak_multiplier) <= 0:
        parser.error("Target, stage durations and multiplier must be positive")
    if math.ceil(args.daily_target / 86400 * max(args.average_seconds, args.peak_seconds * args.peak_multiplier)) > 1000:
        parser.error("The evaluation audit supports up to 1000 orders per stage")
secret = os.environ.get("PAYMENT_WEBHOOK_SECRET", "")
if not secret:
    for line in Path(".env").read_text().splitlines():
        if line.startswith("PAYMENT_WEBHOOK_SECRET="):
            secret = line.partition("=")[2].strip()
if not secret:
    raise SystemExit("Set PAYMENT_WEBHOOK_SECRET.")
base = args.url.rstrip("/")
if args.keep_alive:
    import urllib3
    http_pool = urllib3.PoolManager(maxsize=48 + args.riders if args.wait_for_offers else 48)
center = {"lat": 16.5062, "lng": 80.6480}
if args.endurance:
    center = {"lat": 17.385, "lng": 78.4867}

class Session:
    def __init__(self, actor, delay):
        self.token = actor["token"]
        self.refresh = actor.pop("refresh_token")
        self.next_refresh = time.monotonic() + delay
        self.guard = threading.RLock()

    def current(self):
        with self.guard:
            if time.monotonic() >= self.next_refresh:
                result = api("POST", "/api/auth/refresh", {"refresh_token": self.refresh})
                self.token, self.refresh = result["token"], result["refresh_token"]
                self.next_refresh = time.monotonic() + 600
            return self.token

def api(method, path, data=None, token=None, headers=None, timeout=30):
    if isinstance(token, Session):
        with token.guard:
            return api(method, path, data, token.current(), headers, timeout)
    headers = dict(headers or {})
    if token:
        headers["Authorization"] = "Bearer " + token
    if data is not None:
        headers["Content-Type"] = "application/json"
    raw = data if isinstance(data, bytes) else json.dumps(data).encode() if data is not None else None
    if args.keep_alive:
        response = http_pool.request(method, base + path, body=raw, headers=headers,
                                     timeout=timeout, retries=False, redirect=False)
        if response.status >= 300:
            try:
                reason = json.loads(response.data)["message"]
            except (ValueError, TypeError, KeyError):
                reason = response.reason
            error_headers = HTTPMessage()
            for name, value in response.headers.items():
                error_headers[name] = value
            raise urllib.error.HTTPError(base + path, response.status, f"{method} {path}: {reason}", error_headers, None)
        return json.loads(response.data) if response.data else None
    req = urllib.request.Request(base + path, raw, headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as response:
        content = response.read()
        return json.loads(content) if content else None

actors = api("POST", "/api/eval/actors", {"near": center, "rider_capacity": 2, "riders": args.riders,
             "restaurants": args.restaurants, "customers": args.customers}, timeout=240)
riders = actors["riders"]
if args.endurance:
    people = [a for group in actors.values() for a in group]
    for index, actor in enumerate(people):
        actor["token"] = Session(actor, 30 + 510 * index / len(people))
lock = threading.Lock()
stop = threading.Event()
placed, paid, ready, assigned, delivered = {}, set(), {}, {}, set()
offer_seen, ignored, rejected = {}, set(), set()  # type: tuple[dict[str, float], set[str], set[str]]
errors, dispatch_times, assignment_times = [], [], []
duplicate_prevented = 0
sse_samples = 0

def clock():
    return dt.datetime.now(dt.timezone.utc).isoformat()

def location(rider):
    point = {"latitude": center["lat"] + random.uniform(-.012, .012),
             "longitude": center["lng"] + random.uniform(-.012, .012), "timestamp": clock()}
    api("POST", f"/api/riders/{rider['id']}/location", point, rider["token"])

def move():
    # Actor creation already stores server-timestamped locations for every rider.
    if stop.wait(5):
        return
    with futures.ThreadPoolExecutor(12) as pool:
        while not stop.is_set():
            start = time.monotonic()
            for future in [pool.submit(location, rider) for rider in riders]:
                try:
                    future.result()
                except Exception as exc:
                    errors.append(str(exc))
            stop.wait(max(0, 5 - (time.monotonic() - start)))

def place(i, scheduled=None, submit_replay=None):
    started = time.monotonic()
    customer = actors["customers"][i % args.customers]
    restaurant = actors["restaurants"][i % args.restaurants]
    body = {"restaurant_id": restaurant["id"], "items": [{"item_id": restaurant["item_id"], "quantity": 1}],
            "destination": {"address": "Evaluation destination", "latitude": center["lat"], "longitude": center["lng"]}}
    key = {"Idempotency-Key": str(uuid.uuid4())}
    order = api("POST", "/api/orders", body, customer["token"], key)
    oid = order["id"]
    with lock:
        placed[oid] = customer
        if scheduled is not None:
            timing[oid] = {"scheduled": scheduled, "started": started, "created": time.monotonic()}
    def check_replay():
        if api("POST", "/api/orders", body, customer["token"], key) != order:
            raise AssertionError("Idempotent retry returned a different order")

    if submit_replay is None:
        check_replay()
    else:
        submit_replay(check_replay)
    event = json.dumps({"id": str(uuid.uuid4()), "type": "payment.succeeded",
                        "data": {"order_id": oid, "amount": order["total"]}}).encode()
    ts = str(int(time.time()))
    signature = hmac.new(secret.encode(), ts.encode() + b"." + event, hashlib.sha256).hexdigest()
    api("POST", "/api/payments/webhook", event, headers={"X-Signature": f"t={ts},v1={signature}"})
    with lock:
        paid.add(oid)
    for status in ("ACCEPTED", "READY"):
        api("POST", f"/api/orders/{oid}/status", {"status": status}, restaurant["token"])
    with lock:
        ready[oid] = time.monotonic()

def track_once(oid):
    token = placed[oid]["token"]
    if isinstance(token, Session):
        token = token.current()
    req = urllib.request.Request(base + f"/api/orders/{oid}/track", headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=10) as response:
        require(response.readline().strip() == b"event: snapshot", "Expected an SSE snapshot")
        require(json.loads(response.readline().decode().removeprefix("data: "))["order_id"] == oid, "Unexpected snapshot order")

delivery_pool: futures.ThreadPoolExecutor

def poll(rider):
    path = f"/api/riders/{rider['id']}/offers"
    query = "?waitForOffer=true" if args.wait_for_offers else ""
    # A waiting GET can deliberately hold the response for 15 seconds.
    timeout = 45 if args.wait_for_offers else 30
    for offer in api("GET", path + query, token=rider["token"], timeout=timeout)["offers"]:
        fid, oid = offer["offer_id"], offer["order_id"]
        if oid not in ready or fid in ignored:
            continue
        with lock:
            if oid not in offer_seen:
                offer_seen[oid] = time.monotonic()
                dispatch_times.append(max(0, offer_seen[oid] - ready[oid]))
            if args.riders > 1 and not ignored:
                ignored.add(fid)
                continue
            reject = args.riders > 2 and not rejected
            if reject:
                rejected.add(fid)
        endpoint = path + "/" + fid
        if reject:
            api("POST", endpoint + "/reject", token=rider["token"])
            continue
        try:
            api("POST", endpoint + "/accept", token=rider["token"])
        except urllib.error.HTTPError as exc:
            if exc.code == 409:
                continue
            raise
        with lock:
            require(oid not in assigned, "Order assigned twice")
            assigned[oid] = rider["id"]
            if oid in timing:
                timing[oid]["accepted"] = time.monotonic()
            assignment_times.append(time.monotonic() - ready[oid])
        delivery_pool.submit(complete_delivery, rider, oid, endpoint)

def complete_delivery(rider, oid, endpoint):
    global duplicate_prevented, sse_samples
    try:
        try:
            api("POST", endpoint + "/accept", token=rider["token"])
        except urllib.error.HTTPError as exc:
            if exc.code != 409:
                raise
            with lock:
                duplicate_prevented += 1
        else:
            raise AssertionError("Duplicate acceptance succeeded")
        with lock:
            sample = sse_samples < 3
            if sample:
                sse_samples += 1
        if sample:
            track_once(oid)
        for status in ("PICKED_UP", "DELIVERED"):
            api("POST", f"/api/orders/{oid}/status", {"status": status}, rider["token"])
        actual = api("GET", f"/api/orders/{oid}", token=placed[oid]["token"])
        require(actual["rider_id"] == rider["id"] and actual["status"] == "DELIVERED", "Delivery or rider mismatch")
        with lock:
            delivered.add(oid)
            if oid in timing:
                timing[oid]["delivered"] = time.monotonic()
    except Exception as exc:
        errors.append(repr(exc))

def batch(function, inputs, workers):
    with futures.ThreadPoolExecutor(workers) as pool:
        for future in [pool.submit(function, item) for item in inputs]:
            try:
                future.result()
            except Exception as exc:
                errors.append(repr(exc))

def distribution(values):
    ordered = sorted(values)
    return {f"p{p}": round(ordered[math.ceil(len(ordered)*p/100)-1], 4) if ordered else None
            for p in (50, 95, 99)}

def wait_for_offers(rider):
    while not stop.is_set():
        try:
            poll(rider)
        except Exception as exc:
            errors.append(repr(exc))
            stop.wait(1)
        # An intentionally ignored offer stays visible until its expiry.
        stop.wait(.25)

def poll_continuously():
    global delivery_pool
    with futures.ThreadPoolExecutor(10) as delivery_pool:
        if args.wait_for_offers:
            batch(wait_for_offers, riders, len(riders))
            return
        while not stop.is_set():
            start = time.monotonic()
            batch(poll, riders, 16)
            stop.wait(max(0, 3 - (time.monotonic() - start)))

def paced_stage(label, seconds, rate):
    before = set(placed)
    error_offset = len(errors)
    count = math.ceil(seconds * rate)
    issue_seconds = (args.peak_issue_seconds or seconds) if label == "peak" else seconds
    started_utc = clock()
    start = time.monotonic()
    end = start + seconds
    print(f"{label}: scheduling {count} orders over {seconds}s", flush=True)
    with futures.ThreadPoolExecutor(args.order_workers) as pool, futures.ThreadPoolExecutor(8) as replay_pool:
        replay_tasks: list[futures.Future] = []
        def submit_replay(check):
            with lock:
                replay_tasks.append(replay_pool.submit(check))

        replays = submit_replay if args.parallel_replay else None
        tasks = []
        for i in range(count):
            due = start + i / rate * (issue_seconds / seconds)
            time.sleep(max(0, due - time.monotonic()))
            tasks.append(pool.submit(place, i, due, replays))
        for task in tasks:
            try:
                task.result()
            except Exception as exc:
                errors.append(repr(exc))
        verified_replays = 0
        for task in replay_tasks:
            try:
                task.result()
                verified_replays += 1
            except Exception as exc:
                errors.append(repr(exc))
    time.sleep(max(0, end - time.monotonic()))
    ids = set(placed) - before
    while time.monotonic() < end + args.timeout:
        with lock:
            if ids <= delivered:
                break
        time.sleep(.25)
    finished = time.monotonic()
    samples = [timing[oid].copy() for oid in ids]
    completions = [s for s in samples if "delivered" in s]
    on_time = sum(s["delivered"] <= end for s in completions)
    audit = api("POST", "/api/eval/report", {"orders":sorted(ids)}, actors["customers"][0]["token"]) if ids else {}
    result = dict(stage=label, started_utc=started_utc, finished_utc=clock(), target_orders_per_second=rate, window_seconds=seconds, scheduled=count,
                  issue_seconds=issue_seconds, created=len(ids), created_in_window=sum(s["created"] <= end for s in samples),
                  accepted_by_client_in_window=sum(s.get("accepted", math.inf) <= end for s in samples),
                  last_accept_response=max((s["accepted"]-start for s in samples if "accepted" in s), default=None),
                  paid=len(ids & paid), ready=len(ids & ready.keys()), assigned=len(ids & assigned.keys()),
                  delivered=len(completions), delivered_in_window=on_time, outstanding_at_window_end=count-on_time,
                  delivered_per_second_in_window=on_time/seconds, drain_seconds=round(finished-end,3),
                  create_latency_seconds=distribution(s["created"]-s["started"] for s in samples),
                  launch_lag_seconds=distribution(s["started"]-s["scheduled"] for s in samples),
                  lifecycle_seconds=distribution(s["delivered"]-s["scheduled"] for s in completions),
                  unexpected_errors=len(errors)-error_offset, audit=audit)
    result["passed"] = (count == len(ids) == len(completions) and result["created_in_window"] >= count-1
                        and not result["unexpected_errors"] and audit_ok(audit))
    if args.parallel_replay:
        result["verified_replays"] = verified_replays
        result["passed"] = result["passed"] and verified_replays == count
    if label == "peak" and args.peak_issue_seconds is not None:
        result["passed"] = result["passed"] and result["accepted_by_client_in_window"] == count
    print(json.dumps(result), flush=True)
    return result

def verify_tracking():
    rider = riders[0]
    rider_path = "/api/riders/" + rider["id"]
    def ping(offset):
        api("POST", rider_path + "/location", {"latitude": center["lat"] + offset,
            "longitude": center["lng"], "timestamp": clock()}, rider["token"])
    place(0)
    oid = next(iter(placed))
    path = "/api/orders/" + oid
    customer = placed[oid]["token"]
    answer = api("POST", "/api/support/ask", {"order_id": oid, "question": "What is my payment status?"}, customer)
    print("Support tool:", answer["tool"], "fallback:", answer["fallback"], flush=True)
    for attempt in range(50):
        offers = api("GET", rider_path + "/offers", token=rider["token"])["offers"]
        offer = next((x for x in offers if x["order_id"] == oid), None)
        if offer:
            break
        if attempt % 5 == 4:
            ping(.01)
        time.sleep(1)
    else:
        raise RuntimeError("No matching offer")
    api("POST", rider_path + "/offers/" + offer["offer_id"] + "/accept", token=rider["token"])
    api("POST", path + "/status", {"status": "PICKED_UP"}, rider["token"])
    ping(.01)
    request = urllib.request.Request(base + path + "/track", headers={"Authorization": "Bearer " + customer})
    seen = set()
    with urllib.request.urlopen(request, timeout=30) as stream:
        for line in stream:
            if line.startswith(b"event: "):
                event = line.decode().strip().split(": ", 1)[1]
                data = json.loads(stream.readline().decode().removeprefix("data: "))
                require(data["order_id"] == oid and data["rider_id"] == rider["id"], "Tracking identity mismatch")
                print(event, data["status"], data["eta_minutes"], flush=True)
                seen.add(event)
                if event == "snapshot":
                    initial = data["eta_minutes"]
                    time.sleep(5)
                    ping(.001)
                elif event == "rider_location" and data["status"] == "DELIVERED":
                    require(data["rider_location"] is None, "Location retained after delivery")
                elif event == "rider_location":
                    require(abs(data["rider_location"]["latitude"] - center["lat"] - .001) < .00001, "Unexpected rider latitude")
                    seen.add("movement")
                elif event == "eta_updated" and data["status"] == "PICKED_UP":
                    require(0 < data["eta_minutes"] < initial, "ETA did not decrease")
                    api("POST", path + "/status", {"status": "DELIVERED"}, rider["token"])
                elif event == "delivery_completed":
                    require(data["status"] == "DELIVERED" and data["eta_minutes"] == 0, "Invalid terminal delivery")
                    break
    require({"snapshot", "movement", "eta_updated", "delivery_completed"} <= seen, "Incomplete tracking sequence")

timing = {}  # type: dict[str, dict[str, float]]
if args.verify_tracking:
    verify_tracking()
    raise SystemExit(0)
mover = threading.Thread(target=move, daemon=True)
mover.start()
if args.endurance:
    poller = threading.Thread(target=poll_continuously, daemon=True)
    poller.start()
    folder = Path("reports") / time.strftime("endurance-%Y%m%d-%H%M%S")
    folder.mkdir(parents=True)
    (folder/"restaurants.json").write_text(json.dumps([a["id"] for a in actors["restaurants"]]))
    start = time.monotonic()
    started = clock()
    def checkpoint(state):
        with lock:
            data = dict(state=state, started_utc=started, updated_utc=clock(), target=args.orders,
                        elapsed_seconds=round(time.monotonic()-start,2), created=len(placed), paid=len(paid),
                        ready=len(ready), assigned=len(assigned), delivered=len(delivered),
                        duplicate_acceptances_prevented=duplicate_prevented, errors=errors[:20], error_count=len(errors))
        temporary = folder / "progress.tmp"
        temporary.write_text(json.dumps(data, indent=2))
        temporary.replace(folder / "progress.json")
    def submit_order(i, due):
        try:
            place(i, due)
        except Exception as exc:
            errors.append(repr(exc))
    try:
        checkpoint("running")
        with futures.ThreadPoolExecutor(12) as pool:
            for i in range(args.orders):
                due = start + i * 86400 / args.orders
                time.sleep(max(0, due-time.monotonic()))
                if time.monotonic()-due > 60:
                    raise RuntimeError("Arrival schedule interrupted for over 60 seconds")
                pool.submit(submit_order, i, due)
                if i % 10 == 0:
                    checkpoint("running")
        time.sleep(max(0, start+86400-time.monotonic()))
        while len(delivered)<len(ready) and time.monotonic()<start+86400+args.timeout:
            time.sleep(1)
        ids = list(placed)
        audits = [api("POST", "/api/eval/report", {"orders":ids[i:i+1000]}, actors["customers"][0]["token"])
                  for i in range(0,len(ids),1000)]
        (folder/"audits.json").write_text(json.dumps(audits, indent=2))
        passed = len(delivered)==args.orders==duplicate_prevented and not errors and all(map(audit_ok, audits))
        checkpoint("passed" if passed else "failed")
    except BaseException:
        checkpoint("interrupted")
        raise
    finally:
        stop.set()
        mover.join()
        poller.join()
    raise SystemExit(int(not passed))
if args.daily_target is not None:
    poller = threading.Thread(target=poll_continuously, daemon=True)
    poller.start()
    rate = args.daily_target / 86400
    try:
        stages = [paced_stage("daily_average", args.average_seconds, rate),
                  paced_stage("peak", args.peak_seconds, rate * args.peak_multiplier)]
    finally:
        stop.set()
        mover.join()
        poller.join()
    report = dict(daily_target=args.daily_target, riders=args.riders, restaurants=args.restaurants,
                  customers=args.customers, gps_interval_seconds=5, poll_interval_seconds=None if args.wait_for_offers else 3,
                  wait_for_offers=args.wait_for_offers, parallel_replay=args.parallel_replay, stages=stages,
                  duplicate_acceptances_prevented=duplicate_prevented, sse_snapshots=sse_samples, errors=errors[:20],
                  passed=not errors and all(s["passed"] for s in stages))
    Path("reports").mkdir(exist_ok=True)
    report["order_workers"] = args.order_workers
    report["keep_alive"] = args.keep_alive
    path = Path("reports") / f"load-{args.daily_target}-{time.strftime('%Y%m%d-%H%M%S')}.json"
    path.write_text(json.dumps(report, indent=2))
    print(path, flush=True)
    raise SystemExit(int(not report["passed"]))
poller = threading.Thread(target=poll_continuously, daemon=True)
poller.start()
try:
    batch(place, range(args.orders), args.order_workers)
    deadline = time.monotonic() + args.timeout
    while time.monotonic() < deadline and len(delivered) < len(ready):
        time.sleep(.5)
finally:
    stop.set()
    mover.join()
    poller.join()
audit = api("POST", "/api/eval/report", {"orders": list(placed)}, actors["customers"][0]["token"]) if placed else {}
report = dict(audit, created=len(placed), paid=len(paid), ready=len(ready), assigned=len(assigned),
              delivered=len(delivered), failed_assignments=len(ready)-len(assigned), orders_without_riders=len(ready.keys()-assigned.keys()),
              mean_observed_dispatch_seconds=statistics.mean(dispatch_times) if dispatch_times else None,
              mean_observed_assignment_seconds=statistics.mean(assignment_times) if assignment_times else None,
              duplicate_acceptances_prevented=duplicate_prevented, sse_subscriptions=sse_samples, errors=errors[:20])
Path("reports").mkdir(exist_ok=True)
Path("reports/simulation.json").write_text(json.dumps(report, indent=2))
print(json.dumps(report, indent=2))
raise SystemExit(int(bool(errors or len(delivered)!=args.orders or not audit_ok(audit))))
