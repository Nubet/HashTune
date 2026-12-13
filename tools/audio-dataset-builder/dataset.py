import csv
import heapq
import json
import os
import random
import shutil
import sqlite3
import wave
from contextlib import closing
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from uuid import uuid4

import audio


def new_run(output, mode):
    folder = output / f"{datetime.now():%Y-%m-%d_%H%M%S}-{mode}-{uuid4().hex[:8]}"
    folder.mkdir(parents=True)
    return folder


def write_jsonl(path, rows):
    temp = path.with_suffix(".part")
    with temp.open("w", encoding="utf-8") as file:
        for row in rows:
            file.write(json.dumps(row, ensure_ascii=False) + "\n")
    temp.replace(path)


def settings(preset="clean", duration=5, count=1, limit=10, seed=None, export_csv=False):
    if preset not in audio.PRESETS or not 0.1 <= duration <= 120:
        raise ValueError("Choose a preset and a duration between 0.1 and 120 seconds.")
    if not 1 <= count <= 100 or limit < 1:
        raise ValueError("Set the track limit to at least 1 and choose 1 to 100 clips per track.")
    return dict(preset=preset, duration_ms=round(duration * 1000), count=count, limit=limit,
                seed=random.getrandbits(53) if seed is None else seed, export_csv=export_csv)


def export(run, conn, config, total, done, failures):
    tracks, samples = [], []
    for (data,) in conn.execute("SELECT rows FROM jobs WHERE rows IS NOT NULL ORDER BY id"):
        track, rows = json.loads(data)
        tracks.append(track)
        samples.extend(rows)
    write_jsonl(run / "tracks.jsonl", tracks)
    write_jsonl(run / "samples.jsonl", samples)
    if config["export_csv"]:
        fields = ["sample_id", "track_id", "file", "offset_ms", "duration_ms", "preset",
                  "seed", "expected", "transformations"]
        with (run / "samples.csv").open("w", newline="", encoding="utf-8-sig") as file:
            writer = csv.DictWriter(file, fields)
            writer.writeheader()
            for row in samples:
                writer.writerow(dict(row, expected=json.dumps(row["expected"]),
                                     transformations=json.dumps(row["transformations"])))
    write_jsonl(run / "dataset.json", [dict(format_version=1, config=config, sample_rate_hz=audio.RATE,
                channels=1, bits_per_sample=16, selected=total, complete=done == total,
                failures=failures, tracks=len(tracks), samples=len(samples))])


@dataclass
class Result:
    run: Path
    failures: int
    complete: bool

    def __str__(self):
        status = "Completed" if self.complete else "Paused"
        return f"{status} · Errors: {self.failures} · {self.run}"


def scan(library, stop):
    for directory, folders, names in os.walk(library):
        if stop.is_set():
            return
        folders.sort()
        for name in sorted(names):
            if Path(name).suffix.lower() in audio.EXTENSIONS:
                yield Path(directory) / name


def queue_tracks(output, library, files, options, report, stop, update):
    if not files:
        if not library.is_dir():
            raise ValueError("Choose a music folder or select audio files.")
        if output.is_relative_to(library):
            raise ValueError("Choose an output folder outside the music folder.")
        files = scan(library, stop)
    else:
        files = sorted(set(files))
    if "preset" in options:
        rng = random.Random(options["seed"])
        files = heapq.nsmallest(options["limit"], files, key=lambda _: rng.random())
    files = sorted(files)
    if stop.is_set():
        return "Folder scan canceled."
    if not files:
        raise ValueError("No audio files found.")
    ids = audio.import_ids(report)
    seeds = random.Random(options["seed"])
    run = new_run(output, "noise" if options.get("variants") else "clips")
    db = run / "queue.sqlite"
    with closing(sqlite3.connect(db)) as conn, conn:
        conn.execute("CREATE TABLE jobs (id INTEGER PRIMARY KEY, source TEXT, track_id TEXT, options TEXT, rows TEXT, error TEXT)")
        conn.execute("CREATE INDEX pending ON jobs(id) WHERE rows IS NULL AND error IS NULL")
        if "preset" in options:
            (run / "samples").mkdir()
            conn.execute("CREATE TABLE config (settings TEXT)")
            conn.execute("INSERT INTO config VALUES (?)", (json.dumps(options),))
        conn.executemany("INSERT INTO jobs (source, track_id, options) VALUES (?, ?, ?)", (
            (str(source), audio.track_id(source, library, ids) if library else None,
             json.dumps(dict(options, seed=seeds.getrandbits(64), batch_seed=options["seed"])))
            for source in files
        ))
    return run_queue(db, stop, update)


def run_queue(db, stop, update):
    run = db.parent
    with closing(sqlite3.connect(db.as_uri() + "?mode=rw", uri=True, timeout=1)) as conn:
        total, done = conn.execute("SELECT count(*), count(coalesce(rows, error)) FROM jobs").fetchone()
        try:
            conn.execute("BEGIN IMMEDIATE")
            modern = conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='config'").fetchone()
            if modern:
                config = json.loads(conn.execute("SELECT settings FROM config").fetchone()[0])
            while not stop.is_set():
                job = conn.execute("SELECT id, source, track_id, options FROM jobs WHERE rows IS NULL AND error IS NULL ORDER BY id LIMIT 1").fetchone()
                if job is None:
                    break
                job_id, source, expected_id, settings = job
                update(done, total, Path(source).name)
                name = f"track-{job_id:06}"
                folder = run / name
                scratch = run / (name + ".part")
                for leftover in (scratch, folder):
                    if leftover.exists():
                        shutil.rmtree(leftover)
                scratch.mkdir()
                options = json.loads(settings)
                try:
                    if modern:
                        track, rows = audio.clips(Path(source), scratch, options, expected_id)
                        track["track_id"] = f"track_{job_id:06}"
                        for index, row in enumerate(rows, 1):
                            sample_id = f"sample_{(job_id - 1) * options['count'] + index:06}"
                            path = f"samples/{sample_id}.wav"
                            (scratch / row["file"]).replace(run / path)
                            row.update(sample_id=sample_id, track_id=track["track_id"], file=path,
                                       expected={"match": True})
                        scratch.rmdir()
                    else:
                        rows = audio.generate(Path(source), scratch, options, expected_id)
                except (OSError, ValueError, TimeoutError) as error:
                    shutil.rmtree(scratch)
                    conn.execute("UPDATE jobs SET error = ? WHERE id = ?", (str(error), job_id))
                else:
                    if modern:
                        rows = [track, rows]
                    else:
                        for row in rows:
                            row["batch_seed"] = options["batch_seed"]
                            for field in ("sample_audio", "cover", "clean_sample"):
                                if row.get(field):
                                    row[field] = f"{name}/{row[field]}"
                        scratch.replace(folder)
                    conn.execute("UPDATE jobs SET rows = ? WHERE id = ?", (json.dumps(rows), job_id))
                conn.commit()
                conn.execute("BEGIN IMMEDIATE")
                done += 1
            if not modern:
                write_jsonl(run / "samples.jsonl", (row for (rows,) in conn.execute("SELECT rows FROM jobs WHERE rows IS NOT NULL ORDER BY id") for row in json.loads(rows)))
            write_jsonl(run / "errors.jsonl", (dict(source_audio=source, error=error) for source, error in conn.execute("SELECT source, error FROM jobs WHERE error IS NOT NULL")))
            total, done, failures = conn.execute("SELECT count(*), count(coalesce(rows, error)), count(error) FROM jobs").fetchone()
            if modern:
                export(run, conn, config, total, done, failures)
        except sqlite3.OperationalError as error:
            if "locked" in str(error):
                raise ValueError("This queue is already running in another window.") from error
            raise
    update(done, total, f"{done}/{total} tracks · Errors: {failures}")
    return Result(run, failures, done == total)


def demo(root):
    root.mkdir(parents=True, exist_ok=True)
    for index, (color, frequency) in enumerate((("#2349a2", 220), ("#18695c", 330)), 1):
        name = f"HashTune Demo {index}"
        target = root / f"{name}.m4a"
        if target.is_file():
            continue
        temp = target.with_suffix(".part.m4a")
        try:
            audio.ffmpeg("-y", "-f", "lavfi", "-i", f"aevalsrc=0.25*sin(2*PI*{frequency}*t)*(0.65+0.35*sin(2*PI*2*t))+0.12*sin(2*PI*({frequency}+4*t)*t):d=22",
                         "-f", "lavfi", "-i", f"color=c={color}:s=256x256:d=0.04", "-map", "0:a", "-map", "1:v",
                         "-c:a", "aac", "-c:v", "mjpeg", "-disposition:v", "attached_pic",
                         "-metadata", f"title={name}", "-metadata", "artist=HashTune Lab", temp)
            temp.replace(target)
        finally:
            temp.unlink(missing_ok=True)
    return root


def record(output, track, cover, expected_id, device, timing, stop, update):
    import sounddevice as sd

    info = sd.query_devices(device, "input")
    rate = round(info["default_samplerate"])
    run = new_run(output, "microphone")
    capture = run / "recording.wav"
    update(f"● Recording · {track['title']}")
    frames = overruns = 0
    with sd.RawInputStream(device=device, channels=1, dtype="int16", samplerate=rate) as stream, wave.open(str(capture), "wb") as raw:
        raw.setparams((1, 2, rate, 0, "NONE", "not compressed"))
        while not stop.is_set():
            block, overflow = stream.read(rate // 10)
            raw.writeframesraw(block)
            frames += len(block) // 2
            overruns += int(overflow)
    update("Splitting recording…")
    count = export_recording(capture, track, cover, expected_id, info["name"], timing, frames * 1000 // rate, overruns)
    if not count:
        return f"Recording too short for a full clip. Saved to: {capture}"
    return f"Clips saved: {count} · {run}"


def export_recording(capture, track, cover, expected_id, device, timing, duration, overruns):
    length, step, trim_start, trim_end = timing
    folder = capture.parent
    if cover:
        (folder / "cover.png").write_bytes(cover)
    rows = []
    for index, start in enumerate(range(trim_start, duration - trim_end - length + 1, step), 1):
        samples = audio.cut(capture, start, length)
        sample = f"{index:04}-mic.wav"
        audio.wav(folder / sample, samples)
        rows.append(dict(track, kind="microphone", cover="cover.png" if cover else None,
                         sample_audio=sample, expected_track_id=expected_id, recording_audio=capture.name,
                         source_start_ms=None, recording_start_ms=start, duration_ms=round(len(samples) * 1000 / audio.RATE),
                         sample_rate_hz=audio.RATE, device=device, input_overruns=overruns))
    write_jsonl(folder / "samples.jsonl", rows)
    return len(rows)
