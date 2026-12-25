import hashlib
import hmac
import json
import unittest
from uuid import uuid4
from unittest.mock import patch

from sign_payment import sign_payment


class SwaggerPaymentTest(unittest.TestCase):
    def test_signature_covers_exact_compact_body(self):
        order = uuid4()
        with patch("sign_payment.time.time", return_value=1700000000):
            header, body = sign_payment(order, 15600, "fixture")
        digest = hmac.new(b"fixture", b"1700000000." + body.encode(), hashlib.sha256).hexdigest()
        self.assertEqual(header, f"t=1700000000,v1={digest}")
        self.assertNotIn("\n", body)
        event = json.loads(body)
        self.assertEqual(event["type"], "payment.succeeded")
        self.assertEqual(event["data"], {"order_id": str(order), "amount": 15600})

    def test_reject_invalid_inputs(self):
        for amount, secret in [(0, "fixture"), (-1, "fixture"), (1, "")]:
            with self.assertRaises(ValueError):
                sign_payment(uuid4(), amount, secret)
