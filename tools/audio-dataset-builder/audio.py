import json
import math
import os
import random
import subprocess
import wave
from pathlib import Path

import numpy as np

RATE = 22050
EXTENSIONS = {".m4a", ".mp4", ".aac", ".flac", ".mp3", ".wav", ".ogg", ".opus", ".webm"}
COLORS = {"biały": 0, "różowy": 1, "brązowy": 2}


def command(program, *args):
    try:
        result = subprocess.run(
            [program, *map(str, args)], capture_output=True, timeout=90,
            creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
        )
    except subprocess.TimeoutExpired as error:
        raise TimeoutError(f"{program} nie zakończył się w ciągu 90 sekund.") from error
    if result.returncode:
        raise ValueError(result.stderr.decode("utf-8", "replace").strip() or f"Błąd {program}")
    return result.stdout


def ffmpeg(*args):
    return command("ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", *args)


def metadata(source):
    info = json.loads(command("ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", source))
    streams = info.get("streams", [])
    audio = next((s for s in streams if s["codec_type"] == "audio"), None)
    if audio is None:
        raise ValueError("Nie znaleziono ścieżki audio.")
    fmt = info["format"]
    tags = {key.lower(): value for tags in (fmt.get("tags", {}), audio.get("tags", {})) for key, value in tags.items()}
    raw_duration = audio.get("duration")
    duration = float(raw_duration if raw_duration not in (None, "N/A") else fmt.get("duration", 0))
    if not math.isfinite(duration) or duration <= 0:
        raise ValueError("Nie można ustalić długości audio.")
    cover = next((s["index"] for s in streams if s.get("disposition", {}).get("attached_pic")), None)
    return {
        "source_audio": str(source), "source_duration_ms": int(duration * 1000),
        "title": tags.get("title") or source.stem, "artist": tags.get("artist"),
        "album": tags.get("album"), "album_artist": tags.get("album_artist") or tags.get("albumartist"),
        **{key: tags.get(key) for key in ("composer", "genre", "date", "track", "disc")},
        "codec": audio.get("codec_name"), "profile": audio.get("profile"),
        "bit_rate": audio.get("bit_rate"), "sample_rate_hz": int(audio.get("sample_rate", 0)),
        "channels": audio.get("channels"), "channel_layout": audio.get("channel_layout"),
        "artwork": next(({k: stream.get(k) for k in ("codec_name", "width", "height")}
                         for stream in streams if stream["index"] == cover), None),
    }, cover


def artwork(source, attached_stream):
    if attached_stream is not None:
        inputs = ["-i", source, "-map", f"0:{attached_stream}"]
    else:
        candidates = [source.with_suffix(ext) for ext in (".jpg", ".jpeg", ".png")]
        candidates += [source.parent / name for name in ("cover.jpg", "folder.jpg", "cover.png", "folder.png")]
        image = next((path for path in candidates if path.is_file()), None)
        if image is None:
            return None
        inputs = ["-i", image, "-map", "0:v:0"]
    return ffmpeg(*inputs, "-frames:v", 1, "-vf", "scale=256:256:force_original_aspect_ratio=decrease", "-threads", 1, "-c:v", "png", "-f", "image2pipe", "pipe:1") or None


def cut(source, start, duration, filters=None):
    raw = ffmpeg("-ss", f"{start / 1000:.3f}", "-i", source, "-t", f"{duration / 1000:.3f}",
                 "-map", "0:a:0", *(["-af", filters] if filters else []), "-ac", 1, "-ar", RATE, "-c:a", "pcm_f32le", "-f", "f32le", "pipe:1")
    samples = np.frombuffer(raw, dtype="<f4")
    if not samples.size or not np.isfinite(samples).all():
        raise ValueError("Fragment jest pusty albo uszkodzony.")
    return samples


def wav(path, samples):
    temp = path.with_suffix(".part")
    try:
        with wave.open(str(temp), "wb") as output:
            output.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
            pcm = np.rint(np.clip(samples, -1, 1) * 32767).astype("<i2")
            output.writeframes(pcm.tobytes())
        temp.replace(path)
    finally:
        temp.unlink(missing_ok=True)


def mix(samples, color, snr, seed):
    noise = np.random.default_rng(seed).standard_normal(samples.size)
    if slope := COLORS[color]:
        spectrum = np.fft.rfft(noise)
        bins = np.arange(1, spectrum.size)
        spectrum[1:] /= bins ** (slope / 2)
        noise = np.fft.irfft(spectrum, n=samples.size)
    noise -= noise.mean()
    rms = np.linalg.norm(samples.astype(np.float64)) / math.sqrt(samples.size)
    if rms < 1 / 32768 or not np.any(noise):
        raise ValueError("Nie można ustawić SNR dla ciszy lub zbyt krótkiego fragmentu.")
    noise *= rms * 10 ** (-snr / 20) / (np.linalg.norm(noise) / math.sqrt(noise.size))
    mixed = samples + noise
    gain = min(1.0, 0.99 / max(0.99, float(np.max(np.abs(mixed)))))
    return mixed * gain, gain


def plan(total, options, rng):
    lengths = options["lengths"]
    earliest, latest = options["start"]
    available = total - earliest
    if options["length_range"]:
        minimum, maximum = lengths
        if minimum > available:
            raise ValueError("Utwór za krótki przy wybranej pozycji i długości.")
        choices = (rng.randint(minimum, min(maximum, available)) for _ in range(options["count"]))
    else:
        choices = (length for _ in range(options["count"]) for length in lengths if length <= available)
    planned = False
    for length in choices:
        last = total - length
        start = rng.randint(earliest, min(last, latest) if latest is not None else last)
        planned = True
        yield start, length
    if not planned:
        raise ValueError("Utwór za krótki przy wybranej pozycji i długości.")


def import_ids(report):
    if not report:
        return {}
    latest = {}
    with Path(report).open(encoding="utf-8-sig") as records:
        for line in records:
            if line.strip():
                row = json.loads(line)
                latest[row["path"].replace("\\", "/")] = row
    return {path: row["trackId"] for path, row in latest.items() if row.get("status") == "INDEXED" and row.get("trackId")}


def track_id(source, library, ids):
    if source.is_relative_to(library):
        return ids.get(source.relative_to(library).as_posix())
    return None


def generate(source, folder, options, expected_id):
    track, stream = metadata(source)
    cover = artwork(source, stream)
    cover_path = "cover.png" if cover else None
    if cover:
        (folder / cover_path).write_bytes(cover)
    rng = random.Random(options["seed"])
    noise_rng = random.Random(rng.getrandbits(64))
    rows = []
    for index, (start, length) in enumerate(plan(track["source_duration_ms"], options, rng), 1):
        samples = cut(source, start, length)
        clean = f"{index:04}-clean.wav"
        clean_samples = np.clip(samples, -1, 1)
        wav(folder / clean, clean_samples)
        row = dict(track, cover=cover_path, expected_track_id=expected_id, sample_audio=clean,
                   kind="clean", source_start_ms=start, duration_ms=round(len(samples) * 1000 / RATE),
                   requested_duration_ms=length, sample_rate_hz=RATE, seed=options["seed"])
        rows.append(row)
        for variant in range(options["variants"]):
            color = options["color"]
            if color == "losowy":
                color = noise_rng.choice(tuple(COLORS))
            snr = round(noise_rng.uniform(*options["snr"]), 2)
            seed = noise_rng.getrandbits(64)
            mixed, gain = mix(clean_samples, color, snr, seed)
            name = f"{index:04}-noise-{variant + 1:02}.wav"
            wav(folder / name, mixed)
            rows.append(dict(row, kind="synthetic_noise", sample_audio=name, clean_sample=clean,
                             noise_color=color, snr_db=snr, noise_seed=seed, mix_gain=gain))
    return rows


NOISE = {"light_noise": (20, 30), "moderate_noise": (10, 20),
         "heavy_noise": (0, 10), "extreme_noise": (-10, 0)}
FILTERS = {
    "phone_speaker": "highpass=f=300,lowpass=f=3400,acompressor=threshold=0.1:ratio=4:attack=5:release=80",
    "poor_microphone": "highpass=f=180,lowpass=f=4200,volume=3,asoftclip=type=tanh",
}
PRESETS = ("clean", *NOISE, *FILTERS)


def clips(source, folder, options, expected_id):
    track, _ = metadata(source)
    track["hashtune_track_id"] = expected_id
    preset = options["preset"]
    length = options["duration_ms"]
    positions = track["source_duration_ms"] - length + 1
    if positions < options["count"]:
        raise ValueError("Utwór za krótki na tyle różnych fragmentów.")
    rng = random.Random(options["seed"])
    starts = rng.sample(range(positions), options["count"])
    rows = []
    for index, start in enumerate(starts, 1):
        seed = rng.getrandbits(53)
        transforms = []
        filters = FILTERS.get(preset)
        samples = cut(source, start, length, filters)
        if abs(len(samples) - length * RATE / 1000) > 1:
            raise ValueError("Nie udało się odczytać całego fragmentu.")
        if filters:
            transforms.append(dict(type="ffmpeg", filters=filters))
        if preset in NOISE or preset == "poor_microphone":
            snr = round(rng.uniform(*NOISE.get(preset, (8, 15))), 2)
            samples, gain = mix(samples, "różowy", snr, seed)
            transforms.append(dict(type="noise", color="pink", snr_db=snr, gain=gain))
        name = f"{index:04}.wav"
        wav(folder / name, samples)
        rows.append(dict(file=name, offset_ms=start, duration_ms=length, preset=preset,
                         transformations=transforms, seed=seed))
    return track, rows
