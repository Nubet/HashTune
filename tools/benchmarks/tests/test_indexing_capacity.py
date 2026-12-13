import argparse
import json
import tempfile
import unittest
from pathlib import Path
from ..indexing_capacity import prepare, write_summary


class CapacityTest(unittest.TestCase):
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
