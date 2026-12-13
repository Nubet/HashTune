#!/usr/bin/env python3
"""Run: --dataset DIR --output run.jsonl --label NAME --environment HARDWARE.

Set HASHTUNE_ADMIN_TOKEN. Start an isolated backend with the benchmark profile and
a known BUILD_REVISION. Optional --grafana collects stage timings from Loki.
Compare: compare baseline.jsonl candidate.jsonl
"""

import argparse
import hashlib
import json
import math
import os
import platform
import random
import re
import sys
import time
import unicodedata
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
from uuid import UUID, uuid4


def finite_number(value, name, minimum=0):
    if (
        isinstance(value, bool)
        or not isinstance(value, (int, float))
        or not math.isfinite(value)
        or value < minimum
    ):
        raise ValueError(f"Invalid {name}: {value!r}")
    return value


SCORING = "artist-title-v1"
# Only strip explicit release labels. Keep live, remix, cover and feature credits.
RELEASE = r"(?:(?:\d{4} )?remaster(?:ed)?(?: \d{4})?|single version|album version)"
SUFFIX = re.compile(rf"(?:\({RELEASE}\)|\[{RELEASE}\]| [-\u2013\u2014] {RELEASE})$")


def normalize(value):
    text = unicodedata.normalize("NFC", value or "").casefold().replace("\u2019", "'")
    return " ".join(text.split())


def song_title(value):
    title = normalize(value)
    while match := SUFFIX.search(title):
        title = title[:match.start()].rstrip()
    return title


def classify(sample, track):
    expected = sample["expected_track_id"]
    if track is None:
        return "no_match" if expected else "correct_rejection"
    actual = str(UUID(track["id"]))
    if not expected:
        return "false_positive"
    if actual == expected:
        return "correct_match"
    artist = normalize(sample.get("artist"))
    title = song_title(sample.get("title"))
    if (artist and title and artist == normalize(track.get("artist"))
            and title == song_title(track.get("title"))):
        return "alternate_edition"
    return "wrong_match"


def load_dataset(root):
    root = root.resolve()
    samples = []
    digest = hashlib.sha256()
    for manifest in sorted(root.rglob("samples.jsonl")):
        if not manifest.resolve().is_relative_to(root):
            raise ValueError("Manifest must be inside the dataset")
        digest.update(manifest.relative_to(root).as_posix().encode())
        digest.update(manifest.read_bytes())
        tracks = {}
        catalog = manifest.with_name("tracks.jsonl")
        if catalog.exists():
            if not catalog.resolve().is_relative_to(root):
                raise ValueError("Track manifest must be inside the dataset")
            digest.update(catalog.read_bytes())
            for record in catalog.read_text(encoding="utf-8-sig").splitlines():
                if record.strip():
                    track = json.loads(record)
                    if track["track_id"] in tracks:
                        raise ValueError(f"Duplicate track ID in {catalog}")
                    tracks[track["track_id"]] = track
        for line in manifest.read_text(encoding="utf-8-sig").splitlines():
            if not line.strip():
                continue
            sample = json.loads(line)
            if not isinstance(sample, dict):
                raise TypeError(f"Manifest rows must be objects: {manifest}")
            if "file" in sample and "sample_audio" not in sample:
                track = tracks[sample["track_id"]]
                negative = sample["expected"]["match"] is False
                sample.update(
                    sample_audio=sample["file"],
                    expected_track_id=None if negative else track.get("hashtune_track_id"),
                    expected_no_match=negative,
                    artist=track.get("artist"),
                    title=track.get("title"),
                    source_start_ms=sample.get("offset_ms"),
                )
            name = sample.get("sample_audio")
            if not isinstance(name, str) or not name:
                raise ValueError(f"Missing sample_audio in {manifest}")
            audio = (manifest.parent / name).resolve()
            if (
                not audio.is_relative_to(root)
                or not audio.is_file()
                or audio.suffix.lower() != ".wav"
            ):
                raise ValueError(f"Sample must be a WAV inside the dataset: {name}")
            expected = sample.get("expected_track_id")
            negative = sample.get("expected_no_match") is True
            if expected:
                if not isinstance(expected, str):
                    raise ValueError("expected_track_id must be a UUID string")
                expected = str(UUID(expected))
            if bool(expected) == negative:
                raise ValueError(
                    f"Provide expected_track_id OR explicit expected_no_match=true: {audio.name}"
                )
            finite_number(sample.get("duration_ms"), "duration_ms", 1)
            if sample.get("source_start_ms") is not None:
                finite_number(sample["source_start_ms"], "source_start_ms")
            if sample.get("snr_db") is not None:
                finite_number(sample["snr_db"], "snr_db", -200)
            checksum = hashlib.sha256(audio.read_bytes()).hexdigest()
            relative = audio.relative_to(root).as_posix()
            digest.update(relative.encode())
            digest.update(checksum.encode())
            samples.append(
                dict(
                    sample,
                    expected_track_id=expected,
                    path=relative,
                    checksum=checksum,
                    absolute=audio,
                )
            )
    if not samples:
        raise ValueError("No samples.jsonl with labelled WAV samples found")
    if len({sample["path"] for sample in samples}) != len(samples):
        raise ValueError("The same audio file occurs more than once in the manifests")
    return samples, digest.hexdigest()


def request_json(url, token=None, data=None, headers=None, timeout=60):
    request_headers = dict(headers or {})
    if token:
        request_headers["Authorization"] = "Bearer " + token

    class NoRedirect(HTTPRedirectHandler):
        def redirect_request(self, request, response, code, message, headers, new_url):
            raise ValueError("Benchmark API redirects are not allowed")

    with build_opener(NoRedirect).open(
        Request(url, data=data, headers=request_headers), timeout=timeout
    ) as response:
        return json.load(response)


def index_ready(context):
    return context["indexedTracks"] > 0 and context["indexProfiles"] == {
        context["profileId"]: context["indexedTracks"]
    }


def validate_context(context):
    if context["engine"] != "spectral" or context["revision"] in (None, "unknown", ""):
        raise ValueError(
            "Benchmark requires the spectral engine and a known build revision (BUILD_REVISION at build time)"
        )
    if context["busyJobs"]:
        raise ValueError(
            "Indexing is still running or pending; wait for a stable catalog"
        )
    if not index_ready(context):
        raise ValueError(
            "Index is empty, legacy, unfinished or incompatible with current fingerprint parameters; reindex from source audio"
        )


def recognize(base, token, sample, timeout):
    boundary = uuid4().hex
    trace_id = uuid4().hex
    wav = sample["absolute"].read_bytes()
    if "checksum" in sample and hashlib.sha256(wav).hexdigest() != sample["checksum"]:
        raise ValueError("Audio changed after loading the dataset")
    body = (
        (
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="sample.wav"\r\n'
            "Content-Type: audio/wav\r\n\r\n"
        ).encode()
        + wav
        + f"\r\n--{boundary}--\r\n".encode()
    )
    row = {key: value for key, value in sample.items() if key != "absolute"}
    row.update(trace_id=trace_id, started_at_ns=time.time_ns())
    start = time.perf_counter_ns()
    try:
        payload = request_json(
            base + "/api/v1/admin/benchmark-recognitions",
            token,
            body,
            {
                "Content-Type": "multipart/form-data; boundary=" + boundary,
                "traceparent": f"00-{trace_id}-{uuid4().hex[:16]}-01",
            },
            timeout,
        )
        status = payload["status"]
        if status not in ("MATCHED", "NO_MATCH"):
            raise ValueError(f"Unexpected recognition status: {status}")
        track = payload["track"] if status == "MATCHED" else None
        if status == "MATCHED" and not isinstance(track, dict):
            raise ValueError("Missing matched track")
        outcome = classify(sample, track)
        row.update(outcome=outcome, response=payload)
        if (
            outcome == "correct_match"
            and sample.get("source_start_ms") is not None
            and payload.get("matchedAtMs") is not None
        ):
            row["offset_error_ms"] = abs(
                finite_number(payload["matchedAtMs"], "matchedAtMs", -1e12)
                - sample["source_start_ms"]
            )
    except HTTPError as error:
        row.update(
            outcome="error",
            http_status=error.code,
            error=error.read(4096).decode("utf-8", errors="replace"),
        )
    except (OSError, ValueError, KeyError, TypeError) as error:
        row.update(outcome="error", error=str(error),
                   timeout=isinstance(getattr(error, "reason", error), TimeoutError))
    row["latency_ms"] = (time.perf_counter_ns() - start) / 1e6
    return row


def percentile(values, probability):
    if not values:
        return None
    values = sorted(values)
    position = (len(values) - 1) * probability
    lower = math.floor(position)
    upper = math.ceil(position)
    return values[lower] + (values[upper] - values[lower]) * (position - lower)


def summarize(rows):
    counts = Counter(row["outcome"] for row in rows)
    positive = sum(bool(row["expected_track_id"]) for row in rows)
    negative = len(rows) - positive
    songs = counts["correct_match"] + counts["alternate_edition"]
    latencies = [row["latency_ms"] for row in rows if row["outcome"] != "error"]
    offsets = [row["offset_error_ms"] for row in rows if "offset_error_ms" in row]
    return {
        "samples": len(rows),
        "scoring": SCORING,
        "song_accuracy": songs / positive if positive else None,
        "exact_track_accuracy": counts["correct_match"] / positive if positive else None,
        "accuracy": (songs + counts["correct_rejection"]) / len(rows) if rows else None,
        "false_negative_rate": counts["no_match"] / positive if positive else None,
        "wrong_match_rate": counts["wrong_match"] / positive if positive else None,
        "outcomes": dict(counts),
        "errors": counts["error"],
        "timeouts": sum(bool(r.get("timeout")) for r in rows),
        "positive_accuracy": songs / positive if positive else None,
        "negative_false_positive_rate": counts["false_positive"] / negative
        if negative
        else None,
        "latency_ms": {
            "p50": percentile(latencies, 0.5),
            "p95": percentile(latencies, 0.95),
            "p99": percentile(latencies, 0.99),
        },
        "offset_error_ms": {
            "count": len(offsets),
            "p50": percentile(offsets, 0.5),
            "p95": percentile(offsets, 0.95),
        },
    }


def collect_diagnostics(rows, grafana, wait):
    deadline = time.monotonic() + wait
    collected = 0
    pending = list(rows)
    while pending:
        missing = []
        for row in pending:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return collected
            query = (
                '{service_name="hashtune-backend"} | json | traceId = "'
                + row["trace_id"]
                + '"'
            )
            try:
                data = request_json(
                    grafana.rstrip("/")
                    + "/api/datasources/proxy/uid/loki/loki/api/v1/query_range?"
                    + urlencode(
                        {"query": query, "start": row["started_at_ns"], "limit": 200}
                    ),
                    timeout=remaining,
                )
                logs = [
                    json.loads(value[1])
                    for stream in data["data"]["result"]
                    for value in stream["values"]
                ]
                benchmark = next(
                    (
                        log
                        for log in logs
                        if log.get("event") == "recognition.benchmark"
                    ),
                    None,
                )
                if (
                    benchmark
                    or row["outcome"] == "error"
                    and any(log.get("outcome") == "error" for log in logs)
                ):
                    row["candidates"] = next(
                        (log["candidates"] for log in logs if log.get("event") == "recognition.candidates"), []
                    )
                    row["stages_ms"] = {
                        log["operation"] + "." + log["stage"]: log["duration_ms"]
                        for log in logs
                        if log.get("event") == "pipeline.stage"
                    }
                    row["engine"] = {
                        key: value
                        for key, value in (benchmark or {}).items()
                        if key
                        in (
                            "fingerprint_count",
                            "distinct_hash_count",
                            "db_rows_fetched",
                            "decode_ms",
                            "fingerprint_ms",
                            "lookup_ms",
                            "match_ms",
                            "engine_total_ms",
                        )
                    }
                    collected += 1
                else:
                    missing.append(row)
            except (OSError, ValueError, KeyError):
                missing.append(row)
        remaining = deadline - time.monotonic()
        if not missing or remaining <= 0:
            break
        pending = missing
        time.sleep(min(2, remaining))
    return collected


def write_json(output, value):
    output.write(json.dumps(value, ensure_ascii=False, allow_nan=False) + "\n")
    output.flush()


def run(args):
    parsed = urlsplit(args.backend)
    if (
        parsed.scheme not in ("http", "https")
        or "@" in parsed.netloc
        or parsed.query
        or parsed.fragment
    ):
        raise ValueError("Provide an HTTP(S) backend URL without embedded credentials")
    if args.repeat < 1 or args.warmup < 0 or args.concurrency < 1 or args.timeout <= 0:
        raise ValueError(
            "repeat/concurrency/timeout must be positive; warmup cannot be negative"
        )
    finite_number(args.timeout, "timeout", 0.001)
    finite_number(args.diagnostics_wait, "diagnostics_wait")
    token = os.environ.get("HASHTUNE_ADMIN_TOKEN")
    if not token:
        raise ValueError("Set HASHTUNE_ADMIN_TOKEN to an administrator JWT")
    base = args.backend.rstrip("/")
    samples, dataset_id = load_dataset(args.dataset)
    before = request_json(base + "/api/v1/admin/benchmark-context", token)
    validate_context(before)
    workload = {
        "seed": args.seed,
        "repeat": args.repeat,
        "warmup": args.warmup,
        "concurrency": args.concurrency,
    }
    order = samples * args.repeat
    random.Random(args.seed).shuffle(order)
    header = {
        "type": "run",
        "schema_version": 1,
        "run_id": str(uuid4()),
        "label": args.label,
        "created_at": datetime.now(timezone.utc).isoformat(),
        "environment": args.environment,
        "client": {
            "python": platform.python_version(),
            "platform": platform.platform(),
        },
        "dataset_id": dataset_id,
        "workload": workload,
        "context": before,
    }
    with args.output.open("x", encoding="utf-8") as output:
        write_json(output, header)
        for index in range(args.warmup):
            row = recognize(base, token, order[index % len(order)], args.timeout)
            write_json(output, dict(row, type="warmup"))
            if row["outcome"] == "error":
                raise RuntimeError(
                    "Warm-up request failed; incomplete report retained. Check auth, quotas and backend logs"
                )
        resources_start = request_json(base + "/api/v1/admin/benchmark-context", token)[
            "resources"
        ]
        start = time.perf_counter()
        with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
            rows = []
            for index, row in enumerate(
                pool.map(
                    lambda sample: recognize(base, token, sample, args.timeout), order
                )
            ):
                row.update(type="sample", sequence=index)
                write_json(output, row)
                rows.append(row)
        wall_seconds = time.perf_counter() - start
        after = request_json(base + "/api/v1/admin/benchmark-context", token)
        stable = (
            all(
                before[key] == after[key]
                for key in (
                    "revision",
                    "profileId",
                    "matching",
                    "catalogId",
                    "indexId",
                    "runtime",
                    "telemetryEnabled",
                )
            )
            and after["busyJobs"] == 0
            and index_ready(after)
            and before["resources"]["processStartedAt"]
            == after["resources"]["processStartedAt"]
        )
        diagnostics = (
            collect_diagnostics(rows, args.grafana, args.diagnostics_wait)
            if args.grafana
            else 0
        )
        if args.grafana:
            for row in rows:
                if "stages_ms" in row:
                    write_json(
                        output,
                        {
                            "type": "diagnostics",
                            "sequence": row["sequence"],
                            "stages_ms": row["stages_ms"],
                            "engine": row["engine"],
                            "candidates": row["candidates"],
                        },
                    )
        groups = defaultdict(list)
        for row in rows:
            snr = row.get("snr_db")
            key = f"{row.get('kind', 'unknown')} / {row['duration_ms']}ms / {row.get('noise_color', 'none')} / SNR {math.floor(snr / 5) * 5 if snr is not None else 'n/a'}"
            groups[row.get("preset") or key].append(row)
        summary = dict(
            summarize(rows),
            type="summary",
            stable_context=stable,
            valid=stable and not any(row["outcome"] == "error" for row in rows),
            wall_seconds=wall_seconds,
            requests_per_second=len(rows) / wall_seconds,
            diagnostics_samples=diagnostics,
            resources={
                "cpu_ms": (
                    after["resources"]["processCpuNanos"]
                    - resources_start["processCpuNanos"]
                )
                / 1e6
                if resources_start["processCpuNanos"] >= 0
                else None,
                "gc_ms": after["resources"]["gcMillis"] - resources_start["gcMillis"],
                "heap_before_bytes": resources_start["heapUsedBytes"],
                "heap_after_bytes": after["resources"]["heapUsedBytes"],
            },
            groups={key: summarize(value) for key, value in groups.items()},
        )
        write_json(output, summary)
    print(json.dumps(summary, indent=2))
    return 0 if summary["valid"] else 1


def read_report(path):
    rows = [
        json.loads(line)
        for line in path.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    if (
        not rows
        or rows[0].get("type") != "run"
        or rows[0].get("schema_version") != 1
        or rows[-1].get("type") != "summary"
        or not rows[-1].get("valid")
    ):
        raise ValueError(f"Incomplete or invalid benchmark: {path}")
    return rows[0], rows[-1]


def compare(baseline, candidate):
    before, a = read_report(baseline)
    after, b = read_report(candidate)
    if a.get("scoring") != b.get("scoring"):
        raise ValueError("Incomparable benchmarks: different scoring rules")
    for key in ("dataset_id", "workload", "environment", "client"):
        if before[key] != after[key]:
            raise ValueError(f"Incomparable benchmarks: different {key}")
    for key in ("catalogId", "runtime"):
        if before["context"][key] != after["context"][key]:
            raise ValueError(f"Incomparable benchmarks: different server {key}")
    ratios = {
        key: b["latency_ms"][key] / a["latency_ms"][key]
        if a["latency_ms"][key]
        else None
        for key in ("p50", "p95", "p99")
    }
    return {
        "baseline": before["label"],
        "candidate": after["label"],
        "latency_ratio": ratios,
        "quality": {
            metric: {"baseline": a.get(metric), "candidate": b.get(metric)}
            for metric in ("song_accuracy", "exact_track_accuracy", "accuracy", "false_negative_rate", "wrong_match_rate")
        },
        "resources": {"baseline": a.get("resources"), "candidate": b.get("resources")},
        "positive_accuracy": {
            "baseline": a["positive_accuracy"],
            "candidate": b["positive_accuracy"],
        },
        "negative_false_positive_rate": {
            "baseline": a["negative_false_positive_rate"],
            "candidate": b["negative_false_positive_rate"],
        },
        "fingerprint_rows": {
            "baseline": before["context"]["fingerprintRows"],
            "candidate": after["context"]["fingerprintRows"],
        },
        "configurations": {
            "baseline": before["context"],
            "candidate": after["context"],
        },
    }


def main(argv=None):
    if (argv or sys.argv[1:])[:1] == ["compare"]:
        parser = argparse.ArgumentParser(
            description="Compare valid, equivalent benchmark workloads"
        )
        parser.add_argument("baseline", type=Path)
        parser.add_argument("candidate", type=Path)
        args = parser.parse_args((argv or sys.argv[1:])[1:])
        print(json.dumps(compare(args.baseline, args.candidate), indent=2))
        return 0
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--dataset", type=Path, required=True)
    parser.add_argument(
        "--output",
        type=Path,
        required=True,
        help="New JSONL report; existing files are never overwritten",
    )
    parser.add_argument("--backend", default="http://localhost:8080")
    parser.add_argument("--label", required=True)
    parser.add_argument(
        "--environment",
        required=True,
        help="Hardware and load description; must match when comparing runs",
    )
    parser.add_argument("--seed", type=int, default=1729)
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--warmup", type=int, default=3)
    parser.add_argument("--concurrency", type=int, default=1)
    parser.add_argument("--timeout", type=float, default=60)
    parser.add_argument(
        "--grafana", help="Optional Grafana URL for per-sample stage diagnostics"
    )
    parser.add_argument("--diagnostics-wait", type=float, default=30)
    return run(parser.parse_args(argv))


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, TypeError, KeyError, RuntimeError) as failure:
        print(f"Benchmark failed: {failure}", file=sys.stderr)
        sys.exit(1)
