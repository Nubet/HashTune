import json
import os
import tempfile
import unittest
from argparse import Namespace
from copy import deepcopy
from pathlib import Path
from unittest.mock import patch
from uuid import UUID

from .. import analyze, catalog, paired, publish
from .test_recognition import context


class PublicationTest(unittest.TestCase):
    def test_rejects_reversed_or_duplicate_mixed_modes_before_writing(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            for modes in (("rocksdb", "postgres"), ("postgres", "postgres"), ("rocksdb", "rocksdb")):
                for name, mode in zip(("postgres", "rocksdb"), modes):
                    header = dict(context=dict(runtime=dict(fingerprintStorage=mode)))
                    (root/f"{name}-mixed.jsonl").write_text(json.dumps(header))
                with self.assertRaisesRegex(ValueError, "Expected PostgreSQL"):
                    publish.publish(root, root/"export", [], [])
                self.assertFalse((root/"export").exists())

    def test_retains_timing_and_identity_without_track_metadata(self):
        for kind in ("request", "warmup"):
            event = dict(type=kind, latency_ms=123, artist="private", path="private/artist - title.wav",
                         response=dict(track=dict(id="winner", title="private"), matchedAtMs=43))
            row = publish.public_event(event)
            self.assertNotIn("private", json.dumps(row))
            self.assertRegex(row["path"], r"^clip-[0-9a-f]{64}$")
            self.assertEqual(row["path"], analyze.clip_id(event["path"]))
            self.assertEqual(row["path"], analyze.clip_id(row["path"]))
            self.assertEqual(row["latency_ms"], 123)
            self.assertEqual(row["response"]["track"], {"id": "winner"})
            self.assertEqual(row["response"]["matchedAtMs"], 43)


class CatalogTest(unittest.TestCase):
    def test_nested_catalog_keeps_sources_and_rejects_missing_ids(self):
        rows = [dict(id=str(UUID(int=i)), checksum=str(i), fingerprint_count=i) for i in range(1, 5)]
        labels = [dict(expected_track_id=rows[-1]["id"]), dict(expected_track_id=None)]
        small = catalog.select(rows, labels, 2)
        large = catalog.select(rows[::-1], labels, 3)
        self.assertLess(set(small["ids"]), set(large["ids"]))
        self.assertEqual(small["fingerprintRows"], 5)
        self.assertEqual(small, catalog.select(rows[::-1], labels, 2))
        with self.assertRaises(ValueError):
            catalog.select(rows[:-1], labels, 2)

    def test_unlabelled_containers_cannot_restart(self):
        with patch.object(paired, "docker", return_value='[{"Config":{}}]') as docker:
            with self.assertRaises(ValueError):
                paired.reset("app", "db", None, None)
            docker.assert_called_once_with("inspect", "--type", "container", "--", "app")


class PairedTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        root = Path(folder.name)
        self.args = Namespace(dataset=root, plan=root/"plan.json", environment=root/"env.json",
                              output=root/"raw.jsonl", storage="postgres", seed=7, workers=2,
                              trials=2, passes=2, app="app", db="db", backend="http://localhost",
                              grafana="http://localhost", wait=2)
        self.ctx = context()
        self.ctx["runtime"]["fingerprintStorage"] = "postgres"
        samples = []
        for i in range(3):
            name = f"{i}.wav"
            (root/name).write_bytes(bytes([i]))
            samples.append(json.dumps(dict(sample_audio=name, expected_no_match=True, duration_ms=5000)))
        (root/"samples.jsonl").write_text("\n".join(samples))
        plan = {k: self.ctx[k] for k in paired.CATALOG}
        plan["dataset_id"] = paired.api.load_dataset(root)[1]
        self.args.plan.write_text(json.dumps(plan))
        self.args.environment.write_text('{"host":"fixture"}')

    def collect(self, missing=False, db_times=(10, 10, 20, 20)):
        def request(url, *args, **kwargs):
            if url.endswith(paired.CONTEXT):
                return deepcopy(self.ctx)
            return {"status": "NO_MATCH"}

        def restart(*args):
            self.ctx["resources"]["processStartedAt"] += 1
            return deepcopy(self.ctx)

        def diagnostics(rows, *args):
            if not missing:
                for row in rows:
                    row["engine"] = dict.fromkeys(paired.STAGES, 2)

        with (patch.dict(os.environ, HASHTUNE_ADMIN_TOKEN="test-only"),
              patch.object(paired.api, "request_json", side_effect=request),
              patch.object(paired.api, "collect_diagnostics", side_effect=diagnostics),
              patch.object(paired, "database_start", side_effect=db_times),
              patch.object(paired, "reset", side_effect=restart)):
            paired.collect(self.args)
        return analyze.load(self.args.output)

    def test_database_restart_aborts_collection(self):
        with self.assertRaisesRegex(RuntimeError, "Database restarted"):
            self.collect(db_times=(10, 11))
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            analyze.load(self.args.output)

    def test_analyzer_checks_both_database_boundaries(self):
        self.collect()
        events = [json.loads(line) for line in self.args.output.read_text().splitlines()]
        end = next(row for row in events if row["type"] == "end")
        for value in (11, None):
            if value is None:
                del end["database_started_us"]
            else:
                end["database_started_us"] = value
            self.args.output.write_text("\n".join(map(json.dumps, events)))
            with self.assertRaisesRegex(ValueError, "database reset"):
                analyze.load(self.args.output)

    def test_roundtrip_excludes_warmup_and_detects_new_false_positive(self):
        before = self.collect()
        self.assertNotIn("test-only", self.args.output.read_text())
        self.args.output = self.args.output.with_name("candidate.jsonl")
        self.ctx["runtime"]["fingerprintStorage"] = self.args.storage = "rocksdb"
        after = self.collect()
        report = analyze.compare(before, after)
        self.assertTrue(report["parity"])
        self.assertEqual(report["cold"]["baseline"]["samples"], 4)
        self.assertEqual(report["warm"]["baseline"]["samples"], 12)
        self.assertEqual(report["warm"]["baseline"]["engine"]["decode_ms"]["p95"], 2)
        after[1][0, "warm", 1, 0]["outcome"] = "false_positive"
        change = analyze.compare(before, after)["changes"][0]
        sample = before[1][0, "warm", 1, 0]
        self.assertEqual(change["path"], publish.public_event(sample)["path"])
        self.assertNotIn(sample["path"], json.dumps(change))
        after[1][0, "cold", 0, 0]["checksum"] = "changed"
        with self.assertRaisesRegex(ValueError, "Unpaired"):
            analyze.compare(before, after)
        after[0]["context"]["matching"] = {"threshold": 10}
        with self.assertRaisesRegex(ValueError, "Different"):
            analyze.compare(before, after)

    def test_incomplete_telemetry_and_overwrite_fail_closed(self):
        with self.assertRaisesRegex(RuntimeError, "Missing stage"):
            self.collect(missing=True)
        with self.assertRaises(ValueError):
            analyze.load(self.args.output)
        with self.assertRaises(FileExistsError):
            self.collect()

    def test_changed_audio_rejected_before_restart(self):
        (self.args.dataset/"1.wav").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "changed dataset"):
            self.collect()
        self.assertFalse(self.args.output.exists())
