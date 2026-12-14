"""Paired clean-clip probes with and without one active reindex job."""

import argparse
import hashlib
import json
import os
import random
import time
from pathlib import Path
from uuid import UUID

from . import recognition as api
from .paired import CONTEXT, STAGES, container_timings, inspect, signature


def wait_for(get_job, expected):
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        job = get_job()
        if job["status"] == expected:
            return job
        if job["status"] in ("COMPLETED", "FAILED"):
            raise RuntimeError(f"Expected {expected}, got {job['status']}")
        time.sleep(0.05)
    raise TimeoutError(f"Job did not reach {expected}")


def run(args):
    inspect(args.app)
    base = f"http://127.0.0.1:{args.port}"
    token = os.environ["HASHTUNE_ADMIN_TOKEN"]
    samples, digest = api.load_dataset(args.dataset)
    if any(s["expected_track_id"] == str(args.track) for s in samples):
        raise ValueError("Choose a background track outside the probe set")
    if args.trials < 2:
        raise ValueError("At least two trials required")
    metadata = json.loads(args.reference.open(encoding="utf-8").readline())

    def context():
        return api.request_json(base + CONTEXT, token)

    before = context()
    if signature(before) != metadata["context"]:
        raise ValueError("Use the matching idle catalog and build")

    def recognize(sample):
        return api.recognize(base, token, sample, 60)

    def start_job():
        job = api.request_json(f"{base}/api/v1/library/tracks/{args.track}/reindex", token, b"")
        url = f"{base}/api/v1/indexing-jobs/{UUID(job['id'])}"
        return lambda: api.request_json(url, token)

    with args.output.open("x", encoding="utf-8") as file:
        api.write_json(file, dict(type="run", schema="reindex-v1", context=before,
                                  reference=metadata, dataset_id=digest, track=str(args.track),
                                  source_sha256=args.checksum, trials=args.trials, seed=args.seed,
                                  runner=hashlib.sha256(Path(__file__).read_bytes()).hexdigest()))
        for sample in samples:
            row = recognize(sample)
            api.write_json(file, dict(row, type="warmup"))
            if row["outcome"] == "error":
                raise RuntimeError("Warm-up failed")
        for trial in range(args.trials):
            order = samples.copy()
            random.Random(args.seed + trial).shuffle(order)
            measured = []
            since = str(int(time.time()) - 2)
            for i, sample in enumerate(order):
                for mixed in ((i + trial) % 2 == 0, (i + trial) % 2 != 0):
                    if mixed:
                        start = time.perf_counter()
                        job = start_job()
                        active = wait_for(job, "PROCESSING")
                        api.write_json(file, dict(type="job", trial=trial, sequence=i, job=active))
                    row = recognize(sample)
                    row.update(type="request", phase="indexing" if mixed else "idle",
                               trial=trial, sequence=i)
                    api.write_json(file, row)
                    if row["outcome"] == "error":
                        raise RuntimeError("Recognition failed")
                    measured.append(row)
                    if mixed:
                        state = job()
                        done = wait_for(job, "COMPLETED")
                        api.write_json(file, dict(type="completed", trial=trial, sequence=i,
                                                 duration_s=time.perf_counter() - start,
                                                 still_processing=state["status"] == "PROCESSING",
                                                 job=done))
            container_timings(measured, args.app, since)
            for row in measured:
                engine = row.get("engine", {})
                api.write_json(file, dict(type="timing", trace_id=row["trace_id"], engine=engine))
                if not set(STAGES).issubset(engine):
                    raise RuntimeError("Missing stage timings")
            after = context()
            # A reindex changes indexed_at, which is part of indexId.
            if (signature(after) != dict(signature(before), indexId=after["indexId"])
                    or before["resources"]["processStartedAt"] != after["resources"]["processStartedAt"]):
                raise RuntimeError("Unexpected change to the catalog or server")
            api.write_json(file, dict(type="end", trial=trial, context=after))
        api.write_json(file, {"type": "complete"})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app", required=True)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--track", type=UUID, required=True)
    parser.add_argument("--checksum", required=True)
    parser.add_argument("--reference", type=Path, required=True)
    parser.add_argument("--dataset", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=1729)
    parser.add_argument("--trials", type=int, default=5)
    run(parser.parse_args())


if __name__ == "__main__":
    main()
