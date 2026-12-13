import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError
from uuid import uuid4

from .. import recognition as benchmark


def context():
    return {
        "revision": "test-build",
        "engine": "spectral",
        "profileId": "profile",
        "catalogId": "catalog",
        "indexId": "index",
        "indexedTracks": 1,
        "fingerprintRows": 100,
        "indexProfiles": {"profile": 1},
        "busyJobs": 0,
        "fingerprinting": {},
        "matching": {},
        "runtime": {"processors": 4},
        "telemetryEnabled": True,
        "resources": {
            "processCpuNanos": 100,
            "gcMillis": 0,
            "heapUsedBytes": 1000,
            "processStartedAt": 1000,
        },
    }


class BenchmarkTest(unittest.TestCase):
    def test_compare_allows_algorithm_changes_but_rejects_different_workloads(self):
        with tempfile.TemporaryDirectory() as directory:
            baseline = Path(directory) / "baseline.jsonl"
            candidate = Path(directory) / "candidate.jsonl"
            header = {
                "type": "run",
                "schema_version": 1,
                "label": "baseline",
                "dataset_id": "same-dataset",
                "workload": {"repeat": 1},
                "environment": "same-machine",
                "client": {},
                "context": context(),
            }
            summary = {
                "type": "summary",
                "valid": True,
                "latency_ms": {"p50": 100, "p95": 200, "p99": 300},
                "positive_accuracy": 1,
                "negative_false_positive_rate": 0,
            }

            def save(path, metadata):
                path.write_text(
                    json.dumps(metadata) + "\n" + json.dumps(summary) + "\n",
                    encoding="utf-8",
                )

            save(baseline, header)
            changed = dict(
                header,
                label="candidate",
                context=dict(
                    context(),
                    revision="new-build",
                    profileId="new-profile",
                    indexId="new-index",
                ),
            )
            save(candidate, changed)
            self.assertEqual(
                benchmark.compare(baseline, candidate)["latency_ratio"]["p95"], 1
            )
            save(candidate, dict(changed, workload={"repeat": 2}))
            with self.assertRaisesRegex(ValueError, "workload"):
                benchmark.compare(baseline, candidate)

    def dataset(self, root, **fields):
        (root / "clip.wav").write_bytes(b"RIFF-test-fixture")
        row = {
            "sample_audio": "clip.wav",
            "expected_track_id": str(uuid4()),
            "duration_ms": 5000,
            "kind": "clean",
        }
        row.update(fields)
        (root / "samples.jsonl").write_text(json.dumps(row), encoding="utf-8")
        return row

    def test_builder_edition_scoring(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "clip.wav").write_bytes(b"RIFF-test-fixture")
            track = dict(track_id="local", hashtune_track_id=str(uuid4()),
                         artist="Michael Jackson", title="Billie Jean (Single Version)")
            sample = dict(file="clip.wav", track_id="local", expected={"match": True},
                          duration_ms=5000, offset_ms=500, preset="clean")
            (root / "tracks.jsonl").write_text(json.dumps(track), encoding="utf-8")
            (root / "samples.jsonl").write_text(json.dumps(sample), encoding="utf-8")
            samples, digest = benchmark.load_dataset(root)
            actual = dict(id=str(uuid4()), artist="MICHAEL Jackson", title="Billie Jean")
            with patch.object(benchmark, "request_json", return_value=dict(
                status="MATCHED", track=actual, matchedAtMs=123
            )):
                result = benchmark.recognize("http://localhost", "test", samples[0], 1)
            self.assertEqual(result["outcome"], "alternate_edition")
            self.assertNotIn("offset_error_ms", result)
            summary = benchmark.summarize([result])
            self.assertEqual(summary["song_accuracy"], 1)
            self.assertEqual(summary["exact_track_accuracy"], 0)
            self.assertEqual(summary["wrong_match_rate"], 0)
            track["title"] = "Another Song"
            (root / "tracks.jsonl").write_text(json.dumps(track), encoding="utf-8")
            self.assertNotEqual(digest, benchmark.load_dataset(root)[1])

    def test_edition_boundaries(self):
        sample = dict(expected_track_id=str(uuid4()), artist="Alphaville", title="Big In Japan")
        track = dict(id=str(uuid4()), artist="Alphaville", title="Big in Japan (Remaster)")
        self.assertEqual(benchmark.classify(sample, track), "alternate_edition")
        for suffix in (" (Live)", " [Remix]", " (Cover)", " II"):
            actual = dict(track, title=sample["title"] + suffix)
            self.assertEqual(benchmark.classify(sample, actual), "wrong_match")
        for artist in ("Other", "", None):
            self.assertEqual(benchmark.classify(sample, dict(track, artist=artist)), "wrong_match")
        self.assertEqual(benchmark.classify(dict(sample, expected_track_id=None), track), "false_positive")
        self.assertEqual(benchmark.classify(sample, None), "no_match")
        self.assertEqual(benchmark.classify(sample, dict(track, id=sample["expected_track_id"])), "correct_match")

    def test_requires_ground_truth_and_rejects_path_escape(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.dataset(root, expected_track_id=None)
            with self.assertRaisesRegex(ValueError, "expected_track_id"):
                benchmark.load_dataset(root)
            self.dataset(root, sample_audio="../outside.wav")
            with self.assertRaisesRegex(ValueError, "inside the dataset"):
                benchmark.load_dataset(root)

    def test_refuses_unknown_or_incompatible_index_and_busy_catalog(self):
        for changes in (
            {"indexProfiles": {"unknown": 1}},
            {"busyJobs": 1},
            {"revision": "unknown"},
        ):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                benchmark.validate_context(dict(context(), **changes))

    def test_classifies_wrong_match_and_does_not_retry_rate_limits(self):
        with tempfile.TemporaryDirectory() as directory:
            sample = self.dataset(Path(directory))
            sample["absolute"] = Path(directory) / "clip.wav"
            with patch.object(
                benchmark,
                "request_json",
                return_value={"status": "MATCHED", "track": {"id": str(uuid4())}},
            ):
                self.assertEqual(
                    benchmark.recognize("http://localhost", "test-only", sample, 1)[
                        "outcome"
                    ],
                    "wrong_match",
                )
            error = HTTPError(
                "http://localhost",
                429,
                "quota",
                {},
                io.BytesIO(b'{"code":"RATE_LIMITED"}'),
            )
            with patch.object(benchmark, "request_json", side_effect=error) as request:
                result = benchmark.recognize("http://localhost", "test-only", sample, 1)
                self.assertEqual(result["http_status"], 429)
                self.assertEqual(result["outcome"], "error")
                self.assertEqual(request.call_count, 1)

    def test_diagnostics_share_one_deadline_and_keep_partial_results(self):
        rows = [dict(trace_id=str(i), started_at_ns=1, outcome="correct_match") for i in range(2)]
        values = [[1, json.dumps({"event": "recognition.benchmark", "decode_ms": 5})]]
        with (
            patch.object(benchmark.time, "monotonic", side_effect=[10, 10.25, 11]),
            patch.object(benchmark, "request_json", return_value={
                "data": {"result": [{"values": values}]}
            }) as request,
        ):
            self.assertEqual(benchmark.collect_diagnostics(rows, "http://localhost", 1), 1)
        self.assertEqual(request.call_count, 1)
        self.assertEqual(request.call_args.kwargs["timeout"], 0.75)
        self.assertEqual(rows[0]["engine"]["decode_ms"], 5)
        self.assertNotIn("engine", rows[1])

    def test_warmups_are_excluded_and_catalog_mutation_invalidates_report(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.dataset(root)
            report = root / "run.jsonl"

            def result(base, token, sample, timeout):
                return {
                    key: value for key, value in sample.items() if key != "absolute"
                } | {"outcome": "correct_match", "latency_ms": 10}

            snapshots = [
                context(),
                context(),
                dict(context(), indexId="changed-during-run"),
            ]
            with (
                patch.dict("os.environ", {"HASHTUNE_ADMIN_TOKEN": "test-only"}),
                patch.object(benchmark, "request_json", side_effect=snapshots),
                patch.object(benchmark, "recognize", side_effect=result) as recognize,
                patch("builtins.print"),
            ):
                exit_code = benchmark.main(
                    [
                        "--dataset",
                        directory,
                        "--output",
                        str(report),
                        "--label",
                        "test",
                        "--environment",
                        "test-hardware",
                        "--warmup",
                        "3",
                        "--repeat",
                        "2",
                    ]
                )
            rows = [
                json.loads(line)
                for line in report.read_text(encoding="utf-8").splitlines()
            ]
            self.assertEqual(recognize.call_count, 5)
            self.assertEqual(rows[-1]["samples"], 2)
            self.assertFalse(rows[-1]["valid"])
            self.assertEqual(exit_code, 1)
            with self.assertRaisesRegex(ValueError, "invalid"):
                benchmark.compare(report, report)

    def test_quality_keeps_transport_errors_visible_and_scores_negatives_separately(
        self,
    ):
        rows = [
            {
                "expected_track_id": "positive",
                "outcome": "correct_match",
                "latency_ms": 10,
                "offset_error_ms": 25,
            },
            {"expected_track_id": "positive", "outcome": "error", "latency_ms": 1000},
            {"expected_track_id": None, "outcome": "false_positive", "latency_ms": 20},
        ]
        summary = benchmark.summarize(rows)
        self.assertEqual(summary["positive_accuracy"], 0.5)
        self.assertEqual(summary["negative_false_positive_rate"], 1)
        self.assertEqual(summary["errors"], 1)
        self.assertEqual(summary["latency_ms"]["p50"], 15)
        self.assertEqual(summary["offset_error_ms"]["count"], 1)


if __name__ == "__main__":
    unittest.main()
