import base64
import math
import os
import queue
import subprocess
import sys
import time
import shutil
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

import audio
import dataset

DEFAULT_OUTPUT = Path.home() / "HashTune Datasets"
FILE_TYPES = [("Audio", tuple(f"*{ext}" for ext in sorted(audio.EXTENSIONS))), ("All files", "*")]


def number(text, minimum, maximum, integer=False):
    value = int(text) if integer else float(text.replace(",", "."))
    if not math.isfinite(value) or not minimum <= value <= maximum:
        raise ValueError(f"Enter a value between {minimum} and {maximum}.")
    return value


def milliseconds(text, minimum=0):
    return round(number(text, minimum, 86400) * 1000)


class Lab:
    def __init__(self, root):
        self.root = root
        self.library = self.report = self.reference = None
        self.files = ()
        self.cover = None
        self.devices = [None]
        self.inputs_loaded = False
        self.worker = None
        self.closing = False
        self.stop = threading.Event()
        self.inbox = queue.SimpleQueue()
        self.output = tk.StringVar(value=str(DEFAULT_OUTPUT))
        self.source = tk.StringVar(value="No audio selected")
        self.status = tk.StringVar()
        self.result_dir = self.paused_queue = None
        self.last_done = 0
        self.controls = []
        self.recording_since = None

        root.title("Dataset Lab · HashTune")
        self.style()
        page = ttk.Frame(root, padding=(24, 18))
        page.pack(fill="both", expand=True)
        header = self.row(page)
        ttk.Label(header, text="Dataset Lab", style="Title.TLabel").pack(side="left")
        self.resume_button = self.button(header, "Resume queue…", self.resume, "Link.TButton")
        self.resume_button.pack(side="right")

        self.tabs = ttk.Notebook(page)
        self.tabs.pack(fill="both", expand=True, pady=(12, 0))
        self.batch_tab(self.tabs)
        self.microphone_tab(self.tabs)
        self.tabs.bind("<<NotebookTabChanged>>", self.switch_tab)

        output = self.row(page, 14)
        ttk.Label(output, text="Save to").pack(side="left", padx=(0, 10))
        self.button(output, "Change…", self.pick_output).pack(side="right")
        self.path_field(output, self.output)
        self.progress = ttk.Progressbar(page, style="Horizontal.TProgressbar")
        self.progress.pack(fill="x", pady=(16, 12))
        footer = self.row(page)
        self.primary = ttk.Button(footer, style="Primary.TButton", command=self.submit)
        self.primary.pack(side="right")
        self.open_button = ttk.Button(footer, text="Open results", command=self.open_results)
        self.feedback = ttk.Label(footer, textvariable=self.status, style="Muted.TLabel",
                                  width=1, wraplength=355)
        self.feedback.pack(side="left", fill="x", expand=True)
        self.sync_form()
        root.update_idletasks()
        width = max(720, root.winfo_reqwidth())
        height = root.winfo_reqheight() + 44
        root.minsize(width, height)
        root.geometry(f"{width}x{height}")
        root.protocol("WM_DELETE_WINDOW", self.close)
        self.poll_id = root.after(100, self.poll)

    def style(self):
        style = ttk.Style(self.root)
        style.theme_use("clam")
        # Match the light .app-shell and brand tokens in frontend/app/globals.css.
        bg, subtle, line = "#f7f8fb", "#eef1f6", "#dbe2ec"
        ink, muted, white = "#111827", "#64748b", "#ffffff"
        accent, hover, pale = "#0a58ca", "#3b82f6", "#bfdbfe"
        danger = "#dc2626"
        self.root.configure(background=bg)
        self.root.option_add("*TCombobox*Listbox.background", white)
        self.root.option_add("*TCombobox*Listbox.foreground", ink)
        self.root.option_add("*TCombobox*Listbox.selectBackground", accent)
        self.root.option_add("*TCombobox*Listbox.selectForeground", white)
        family = "Segoe UI" if os.name == "nt" else "TkDefaultFont"
        style.configure(".", background=bg, foreground=ink, font=(family, 10))
        style.configure("Title.TLabel", font=(family, 19, "bold"))
        style.configure("Heading.TLabel", font=(family, 10, "bold"))
        style.configure("Muted.TLabel", foreground=muted)
        style.configure("Error.TLabel", foreground=danger)
        style.configure("TNotebook", borderwidth=0, tabmargins=0)
        style.configure("TNotebook.Tab", padding=(18, 8), borderwidth=0,
                        font=(family, 10, "bold"), lightcolor=bg, darkcolor=bg)
        style.map("TNotebook.Tab",
                  background=[("selected", white), ("active", subtle), ("!selected", bg)],
                  foreground=[("disabled", muted), ("selected", accent), ("active", ink), ("!selected", muted)])
        style.configure("TButton", padding=(11, 6), bordercolor=line, lightcolor=bg, darkcolor=bg)
        style.map("TButton", background=[("disabled", bg), ("active", subtle), ("!active", bg)],
                  foreground=[("disabled", muted), ("!disabled", ink)],
                  bordercolor=[("focus", accent), ("active", muted)])
        style.configure("Link.TButton", bordercolor=bg)
        style.map("Link.TButton", foreground=[("disabled", muted), ("active", ink), ("!active", muted)],
                  bordercolor=[("focus", accent), ("!focus", bg)])
        for name, color, active, text in (
            ("Primary", accent, hover, white),
            ("Stop", "#fef2f2", "#fee2e2", danger),
        ):
            key = name + ".TButton"
            style.configure(key, padding=(18, 10), font=(family, 10, "bold"))
            colors = [("disabled", line), ("active", active), ("!disabled", color)]
            style.map(key, background=colors, bordercolor=colors, lightcolor=colors,
                      darkcolor=colors, foreground=[("disabled", muted), ("!disabled", text)])
        for key in ("TEntry", "TCombobox"):
            style.configure(key, padding=7, bordercolor=line, lightcolor=white, darkcolor=white,
                            fieldbackground=white, selectbackground=pale, selectforeground=ink,
                            insertcolor=ink, arrowcolor=muted)
            style.map(key, bordercolor=[("focus", accent), ("active", hover)],
                      background=[("active", subtle), ("!active", white)],
                      foreground=[("disabled", muted), ("!disabled", ink)],
                      fieldbackground=[("disabled", subtle), ("readonly", white)])
        style.map("TCheckbutton", background=[("active", bg)],
                  indicatorbackground=[("selected", accent), ("!selected", white)],
                  indicatorforeground=[("selected", white), ("!selected", ink)],
                  bordercolor=[("focus", accent), ("!focus", line)])
        style.configure("Horizontal.TProgressbar", background=accent, troughcolor=line,
                        thickness=4, borderwidth=0, lightcolor=accent, darkcolor=accent)
        style.configure("TSeparator", background=line)

    @staticmethod
    def row(parent, top=0):
        row = ttk.Frame(parent)
        row.pack(fill="x", pady=(top, 0))
        return row

    def button(self, parent, text, action, style="TButton"):
        button = ttk.Button(parent, text=text, command=action,
                            style=style)
        self.controls.append(button)
        return button

    @staticmethod
    def path_field(parent, variable):
        entry = ttk.Entry(parent, textvariable=variable, state="readonly", width=1)
        entry.pack(side="left", fill="x", expand=True, padx=(0, 8))
        variable.trace_add("write", lambda *_: entry.after_idle(entry.xview_moveto, 1))

    def fields(self, parent, labels, defaults):
        group = self.row(parent, 15)
        result = []
        for col, (label, default) in enumerate(zip(labels, defaults)):
            group.columnconfigure(col, weight=1, uniform="fields")
            field = ttk.Frame(group)
            field.grid(row=0, column=col, sticky="ew", padx=(10 if col else 0, 0))
            ttk.Label(field, text=label).pack(anchor="w")
            variable = tk.StringVar(value=default)
            entry = ttk.Entry(field, textvariable=variable, width=12)
            entry.pack(fill="x", pady=(4, 0))
            self.controls.append(entry)
            variable.trace_add("write", self.sync_form)
            result.append(variable)
        return result

    def batch_tab(self, tabs):
        body = ttk.Frame(tabs, padding=(0, 14, 0, 0))
        tabs.add(body, text="Clips")
        source = self.row(body)
        ttk.Label(source, text="Source audio", style="Heading.TLabel").pack(side="left")
        self.button(source, "Load demo", self.load_demo, "Link.TButton").pack(side="right")
        choices = self.row(body, 3)
        self.button(choices, "Files…", self.pick_files).pack(side="right")
        self.button(choices, "Folder…", self.pick_library).pack(side="right", padx=(0, 8))
        self.path_field(choices, self.source)
        report = self.row(body, 6)
        self.report_button = self.button(report, "Add import report…", self.pick_report, "Link.TButton")
        self.report_button.pack(side="left")
        self.report_label = ttk.Label(report, text="Optional · Links clips to HashTune track IDs",
                                      style="Muted.TLabel", width=1)
        self.report_label.pack(side="left", fill="x", expand=True, padx=6)
        self.remove_report = self.button(report, "Remove", self.clear_report, "Link.TButton")
        ttk.Separator(body).pack(fill="x", pady=14)
        settings = self.row(body)
        ttk.Label(settings, text="Preset", style="Heading.TLabel").pack(side="left", padx=(0, 14))
        self.preset = ttk.Combobox(settings, state="readonly", width=19, values=[
            key.replace("_", " ").title() for key in audio.PRESETS])
        self.preset.current(0)
        self.preset.pack(side="left")
        self.controls.append(self.preset)
        self.preset.bind("<<ComboboxSelected>>", self.sync_form)
        self.hint = ttk.Label(settings, style="Muted.TLabel")
        self.hint.pack(side="left", padx=12)
        self.options = self.fields(body, ("Track limit", "Clips per track", "Duration (s)", "Seed (optional)"),
                                   ("10", "1", "5", ""))
        exports = self.row(body, 16)
        self.estimate = ttk.Label(exports, style="Heading.TLabel")
        self.estimate.pack(side="left")
        self.csv = tk.BooleanVar()
        check = ttk.Checkbutton(exports, text="Export CSV", variable=self.csv)
        check.pack(side="right")
        self.controls.append(check)

    def microphone_tab(self, tabs):
        body = ttk.Frame(tabs, padding=(0, 18, 0, 0))
        tabs.add(body, text="Microphone")
        ref = self.row(body)
        ttk.Label(ref, text="Reference track", style="Heading.TLabel").pack(side="left")
        self.button(ref, "Choose track…", self.pick_reference).pack(side="right")
        track = self.row(body, 8)
        self.art_label = ttk.Label(track)
        self.art_label.pack(side="left")
        self.track_label = ttk.Label(track, text="Select a track, then play it on a speaker while recording.",
                                     style="Muted.TLabel", wraplength=500)
        self.track_label.pack(side="left", padx=6)
        ttk.Separator(body).pack(fill="x", pady=16)
        device = self.row(body)
        ttk.Label(device, text="Audio input", style="Heading.TLabel").pack(side="left", padx=(0, 12))
        self.button(device, "Refresh", self.refresh_devices).pack(side="right")
        self.device = ttk.Combobox(device, state="readonly", values=("Default input device",))
        self.device.current(0)
        self.device.pack(side="left", fill="x", expand=True, padx=(0, 8))
        self.controls.append(self.device)
        self.timing = self.fields(body, ("Duration (s)", "Start interval (s)", "Trim start (s)", "Trim end (s)"),
                                  ("8", "8", "0", "0"))
        self.mic_hint = ttk.Label(body, style="Muted.TLabel")
        self.mic_hint.pack(anchor="w", pady=(14, 0))

    def batch_settings(self):
        limit, count, duration, seed = [field.get().strip() for field in self.options]
        try:
            values = int(limit), int(count), float(duration.replace(",", ".")), int(seed) if seed else None
        except ValueError:
            raise ValueError("Use whole numbers for counts and seed, and seconds for duration.") from None
        limit, count, duration, seed = values
        return dataset.settings(audio.PRESETS[self.preset.current()], duration, count, limit, seed, self.csv.get())

    def recording_settings(self):
        try:
            length, step, start, end = [field.get() for field in self.timing]
            return (round(number(length, 0.1, 120) * 1000), milliseconds(step, 0.1),
                    milliseconds(start), milliseconds(end))
        except ValueError:
            raise ValueError("Use 0.1–120 s for duration, at least 0.1 s for interval and nonnegative trim times.") from None

    def switch_tab(self, event):
        self.sync_form()
        if self.tabs.index("current") == 1 and not self.inputs_loaded:
            self.inputs_loaded = True
            self.refresh_devices()

    def sync_form(self, *_):
        if self.worker:
            return
        clips = self.tabs.index("current") == 0
        self.primary.configure(text="Generate clips" if clips else "Start recording",
                               style="Primary.TButton", command=self.submit)
        self.feedback.configure(style="Muted.TLabel")
        try:
            if clips:
                key = audio.PRESETS[self.preset.current()]
                if key in audio.NOISE:
                    low, high = audio.NOISE[key]
                    description = f"Pink noise · SNR {low} to {high} dB"
                else:
                    description = {"clean": "No added effects", "phone_speaker": "Limited bandwidth and compression",
                                   "poor_microphone": "Limited bandwidth, clipping and noise"}[key]
                self.hint.configure(text=description)
                self.estimate.configure(text="")
                settings = self.batch_settings()
                tracks = min(settings["limit"], sys.maxsize)
                if self.files:
                    tracks = min(tracks, len(self.files))
                n = tracks * settings["count"]
                size = n * (44 + settings["duration_ms"] * audio.RATE * 2 / 1000)
                self.estimate.configure(text=f"Up to {n:,} clip{'s' if n != 1 else ''}  ·  {size / 1e6:,.1f} MB WAV")
                ready = bool(self.library or self.files)
                message = "Choose audio or load the demo."
            else:
                self.mic_hint.configure(text="")
                length, step, start, end = self.recording_settings()
                spacing = "No overlap" if step == length else f"{abs(step - length)/1000:g} s " + (
                    "overlap" if step < length else "gap")
                self.mic_hint.configure(text=f"{spacing}  ·  Record at least {(length+start+end)/1000:g} s for one clip")
                ready = self.reference is not None
                message = "Choose a reference track."
            self.status.set("Ready" if ready else message)
        except ValueError as error:
            ready = False
            self.feedback.configure(style="Error.TLabel")
            self.status.set(str(error))
        self.primary.configure(state="normal" if ready else "disabled")
        self.progress.configure(value=0)
        self.open_button.pack_forget()

    def submit(self):
        if self.tabs.index("current") == 1:
            self.record()
            return
        settings = self.batch_settings()
        output = Path(self.output.get())
        self.start(lambda: dataset.queue_tracks(output, self.library, self.files, settings,
                                               self.report, self.stop, self.progress_event),
                   "Preparing queue…", "Pause")

    def open_results(self):
        try:
            if os.name == "nt":
                os.startfile(self.result_dir)
            else:
                subprocess.Popen(["open" if sys.platform == "darwin" else "xdg-open", str(self.result_dir)])
        except OSError as error:
            messagebox.showerror("Cannot open folder", str(error), parent=self.root)

    def clear_report(self):
        self.report = None
        self.describe_source()

    def pick_output(self):
        value = filedialog.askdirectory(initialdir=self.output.get(), title="Choose output folder")
        if value:
            self.output.set(str(Path(value).resolve()))
            self.sync_form()

    def pick_library(self):
        value = filedialog.askdirectory(initialdir=str(self.library or Path.home()))
        if value:
            if self.library != Path(value).resolve():
                self.report = None
            self.library, self.files = Path(value).resolve(), ()
            self.describe_source()

    def pick_files(self):
        values = filedialog.askopenfilenames(filetypes=FILE_TYPES, initialdir=str(self.library or Path.home()))
        if values:
            self.files = tuple(Path(value).resolve() for value in values)
            if not self.library or not all(path.is_relative_to(self.library) for path in self.files):
                try:
                    self.library = Path(os.path.commonpath([p.parent for p in self.files]))
                except ValueError:  # Files on different drives have no common folder.
                    self.library = None
                self.report = None
            self.describe_source()

    def pick_report(self):
        value = filedialog.askopenfilename(title="Select HashTune import report", filetypes=[("JSONL report", "*.jsonl")])
        if value:
            self.report = Path(value)
            self.describe_source()

    def describe_source(self):
        if self.files:
            label = str(self.files[0]) if len(self.files) == 1 else f"{len(self.files)} files · {self.files[0].name} and more"
        else:
            label = str(self.library or "No audio selected")
        self.source.set(label)
        self.report_button.configure(text="Change report…" if self.report else "Add import report…")
        self.report_label.configure(text=self.report.name if self.report else "Optional · Links clips to HashTune track IDs")
        if self.report:
            self.remove_report.pack(side="right")
        else:
            self.remove_report.pack_forget()
        self.sync_form()

    def load_demo(self):
        def load():
            library = dataset.demo(DEFAULT_OUTPUT / "demo-input")
            self.inbox.put(("demo", (library, tuple(sorted(library.glob("HashTune Demo *.m4a"))))))
            return "Demo loaded. Select Generate clips to start."
        self.start(load, "Creating demo tracks…")

    def pick_reference(self):
        value = filedialog.askopenfilename(filetypes=FILE_TYPES, initialdir=str(self.library or Path.home()))
        if value:
            source = Path(value).resolve()

            def load():
                track, stream = audio.metadata(source)
                cover = audio.artwork(source, stream)
                self.inbox.put(("reference", (source, track, cover)))
                return "Reference track ready."
            self.start(load, "Reading track metadata…")

    def refresh_devices(self):
        def load():
            import sounddevice as sd
            devices = [(i, f"{item['name']} · {sd.query_hostapis(item['hostapi'])['name']}")
                       for i, item in enumerate(sd.query_devices()) if item["max_input_channels"] > 0]
            self.inbox.put(("devices", devices))
            return None if devices else "No input devices found. Connect a microphone and select Refresh."
        self.start(load, "Finding microphones…")

    def record(self):
        source, track, cover = self.reference
        timing = self.recording_settings()
        device, output, library, report = self.devices[self.device.current()], Path(self.output.get()), self.library, self.report

        def capture():
            expected = audio.track_id(source, library, audio.import_ids(report)) if library and report else None
            return dataset.record(output, track, cover, expected, device, timing, self.stop,
                                  lambda text: self.inbox.put(("status", text)))
        self.start(capture, "Starting microphone…", "Stop and split")

    def resume(self):
        value = self.paused_queue or filedialog.askopenfilename(
            initialdir=self.output.get(), filetypes=[("Dataset Lab queue", "queue.sqlite")])
        if value:
            self.start(lambda: dataset.run_queue(Path(value).resolve(), self.stop, self.progress_event),
                       "Resuming queue…", "Pause")

    def start(self, action, status, stop_label=None):
        if self.worker is not None:
            return
        if not all(shutil.which(exe) for exe in ("ffmpeg", "ffprobe")):
            messagebox.showerror("FFmpeg not found", "Install FFmpeg and add ffmpeg and ffprobe to PATH.", parent=self.root)
            return
        self.stop.clear()
        self.status.set(status)
        self.feedback.configure(style="Muted.TLabel")
        self.progress.configure(value=0, maximum=100)
        self.open_button.pack_forget()
        self.last_done = 0
        for control in self.controls:
            control.state(["disabled"])
        self.tabs.tab(1 - self.tabs.index("current"), state="disabled")
        self.primary.configure(text=stop_label or "Working…", command=self.stop_work,
                               style="Stop.TButton" if stop_label == "Stop and split" else "Primary.TButton",
                               state="normal" if stop_label else "disabled")
        self.progress.configure(mode="indeterminate")
        self.progress.start(15)

        def execute():
            try:
                self.inbox.put(("done", action()))
            except Exception as error:
                self.inbox.put(("error", str(error)))
        self.worker = threading.Thread(target=execute)
        self.worker.start()

    def progress_event(self, done, total, text):
        self.inbox.put(("progress", (done, total, text)))

    def poll(self):
        while not self.inbox.empty():
            event, value = self.inbox.get()
            if event == "progress":
                done, total, text = value
                self.last_done = done
                self.progress.stop()
                self.progress.configure(mode="determinate", maximum=max(1, total), value=done)
                if not self.stop.is_set():
                    self.status.set(f"{done}/{total} · {text}" if done < total else text)
            elif event == "status":
                self.status.set(value)
                if value.startswith("●"):
                    self.recording_since = time.monotonic()
                else:
                    self.recording_since = None
            elif event == "devices":
                selected = self.devices[self.device.current()]
                self.devices = [None, *(index for index, _ in value)]
                self.device.configure(values=("Default input device", *(name for _, name in value)))
                self.device.current(self.devices.index(selected) if selected in self.devices else 0)
            elif event == "demo":
                self.library, self.files = value
                self.report = None
                self.describe_source()
            elif event == "reference":
                self.reference = value
                _, track, cover = value
                self.track_label.configure(text="  ·  ".join(filter(None, (track["title"], track["artist"], track["album"]))))
                self.cover = tk.PhotoImage(data=base64.b64encode(cover).decode("ascii")).subsample(4, 4) if cover else None
                self.art_label.configure(image=self.cover or "")
            else:
                self.worker = None
                if self.closing:
                    self.root.destroy()
                    return
                self.recording_since = None
                self.progress.stop()
                self.progress.configure(mode="determinate")
                for control in self.controls:
                    control.state(["!disabled"])
                for tab in self.tabs.tabs():
                    self.tabs.tab(tab, state="normal")
                self.sync_form()
                if isinstance(value, (dataset.Result, dataset.RecordingResult)):
                    self.result_dir = value.run
                    self.open_button.pack(side="right", padx=(0, 10))
                if isinstance(value, dataset.RecordingResult):
                    self.status.set(f"Saved {value.count} clip{'s' if value.count != 1 else ''}" if value.count else
                                    "Recording saved. Too short for a full clip.")
                elif isinstance(value, dataset.Result):
                    self.paused_queue = None if value.complete else value.run / "queue.sqlite"
                    self.resume_button.configure(text="Resume queue…" if value.complete else "Resume paused batch")
                    self.progress.configure(value=self.progress["maximum"] if value.complete else self.last_done)
                    message = "Completed" if value.complete else "Paused"
                    if value.failures:
                        message += f" · {value.failures} failed · See errors.jsonl"
                        self.feedback.configure(style="Error.TLabel")
                    self.status.set(message)
                elif event == "error":
                    self.status.set("Operation failed.")
                    messagebox.showerror("Error", value, parent=self.root)
                elif value:
                    self.status.set(value)
        if self.recording_since is not None and not self.stop.is_set():
            seconds = int(time.monotonic() - self.recording_since)
            self.status.set(f"● Recording  {seconds // 60:02}:{seconds % 60:02}")
        self.poll_id = self.root.after(100, self.poll)

    def stop_work(self):
        self.stop.set()
        self.primary.configure(state="disabled")
        self.status.set("Pausing after the current track…" if self.primary["text"] == "Pause" else "Stopping…")

    def close(self):
        if self.worker is None:
            self.root.after_cancel(self.poll_id)
            self.root.destroy()
        else:
            self.closing = True
            self.stop_work()


if __name__ == "__main__":
    root = tk.Tk()
    Lab(root)
    root.mainloop()
