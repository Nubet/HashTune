import base64
import math
import queue
import shutil
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

import audio
import dataset

DEFAULT_OUTPUT = Path.home() / "HashTune Datasets"
FILE_TYPES = [("Audio", tuple(f"*{ext}" for ext in sorted(audio.EXTENSIONS))), ("Wszystkie pliki", "*")]


def number(text, minimum, maximum, integer=False):
    value = int(text) if integer else float(text.replace(",", "."))
    if not math.isfinite(value) or not minimum <= value <= maximum:
        raise ValueError(f"Wartość musi być między {minimum} i {maximum}.")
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
        self.worker = None
        self.closing = False
        self.stop = threading.Event()
        self.inbox = queue.SimpleQueue()
        self.output = tk.StringVar(value=str(DEFAULT_OUTPUT))
        self.source = tk.StringVar(value="Wybierz folder, pliki lub dwa utwory demo.")
        self.status = tk.StringVar(value="Gotowe do pracy")
        self.controls = []

        root.title("HashTune · Dataset Lab")
        root.geometry("810x720")
        root.minsize(720, 685)
        style = ttk.Style(root)
        style.theme_use("clam")
        bg, ink, muted, accent = "#f4f6fb", "#142137", "#4e5e77", "#2746b2"
        root.configure(background=bg)
        style.configure("TFrame", background=bg)
        style.configure("TLabel", background=bg, foreground=ink)
        style.configure("Muted.TLabel", foreground=muted)
        style.configure("Title.TLabel", font=("TkDefaultFont", 23, "bold"))
        style.configure("Section.TLabel", font=("TkDefaultFont", 12, "bold"))
        style.configure("TButton", padding=(10, 6))
        style.configure("Accent.TButton", background=accent, foreground="white")
        style.map("Accent.TButton", background=[("disabled", "#dce2ed"), ("active", "#1c368f")],
                  foreground=[("disabled", muted), ("!disabled", "white")])
        style.configure("TNotebook", background=bg, borderwidth=0)
        style.configure("TNotebook.Tab", padding=(16, 8))
        style.configure("Horizontal.TProgressbar", background=accent)

        page = ttk.Frame(root, padding=(24, 18))
        page.pack(fill="both", expand=True)
        ttk.Label(page, text="HASHTUNE  /  NARZĘDZIA", style="Muted.TLabel").pack(anchor="w")
        ttk.Label(page, text="Dataset Lab", style="Title.TLabel").pack(anchor="w", pady=(1, 0))
        ttk.Label(page, text="Przygotuj próbki do testów rozpoznawania muzyki.", style="Muted.TLabel").pack(anchor="w", pady=(0, 12))
        output_row = ttk.Frame(page)
        output_row.pack(fill="x", pady=(0, 12))
        ttk.Label(output_row, text="Zapis do").pack(side="left", padx=(0, 10))
        self.button(output_row, "Zmień…", self.pick_output).pack(side="right")
        ttk.Entry(output_row, textvariable=self.output, state="readonly").pack(side="left", fill="x", expand=True, padx=(0, 8))

        tabs = ttk.Notebook(page)
        tabs.pack(fill="both", expand=True)
        self.batch_tab(tabs)
        self.microphone_tab(tabs)

        footer = ttk.Frame(page)
        footer.pack(fill="x", pady=(12, 0))
        self.progress = ttk.Progressbar(footer)
        self.progress.pack(fill="x")
        ttk.Label(footer, textvariable=self.status, style="Muted.TLabel", wraplength=670).pack(fill="x", pady=(6, 4))
        self.button(footer, "Wznów kolejkę…", self.resume).pack(side="left")
        self.pause = ttk.Button(footer, text="Wstrzymaj", command=self.stop_work, state="disabled")
        self.pause.pack(side="left", padx=8)
        root.protocol("WM_DELETE_WINDOW", self.close)
        root.after(100, self.poll)

    def button(self, parent, text, action, accent=False):
        button = ttk.Button(parent, text=text, command=action, style="Accent.TButton" if accent else "TButton")
        self.controls.append(button)
        return button

    @staticmethod
    def fields(parent, row, labels, defaults):
        group = ttk.Frame(parent)
        group.pack(fill="x", pady=(0 if row == 0 else 8, 0))
        result = []
        for col, (label, default) in enumerate(zip(labels, defaults)):
            group.columnconfigure(col, weight=1, uniform="fields")
            field = ttk.Frame(group)
            field.grid(row=0, column=col, sticky="ew", padx=(0, 8))
            ttk.Label(field, text=label).pack(anchor="w")
            variable = tk.StringVar(value=default)
            ttk.Entry(field, textvariable=variable).pack(fill="x", pady=(3, 0))
            result.append(variable)
        return result

    def batch_tab(self, tabs):
        body = ttk.Frame(tabs, padding=16)
        tabs.add(body, text="Próbki")
        ttk.Label(body, text="Wytnij próbki z utworów", style="Section.TLabel").pack(anchor="w")
        choices = ttk.Frame(body)
        choices.pack(fill="x", pady=(8, 4))
        for text, action in (("Folder…", self.pick_library), ("Pliki…", self.pick_files), ("Załaduj demo", self.load_demo), ("Raport importu…", self.pick_report)):
            self.button(choices, text, action).pack(side="left", padx=(0, 8))
        ttk.Label(body, textvariable=self.source, style="Muted.TLabel", wraplength=625).pack(anchor="w", pady=(0, 8))
        limit, count, duration, seed = self.fields(body, 0,
            ("Limit utworów", "Próbki / utwór", "Długość [s]", "Seed (opcjonalny)"), ("10", "1", "5", ""))
        ttk.Label(body, text="Preset", style="Muted.TLabel").pack(anchor="w", pady=(12, 3))
        preset = ttk.Combobox(body, state="readonly", values=[
            key.replace("_", " ").title() for key in audio.PRESETS])
        preset.current(0)
        preset.pack(fill="x")
        estimate = tk.StringVar()
        def refresh(*_):
            try:
                tracks = min(int(limit.get()), len(self.files)) if self.files else int(limit.get())
                n = tracks * int(count.get())
                size = n * float(duration.get().replace(",", ".")) * audio.RATE * 2
                estimate.set(f"Do {n} próbek · ok. {size / 1e6:.1f} MB WAV")
            except ValueError:
                estimate.set("")
        for variable in (limit, count, duration, self.source):
            variable.trace_add("write", refresh)
        refresh()
        summary = ttk.Frame(body)
        summary.pack(fill="x", pady=(10, 0))
        ttk.Label(summary, textvariable=estimate, style="Muted.TLabel").pack(side="left")
        export_csv = tk.BooleanVar()
        ttk.Checkbutton(summary, text="Eksport CSV", variable=export_csv).pack(side="right")

        def start_batch():
            def prepare():
                if not self.library and not self.files:
                    raise ValueError("Najpierw wybierz folder, pliki albo demo.")
                options = dataset.settings(audio.PRESETS[preset.current()], float(duration.get().replace(",", ".")),
                                           int(count.get()), int(limit.get()), int(seed.get()) if seed.get().strip() else None,
                                           export_csv.get())
                output, library, files, report = Path(self.output.get()), self.library, self.files, self.report
                self.start(lambda: dataset.queue_tracks(output, library, files, options, report, self.stop, self.progress_event), "Przygotowanie kolejki…", "Wstrzymaj")
            self.validate(prepare)

        self.button(body, "Generuj WAV + JSONL", start_batch, True).pack(anchor="w", pady=(12, 0))

    def microphone_tab(self, tabs):
        body = ttk.Frame(tabs, padding=16)
        tabs.add(body, text="Mikrofon")
        ttk.Label(body, text="Nagraj utwór z otoczenia", style="Section.TLabel").pack(anchor="w")
        ttk.Label(body, text="Wskaż jeden plik jako wzorzec, a następnie odtwórz utwór np. z telefonu.", style="Muted.TLabel", wraplength=620).pack(anchor="w")
        self.button(body, "Wybierz utwór…", self.pick_reference).pack(anchor="w", pady=8)
        track_row = ttk.Frame(body)
        track_row.pack(fill="x", pady=(0, 8))
        self.art_label = ttk.Label(track_row)
        self.art_label.pack(side="left", padx=(0, 10))
        self.track_label = ttk.Label(track_row, text="Nie wybrano utworu", wraplength=540)
        self.track_label.pack(side="left")
        device_row = ttk.Frame(body)
        device_row.pack(fill="x")
        ttk.Label(device_row, text="Mikrofon").pack(side="left", padx=(0, 8))
        self.device = ttk.Combobox(device_row, state="readonly", values=("Domyślne wejście systemu",), width=35)
        self.device.current(0)
        self.device.pack(side="left", fill="x", expand=True)
        self.button(device_row, "Odśwież", self.refresh_devices).pack(side="left", padx=(8, 0))
        self.timing = self.fields(body, 1, ("Długość [s]", "Krok [s]", "Pomiń początek [s]", "Pomiń koniec [s]"), ("8", "8", "0", "0"))
        self.record_button = self.button(body, "Rozpocznij nagrywanie", lambda: self.validate(self.record), True)
        self.record_button.pack(anchor="w", pady=12)
        self.record_button.configure(state="disabled")

    def pick_output(self):
        value = filedialog.askdirectory(initialdir=str(Path.home()))
        if value:
            self.output.set(str(Path(value).resolve()))

    def pick_library(self):
        value = filedialog.askdirectory(initialdir=str(self.library or Path.home()))
        if value:
            self.library, self.files = Path(value).resolve(), ()
            self.describe_source()

    def pick_files(self):
        values = filedialog.askopenfilenames(filetypes=FILE_TYPES, initialdir=str(self.library or Path.home()))
        if values:
            self.files = tuple(Path(value).resolve() for value in values)
            self.describe_source()

    def pick_report(self):
        value = filedialog.askopenfilename(filetypes=[("Raport JSONL", "*.jsonl")])
        if value:
            self.report = Path(value)
            self.describe_source()

    def describe_source(self):
        label = f"Wybrane pliki: {len(self.files)}" if self.files else str(self.library or "Nie wybrano źródła")
        self.source.set(label + (f"  ·  Raport: {self.report.name}" if self.report else ""))

    def load_demo(self):
        def load():
            library = dataset.demo(DEFAULT_OUTPUT / "demo-input")
            self.inbox.put(("demo", library))
            return "Załadowano demo. Kliknij Generuj WAV + JSONL."
        self.start(load, "Tworzenie zestawu demo…")

    def pick_reference(self):
        value = filedialog.askopenfilename(filetypes=FILE_TYPES, initialdir=str(self.library or Path.home()))
        if value:
            source = Path(value).resolve()

            def load():
                track, stream = audio.metadata(source)
                cover = audio.artwork(source, stream)
                self.inbox.put(("reference", (source, track, cover)))
                return "Utwór gotowy do nagrania."
            self.start(load, "Odczyt metadanych utworu…")

    def refresh_devices(self):
        def load():
            import sounddevice as sd
            devices = [(i, f"{item['name']} · {sd.query_hostapis(item['hostapi'])['name']}")
                       for i, item in enumerate(sd.query_devices()) if item["max_input_channels"] > 0]
            self.inbox.put(("devices", devices))
            return f"Znaleziono wejścia audio: {len(devices)}"
        self.start(load, "Wyszukiwanie mikrofonów…")

    def record(self):
        source, track, cover = self.reference
        length, step, trim_start, trim_end = (field.get() for field in self.timing)
        timing = (round(number(length, 0.1, 120) * 1000), milliseconds(step, 0.1), milliseconds(trim_start), milliseconds(trim_end))
        device, output, library, report = self.devices[self.device.current()], Path(self.output.get()), self.library, self.report

        def capture():
            expected = audio.track_id(source, library, audio.import_ids(report)) if library and report else None
            return dataset.record(output, track, cover, expected, device, timing, self.stop,
                                  lambda text: self.inbox.put(("status", text)))
        self.start(capture, "Uruchamianie mikrofonu…", "Zatrzymaj i podziel")

    def resume(self):
        value = filedialog.askopenfilename(initialdir=self.output.get(), filetypes=[("Kolejka Dataset Lab", "queue.sqlite")])
        if value:
            self.start(lambda: dataset.run_queue(Path(value).resolve(), self.stop, self.progress_event), "Wznawianie kolejki…", "Wstrzymaj")

    def validate(self, action):
        try:
            action()
        except ValueError as error:
            messagebox.showerror("Sprawdź ustawienia", str(error), parent=self.root)

    def start(self, action, status, stop_label=None):
        if self.worker is not None:
            return
        if not all(shutil.which(exe) for exe in ("ffmpeg", "ffprobe")):
            messagebox.showerror("Brak FFmpeg", "Zainstaluj FFmpeg i dodaj ffmpeg oraz ffprobe do PATH.", parent=self.root)
            return
        self.stop.clear()
        self.status.set(status)
        self.progress.configure(value=0)
        for button in self.controls:
            button.configure(state="disabled")
        self.pause.configure(text=stop_label or "Wstrzymaj", state="normal" if stop_label else "disabled")

        def execute():
            try:
                self.inbox.put(("done", str(action())))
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
                self.progress.configure(maximum=max(1, total), value=done)
                self.status.set(f"{done}/{total} · {text}" if done < total else text)
            elif event == "status":
                self.status.set(value)
            elif event == "devices":
                self.devices = [None, *(index for index, _ in value)]
                self.device.configure(values=("Domyślne wejście systemu", *(name for _, name in value)))
                self.device.current(0)
            elif event == "demo":
                self.library, self.files, self.report = value, (), None
                self.describe_source()
            elif event == "reference":
                self.reference = value
                _, track, cover = value
                self.track_label.configure(text="  ·  ".join(filter(None, (track["title"], track["artist"], track["album"]))))
                self.cover = tk.PhotoImage(data=base64.b64encode(cover).decode("ascii")).subsample(3, 3) if cover else None
                self.art_label.configure(image=self.cover or "")
            else:
                self.worker = None
                if self.closing:
                    self.root.destroy()
                    return
                for button in self.controls:
                    button.configure(state="normal")
                self.record_button.configure(state="normal" if self.reference else "disabled")
                self.pause.configure(state="disabled")
                self.status.set(value if event == "done" else "Operacja nie powiodła się.")
                if event == "error":
                    messagebox.showerror("Błąd", value, parent=self.root)
        self.root.after(100, self.poll)

    def stop_work(self):
        self.stop.set()
        self.pause.configure(state="disabled")
        self.status.set("Zatrzymywanie…")

    def close(self):
        if self.worker is None:
            self.root.destroy()
        else:
            self.closing = True
            self.stop_work()


if __name__ == "__main__":
    root = tk.Tk()
    Lab(root)
    root.mainloop()
