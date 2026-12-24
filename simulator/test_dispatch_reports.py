"""Check the published aggregates without credentials or hosted requests."""
import csv
import json
from pathlib import Path
import unittest


DOCS = Path(__file__).resolve().parents[1] / "docs"


class DispatchReportTests(unittest.TestCase):
    def test_hosted_cutoff_and_final_totals(self):
        with (DOCS / "render-dispatch.csv").open(encoding="utf-8", newline="") as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual(len({(r["commit"], r["run"]) for r in rows}), 11)
        self.assertEqual(len(rows), 11)
        report = (DOCS / "render-dispatch.md").read_text(encoding="utf-8")
        table = [line.split("|") for line in report.splitlines()
                 if line.startswith("|") and line[1:2].isdigit()]
        self.assertEqual(len(table), len(rows))
        for row, cells in zip(rows, table):
            with self.subTest(commit=row["commit"], run=row["run"]):
                self.assertEqual(cells[1:5], [row[key] for key in (
                    "run", "simulator_passed", "client_accepted_120", "neon_assigned_120")])
                self.assertEqual(int(cells[8]), int(row["errors"]) + int(row["warmup_errors"]))
                for key in ("scheduled", "created", "paid", "ready", "assigned", "delivered"):
                    self.assertEqual(int(row[key]), 300)
                self.assertEqual(int(row["neon_assigned_120"]) + int(row["unassigned_120"]), 300)
                self.assertEqual(int(row["delivered_120"]) + int(row["undelivered_120"]), 300)
                self.assertEqual(float(row["last_db_s"]) <= 120, int(row["neon_assigned_120"]) == 300)
                self.assertEqual(float(row["last_client_s"]) <= 120, int(row["client_accepted_120"]) == 300)
                for key in ("duplicates", "capacity_violations", "queue_failures", "outbox", "pending", "failed_jobs"):
                    self.assertEqual(int(row[key]), 0)
                passed = row["simulator_passed"] == "True" and int(row["neon_assigned_120"]) == 300
                self.assertEqual(row["passed"], str(passed))
        self.assertEqual([r["run"] for r in rows[-5:]], ["3", "4", "5", "6", "7"])
        self.assertTrue(all(r["passed"] == "True" and r["commit"] == "a2eb3f8" for r in rows[-5:]))

    def test_local_submission_summary_matches_measured_limits(self):
        with (DOCS / "local-dispatch.csv").open(encoding="utf-8", newline="") as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual([int(row["trial"]) for row in rows], list(range(1, 6)))
        for row in rows:
            with self.subTest(trial=row["trial"]):
                self.assertEqual(int(row["riders_simulated"]), 100)
                self.assertTrue(0 < int(row["riders_assigned"]) <= 100)
                for field in ("orders", "accepted_120s", "delivered_120s", "load_records"):
                    self.assertEqual(int(row[field]), 300, field)
                self.assertTrue(0 < float(row["last_accept_s"]) <= 120)
                self.assertTrue(0 < int(row["max_concurrent_load"]) <= int(row["capacity"]))
                for field in ("duplicates", "overloads", "queue_failures", "backlog", "unexpected_errors"):
                    self.assertEqual(int(row[field]), 0, field)

    def test_local_results_reconcile_with_database(self):
        rows = json.loads((DOCS / "phase6-dispatch.json").read_text(encoding="utf-8"))
        self.assertEqual([row["trial"] for row in rows], [1, 2, 3, 4, 5])
        for row in rows:
            with self.subTest(trial=row["trial"]):
                peak, db = row["peak"], row["database"]
                self.assertEqual(row["available_riders"], 100)
                self.assertTrue(0 < db["riders"] <= row["available_riders"])
                self.assertEqual(peak["window_seconds"], 120)
                self.assertLessEqual(peak["last_accept_response"], 120)
                self.assertEqual(peak["accepted_by_client_in_window"], 300)
                self.assertEqual(peak["delivered_in_window"], 300)
                for field in ("created", "assigned", "delivered"):
                    self.assertEqual(db[field], 300)
                    self.assertEqual(peak[field], db[field])
                self.assertEqual(db["failures"], 0)
                self.assertEqual(db["backlog"], 0)
                self.assertTrue(row["passed"] and peak["passed"] and row["warmup"]["passed"])
