"""Drive a complete evaluation through the public HTTP API (Python 3.10+, standard library)."""
import argparse
import concurrent.futures as futures
import datetime as dt
import hashlib
import hmac
import json
import os
import random
import statistics
import threading
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("--url", default="http://127.0.0.1:8080")
parser.add_argument("--orders", type=int, default=200)
parser.add_argument("--riders", type=int, default=100)
parser.add_argument("--restaurants", type=int, default=10)
parser.add_argument("--customers", type=int, default=100)
parser.add_argument("--timeout", type=int, default=300)
args = parser.parse_args()
secret = os.environ.get("PAYMENT_WEBHOOK_SECRET")
if not secret:
    for line in Path(".env").read_text().splitlines():
        if line.startswith("PAYMENT_WEBHOOK_SECRET="):
            secret = line.partition("=")[2].strip()
if not secret:
    raise SystemExit("Set PAYMENT_WEBHOOK_SECRET.")
base = args.url.rstrip("/")
center = {"lat": 16.5062, "lng": 80.6480}

def api(method, path, data=None, token=None, headers=None, timeout=30):
    headers = dict(headers or {})
    if token:
        headers["Authorization"] = "Bearer " + token
    if data is not None:
        headers["Content-Type"] = "application/json"
    raw = data if isinstance(data, bytes) else json.dumps(data).encode() if data is not None else None
    req = urllib.request.Request(base + path, raw, headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as response:
        content = response.read()
        return json.loads(content) if content else None

actors = api("POST", "/api/eval/actors", {"near": center, "rider_capacity": 2, "riders": args.riders,
             "restaurants": args.restaurants, "customers": args.customers}, timeout=240)
riders = actors["riders"]
lock = threading.Lock()
stop = threading.Event()
placed, paid, ready, assigned, delivered = {}, set(), {}, {}, set()
offer_seen, ignored, rejected = {}, set(), set()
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
    with futures.ThreadPoolExecutor(12) as pool:
        while not stop.is_set():
            start = time.monotonic()
            for future in [pool.submit(location, rider) for rider in riders]:
                try:
                    future.result()
                except Exception as exc:
                    errors.append(str(exc))
            stop.wait(max(0, 5 - (time.monotonic() - start)))

def place(i):
    customer = actors["customers"][i % args.customers]
    restaurant = actors["restaurants"][i % args.restaurants]
    body = {"restaurant_id": restaurant["id"], "items": [{"item_id": restaurant["item_id"], "quantity": 1}],
            "destination": {"address": "Evaluation destination", "latitude": center["lat"], "longitude": center["lng"]}}
    key = {"Idempotency-Key": str(uuid.uuid4())}
    order = api("POST", "/api/orders", body, customer["token"], key)
    oid = order["id"]
    with lock:
        placed[oid] = customer
    assert api("POST", "/api/orders", body, customer["token"], key) == order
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
    req = urllib.request.Request(base + f"/api/orders/{oid}/track", headers={"Authorization": "Bearer " + placed[oid]["token"]})
    with urllib.request.urlopen(req, timeout=10) as response:
        assert response.readline().strip() == b"event: snapshot"
        assert json.loads(response.readline().decode().removeprefix("data: "))["order_id"] == oid

def poll(rider):
    global duplicate_prevented, sse_samples
    path = f"/api/riders/{rider['id']}/offers"
    for offer in api("GET", path, token=rider["token"])["offers"]:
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
            assert oid not in assigned, "Order assigned twice"
            assigned[oid] = rider["id"]
            assignment_times.append(time.monotonic() - ready[oid])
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
        assert actual["rider_id"] == rider["id"] and actual["status"] == "DELIVERED"
        with lock:
            delivered.add(oid)

def batch(function, inputs, workers):
    with futures.ThreadPoolExecutor(workers) as pool:
        for future in [pool.submit(function, item) for item in inputs]:
            try:
                future.result()
            except Exception as exc:
                errors.append(repr(exc))

mover = threading.Thread(target=move, daemon=True)
mover.start()
try:
    batch(place, range(args.orders), 12)
    deadline = time.monotonic() + args.timeout
    while time.monotonic() < deadline and len(delivered) < len(ready):
        batch(poll, riders, 20)
        time.sleep(.5)
finally:
    stop.set()
    mover.join()
audit = api("POST", "/api/eval/report", {"orders": list(placed)}, actors["customers"][0]["token"]) if placed else {}
report = dict(audit, created=len(placed), paid=len(paid), ready=len(ready), assigned=len(assigned),
              delivered=len(delivered), failed_assignments=len(ready)-len(assigned), orders_without_riders=len(ready.keys()-assigned.keys()),
              mean_observed_dispatch_seconds=statistics.mean(dispatch_times) if dispatch_times else None,
              mean_observed_assignment_seconds=statistics.mean(assignment_times) if assignment_times else None,
              duplicate_acceptances_prevented=duplicate_prevented, sse_subscriptions=sse_samples, errors=errors[:20])
Path("reports").mkdir(exist_ok=True)
Path("reports/simulation.json").write_text(json.dumps(report, indent=2))
print(json.dumps(report, indent=2))
raise SystemExit(int(bool(errors or len(delivered)!=args.orders or audit.get("capacity_violations") or audit.get("duplicate_assignments"))))
