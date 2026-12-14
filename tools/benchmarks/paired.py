"""Collect paired cold and warm HTTP observations on an isolated Docker stack."""

import argparse
import hashlib
import json
import os
import platform
import random
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

from . import recognition as api

CONTEXT = "/api/v1/admin/benchmark-context"
STAGES = ("decode_ms", "fingerprint_ms", "lookup_ms", "match_ms", "engine_total_ms")
CATALOG = ("catalogId", "indexedTracks", "fingerprintRows")


def container_timings(rows, app, since):
    """Read structured logs outside the timed interval, matching exact trace IDs."""
    pending = {row["trace_id"]: row for row in rows}
    logs = subprocess.check_output(["docker", "logs", "--since", since, app],
                                   stderr=subprocess.STDOUT, timeout=120)
    for line in logs.splitlines():
        if b'recognition.benchmark' not in line:
            continue
        event = json.loads(line)
        if event.get("event") == "recognition.benchmark":
            row = pending.pop(event.get("traceId"), None)
            if row is not None:
                row["engine"] = {k: event[k] for k in STAGES}


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=120).strip()


def inspect(name):
    container = json.loads(docker("inspect", "--type", "container", "--", name))[0]
    if (container["Config"].get("Labels") or {}).get("hashtune.benchmark") != "isolated":
        raise ValueError(f"{name} must be a dedicated benchmark container")
    return container


def database_start(db):
    container = inspect(db)
    return int(docker("exec", container["Id"], "sh", "-c",
                      'exec psql -XAt -U "${POSTGRES_USER:-postgres}" -d postgres '
                      '-c "SELECT (extract(epoch FROM pg_postmaster_start_time()) * 1000000)::bigint"'))


def reset(app, db, context, previous):
    # Restart only explicitly labelled containers. Pin IDs before changing anything.
    backend, database = inspect(app), inspect(db)
    if backend["Id"] == database["Id"]:
        raise ValueError("Expected separate application and database containers")
    docker("restart", database["Id"])
    docker("restart", backend["Id"])
    for container in (database, backend):
        if inspect(container["Id"])["State"]["StartedAt"] == container["State"]["StartedAt"]:
            raise RuntimeError("Docker restart did not change the process start time")
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        try:
            current = context()
            if current["resources"]["processStartedAt"] != previous["resources"]["processStartedAt"]:
                return current
        except OSError:
            pass
        time.sleep(1)
    raise RuntimeError("New application process was not ready after reset")


def signature(context):
    api.validate_context(context)
    if not context["telemetryEnabled"]:
        raise ValueError("Stage telemetry must be enabled")
    return {k: v for k, v in context.items() if k != "resources"}


def schedule(samples, seed, trial, workers, passes):
    # Cold waves rotate through a fixed permutation; warm passes use all clips.
    permutation = list(samples)
    random.Random(seed).shuffle(permutation)
    yield "cold", 0, [permutation[(trial * workers + i) % len(samples)] for i in range(workers)]
    for number in range(passes + 1):
        order = list(samples)
        random.Random(f"{seed}/{trial}/{number}").shuffle(order)
        yield "warmup" if number == 0 else "warm", number, order


def collect(args):
    url = urlsplit(args.backend)
    if url.scheme != "http" or url.hostname not in ("localhost", "127.0.0.1") or url.username or url.query or url.fragment:
        raise ValueError("Use an isolated local HTTP backend")
    samples, digest = api.load_dataset(args.dataset)
    plan = json.loads(args.plan.read_text(encoding="utf-8"))
    environment = json.loads(args.environment.read_text(encoding="utf-8"))
    if not isinstance(environment, dict) or not environment or digest != plan["dataset_id"]:
        raise ValueError("Missing environment or changed dataset")
    if min(args.trials, args.passes) < 2 or not 1 <= args.workers <= len(samples):
        raise ValueError("Need at least two trials and passes, and one clip per worker")
    token = os.environ["HASHTUNE_ADMIN_TOKEN"]
    base = args.backend.rstrip("/")

    def context():
        return api.request_json(base + CONTEXT, token, timeout=10)

    previous = context()
    fixed = signature(previous)
    if any(fixed[k] != plan[k] for k in CATALOG):
        raise ValueError("Server does not match the catalog selection")
    storage = fixed["runtime"]["fingerprintStorage"].lower()
    if storage != args.storage:
        raise ValueError("Wrong storage mode")
    workload = dict(seed=args.seed, workers=args.workers, trials=args.trials,
                    passes=args.passes, samples=len(samples), timeout=60, reset="docker-restart-v1")
    workload["timings"] = "loki" if args.grafana else "docker"
    runner = hashlib.sha256(Path(__file__).read_bytes() + Path(api.__file__).read_bytes()).hexdigest()
    header = dict(type="run", schema="paired-http-v2", context=fixed, dataset_id=digest, runner=runner,
                  environment=environment, scoring=api.SCORING, workload=workload,
                  client=[platform.platform(), platform.python_version()],
                  started=datetime.now(timezone.utc).isoformat())
    with args.output.open("x", encoding="utf-8") as output:
        api.write_json(output, header)
        for trial in range(args.trials):
            current = reset(args.app, args.db, context, previous)
            if signature(current) != fixed:
                raise RuntimeError("Context changed on restart")
            db_start = database_start(args.db)
            api.write_json(output, dict(type="reset", trial=trial, resources=current["resources"],
                                        database_started_us=db_start))
            measured = []
            with ThreadPoolExecutor(args.workers) as pool:
                for phase, number, order in schedule(samples, args.seed, trial, args.workers, args.passes):
                    start = time.perf_counter()
                    rows = list(pool.map(lambda s: api.recognize(base, token, s, 60), order))
                    elapsed = time.perf_counter() - start
                    for i, row in enumerate(rows):
                        row.update(type="request", trial=trial, phase=phase, batch=number, sequence=i)
                        api.write_json(output, row)
                    api.write_json(output, dict(type="batch", phase=phase, trial=trial,
                                                batch=number, seconds=elapsed, count=len(rows)))
                    if any(r["outcome"] == "error" for r in rows):
                        raise RuntimeError("Request error; partial observations retained")
                    if phase != "warmup":
                        measured.extend(rows)
            previous = context()
            if (signature(previous) != fixed or
                    previous["resources"]["processStartedAt"] != current["resources"]["processStartedAt"]):
                raise RuntimeError("Catalog or application changed during trial")
            if args.grafana:
                api.collect_diagnostics(measured, args.grafana, args.wait)
            else:
                since = str(current["resources"]["processStartedAt"] // 1000)
                container_timings(measured, args.app, since)
            for row in measured:
                api.write_json(output, dict(type="timing", trace_id=row["trace_id"],
                                            engine=row.get("engine", {}), stages=row.get("stages_ms", {})))
            if any(not set(STAGES).issubset(r.get("engine", {})) for r in measured):
                raise RuntimeError("Missing stage timings; check trace sampling and Loki")
            db_end = database_start(args.db)
            api.write_json(output, dict(type="end", trial=trial, resources=previous["resources"],
                                        database_started_us=db_end))
            if db_end != db_start:
                raise RuntimeError("Database restarted during trial")
        if api.load_dataset(args.dataset)[1] != digest:
            raise RuntimeError("Dataset changed during collection")
        api.write_json(output, {"type": "complete"})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("dataset", "plan", "environment", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--grafana", help="Use Loki instead of structured Docker logs")
    for name in ("app", "db"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--storage", choices=["postgres", "rocksdb"], required=True)
    parser.add_argument("--backend", default="http://127.0.0.1:8080")
    parser.add_argument("--trials", type=int, default=5)
    parser.add_argument("--passes", type=int, default=3)
    parser.add_argument("--workers", type=int, default=1)
    parser.add_argument("--seed", type=int, default=1729)
    parser.add_argument("--wait", type=int, default=180)
    collect(parser.parse_args())


if __name__ == "__main__":
    main()
