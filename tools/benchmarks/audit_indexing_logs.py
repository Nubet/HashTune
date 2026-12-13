"""Validate per-attempt indexing diagnostics against a PostgreSQL count export.

Counts is a JSON object mapping track UUIDs to committed fingerprint row counts.
Logs must be JSONL from one controlled test run, with pipeline DEBUG enabled.
"""

import argparse
import json
from collections import defaultdict
from pathlib import Path


def audit(events, counts):
    attempts = defaultdict(list)
    for event in events:
        if event.get("execution_id") and event.get("attempt"):
            attempts[(event["execution_id"], str(event["attempt"]))].append(event)
    results = []
    for (execution, attempt), entries in attempts.items():
        completed = [e for e in entries if e.get("event") == "indexing.completed"]
        if not completed:
            if any(e.get("event") == "indexing.started" for e in entries) and not any(
                e.get("event") in ("indexing.failed", "indexing.retry_scheduled", "indexing.aborted")
                for e in entries
            ):
                results.append(dict(execution_id=execution, attempt=attempt,
                                    errors=["started attempt has no terminal event"]))
            continue
        end = completed[0]
        generated = [e for e in entries if e.get("event") == "fingerprint.generated"]
        stages = {
            e["operation"] + "." + e["stage"]: e["duration_ms"]
            for e in entries if e.get("event") == "pipeline.stage"
        }
        errors = []
        if len(completed) != 1:
            errors.append("duplicate completion")
        if sum(e.get("event") == "indexing.started" for e in entries) != 1:
            errors.append("missing or duplicate start")
        if len(generated) != 1:
            errors.append("missing or duplicate generation diagnostics")
        for field in ("audio_duration_ms", "fingerprint_count", "processing_duration_ms", "queue_duration_ms"):
            if end.get(field) is None or end[field] < 0:
                errors.append("missing or invalid " + field)
        expected = counts.get(end.get("track_id"))
        if expected is None or end.get("fingerprint_count") != expected:
            errors.append("completion count differs from database")
        if generated and generated[0].get("fingerprint_count") != expected:
            errors.append("generated count differs from database")
        for stage in ("index.decode", "index.fft", "index.peaks", "index.encoding", "index.fingerprint_write"):
            if stage not in stages:
                errors.append("missing stage " + stage)
        if any(value < 0 for value in stages.values()):
            errors.append("negative stage duration")
        results.append(dict(execution_id=execution, attempt=attempt, track_id=end.get("track_id"),
                            fingerprint_count=end.get("fingerprint_count"),
                            peak_count=generated[0].get("peak_count") if generated else None,
                            duration_ms=end.get("processing_duration_ms"),
                            queue_ms=end.get("queue_duration_ms"), stages_ms=stages, errors=errors))
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", type=Path)
    parser.add_argument("counts", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    events = [json.loads(line) for line in args.logs.read_text(encoding="utf-8-sig").splitlines() if line.strip()]
    results = audit(events, json.loads(args.counts.read_text(encoding="utf-8-sig")))
    args.output.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
    failures = sum(bool(row["errors"]) for row in results)
    print(f"Audited {len(results)} completed attempts, {failures} failed checks")
    return int(not results or failures > 0)


if __name__ == "__main__":
    raise SystemExit(main())
