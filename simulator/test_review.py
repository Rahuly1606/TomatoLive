"""Check evaluator target selection without contacting either service."""
import unittest
from unittest.mock import patch

import review


class ReviewTargetTest(unittest.TestCase):
    def test_local_review_uses_compose_ipv4_binding(self):
        self.check_target([], "http://127.0.0.1:8080")

    def test_live_review_uses_render(self):
        self.check_target(["--live"], "https://tomatolive-rahuly1606.onrender.com")

    def check_target(self, flags, expected):
        with (
            patch("sys.argv", ["review.py", "--check-only", *flags]),
            patch.object(review, "check_public_api") as check,
        ):
            review.main()
        check.assert_called_once_with(expected)
