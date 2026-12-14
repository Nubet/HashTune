# Recognition and continuous writes

This historical experiment uses the test code at Git revision `b1d482d`.
See the [paired HTTP report](../../recognition/results/2026-12-14-paired.md) for the application comparison.

14 December 2026 · HashTune · RocksDB 9.11.2 with Zstd and delta encoding

## Why

The [single-track test](2026-12-13-rocksdb-mutations.md) showed that a small change can rewrite many posting lists. We want to keep the current disk format and recognition results. Write optimizations only matter if they justify their maintenance cost.

## Recognition

See [all 160 engine calls](../../recognition/results/2026-12-14-engine.csv).
The input offset is in `offset_ms`. The returned position is in `offset`
in milliseconds. The reconstructed WAV checksums were added during archival.
This historical run used a different cache reset from the [HTTP protocol](../../recognition/paired.md).

We copied 59,466,816 occurrences for 1,335 tracks into a disposable PostgreSQL 17 container and built RocksDB from the same rows. We selected 40 different AAC files by matching their SHA-256 checksums to catalog entries. FFmpeg extracted five seconds of mono WAV at 22,050 Hz from each file, starting at 15, 22, 29, 36 or 43 seconds.

The timer covers the Java recognition engine from local audio read through decoding, fingerprint extraction, lookup and scoring. HTTP, remote storage, database startup and cache reset are outside the timer. Lookup includes the original PostgreSQL Spring Data query, entity mapping and local Docker connection, or the embedded RocksDB read and decoding. This compares the two application paths on this machine.

After one untimed clip we alternated engine order. Cold means a new RocksDB instance or zero shared buffers for the PostgreSQL fingerprint table and indexes, verified with pg_buffercache. PostgreSQL had 128 MiB of shared buffers. Warm means one immediate replay. OS caches stayed active. We discarded an incomplete run when 60 buffers remained and ran VACUUM FREEZE and CHECKPOINT on the isolated copy before repeating the test.

| Engine | Cache | Total median ms | Total p95 ms | Lookup median ms | Lookup p95 ms |
|---|---|---:|---:|---:|---:|
| PostgreSQL | Cold | 377.8 | 1047.7 | 237.3 | 870.3 |
| RocksDB | Cold | 160.0 | 211.3 | 14.8 | 25.7 |
| PostgreSQL | Warm | 383.9 | 1000.5 | 239.6 | 834.2 |
| RocksDB | Warm | 149.7 | 194.2 | 5.7 | 10.9 |

RocksDB finished first in all 80 paired calls. The median engine call was 2.36 times faster cold and 2.56 times faster warm with RocksDB. The PostgreSQL warm median was slightly higher in this run. A replay does not guarantee that the working set fits in shared buffers. We used nearest-rank p95, the 38th sorted observation out of 40.

All four results per clip were equal, including confidence, offset and hit counts. Both engines returned 36 exact source IDs. Three clips selected another Modern Talking release or version of the same song (Brother Louie, One In a Million, Don't Take Away My Heart). The catalog has no ISRC for these pairs. We cannot assume identical recordings. Neither engine matched the Cornfield Chase sample by Hans Zimmer. This is a parity check on clean clips. It does not measure microphone noise, false positives on unknown songs or accuracy on the whole catalog.

## Prototype measurements for insert batches

The [batch counters](2026-12-14-batches.csv) include a production control
at width one. The other widths and the digest shortcut ran only in tests.

We removed 100 tracks selected by md5(track_id) order, compacted the copy and restored the same 4,408,076 occurrences in each run. Each variant started at 247.7 MiB. The production method handles one track. The test prototype combines new postings by hash and commits once per group. It only supports adding tracks with no live postings. This test combines fewer sync calls and fewer list rewrites, so it cannot isolate their individual effects.

| Tracks per commit | Seconds | List writes | WAL MiB | End MiB | After 10 s MiB | After full compaction MiB |
|---:|---:|---:|---:|---:|---:|---:|
| 1 | 43.64 | 3,793,256 | 727.5 | 1,119.1 | 1,119.1 | 266.0 |
| 5 | 29.48 | 3,544,712 | 601.6 | 1,020.9 | 861.8 | 266.0 |
| 10 | 23.49 | 3,310,155 | 509.6 | 783.6 | 843.7 | 266.0 |
| 20 | 17.74 | 2,947,917 | 396.5 | 899.7 | 654.8 | 266.0 |

Groups of 20 reduced list writes by 22%, WAL by 45% and time by 59%. The final size was the same to 0.1 MiB. Background work can increase directory size during idle time.

Times sum the write calls including grouping. They exclude SQL reads, audio processing, sampling, idle time, final manual compaction and verification. We checked every touched posting list against the original bytes, plus track mappings, reverse entries and counts. Directory sizes include logs, WAL and SST file lengths. WAL bytes measure writes over time, not space currently occupied or physical SSD writes.

## Prototype measurements for identical input

Rewriting the same 100 tracks with a higher revision took 43.76 s and wrote 752.6 MiB to WAL. Sorting the input pairs and comparing SHA-256 digests took 212 ms and wrote zero bytes. Reversing the input preserved its digest. Removing one occurrence changed it.

The test assumes trusted prior digests in memory for the same fingerprint profile. It excludes digest persistence and audio processing. Before production use, check that the active projection is current and healthy. A skipped write must not hide a pending update or repair.

## Continuous writes

The [stream counters](2026-12-14-stream.csv) capture cumulative milliseconds
and bytes every 25 operations. In both counter files, zero for an unmeasured
list count or peak is a placeholder. Peak samples exclude idle and final flush.

The production writer reindexed 100 tracks, removed them and restored them without manual flushes or pauses between phases. We sampled file lengths after every synchronous write.

| Completed operations | Elapsed s | Directory MiB | Cumulative automatic compaction writes MiB |
|---|---:|---:|---:|
| 100 | 46.56 | 1,153.4 | 407.2 |
| 200 | 86.68 | 1,837.0 | 979.0 |
| 300 | 131.03 | 2,534.8 | 1,542.2 |
| After 10 s idle | 141.05 | 2,534.8 | 1,542.2 |

The largest sample was 2,781.0 MiB. The true peak could be higher. After operation 300 we counted 35 WAL files (2,180.9 MiB) and 10 SST files (351.5 MiB). A final flush of all column families and full compaction took about 5.4 s and reduced the directory to 267.7 MiB. Verification against the original posting lists passed. The two maintenance actions were timed together. The test does not show how much a flush alone would reclaim.

## Engineering interpretation

The temporary space cost matters for capacity planning. A different WAL
limit or a bulk import path may change this cost. Neither was validated
as a production configuration in this run.

## Reproduction

Use a disposable PostgreSQL 17 copy with the pre-V22 tables, indexes on `hash` and `track_id`, and the `id` primary key. Enable `pg_buffercache` and use a role allowed to evict buffers. Run `VACUUM (FREEZE, ANALYZE) audio_fingerprints` and `CHECKPOINT` separately before timing.

1. Set `PILOT_URL` to the JDBC URL of the copy on `127.0.0.1` with credentials. Set `PILOT_DIR` to a new absolute directory. Without a matching URL, JUnit skips the tests.
2. Install FFmpeg and ffprobe on PATH. Create `pilot-clips` under `PILOT_DIR`. For each source file, use its catalog UUID as the WAV name. For example, run `ffmpeg -ss 15 -i source.m4a -t 5 -vn -ar 22050 -ac 1 UUID.wav`. Keep the same clips and offsets across runs. The source recordings are private, so a different sample is a new baseline.
3. Use the [benchmark heap settings](2026-12-13-rocksdb-mutations.md#reproduction-and-data). Run these commands in order from `backend` with no other writers. The fixture creates `PILOT_DIR/base` once and rolls back the SQL migration. Close each test before opening the index again.

```sh
./gradlew -I benchmark.gradle test --tests '*PilotFixtureTest' --rerun-tasks
./gradlew -I benchmark.gradle test --tests '*RecognitionComparisonTest' --rerun-tasks
./gradlew -I benchmark.gradle test --tests '*ContinuousIndexBenchmarkTest' --rerun-tasks
```

The tests write `recognition.csv`, `continuous.csv` and `stream.csv` under `PILOT_DIR`. Save them before repeating a run. Group recognition times by engine and cache state. For writes, divide byte counts by 1,048,576 to get MiB. Compare the same phase across runs.

Each configuration ran once. Do not extrapolate these figures to a larger catalog or concurrent load.
