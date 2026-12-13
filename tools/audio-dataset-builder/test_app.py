import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

try:
    import tkinter as tk
except ImportError:
    tk = None


@unittest.skipIf(tk is None, "Tkinter is not installed")
class LabTest(unittest.TestCase):
    def setUp(self):
        import app

        try:
            self.root = tk.Tk()
        except tk.TclError as error:
            self.skipTest(str(error))
        self.root.withdraw()
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.temp = directory.name
        output = patch.object(app, "DEFAULT_OUTPUT", Path(self.temp))
        output.start()
        self.addCleanup(output.stop)
        dialogs = patch.object(app.messagebox, "showerror", side_effect=AssertionError)
        dialogs.start()
        self.addCleanup(dialogs.stop)
        self.lab = app.Lab(self.root)
        self.addCleanup(self.lab.close)
        self.root.update()

    def wait_for_job(self):
        deadline = time.monotonic() + 15
        while self.lab.worker:
            self.assertLess(time.monotonic(), deadline)
            self.root.update()
            time.sleep(0.01)

    def test_demo_validation_pause_and_resume(self):
        lab = self.lab
        self.assertTrue(lab.primary.instate(["disabled"]))
        lab.load_demo()
        self.wait_for_job()
        self.assertIn("2 clips", lab.estimate["text"])
        lab.options[2].set("0")
        self.assertTrue(lab.primary.instate(["disabled"]))
        lab.options[2].set("1")
        lab.primary.invoke()
        self.assertTrue(lab.preset.instate(["disabled"]))
        lab.primary.invoke()
        self.wait_for_job()
        self.assertTrue(lab.paused_queue.is_file())
        lab.resume_button.invoke()
        self.wait_for_job()
        self.assertIsNone(lab.paused_queue)
        self.assertTrue(lab.preset.instate(["readonly", "!disabled"]))
        self.assertEqual(len(list(lab.result_dir.rglob("*.wav"))), 2)
        self.assertEqual(lab.open_button.winfo_manager(), "pack")

    def test_recording_duration_includes_both_trims(self):
        lab = self.lab
        with patch.object(lab, "refresh_devices"):
            lab.tabs.select(1)
            self.root.update()
        for field, value in zip(lab.timing, ("5", "3", "1", "2")):
            field.set(value)
        self.assertIn("2 s overlap", lab.mic_hint["text"])
        self.assertIn("at least 8 s", lab.mic_hint["text"])
        self.assertTrue(lab.primary.instate(["disabled"]))
