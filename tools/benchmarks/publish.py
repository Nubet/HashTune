"""Validate a completed matrix and archive the observations without audio or track metadata."""

import argparse
import csv
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED

from . import analyze, analyze_interference


def public_event(event):
    if event["type"] not in ("request", "warmup"):
        return event
    row = {k: event[k] for k in (
        "type", "trial", "phase", "batch", "sequence", "preset", "trace_id", "checksum",
        "expected_track_id", "expected_no_match", "source_start_ms", "duration_ms", "outcome",
        "offset_error_ms", "latency_ms", "started_at_ns"
    ) if k in event}
    if "path" in event:
        row["path"] = analyze.clip_id(event["path"])
    response = event["response"]
    row["response"] = {k: response.get(k) for k in ("status", "confidence", "matchedAtMs")}
    if response.get("track"):
        row["response"]["track"] = {"id": response["track"]["id"]}
    return row


def add_run(archive, path):
    with path.open(encoding="utf-8") as source, archive.open(path.name, "w") as target:
        for line in source:
            event = public_event(json.loads(line))
            target.write((json.dumps(event, separators=(",", ":"), allow_nan=False) + "\n").encode())
    return hashlib.sha256(path.read_bytes()).hexdigest()


def publish(source, output, sizes, workers):
    mixed = [source / f"{mode}-mixed.jsonl" for mode in ("postgres", "rocksdb")]
    headers = []
    for path in mixed:
        with path.open(encoding="utf-8") as file:
            headers.append(json.loads(file.readline()))
    analyze.require_storage_pair(headers)
    mixed_changes = analyze_interference.compare(*mixed)["changes"]
    output.mkdir(exist_ok=False)
    hashes, differences = {}, {}
    archive = output / "observations.zip"
    with ZipFile(archive, "x", ZIP_DEFLATED) as bundle, (output / "trials.csv").open("x", newline="") as file:
        writer = csv.writer(file, lineterminator="\n")
        writer.writerow(["storage", "tracks", "workers", "phase", "trial", "requests", "errors",
                         "timeouts", "requests_per_second", "p50_ms", "p95_ms", "p99_ms"])
        for size in sizes:
            for concurrency in workers:
                cell = f"{size}-{concurrency}"
                paths = [source / f"{mode}-{cell}.jsonl" for mode in ("postgres", "rocksdb")]
                runs = [analyze.load(p) for p in paths]
                comparison = analyze.compare(*runs)
                differences[cell] = comparison["changes"]
                for path, run in zip(paths, runs):
                    if (run[0]["context"]["indexedTracks"] != size or
                            run[0]["workload"]["workers"] != concurrency):
                        raise ValueError(f"Incorrect filename: {path}")
                    hashes[path.name] = add_run(bundle, path)
                    for phase in ("cold", "warm"):
                        for t in analyze.summarize(run, phase)["trials"]:
                            writer.writerow([run[0]["context"]["runtime"]["fingerprintStorage"], size,
                                             concurrency, phase, t["trial"], t["samples"], t["errors"],
                                             t["timeouts"], t["requests_per_second"],
                                             *(t["latency_ms"][k] for k in ("p50", "p95", "p99"))])
        differences["mixed"] = mixed_changes
        for path in mixed:
            hashes[path.name] = add_run(bundle, path)
    manifest = dict(original_sha256=hashes, archive_sha256=hashlib.sha256(archive.read_bytes()).hexdigest(),
                    changed_pairs=differences)
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--sizes", nargs="+", type=int, default=[100, 500, 1335])
    parser.add_argument("--workers", nargs="+", type=int, default=[1, 2, 4])
    args = parser.parse_args()
    publish(args.source, args.output, args.sizes, args.workers)
