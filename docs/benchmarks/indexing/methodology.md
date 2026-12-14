# Indexing capacity test

## Purpose

Measure new tracks completed in 3600 seconds and the CPU, memory, and disk space
used by serial import. Each upload starts after the previous indexing job ends.

Count completions observed inside the window separately from the last job that
finishes after it. Exclude duplicates from new-track counts. Keep failed attempts.
This test measures the full import process, including upload, validation, polling,
and indexing.

See the [first baseline](results/2026-12-13-baseline.md) for a complete example.
The historical import used MinIO. The current procedure uses RustFS.
Record this change when reporting end-to-end throughput. For comparisons
of fingerprint storage alone, keep object storage and audio retention fixed.
Use the [paired HTTP protocol](../recognition/paired.md) for recognition.

## Baseline settings

| Setting | Value |
| --- | --- |
| Initial data | Empty PostgreSQL, RocksDB and RustFS volumes in a dedicated Docker project |
| Input | AAC/M4A files, sorted and shuffled with seed 813 |
| Profiles | observability, benchmark |
| Indexing pool | 1 worker |
| JVM heap / container limit | 1 GiB / 2 GiB |
| Audio retention | Enabled |
| Pipeline logs / trace sampling | DEBUG / 100% |
| Other requests | None |

JVM startup and migrations finish before measurement. There is no audio warm-up.
CallerRunsPolicy can also execute a job in the scheduler. Serial submission avoids
multiple active jobs during this test.

## Procedure

Record the host OS, CPU, RAM, source disk type, Docker runtime and resource
limits, JVM, FFmpeg, database, and storage versions for each baseline. Record the
input root, candidate count and bytes, manifest hash, selection rule, and any
codec or duration checks. State whether other workloads share the machine.
The runner needs Python with requests, Docker CLI access, an authenticated API,
and access to the source files. Run it on the same host as the source directory.
Keep the manifest and original files unchanged for later comparisons.

1. Build the backend. Copy the JAR to a fixed test path before starting Docker.
   Do not replace a JAR mounted in a running JVM.
2. Start a dedicated stack from devenv/compose.yaml and
   devenv/compose.observability.yaml. Set the values above. Use separate ports,
   container names, and volumes.
3. Create an admin JWT valid through the final job. Save it as plain text in
   `$env:TEMP/hashtune-capacity/token`. Create the parent directory first.
4. Create the manifest once. Reuse it for comparisons. Run these PowerShell commands from the repository root.

~~~powershell
python tools/benchmarks/indexing_capacity.py prepare --root "E:/Music/AAC256" --seed 813 --output "$env:TEMP/hashtune-capacity/manifest.json"
~~~

5. Run the command below with `--seconds 8` on empty test volumes. Check fingerprint counts against
   the database. Reset only these test volumes before the hourly test.
6. Run the full block again with `--seconds 3600`. The example uses ht-capacity-api, ht-capacity-db, and
   ht-capacity-store.

~~~powershell
$work = "$env:TEMP/hashtune-capacity"
$run = Get-Date -Format "yyyyMMdd-HHmmss"
python tools/benchmarks/indexing_capacity.py run `
  --manifest "$work/manifest.json" `
  --output "$work/artifacts/$run" `
  --token-file "$work/token" `
  --seconds 3600
~~~

Use --backend, --db, --api, and --storage for other service names or ports.
Use a new output directory for each run. The default host disk reserve is 15 GiB.
Check the Docker data disk separately. The host reserve does not measure free
space inside the Docker VM.

7. Check summary.json after the run. For the archived SQL build compare actual
   rows with metadata. For RocksDB, `actual_fingerprints` is null. Compare
   metadata with indexing logs and verify lookups after restart. Metadata
   alone does not establish index correctness. Report interruptions and failures. Do not extrapolate a
   short run into an hourly result.

## Output

| File | Contents |
| --- | --- |
| run.json | Commit, manifest and JAR hashes, image ID, Docker version, JVM, algorithm profile, and container settings |
| admitted.jsonl | File checksum, track ID, and job ID recorded before polling |
| tracks.jsonl | Import result, indexing result, and observed completion time for each finished job |
| samples.jsonl | Queue counts, fingerprints, disk sizes, backend CPU, and memory |
| summary.json | Window count, count including the final job, failures, and before/after measurements |
| logs/ | Backend logs, including rotated files |

Samples are taken between tracks, about every 30 seconds. Long tracks can extend
this interval. Sampling adds overhead to the measurement. Backend CPU includes
FFmpeg, but excludes PostgreSQL and RustFS. Memory samples can miss short peaks.

A local JAR can report revision=unknown. Keep its SHA-256 and source commit.
Do not use unknown as a version identifier.

## Disk measurements

| Measurement | Scope |
| --- | --- |
| pg_table_size and pg_indexes_size | Historical SQL table and indexes only |
| rocks_allocated_bytes | Allocated space under FINGERPRINT_PATH including WAL and logs |
| projection_bytes | SQL mapping, generation and recovery tables with indexes |
| fingerprint_metadata_bytes | SQL profile and count metadata in both builds |
| pg_database_size | Entire application database |
| PostgreSQL volume allocation | Database files, WAL, and other PostgreSQL data |
| WAL bytes | Current reusable allocation, not cumulative writes |
| RustFS allocation | Retained audio, artwork, and object metadata |
| Backend log allocation | Cost of detailed pipeline logging |

These measurements overlap. Do not add them together. They exclude Docker VM
disk-image allocation and the full storage cost of Prometheus, Loki, and Tempo.
Memory change is not memory allocated per track.

## Compare runs

Keep the manifest, file checksums, hardware, JVM, heap, worker settings, retention,
logging, sampling, and initial database state equivalent. Record any differences.

Compare window completions, indexed audio duration, fingerprints, failures, and
disk growth. Divide growth by completed tracks or fingerprints for unit costs.
A faster run consumes a longer manifest prefix. Also compare the shared prefix
and track durations. Repeat runs before interpreting small differences.

## Publish a result

Write a separate report in `results/YYYY-MM-DD-description.md`. Include the
objective, environment, dataset, procedure, results, findings, and limitations.
Record the backend revision, JAR hash, and manifest hash. For a follow-up run,
link the baseline and show absolute and percentage changes for comparable metrics.
Report recognition accuracy separately.

The runner writes local artifacts only. Keep audio, manifests, credentials,
per-track records, and logs outside Git.
