"""Repeatable serial ingestion capacity experiment. Requires requests and Docker CLI."""
import argparse
import hashlib
import json
import random
import shutil
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path

import requests


def utc():
    return datetime.now(timezone.utc).isoformat()


def command(*args):
    result = subprocess.run(args, capture_output=True, text=True, encoding="utf-8", timeout=120)
    if result.returncode:
        raise RuntimeError(result.stderr[:500])
    return result.stdout.strip()


def sql(container, query):
    return json.loads(command("docker", "exec", container, "psql", "-U", "hashtune", "-At", "-c", query))


def snapshot(args):
    database = sql(args.db, """
        SELECT json_build_object(
          'database_bytes',pg_database_size(current_database()),
          'fingerprint_table_bytes',pg_table_size('audio_fingerprints'),
          'fingerprint_indexes_bytes',pg_indexes_size('audio_fingerprints'),
          'known_fingerprints',(SELECT coalesce(sum(fingerprint_count),0) FROM fingerprint_index_metadata),
          'indexed_audio_seconds',(SELECT coalesce(sum(duration_ms),0)/1000.0 FROM tracks WHERE status='INDEXED'),
          'tracks',(SELECT count(*) FROM tracks),
          'completed',(SELECT count(*) FROM indexing_jobs WHERE status='COMPLETED'),
          'failed',(SELECT count(*) FROM indexing_jobs WHERE status='FAILED'),
          'busy',(SELECT count(*) FROM indexing_jobs WHERE status IN ('PENDING','PROCESSING')),
          'wal_bytes',(SELECT coalesce(sum(size),0) FROM pg_ls_waldir()))
    """)
    resources = command("docker", "exec", args.api, "sh", "-c",
                        "cat /sys/fs/cgroup/cpu.stat; echo MEMORY; cat /sys/fs/cgroup/memory.current")
    cpu, memory = resources.split("MEMORY")
    database.update(at=utc(), memory_bytes=int(memory.strip()),
                    container_cpu_usec=int(next(line.split()[1] for line in cpu.splitlines()
                                                if line.startswith("usage_usec"))),
                    backend_log_allocated_bytes=int(command("docker", "exec", args.api,
                                                             "du", "-sk", "/var/log/hashtune").split()[0]) * 1024,
                    minio_allocated_bytes=int(command("docker", "exec", args.storage,
                                                     "du", "-sk", "/data").split()[0]) * 1024,
                    postgres_allocated_bytes=int(command("docker", "exec", args.db,
                                                        "du", "-sk", "/var/lib/postgresql/data").split()[0]) * 1024)
    return database


def prepare(args):
    paths = sorted(args.root.resolve().rglob("*.m4a"), key=lambda p: p.as_posix().casefold())
    random.Random(args.seed).shuffle(paths)
    entries = [dict(ordinal=i + 1, path=str(p), bytes=p.stat().st_size,
                    modified_ns=p.stat().st_mtime_ns) for i, p in enumerate(paths)]
    payload = dict(seed=args.seed, created_at=utc(), entries=entries)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"Prepared {len(entries)} files. No audio has been uploaded.")


def report(args, header, rows, before, after, elapsed, error):
    successful = [r for r in rows if r.get("status") == "COMPLETED" and r.get("import_status") != "DUPLICATE"]
    window = [r for r in successful if r["finished_seconds"] <= args.seconds]
    summary = dict(schema_version=1, run_id=header["run_id"], status="failed" if error else "completed",
                   error=error, admission_seconds=args.seconds, observed_seconds=elapsed,
                   window_completed=len(window), completed_including_drain=len(successful),
                   attempted=len(rows), duplicates=sum(r.get("import_status")=="DUPLICATE" for r in rows), exhausted=len(rows) == header["manifest_entries"],
                   before=before, after=after,
                   changes={key: after[key] - before[key] for key in before
                            if key != "at" and isinstance(before[key], (int, float))},
                   note="Counts in the admission window are measured. No hourly extrapolation is used.")
    (args.output / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    args.report.parent.mkdir(parents=True, exist_ok=True)
    text = f"""# Serial indexing capacity result

Run `{header['run_id']}` at commit `{header['revision']}`.

| Measurement | Result |
| --- | ---: |
| Status | {summary['status']} |
| Admission window | {args.seconds} s |
| Observed time, including final job and measurements | {elapsed:.2f} s |
| New tracks completed inside the window | {len(window)} |
| New tracks completed, including the final job | {len(successful)} |
| Attempted files | {len(rows)} |
| Duplicate imports | {summary['duplicates']} |
| Manifest exhausted | {summary['exhausted']} |

The test sends one file at a time and waits for indexing to end.
Times include upload, validation, polling, and indexing.
Window counts use observed completion times. The final job can finish outside the
window. No hourly extrapolation is used.

## Resource measurements

| Measurement | Before | After | Change |
| --- | ---: | ---: | ---: |
"""
    for key in summary["changes"]:
        text += f"| {key} | {before[key]} | {after[key]} | {summary['changes'][key]} |\n"
    text += """
## Interpretation

Database, relation, and volume sizes overlap. Do not add them together.
PostgreSQL volume allocation includes WAL. WAL bytes measure current reusable
space, not total writes. MinIO includes retained audio, artwork, and metadata.
Docker VM disk-image allocation is a separate measurement.

CPU includes FFmpeg but excludes PostgreSQL and MinIO. Memory samples can miss
short peaks. DEBUG logs are enabled. Compare runs with equivalent input, hardware,
JVM, retention, logging, and worker settings.

See the [test protocol](../indexing-capacity.md) for the procedure and output files.
Raw manifests, audio paths, tokens, and logs remain local.
"""
    if error:
        text += f"\nThe experiment did not complete successfully. Failure category: `{error}`.\n"
    args.report.write_text(text, encoding="utf-8")
    return summary


def run(args):
    args.output.mkdir(parents=True, exist_ok=False)
    manifest_bytes = args.manifest.read_bytes()
    entries = json.loads(manifest_bytes)["entries"]
    revision = command("git", "rev-parse", "HEAD")
    session = requests.Session()
    session.headers["Authorization"] = "Bearer " + args.token_file.read_text().strip()
    def request(method, path, **kwargs):
        response = session.request(method, args.backend.rstrip("/") + "/api/v1" + path,
                                   timeout=180, **kwargs)
        response.raise_for_status()
        return response.json()
    context = request("GET", "/admin/benchmark-context")
    before = snapshot(args)
    if before["tracks"] or before["busy"]:
        raise RuntimeError("Capacity baseline requires an empty dedicated database")
    inspect = json.loads(command("docker", "inspect", args.api))[0]
    allowed = ("JAVA_TOOL_OPTIONS", "APP_INDEXING_WORKERS", "RETAIN_LIBRARY_AUDIO",
               "SPRING_PROFILES_ACTIVE", "LOGGING_LEVEL_COM_NORBERTFILA_HASHTUNE")
    environment = {item.split("=", 1)[0]: item.split("=", 1)[1]
                   for item in inspect["Config"]["Env"] if item.startswith(allowed)}
    header = dict(environment=environment, memory_limit_bytes=inspect["HostConfig"]["Memory"],
                  nano_cpus=inspect["HostConfig"]["NanoCpus"],run_id=args.output.name, revision=revision, started_at=utc(), context=context,
                  manifest_sha256=hashlib.sha256(manifest_bytes).hexdigest(),
                  manifest_entries=len(entries), seconds=args.seconds,
                  backend_image=command("docker", "inspect", args.api, "--format", "{{.Image}}"),
                  docker_version=command("docker", "version", "--format", "{{.Server.Version}}"),
                  artifact_sha256=command("docker", "exec", args.api, "sha256sum", "/app/app.jar").split()[0])
    (args.output / "run.json").write_text(json.dumps(header, indent=2), encoding="utf-8")
    rows, error = [], None
    start, last_sample = time.monotonic(), time.monotonic()
    try:
        for entry in entries:
            if time.monotonic() - start >= args.seconds:
                break
            if shutil.disk_usage(args.output).free < args.min_free_gib * 2**30:
                raise RuntimeError("HostDiskBudgetReached")
            path = Path(entry["path"])
            if path.stat().st_size != entry["bytes"] or path.stat().st_mtime_ns != entry["modified_ns"]:
                raise RuntimeError("Source changed since manifest creation")
            row = dict(ordinal=entry["ordinal"], bytes=entry["bytes"],
                       admitted_seconds=time.monotonic() - start)
            checksum = hashlib.sha256(path.read_bytes()).hexdigest()
            with path.open("rb") as stream:
                imported = request("POST", "/library/tracks/imports",
                                   files={"file": (path.name, stream, "audio/mp4")})
            row.update(checksum=checksum, track_id=imported["trackId"], job_id=imported["indexingJobId"],
                       import_status=imported["status"])
            with (args.output / "admitted.jsonl").open("a", encoding="utf-8") as stream:
                stream.write(json.dumps(row) + "\n")
            deadline = time.monotonic() + args.job_timeout
            while True:
                job = request("GET", "/indexing-jobs/" + row["job_id"])
                if job["status"] in ("COMPLETED", "FAILED"):
                    break
                if time.monotonic() > deadline:
                    raise RuntimeError("Indexing job timeout")
                time.sleep(0.5)
            row.update(status=job["status"], error_code=job.get("errorCode"),
                       finished_seconds=time.monotonic() - start)
            rows.append(row)
            with (args.output / "tracks.jsonl").open("a", encoding="utf-8") as stream:
                stream.write(json.dumps(row) + "\n")
            if time.monotonic() - last_sample >= 30:
                sample = snapshot(args)
                sample["elapsed_seconds"] = time.monotonic() - start
                with (args.output / "samples.jsonl").open("a", encoding="utf-8") as stream:
                    stream.write(json.dumps(sample) + "\n")
                last_sample = time.monotonic()
                print(f"{sample['elapsed_seconds']:.0f}s completed={sample['completed']} "
                      f"fingerprints={sample['known_fingerprints']} db={sample['database_bytes']}", flush=True)
    except Exception as failure:
        error = type(failure).__name__ + ": " + str(failure)[:300]
        raise
    finally:
        after = snapshot(args)
        actual = sql(args.db, "SELECT json_build_object('actual_fingerprints',count(*)) FROM audio_fingerprints")
        after.update(actual)
        before["actual_fingerprints"] = 0
        if after["actual_fingerprints"] != after["known_fingerprints"]:
            error = error or "FingerprintCountMismatch"
        elapsed = time.monotonic() - start
        command("docker", "cp", args.api + ":/var/log/hashtune", str(args.output / "logs"))
        result = report(args, header, rows, before, after, elapsed, error)
        print(json.dumps(result), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    prep = sub.add_parser("prepare")
    prep.add_argument("--root", type=Path, required=True)
    prep.add_argument("--output", type=Path, required=True)
    prep.add_argument("--seed", type=int, default=813)
    task = sub.add_parser("run")
    task.add_argument("--manifest", type=Path, required=True)
    task.add_argument("--output", type=Path, required=True)
    task.add_argument("--report", type=Path, required=True)
    task.add_argument("--token-file", type=Path, required=True)
    task.add_argument("--backend", default="http://127.0.0.1:18090")
    task.add_argument("--db", default="ht-capacity-db")
    task.add_argument("--api", default="ht-capacity-api")
    task.add_argument("--storage", default="ht-capacity-store")
    task.add_argument("--seconds", type=int, default=3600)
    task.add_argument("--min-free-gib", type=float, default=15)
    task.add_argument("--job-timeout", type=int, default=300)
    args = parser.parse_args()
    if args.command == "prepare":
        prepare(args)
    else:
        if args.seconds <= 0 or args.job_timeout <= 0:
            parser.error("Durations must be positive")
        run(args)


if __name__ == "__main__":
    main()
