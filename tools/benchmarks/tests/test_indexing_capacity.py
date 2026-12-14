import argparse
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from .. import indexing_capacity as capacity
from ..indexing_capacity import prepare, write_summary


class CapacityTest(unittest.TestCase):
    def test_rocks_capacity_does_not_count_retired_sql_rows(self):
        with tempfile.TemporaryDirectory() as directory:
            args = argparse.Namespace(output=Path(directory), db="db", api="api", seconds=10)
            header = {"run_id": "test", "manifest_entries": 0,
                      "context": {"runtime": {"fingerprintStorage": "rocksdb"}}}
            with (patch.object(capacity, "snapshot", return_value={"known_fingerprints": 4}),
                  patch.object(capacity, "command"), patch.object(capacity, "sql") as sql):
                result = capacity.finalize(args, header, [], {"known_fingerprints": 0}, 0, None)
            sql.assert_not_called()
            self.assertIsNone(result["after"]["actual_fingerprints"])
            self.assertEqual(result["changes"]["known_fingerprints"], 4)

    def test_manifest_order_is_repeatable(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name in ("b.m4a", "a.m4a", "ignored.jpg"):
                (root / name).write_bytes(b"sample")
            args = argparse.Namespace(root=root, seed=813, output=root / "manifest.json")
            prepare(args)
            first = json.loads(args.output.read_text(encoding="utf-8"))["entries"]
            prepare(args)
            second = json.loads(args.output.read_text(encoding="utf-8"))["entries"]
            self.assertEqual(first, second)
            self.assertEqual(len(first), 2)

    def test_poll_stops_before_another_get_when_budget_expires(self):
        request = Mock(return_value={"status": "PROCESSING"})
        with patch.object(capacity.time, "monotonic", side_effect=[10, 10.75, 11, 11]), \
                patch.object(capacity.time, "sleep"):
            with self.assertRaises(TimeoutError):
                capacity.poll_job(request, "job", 1)
        request.assert_called_once_with("GET", "/indexing-jobs/job", timeout=0.25)

    def test_cli_writes_summary_before_reporting_count_mismatch(self):
        for actual, expected_exit in [(4, 0), (5, 1)]:
            with self.subTest(actual=actual), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                manifest = root / "manifest.json"
                manifest.write_text('{"entries": []}')
                output = root / "run"
                with (
                    patch("sys.argv", ["capacity", "run", "--manifest", str(manifest),
                                      "--output", str(output), "--token-file", str(manifest)]),
                    patch.object(capacity.requests, "Session") as session,
                    patch.object(capacity, "command", return_value='[{"Config":{"Env":[]},"HostConfig":{"Memory":1,"NanoCpus":0}}]'),
                    patch.object(capacity, "snapshot", side_effect=[
                        {"tracks": 0, "busy": 0, "known_fingerprints": 0},
                        {"tracks": 1, "busy": 0, "known_fingerprints": 4},
                    ]),
                    patch.object(capacity, "sql", return_value={"actual_fingerprints": actual}),
                    patch("builtins.print"),
                ):
                    session.return_value.request.return_value.json.return_value = {}
                    self.assertEqual(capacity.main(), expected_exit)
                summary = json.loads((output / "summary.json").read_text())
                self.assertEqual(summary["error"], "FingerprintCountMismatch" if expected_exit else None)

    def test_failed_collection_preserves_unfinished_upload_and_original_error(self):
        with tempfile.TemporaryDirectory() as directory:
            args = argparse.Namespace(output=Path(directory), db="db", api="api", seconds=10)
            upload = {"job_id": "job", "status": "UNFINISHED", "error": "poll failed"}
            with (
                patch.object(capacity, "snapshot", side_effect=RuntimeError("db offline")),
                patch.object(capacity, "sql", side_effect=RuntimeError("count unavailable")),
                patch.object(capacity, "command", side_effect=RuntimeError("copy failed")),
            ):
                capacity.finalize(args, {"run_id": "test", "manifest_entries": 1}, [upload],
                                  {"known_fingerprints": 0}, 0, "poll failed")
            result = json.loads((args.output / "summary.json").read_text())
            self.assertEqual(result["error"], "poll failed")
            self.assertEqual(len(result["collection_errors"]), 3)
            self.assertIsNone(result["changes"]["known_fingerprints"])
            self.assertEqual(result["attempted"], 1)
            self.assertEqual(result["unfinished"], [upload])
            self.assertEqual(result["completed_including_drain"], 0)

    def test_hour_count_excludes_drain_and_duplicates(self):
        with tempfile.TemporaryDirectory() as directory:
            args = argparse.Namespace(output=Path(directory), seconds=3600)
            rows = [
                dict(status="COMPLETED", import_status="IMPORTED", finished_seconds=3599),
                dict(status="COMPLETED", import_status="IMPORTED", finished_seconds=3601),
                dict(status="COMPLETED", import_status="DUPLICATE", finished_seconds=2),
            ]
            write_summary(
                args, dict(run_id="test", manifest_entries=4),
                rows, dict(rows=0), dict(rows=10), 3602, None,
            )
            result = json.loads((args.output / "summary.json").read_text(encoding="utf-8"))
            self.assertEqual(result["window_completed"], 1)
            self.assertEqual(result["completed_including_drain"], 2)
            self.assertEqual(result["duplicates"], 1)
            self.assertFalse(result["exhausted"])


if __name__ == "__main__":
    unittest.main()
