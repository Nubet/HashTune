# Paired recognition protocol v2

The historical v1 archive records application process times only. Its collector checked the database container restart before each trial. A database restart during a trial cannot be ruled out from those files. The analyzer warns on this gap. Use v2 for new measurements.

The decision is RocksDB with Zstandard and delta encoding. This protocol measures the effect of replacing the PostgreSQL fingerprint store. The primary metrics are warm HTTP p95 and exact source ID parity. Report cold latency, song accuracy, false positives, stage times, throughput and disk use separately. Predeclare the matrix and exclusions before running it.

## Historical evidence

| Scope | Baseline and observations | Limits |
|---|---|---|
| Serial ingestion | [Host, images, input and results](../indexing/results/2026-12-13-baseline.md) at backend `b89b1f931253e4cf590c4a7f49beca0807fd16b7` | One worker, 3,600 seconds. The launcher revision differs from the backend. |
| PostgreSQL HTTP | [Scores](results/2026-12-13-presets.md), [requests](results/2026-12-13-clips.csv), [stages](results/2026-12-13-stages.csv), [context](results/2026-12-13-context.json) | 210 clips from 30 positions, seven presets, three warm-ups. Cache uncontrolled, revision unknown. Join by sequence and WAV SHA-256. |
| Lookup and scoring | [59 fingerprint replays](../indexing/results/2026-12-13-rocksdb.md) | No audio decoding or HTTP. |
| Engine from WAV | [40-clip run](../indexing/results/2026-12-14-rocksdb-recognition.md), [160 calls](results/2026-12-14-engine.csv) | Shared buffers evicted or RocksDB reopened. Includes decoding, excludes HTTP. WAV hashes reconstructed later from seed 1335 and original sources. Original WAV hashes were unavailable. |

Keep these cohorts separate. Historical figures are descriptive. A new paired run needs a fresh PostgreSQL arm. Do not mix the historical nearest-rank engine p95 with the interpolated HTTP p95.

## Preserve and restore inputs

The private artifacts below were archived after the pilot. Keep a second private copy with the report. The repository contains measurements and checksums only. Without the matching archive or originals, label the run as a new cohort.

| Private artifact | SHA-256 |
|---|---|
| `benchmark-1335.dump` | `7d52e28de7e34821ee46ef614730e8e7ea4bc2c92d113e0fb68911f476bc0068` |
| `benchmark-inputs-2026-12.zip` | `79d66587718589bb8a46483ea97781d7ac131fe11f44fee09be0746b42619025` |

Verify with `Get-FileHash` or `sha256sum`. The ZIP contains the fixed `local-presets-42` dataset, the reconstructed `benchmark-clean-40` dataset and `catalog-1335.csv`. Use the first dataset for HTTP. Preserve manifest bytes, folder names, labels and WAVs. The [context](results/2026-12-13-context.json) records the verified dataset digest, catalog ID, index ID, runtime, scoring parameters and profile. The 210 observations are correlated. There are no unknown songs in this set. For a separate negative cohort, include verified out-of-catalog recordings with `expected_no_match=true` as described in the [dataset procedure](methodology.md). Freeze and verify that cohort independently.

Restore the private three-table archive into a new empty PostgreSQL 17.12 database named `source`. This is a read source for selecting fixtures. It does not contain accounts, object storage or a complete application schema.

```sh
pg_restore --exit-on-error --no-owner --no-acl -d source benchmark-1335.dump
```

Check for 1,335 indexed tracks and 59,466,816 occurrences. For a new snapshot, export `SELECT t.id,t.checksum,m.fingerprint_count FROM tracks t JOIN fingerprint_index_metadata m ON t.id=m.track_id ORDER BY t.id` as CSV with a header. Use a single quiescent snapshot with no pending jobs.

## Prepare each catalog

Run the Python modules from the repository root with Python 3.11 or later. Use an empty private work directory per size. The examples use shell variables and absolute paths. The catalog selector includes every positive source, then fills remaining slots in UUID order. Smaller catalogs are subsets of larger catalogs. It rejects missing IDs and hashes the sorted ID/checksum pairs using the server convention.

```sh
python -m tools.benchmarks.catalog "$INPUT/catalog-1335.csv" "$INPUT/local-presets-42" 100 "$WORK/plan.json" --export-sql "$WORK/export.sql"
(cd "$WORK" && psql -X -d source -f export.sql)
```

The generated read-only script writes three binary files in the current directory. Never reuse that directory for another selection. Prepare two **separate** empty application databases with the same migrations through V22. Stop the application and workers before loading. Run the following in psql from the export directory once per database. Use the same PostgreSQL version and column order. Leave these copies read-only to ingestion throughout the trial.

```sql
\set ON_ERROR_STOP on
BEGIN;
\copy tracks FROM 'tracks.bin' WITH (FORMAT binary)
\copy fingerprint_index_metadata FROM 'fingerprint_index_metadata.bin' WITH (FORMAT binary)
\copy audio_fingerprints FROM 'audio_fingerprints.bin' WITH (FORMAT binary)
COMMIT;
VACUUM (FREEZE, ANALYZE) audio_fingerprints;
CHECKPOINT;
```

For the measured baseline use `b1d482de4640d3b32e882272234c39cd45513c9d` (Spring Boot 4.1.1). Set `BUILD_REVISION` to the actual SHA at build time. Use the same collector for both builds. The [paired report](results/2026-12-14-paired.md) records the exact build pair, fixture cloning, direct Docker logging and fixed arm order used on 14 December. Follow that report to reproduce the measurements. The general design below also describes options for future runs.

- Use the spectral engine, benchmark and observability profiles, 100% trace sampling, Loki via Grafana and a dedicated admin identity. Keep both arms on the same host and run one at a time. Disable normal traffic and indexing.
- Use the archived SQL build for the baseline. For the dedicated RocksDB-only build follow the [fixture procedure](results/2026-12-14-paired.md#fixture-preparation). Only the historical binary supports storage modes. Never point it at a live RocksDB application database.
- Label **only** the disposable backend and database containers `hashtune.benchmark=isolated`. Both require persistent volumes across restarts. Confirm the local API and the named DB belong to this stack. The runner checks labels and start times but cannot infer database routing.
- Set `HASHTUNE_ADMIN_TOKEN` in the environment. Use the same private environment JSON for both arms. Record CPU, RAM, disks, OS, Docker and image versions, CPU and memory limits, JVM flags, FFmpeg, PostgreSQL version and settings, RocksDB version and options, telemetry, token limits, background load and fixture checksums. Exclude credentials. The server also supplies runtime, actual revision, profile, matching settings, index identity and resource counters.

## Collect

Recommended design, not results. Cross 100, 500 and 1,335 tracks with 1, 2 and 4 closed-loop workers. The benchmark profile limits one identity to four concurrent requests. Run every cell with the same seed and both stores. Alternate which arm goes first between cells. For stronger inference repeat complete blocks with reversed arm order and fresh output names. Do not run both arms concurrently. Use the values below for a smoke series. For reportable cold tails choose enough trials before collection to cover the intended clips and sample count.

```sh
python -m tools.benchmarks.paired --app "$APP" --db "$DB" --backend http://127.0.0.1:8080 --grafana http://127.0.0.1:3000 --dataset "$INPUT/local-presets-42" --plan "$WORK/plan.json" --environment "$INPUT/environment.json" --storage postgres --workers 1 --trials 5 --passes 3 --seed 1729 --output "$WORK/pg-1.jsonl"
```

Repeat with the candidate stack, `--storage rocksdb` and a new filename such as `rocks-1.jsonl`. Keep the same plan and worker count. Use a separate pair of files for every cell.

1. **Cold first wave.** Restart the database and application before each trial. Verify new process start times and wait for the context endpoint. Send one request per worker from a rotating seeded permutation. Workers share a cache and starts can overlap. This measures the first recognition wave after startup checks. JVM compilation, startup reads and context queries may affect it. OS and Docker caches remain active. Service startup time is excluded.
2. **Warm-up.** Send one complete seeded pass at the target concurrency. Keep these records but exclude them from statistics.
3. **Warm workload.** Run each full shuffled pass with the same worker limit, no think time and no retries. Warm describes prior exposure to the workload. It does not guarantee all pages fit in memory.
4. **Validation.** Read context again and collect per-trace stage logs outside the timed interval. Pass `--grafana` for Loki or omit it to use structured Docker console logs. Use the same source for both stores. Check the application start time and PostgreSQL `pg_postmaster_start_time()` at both boundaries of every trial. The DB container needs local `psql` access to the postgres database as POSTGRES_USER (default postgres). The analyzer requires matching reset and end times for each process within a trial and distinct starts across trials. A failed request, lost trace, changed process, changed input or unstable server invalidates the run. Retain the partial file. Correct the cause and repeat the entire cell. Never remove individual slow requests.

## Analyze offline

```sh
python -m tools.benchmarks.analyze "$WORK/pg-1.jsonl"
python -m tools.benchmarks.analyze "$WORK/pg-1.jsonl" "$WORK/rocks-1.jsonl" > "$WORK/comparison-1.json"
```

The raw JSONL stores the header, reset and end counters, request labels and responses, batch durations, trace timings and completion marker. Existing raw files are never overwritten. The analyzer accepts only complete runs. It verifies the client, collector digest, dataset, order, catalog, index, runtime excluding storage mode, matching parameters, telemetry and environment. It allows different backend revisions. A mismatch in outcome, winning ID or matched position returns a nonzero exit status and lists the changed pairs. Investigate improvements and losses separately. Do not offset a lost exact hit with a gain elsewhere.

Report p50/p95/p99 in milliseconds by phase, cell and trial, sample counts, distinct clips, throughput, and [quality definitions](methodology.md#4-interpret-the-scores). Client timing covers the prepared multipart POST through response parsing and local classification. It excludes WAV reads and request assembly. Batch throughput includes client preparation and scheduling. Engine stages are decode, fingerprint extraction, lookup and matching. Their sum need not equal engine or HTTP time. Trace times are rounded to milliseconds.

Use linear interpolation at `(n - 1) p`. Report candidate/baseline quantile ratios and trial spread. Never average percentiles across cells. For fewer than 100 observations flag p99 as exploratory and show individual cold latencies. One cold wave of four requests is one restart, not four independent restarts. Use trial blocks for latency uncertainty and source tracks for accuracy uncertainty. Repeats do not create independent songs. Report unknown-song performance as unavailable when there are no negatives.

## Storage and writes

Keep recognition measurements free of writes. Use the [serial import procedure](../indexing/methodology.md) and [write tests](../indexing/results/2026-12-13-rocksdb-mutations.md) separately. Repeat each on a fresh copy at least three times. Record logical bytes, WAL, SST, peak sampled directory bytes, idle and post-compaction size, SQL support tables and elapsed time. Record sampling intervals and file system allocation separately. For whole-system savings compare equivalent retained data after cutover, including metadata and recovery state. Label extrapolations with assumptions and keep prototype batch and digest results outside production claims.
