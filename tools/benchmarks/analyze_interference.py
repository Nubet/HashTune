"""Compare single-client probes during verified reindexing and idle control probes."""

import argparse
import json
from pathlib import Path

from . import recognition as api
from .analyze import comparable, distribution, result, spread
from .paired import STAGES


def read(path):
    with path.open(encoding="utf-8") as source:
        header, *events = (json.loads(line) for line in source)
    if header["schema"] != "reindex-v1" or events[-1]["type"] != "complete":
        raise ValueError("Incomplete reindex study")
    timings = {r["trace_id"]: r["engine"] for r in events if r["type"] == "timing"}
    samples = [e for e in events if e["type"] == "warmup"]
    keys = {(t, i) for t in range(header["trials"]) for i in range(len(samples))}
    if not keys or any(s["outcome"] == "error" for s in samples):
        raise ValueError("Invalid warm-up")
    groups = {"idle": {}, "indexing": {}}
    started, completed = {}, {}
    for row in events:
        if row["type"] not in ("request", "job", "completed"):
            continue
        key = row["trial"], row["sequence"]
        if row["type"] == "request":
            group = groups[row["phase"]]
            if row["outcome"] == "error":
                raise ValueError("Failed probe")
            row["engine"] = timings.pop(row["trace_id"])
        else:
            group = started if row["type"] == "job" else completed
            status = "PROCESSING" if group is started else "COMPLETED"
            if row["job"]["status"] != status or row["job"]["trackId"] != header["track"]:
                raise ValueError("Unexpected job")
        if key in group:
            raise ValueError("Repeated observation")
        group[key] = row
    if timings or any(g.keys() != keys for g in [started, completed, *groups.values()]):
        raise ValueError("Unpaired data")
    for pos in keys:
        if (started[pos]["job"]["id"] != completed[pos]["job"]["id"]
                or groups["idle"][pos]["checksum"] != groups["indexing"][pos]["checksum"]):
            raise ValueError("Unpaired job or clip")
    summary = dict(jobs=len(keys), active_at_response=sum(r["still_processing"] for r in completed.values()),
                   job_ms=distribution([r["duration_s"] * 1000 for r in completed.values()]))
    for name, group in groups.items():
        rows = list(group.values())
        trial_stats = [api.summarize([r for r in rows if r["trial"] == t]) for t in range(header["trials"])]
        summary[name] = dict(**api.summarize(rows), trials=trial_stats,
                             p95_ms_spread=spread([r["latency_ms"]["p95"] for r in trial_stats]),
                             engine={k: distribution([r["engine"][k] for r in rows]) for k in STAGES})
    summary["p95_ratio"] = summary["indexing"]["latency_ms"]["p95"] / summary["idle"]["latency_ms"]["p95"]
    return header, groups, summary


def compare(before, after):
    left, a, baseline = read(before)
    right, b, candidate = read(after)
    if (comparable(left["reference"]) != comparable(right["reference"])
            or any(left[k] != right[k] for k in ("runner", "dataset_id", "track", "source_sha256", "trials", "seed"))):
        raise ValueError("Different mixed workloads")
    changes = []
    for phase in a:
        if a[phase].keys() != b[phase].keys():
            raise ValueError("Unpaired observations")
        for key, row in a[phase].items():
            other = b[phase][key]
            if row["checksum"] != other["checksum"]:
                raise ValueError("Changed probe order")
            if result(row) != result(other):
                changes.append([phase, key, result(row), result(other)])
    return dict(baseline=baseline, candidate=candidate, changes=changes, parity=not changes)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    report = compare(args.baseline, args.candidate)
    print(json.dumps(report, indent=2))
    raise SystemExit(0 if report["parity"] else 1)
