import json
import tempfile
import threading
import unittest
import wave
from pathlib import Path

import numpy as np

import audio
import dataset


def manifest(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]


class DatasetTest(unittest.TestCase):
    def test_presets(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            library = dataset.demo(root / "input")
            stop = threading.Event()
            baseline = None
            for preset in audio.PRESETS:
                with self.subTest(preset=preset):
                    options = dataset.settings(preset, 1, 2, 1, 42, True)
                    result = dataset.queue_tracks(root, library, (), options, None, stop, lambda *_: None)
                    run = result.run
                    self.assertEqual(result.failures, 0, manifest(run / "errors.jsonl"))
                    track, = manifest(run / "tracks.jsonl")
                    rows = manifest(run / "samples.jsonl")
                    self.assertEqual(len(rows), 2)
                    self.assertTrue((run / "samples.csv").exists())
                    positions = [(track["source_audio"], r["offset_ms"]) for r in rows]
                    self.assertEqual(len(set(positions)), 2)
                    baseline = baseline or positions
                    self.assertEqual(positions, baseline)
                    for row in rows:
                        self.assertEqual(row["track_id"], track["track_id"])
                        self.assertTrue(row["expected"]["match"])
                        self.assertEqual(row["preset"], preset)
                        self.assertEqual(bool(row["transformations"]), preset != "clean")
                        with wave.open(str(run / row["file"])) as wav:
                            self.assertEqual(wav.getnframes(), audio.RATE)
                        if preset in audio.NOISE:
                            low, high = audio.NOISE[preset]
                            self.assertTrue(low <= row["transformations"][0]["snr_db"] <= high)

    def test_resume_preset(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            library = dataset.demo(root / "input")
            stop = threading.Event()
            config = dataset.settings("heavy_noise", seed=123)
            result = dataset.queue_tracks(root, library, (), config, None, stop, lambda *_: stop.set())
            self.assertFalse(result.complete)
            stop.clear()
            run = result.run
            dataset.run_queue(run / "queue.sqlite", stop, lambda *_: None)
            self.assertEqual(manifest(run / "dataset.json")[0]["samples"], 2)
            repeat = dataset.queue_tracks(root, library, (), config, None, stop, lambda *_: None).run
            for name in ("samples.jsonl", "tracks.jsonl", "samples/sample_000002.wav"):
                self.assertEqual((run / name).read_bytes(), (repeat / name).read_bytes())

    def test_batch_resume_and_microphone_export(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            library = dataset.demo(root / "input")
            reference = library / "HashTune Demo 1.m4a"
            report = root / "report.jsonl"
            dataset.write_jsonl(report, [dict(path=reference.name, status="IMPORTED"),
                                        dict(path=reference.name, status="INDEXED", trackId="demo-id")])
            (library / "zzz-broken.m4a").write_bytes(b"not audio")
            output = root / "out"
            options = dict(lengths=[500, 700], length_range=True, count=2, start=(300, 800),
                           variants=2, seed=13, color="losowy", snr=(6, 9))
            stop = threading.Event()
            dataset.queue_tracks(output, library, (), options, report, stop, lambda *_: stop.set())
            run = next(output.iterdir())
            self.assertEqual(len(manifest(run / "samples.jsonl")), 6, manifest(run / "errors.jsonl"))
            stop.clear()
            dataset.run_queue(run / "queue.sqlite", stop, lambda *_: None)
            rows = manifest(run / "samples.jsonl")
            self.assertEqual(len(rows), 12)
            self.assertEqual(len(manifest(run / "errors.jsonl")), 1)
            row = rows[0]
            self.assertEqual((row["title"], row["artist"], row["expected_track_id"]), ("HashTune Demo 1", "HashTune Lab", "demo-id"))
            self.assertTrue((run / row["cover"]).is_file())
            self.assertTrue(300 <= row["source_start_ms"] <= 800)
            self.assertEqual(rows[1]["clean_sample"], row["sample_audio"])
            self.assertNotEqual(rows[1]["noise_seed"], rows[2]["noise_seed"])
            with wave.open(str(run / row["sample_audio"]), "rb") as sample:
                self.assertEqual((sample.getnchannels(), sample.getsampwidth(), sample.getframerate()), (1, 2, audio.RATE))
                self.assertAlmostEqual(sample.getnframes() / audio.RATE * 1000, row["requested_duration_ms"], delta=1)

            clean = audio.cut(reference, row["source_start_ms"], row["requested_duration_ms"])
            noise = rows[1]
            mixed, _ = audio.mix(clean, noise["noise_color"], noise["snr_db"], noise["noise_seed"])
            exported = audio.cut(run / noise["sample_audio"], 0, row["requested_duration_ms"])
            np.testing.assert_allclose(exported, mixed, atol=0.00006)
            clean_with_gain = clean * noise["mix_gain"]
            measured = 20 * np.log10(np.linalg.norm(clean_with_gain) / np.linalg.norm(clean_with_gain - exported))
            self.assertAlmostEqual(measured, noise["snr_db"], delta=0.02)
            dataset.queue_tracks(root / "repeat", library, (), options, report, stop, lambda *_: None)
            self.assertEqual(rows, manifest(next((root / "repeat").iterdir()) / "samples.jsonl"))

            capture = root / "recording.wav"
            audio.wav(capture, audio.cut(reference, 0, 4000))
            track, cover_stream = audio.metadata(reference)
            self.assertEqual(dataset.export_recording(capture, track, audio.artwork(reference, cover_stream),
                                                      "demo-id", "Test input", (1000, 700, 500, 500), 4000, 0), 3)
            mic = manifest(root / "samples.jsonl")
            self.assertEqual([row["recording_start_ms"] for row in mic], [500, 1200, 1900])
            self.assertTrue(all(row["source_start_ms"] is None for row in mic))


if __name__ == "__main__":
    unittest.main()
