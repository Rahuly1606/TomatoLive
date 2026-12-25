"""Exercise four synthetic deliveries. Requires Python 3.10+ and evaluation mode."""
import argparse
from datetime import datetime, timezone
from getpass import getpass
from pathlib import Path
import hashlib
import hmac
import json
import os
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid


def check(condition, label):
    if not condition:
        raise RuntimeError(label)
    print("PASS", label, flush=True)


def check_public_api(base: str) -> None:
    """Check the advertised interface without creating actors or orders."""
    with urlopen(base + "/actuator/health/readiness", timeout=120) as response:
        check(json.load(response)["status"] == "UP", "readiness UP")
    with urlopen(base + "/docs", timeout=30) as response:
        check(b"Swagger UI" in response.read(), "public Swagger UI")
    with urlopen(base + "/v3/api-docs", timeout=30) as response:
        document = json.load(response)
        check(document["servers"][0]["url"] == "/", "Swagger uses the current origin")
        paths = document["paths"]
    required = {
        "post": ("eval/actors", "orders", "orders/{id}/status", "riders/{id}/location",
                 "riders/{id}/offers/{offerId}/accept", "payments/webhook", "support/ask"),
        "get": ("riders/{id}/offers", "orders/{id}", "orders/{id}/track"),
    }
    for method, routes in required.items():
        for route in routes:
            path = "/api/" + route
            check(method in paths.get(path, {}), f"{method.upper()} {path}")
    for path, header in [("/api/orders", "Idempotency-Key"), ("/api/payments/webhook", "X-Signature")]:
        params = paths[path]["post"].get("parameters", [])
        check(any(p.get("in") == "header" and p.get("name") == header and p.get("required")
                  for p in params), "required header " + header)
    tracking = paths["/api/orders/{id}/track"]["get"]["responses"]["200"]
    check("text/event-stream" in tracking.get("content", {}), "SSE response type")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true", help="Use the public Render demo")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check-only", action="store_true", help="Read readiness, Swagger and OpenAPI only")
    mode.add_argument("--rate-limit", action="store_true", help="Consume the actor creation quota")
    args = parser.parse_args()
    # Compose publishes IPv4 only. Avoid waiting on ::1 for every request on Windows.
    base = "https://tomatolive-rahuly1606.onrender.com" if args.live else "http://127.0.0.1:8080"
    print("API target", base, flush=True)
    if args.check_only:
        check_public_api(base)
        return
    print("Creating four synthetic orders with mock payments.", flush=True)
    secret: str | None
    if args.live:
        secret = os.environ.get("TOMATO_REVIEW_SECRET") or getpass("Evaluation webhook secret: ")
    else:
        secret = os.environ.get("PAYMENT_WEBHOOK_SECRET")
        if not secret and Path(".env").is_file():
            secret = next((line.split("=", 1)[1].strip() for line in Path(".env").read_text().splitlines()
                           if line.startswith("PAYMENT_WEBHOOK_SECRET=")), None)
    if not secret:
        raise SystemExit("A mock webhook secret is required.")

    def api(path, body=None, actor=None, headers=None, expected=200):
        fields = {"Content-Type": "application/json", **(headers or {})}
        if actor:
            fields["Authorization"] = "Bearer " + actor["token"]
        data = body if body is None or isinstance(body, bytes) else json.dumps(body).encode()
        try:
            response = urlopen(Request(base + "/api/" + path, data, fields), timeout=90)
        except HTTPError as error:
            response = error
        with response:
            if response.status != expected:
                raise RuntimeError(f"{path}: expected {expected}, got {response.status}")
            if expected == 429:
                check(int(response.headers["Retry-After"]) > 0, "429 with Retry-After")
            return json.loads(response.read() or b"null")

    # Separate simultaneous reviewers from the standard simulator's pickup area.
    lat = 10 + (uuid.uuid4().int % 3000) / 100
    lng = 70 + (uuid.uuid4().int % 1500) / 100
    spec = dict(riders=1, restaurants=1, customers=1, near=dict(lat=lat, lng=lng), rider_capacity=2)
    actors = api("eval/actors", spec)
    check(all(len(actors[group]) == 1 and actors[group][0]["id"] and actors[group][0]["token"]
              for group in ("customers", "restaurants", "riders"))
          and actors["riders"][0]["capacity"] == spec["rider_capacity"], "actor contract and rider capacity")
    customer, shop, rider = (actors[k][0] for k in ("customers", "restaurants", "riders"))
    rp = "riders/" + rider["id"]
    if args.rate_limit:
        empty = dict(spec, riders=0, restaurants=0, customers=0)
        for _ in range(3):
            api("eval/actors", empty)
        api("eval/actors", empty, expected=429)

    def ping():
        api(rp + "/location", dict(latitude=lat, longitude=lng,
                                   timestamp=datetime.now(timezone.utc).isoformat()), rider)

    def status(oid, value, actor, expected=200):
        api(f"orders/{oid}/status", {"status": value}, actor, expected=expected)

    def ask(oid, question, tool, fact):
        reply = api("support/ask", dict(order_id=oid, question=question), customer)
        print(reply["provider"], reply["tool"], "fallback", reply["fallback"], reply["answer"])
        check(fact.lower() in reply["answer"].lower(), question)
        if args.live:
            check(reply["provider"] == "groq" and not reply["fallback"] and reply["tool"] == tool,
                  "live Groq tool " + tool)

    def pay(oid, amount, negative):
        event = dict(id=str(uuid.uuid4()), type="payment.succeeded", data=dict(order_id=oid, amount=amount))
        raw = json.dumps(event).encode()
        stamp = str(int(time.time()))
        digest = hmac.new(secret.encode(), stamp.encode() + b"." + raw, hashlib.sha256).hexdigest()
        headers = {"X-Signature": f"t={stamp},v1={digest}"}
        if negative:
            api("payments/webhook", raw + b" ", headers=headers, expected=401)
            status(oid, "ACCEPTED", shop, 409)
        api("payments/webhook", raw, headers=headers)
        if negative:
            api("payments/webhook", raw, headers=headers)
        detail = api("orders/" + oid, actor=customer)
        check(detail["payment_status"] == "SUCCEEDED" and detail["status"] == "PLACED",
              "payment confirmed before restaurant acceptance")

    orders: list[str] = []
    for offset in (.009, .0045, .009, .0045):
        payload = dict(restaurant_id=shop["id"], items=[dict(item_id=shop["item_id"], quantity=1)],
                       destination=dict(address="Review", latitude=lat + offset, longitude=lng))
        key = {"Idempotency-Key": str(uuid.uuid4())}
        order = api("orders", payload, customer, key)
        check(order["id"] and order["status"] == "PLACED" and order["total"] > 0, "order response contract")
        oid = order["id"]
        if not orders:
            check(api("orders", payload, customer, key) == order, "idempotent order creation")
            status(oid, "ACCEPTED", customer, 403)
            ask(oid, "Why is my order late?", "delay", "Awaiting successful payment")
        pay(oid, order["total"], not orders)
        orders.append(oid)
    print("Synthetic order IDs for admin review:", *orders, flush=True)
    print("PASS wrong role 403, altered webhook 401, unpaid acceptance 409, exact replay acknowledged")

    def accept(oid):
        deadline = time.monotonic() + 55
        while time.monotonic() < deadline:
            ping()
            offers = api(rp + "/offers", actor=rider)["offers"]
            for offer in offers:
                if offer["order_id"] == oid:
                    path = rp + "/offers/" + offer["offer_id"] + "/accept"
                    api(path, {}, rider)
                    api(path, {}, rider, expected=409)
                    return
            time.sleep(1)
        raise TimeoutError("No matching offer within 55 seconds")

    ping()
    for i, oid in enumerate(orders):
        status(oid, "ACCEPTED", shop)
        status(oid, "READY", shop)
        if i < 2:
            accept(oid)
    time.sleep(4)
    route = api(rp + "/route", actor=rider)
    check(len(route) == 2 and route[0]["route_id"] == route[1]["route_id"]
          and [r["drop_sequence"] for r in route] == [1, 2]
          and [r["order_id"] for r in route] == orders[1::-1], "one route, nearest stop first")
    check(api(rp + "/availability", actor=rider)["active"] == 2
          and not api(rp + "/offers", actor=rider)["offers"], "full rider receives no extra offer")
    for batch in (orders[:2], orders[2:]):
        if batch == orders[2:]:
            for oid in batch:
                accept(oid)
        for oid in reversed(batch):
            status(oid, "PICKED_UP", rider)
            status(oid, "DELIVERED", rider)
            detail = api("orders/" + oid, actor=customer)
            check(detail["id"] == oid and detail["total"] > 0 and detail["status"] == "DELIVERED"
                  and detail["rider_id"] == rider["id"], "delivered")
    check(api(rp + "/route", actor=rider) == [] and api(rp + "/availability", actor=rider)["active"] == 0,
          "route cleared and capacity released")
    audit = api("eval/report", {"orders": orders}, customer)
    check(all(audit[k] == 0 for k in ("capacity_violations", "duplicate_assignments", "queue_processing_failures")),
          "no capacity, duplicate assignment or queue processing failures")
    print("Check for surge=true among the last two orders via the admin attempts endpoint.")
    for question, tool, fact in [("What is my payment status?", "payment", "SUCCEEDED"),
                                 ("Where is my order?", "order_status", "DELIVERED"),
                                 ("Why is my order late?", "delay", "Order closed")]:
        ask(orders[0], question, tool, fact)


if __name__ == "__main__":
    main()
