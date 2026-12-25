"""Print a mock webhook signature and its exact JSON body for Swagger."""
from getpass import getpass
import hmac
import json
import time
from uuid import UUID, uuid4


def sign_payment(order_id: UUID, total: int, secret: str) -> tuple[str, str]:
    if total <= 0 or not secret:
        raise ValueError("A positive total in paise and a signing secret are required.")
    event = {"id": str(uuid4()), "type": "payment.succeeded",
             "data": {"order_id": str(order_id), "amount": total}}
    body = json.dumps(event, separators=(",", ":"))
    timestamp = int(time.time())
    digest = hmac.digest(secret.encode(), f"{timestamp}.{body}".encode(), "sha256").hex()
    return f"t={timestamp},v1={digest}", body


if __name__ == "__main__":
    try:
        order = UUID(input("Order UUID: ").strip())
        amount = int(input("Order total in paise: "))
        print(*sign_payment(order, amount, getpass("Mock webhook secret: ")), sep="\n")
    except ValueError as error:
        raise SystemExit(str(error)) from None
