import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from .. import analyze_interference, interference, paired
from ..analyze import spread
from .test_recognition import context


class InterferenceTest(unittest.TestCase):
    def test_job_must_be_observed_processing(self):
        with self.assertRaises(RuntimeError):
            interference.wait_for(lambda: {"status": "COMPLETED"}, "PROCESSING")

    def test_trial_variation_is_sample_sd(self):
        self.assertEqual(spread([2, 4, 6])["sample_sd"], 2)

    def test_container_stages_join_on_trace(self):
        row = {"trace_id": "expected"}
        logs = b"unstructured log\n" + json.dumps(dict(event="recognition.benchmark",
                     traceId="expected", **dict.fromkeys(paired.STAGES, 15))).encode()
        with patch.object(paired.subprocess, "check_output", return_value=logs):
            paired.container_timings([row], "app", "0")
        self.assertEqual(row["engine"]["match_ms"], 15)

    def test_mixed_pairs_and_incomplete_job(self):
        with tempfile.TemporaryDirectory() as folder:
            p = Path(folder) / "mixed.jsonl"
            events = [dict(schema="reindex-v1", trials=2, track="background"),
                      dict(type="warmup", outcome="correct_match")]
            for trial in range(2):
                key = dict(trial=trial, sequence=0)
                job = dict(id="id", trackId="background")
                events.append(dict(type="job", job=dict(job, status="PROCESSING"), **key))
                for phase, latency in (("idle", 10), ("indexing", 20)):
                    trace = phase + str(trial)
                    events.append(dict(type="request", phase=phase, checksum="same", trace_id=trace,
                                       latency_ms=latency, outcome="correct_match", expected_track_id="a", **key))
                    events.append(dict(type="timing", trace_id=trace, engine=dict.fromkeys(paired.STAGES, 1)))
                events.append(dict(type="completed", duration_s=1, still_processing=True,
                                   job=dict(job, status="COMPLETED"), **key))
            events.append(dict(type="complete"))
            p.write_text("\n".join(map(json.dumps, events)))
            self.assertEqual(analyze_interference.read(p)[2]["p95_ratio"], 2)
            events.pop(-2)
            p.write_text("\n".join(map(json.dumps, events)))
            with self.assertRaisesRegex(ValueError, "Unpaired"):
                analyze_interference.read(p)
