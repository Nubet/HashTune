"""Create nested catalog selections for the recognition benchmark."""

import argparse
import csv
import hashlib
import json
from pathlib import Path
from uuid import UUID

from .recognition import load_dataset


def select(rows, samples, size):
    tracks = {str(UUID(r["id"])): r for r in rows}
    required = {s["expected_track_id"] for s in samples if s["expected_track_id"]}
    if len(tracks) != len(rows) or not required.issubset(tracks):
        raise ValueError("Duplicate ID or missing positive source in catalog")
    if not max(1, len(required)) <= size <= len(tracks):
        raise ValueError("Catalog size must include all positive sources")
    ids = sorted(sorted(tracks, key=lambda uid: (uid not in required, uid))[:size])
    catalog = "".join(f"{uid}|{tracks[uid]['checksum']}\n" for uid in ids)
    return {
        "catalogId": hashlib.sha256(catalog.encode()).hexdigest(),
        "indexedTracks": size,
        "fingerprintRows": sum(int(tracks[uid]["fingerprint_count"]) for uid in ids),
        "ids": ids,
    }


def export_sql(plan):
    """Run with psql in a new private directory on the snapshot host."""
    ids = ",".join(f"('{UUID(uid)}')" for uid in plan["ids"])
    yield r"\set ON_ERROR_STOP on"
    yield "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;"
    for table, field in (("tracks", "id"), ("fingerprint_index_metadata", "track_id"),
                         ("audio_fingerprints", "track_id")):
        query = f"SELECT * FROM {table} WHERE {field} IN ({ids})"
        yield f"\\copy ({query}) TO '{table}.bin' WITH (FORMAT binary)"
    yield "COMMIT;"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("catalog", type=Path)
    parser.add_argument("dataset", type=Path)
    parser.add_argument("size", type=int)
    parser.add_argument("output", type=Path)
    parser.add_argument("--export-sql", type=Path)
    args = parser.parse_args()
    samples, digest = load_dataset(args.dataset)
    with args.catalog.open(encoding="utf-8-sig", newline="") as source:
        plan = select(list(csv.DictReader(source)), samples, args.size)
    plan["dataset_id"] = digest
    with args.output.open("x", encoding="utf-8") as output:
        json.dump(plan, output, indent=2)
    if args.export_sql:
        with args.export_sql.open("x", encoding="utf-8") as script:
            print(*export_sql(plan), sep="\n", file=script)


if __name__ == "__main__":
    main()
