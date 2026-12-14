"""Validate and compare immutable paired HTTP observations offline."""

import argparse
import hashlib
import json
import re
import statistics
import warnings
from collections import defaultdict
from pathlib import Path

from . import recognition as api
from .paired import STAGES, signature


def key(row):
    return row["trial"], row["phase"], row["batch"], row["sequence"]


def load(path):
    with path.open(encoding="utf-8") as source:
        header, *events = (json.loads(line) for line in source)
    if (header["schema"] not in ("paired-http-v1", "paired-http-v2") or header["scoring"] != api.SCORING
            or not events or events[-1]["type"] != "complete"):
        raise ValueError(f"Incomplete or incompatible run: {path}")
    signature(header["context"])
    w = header["workload"]
    expected = {}
    for trial in range(w["trials"]):
        expected[trial, "cold", 0] = w["workers"]
        expected[trial, "warmup", 0] = w["samples"]
        for number in range(1, w["passes"] + 1):
            expected[trial, "warm", number] = w["samples"]
    rows, timings, durations = {}, {}, {}
    starts, ends = {}, {}
    db_starts, db_ends = {}, {}
    for event in events:
        if event["type"] in ("reset", "end"):
            processes = starts if event["type"] == "reset" else ends
            if event["trial"] in processes:
                raise ValueError("Duplicate process diagnostic")
            processes[event["trial"]] = event["resources"]["processStartedAt"]
            if "database_started_us" in event:
                value = event["database_started_us"]
                if type(value) is not int or value <= 0:
                    raise ValueError("Invalid database start time")
                database = db_starts if event["type"] == "reset" else db_ends
                database[event["trial"]] = value
        elif event["type"] == "request":
            if key(event) in rows or event["outcome"] == "error":
                raise ValueError("Duplicate or failed request")
            api.finite_number(event["latency_ms"], "latency")
            rows[key(event)] = event
        elif event["type"] == "timing":
            if event["trace_id"] in timings:
                raise ValueError("Duplicate trace")
            timings[event["trace_id"]] = event["engine"]
        elif event["type"] == "batch":
            batch = event["trial"], event["phase"], event["batch"]
            if batch in durations or expected.get(batch) != event["count"]:
                raise ValueError("Unexpected batch")
            durations[batch] = api.finite_number(event["seconds"], "seconds", 1e-12)
    if (starts != ends or set(starts) != set(range(w["trials"]))
            or len(set(starts.values())) != w["trials"]):
        raise ValueError("Unverified process reset or unexpected restart")
    if header["schema"] == "paired-http-v1" and not db_starts and not db_ends:
        warnings.warn("Historical v1 run lacks database restart diagnostics", RuntimeWarning)
    elif db_starts != db_ends or db_starts.keys() != starts.keys() or len(set(db_starts.values())) != w["trials"]:
        raise ValueError("Unverified database reset or unexpected restart")
    if durations.keys() != expected.keys() or rows.keys() != {
        (*batch, i) for batch, count in expected.items() for i in range(count)
    }:
        raise ValueError("Missing or unexpected observations")
    for row in rows.values():
        if row["phase"] != "warmup":
            engine = timings.pop(row["trace_id"], {})
            row["engine"] = {k: api.finite_number(engine.get(k), k) for k in STAGES}
    if timings:
        raise ValueError("Unmatched timings")
    return header, rows, durations


def distribution(values):
    return {f"p{p}": api.percentile(values, p / 100) for p in (50, 95, 99)}


def spread(values):
    mean = statistics.mean(values)
    deviation = statistics.stdev(values) if len(values) > 1 else None
    return dict(mean=mean, minimum=min(values), maximum=max(values), sample_sd=deviation,
                cv=deviation / mean if mean and deviation is not None else None)


def summarize(run, phase):
    header, rows, durations = run
    measured = [r for r in rows.values() if r["phase"] == phase]
    groups = defaultdict(list)
    for row in measured:
        groups[row.get("preset") or "unlabelled"].append(row)
    trials = []
    for trial in range(header["workload"]["trials"]):
        subset = [r for r in measured if r["trial"] == trial]
        seconds = sum(t for (i, p, _), t in durations.items() if i == trial and p == phase)
        trials.append(dict(trial=trial, requests_per_second=len(subset) / seconds,
                           **api.summarize(subset)))
    seconds = sum(t for (_, p, _), t in durations.items() if p == phase)
    return dict(**api.summarize(measured), trials=trials, requests_per_second=len(measured) / seconds,
                across_trials=dict(p95_ms=spread([t["latency_ms"]["p95"] for t in trials]),
                                   requests_per_second=spread([t["requests_per_second"] for t in trials])),
                unique_clips=len({r["checksum"] for r in measured}),
                presets={name: api.summarize(group) for name, group in groups.items()},
                engine={k: distribution([r["engine"][k] for r in measured]) for k in STAGES})


def comparable(header):
    context = dict(header["context"])
    context.pop("revision")
    runtime = context.pop("runtime").copy()
    runtime.pop("fingerprintStorage")
    return context, runtime, header["runner"], header["dataset_id"], header["client"], header["workload"], header["environment"]


def clip_id(path):
    # Preserve IDs when analyzing a published archive again.
    if re.fullmatch(r"clip-[0-9a-f]{64}", path):
        return path
    return "clip-" + hashlib.sha256(path.encode("utf-8")).hexdigest()


def result(row):
    payload = row["response"]
    return [row["outcome"], (payload.get("track") or {}).get("id"), payload.get("matchedAtMs")]


def require_storage_pair(headers):
    modes = [h["context"]["runtime"]["fingerprintStorage"].lower() for h in headers]
    if modes != ["postgres", "rocksdb"]:
        raise ValueError("Expected PostgreSQL baseline and RocksDB candidate")


def compare(before, after):
    if comparable(before[0]) != comparable(after[0]):
        raise ValueError("Different input, index, runtime, environment or workload")
    require_storage_pair((before[0], after[0]))
    changes = []
    for position, left in before[1].items():
        right = after[1][position]
        if any(left.get(k) != right.get(k) for k in ("path", "checksum", "expected_track_id", "source_start_ms")):
            raise ValueError("Unpaired input or different request order")
        if left["phase"] == "warmup":
            continue
        if result(left) != result(right):
            changes.append(dict(position=position, path=clip_id(left["path"]), before=result(left), after=result(right)))
    report = {"baseline": before[0], "candidate": after[0], "changes": changes, "parity": not changes}
    for phase in ("cold", "warm"):
        a, b = summarize(before, phase), summarize(after, phase)
        report[phase] = dict(baseline=a, candidate=b, latency_ratio={
            k: b["latency_ms"][k] / value if value else None for k, value in a["latency_ms"].items()
        })
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path, nargs="?")
    args = parser.parse_args()
    baseline = load(args.baseline)
    if args.candidate:
        result = compare(baseline, load(args.candidate))
    else:
        result = {"run": baseline[0], **{p: summarize(baseline, p) for p in ("cold", "warm")}}
    print(json.dumps(result, indent=2, allow_nan=False))
    return 0 if result.get("parity", True) else 1


if __name__ == "__main__":
    raise SystemExit(main())
