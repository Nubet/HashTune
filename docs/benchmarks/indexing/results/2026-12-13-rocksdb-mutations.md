# RocksDB write costs for 100 tracks

13 December 2026 · HashTune · Java 21, RocksDB 9.11.2, Zstd and delta encoding

The compacted index returned to within 0.3 MiB of its initial size. During the run, the largest directory sample was 1,284.7 MiB, about 5.2 times the initial size. A capacity estimate based only on the [fresh build](2026-12-13-rocksdb.md) would miss this temporary growth.

## Sequential writes

We built a temporary index from an isolated PostgreSQL copy with 1,335 tracks. We sampled 200 tracks across the UUID order and split alternating tracks into two groups. We removed the first group and compacted the index before timing. Each call to `RocksFingerprintIndex.apply` committed one synchronous batch with WAL enabled.

| Phase | Tracks after | Sum of calls | Median | p95 | Max | Flush and compaction |
|---|---:|---:|---:|---:|---:|---:|
| Restore 100 tracks | 1,335 | 46.56 s | 456 ms | 726 ms | 939 ms | 5.71 s |
| Delete the same 100 | 1,235 | 43.57 s | 412 ms | 756 ms | 913 ms | 5.44 s |
| Reindex 100 other tracks | 1,235 | 48.47 s | 483 ms | 742 ms | 975 ms | 5.58 s |

The first group contained 4,391,725 occurrences. Restoring reused the existing IDs and empty reverse entries. Reindexing submitted the same 4,303,463 occurrences with a newer revision. Timings exclude audio extraction, HTTP, SQL projection and validation.

## Directory size in MiB

| Phase | Start | Largest sample | After 100 writes | After flush and compaction |
|---|---:|---:|---:|---:|
| Add | 247.6 | 1,284.7 | 1,064.3 | 265.6 |
| Delete | 265.6 | 1,194.5 | 1,074.8 | 247.8 |
| Reindex | 247.8 | 1,249.9 | 1,008.6 | 247.9 |

We summed file lengths in the open database directory, including WAL, SST, metadata and logs. We sampled after each operation. The actual peak between samples or during manual compaction may be higher. After reopening, the directory measured 247.9 MiB. Automatic compaction stayed enabled. We forced a flush and full compaction after each phase, so the results do not predict growth over 300 uninterrupted operations.

## Write volume in MiB

| Phase | Logical per track, mean | Logical total | WAL | Flush and compaction during writes | Final flush and compaction | WAL and SST total |
|---|---:|---:|---:|---:|---:|---:|
| Add | 7.25 | 724.66 | 724.66 | 827.49 | 316.54 | 1,868.67 |
| Delete | 6.98 | 697.66 | 697.66 | 845.61 | 272.90 | 1,816.16 |
| Reindex | 6.74 | 674.44 | 674.44 | 805.81 | 268.92 | 1,749.16 |

RocksDB reports logical batch bytes separately from bytes written to the WAL and SST files. The last column sums WAL, flush and compaction counters once each. It excludes device-level amplification and file system metadata. The earlier 13.2 MiB result was one fixed-width batch. This test measures averages for the current delta format.

The first run checked each track immediately. It took 45.78, 42.26 and 44.77 seconds of write calls respectively. The second run above verified each group after compaction. Both passed exact comparisons of the affected tracks' occurrences and counts, plus checks of other tracks sharing sampled hashes. Neither run tested a larger catalog.

Keep the current encoding. First evaluate skipping identical replacements and compare continuous imports with automatic compaction alone. Measure the same workload on a larger catalog before estimating future write costs.

## Reproduction and data

The [300 operation records](2026-12-13-mutations.csv) contain elapsed
milliseconds and sampled directory bytes. The [phase counters](2026-12-13-mutations.json)
include logical writes, WAL, flush and compaction bytes.

Use an isolated pre-V22 database copy with an index on `audio_fingerprints(track_id)`. Set `FINGERPRINT_MUTATION_URL` to its JDBC URL. The test rolls back the SQL migration and uses a temporary RocksDB directory.

For these benchmarks, save the following temporary Gradle init script as `benchmark.gradle` in `backend`. It applies only to commands that pass `-I benchmark.gradle`. Remove it after the run.

```groovy
allprojects {
    tasks.withType(Test).configureEach {
        maxHeapSize = '2g'
        systemProperty 'junit.jupiter.execution.timeout.default', '40m'
    }
}
```

Run from `backend`. Use `gradlew.bat` on Windows. Check that the test ran, since JUnit skips it when the URL is missing.

```sh
./gradlew -I benchmark.gradle test --tests '*FingerprintMutationBenchmarkTest' --rerun-tasks --info
```

- [Java benchmark](../../../../backend/src/test/java/com/norbertfila/hashtune/repository/fingerprint/FingerprintMutationBenchmarkTest.java)
- [Follow-up on batching and continuous writes](2026-12-14-rocksdb-recognition.md)
