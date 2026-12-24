import ast
import unittest
from pathlib import Path
from simulation_checks import audit_ok, require


class AcceptanceTests(unittest.TestCase):
    def test_mismatch_raises_even_under_optimization(self):
        with self.assertRaises(AssertionError):
            require("wrong" == "expected", "Identity mismatch")
        tree = ast.parse(Path(__file__).with_name("run.py").read_text(encoding="utf-8"))
        self.assertFalse(any(isinstance(node, ast.Assert) for node in ast.walk(tree)))

    def test_missing_or_failed_counters_fail_acceptance(self):
        clean = dict(capacity_violations=0, duplicate_assignments=0, queue_processing_failures=0)
        self.assertTrue(audit_ok(clean))
        for key in clean:
            self.assertFalse(audit_ok({**clean, key: 1}))
            self.assertFalse(audit_ok({k: v for k, v in clean.items() if k != key}))


if __name__ == "__main__":
    unittest.main()
