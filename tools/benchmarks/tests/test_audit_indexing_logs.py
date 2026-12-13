import unittest

from ..audit_indexing_logs import audit


class IndexingAuditTest(unittest.TestCase):
    def events(self):
        context = dict(execution_id="execution", attempt=1, track_id="track")
        events = [dict(context, event="indexing.started"),
                  dict(context, event="indexing.completed", fingerprint_count=100,
                       audio_duration_ms=1000, processing_duration_ms=25, queue_duration_ms=5),
                  dict(context, event="fingerprint.generated", fingerprint_count=100, peak_count=20)]
        for stage in ("decode", "fft", "peaks", "encoding", "fingerprint_write"):
            events.append(dict(context, event="pipeline.stage", operation="index", stage=stage, duration_ms=1))
        return events

    def test_accepts_complete_correlated_attempt(self):
        result = audit(self.events(), {"track": 100})
        self.assertEqual(len(result), 1)
        self.assertEqual(result[0]["errors"], [])

    def test_detects_database_mismatch_and_missing_stage(self):
        result = audit(self.events()[:-1], {"track": 99})[0]
        self.assertIn("completion count differs from database", result["errors"])
        self.assertIn("generated count differs from database", result["errors"])
        self.assertIn("missing stage index.fingerprint_write", result["errors"])

    def test_separates_retries_and_detects_duplicate_terminal_events(self):
        events = self.events()
        events.append(events[1].copy())
        events.append(dict(execution_id="execution", attempt=2, event="indexing.failed"))
        result = audit(events, {"track": 100})
        self.assertEqual(len(result), 1)
        self.assertIn("duplicate completion", result[0]["errors"])

    def test_detects_an_attempt_lost_after_worker_crash(self):
        result = audit(self.events()[:1], {})
        self.assertIn("started attempt has no terminal event", result[0]["errors"])


if __name__ == "__main__":
    unittest.main()
