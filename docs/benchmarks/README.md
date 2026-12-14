# Benchmarks

## Architecture report

Start with the [14 December paired HTTP results](recognition/results/2026-12-14-paired.md)
for the measured change, raw observations, storage costs and replay instructions.

Use the [paired HTTP protocol](recognition/paired.md) for all new PostgreSQL
and RocksDB comparisons. It pins the reference build and private fixtures,
defines cold and warm runs, and separates raw observations from analysis.
The [single-run procedure](recognition/methodology.md) remains available
for diagnostics and preset development.

| Evidence | Scope |
|---|---|
| [PostgreSQL import](indexing/results/2026-12-13-baseline.md) | Historical host, versions, throughput and resource use |
| [HTTP pilot](recognition/results/2026-12-13-presets.md) | Historical PostgreSQL responses, uncontrolled cache |
| [Storage and replay](indexing/results/2026-12-13-rocksdb.md) | Fresh index size and scoring from stored hashes |
| [Write costs](indexing/results/2026-12-13-rocksdb-mutations.md) | Production single-track writes on a copy |
| [Engine and write experiments](indexing/results/2026-12-14-rocksdb-recognition.md) | Audio engine calls and continuous writes. Batch and digest paths are prototypes. |

These are dated observations. Proposed workloads and projected savings
are separate from measurements. The storage decision is RocksDB with
Zstandard and delta encoding.

## Existing procedures

Start with the [indexing baseline](indexing/results/2026-12-13-baseline.md)
for measured throughput, storage growth, stage timings, and validation.
Follow the [indexing methodology](indexing/methodology.md) to repeat the run.

See the [recognition pilot](recognition/results/2026-12-13-presets.md) for
song accuracy and latency across seven presets. Use the
[recognition procedure](recognition/methodology.md) to repeat the test
and compare backend builds.

## Tools

| Task | Script | Output |
| --- | --- | --- |
| Measure serial imports on an empty catalog | [Indexing capacity](../../tools/benchmarks/indexing_capacity.py) | Local run directory with JSON, JSONL, and logs |
| Check indexing events against row counts per track | [Log audit](../../tools/benchmarks/audit_indexing_logs.py) | JSON with checks per indexing attempt |
| Test recognition on a fixed catalog and compare runs | [Recognition](../../tools/benchmarks/recognition.py) | JSONL per run and comparison on stdout |

Run these commands from the repository root. Install Python and the `requests`
package first. The unit tests use temporary files and require no running backend.

```powershell
python -m unittest discover -s tools/benchmarks/tests -t .
python tools/benchmarks/indexing_capacity.py run --help
python tools/benchmarks/audit_indexing_logs.py --help
python tools/benchmarks/recognition.py --help
python tools/benchmarks/recognition.py compare --help
```

The audit takes one JSONL stream of DEBUG logs and a JSON object that maps
track IDs to fingerprint counts from PostgreSQL. Decompress rotated logs and
combine them in time order before running the audit.

Keep audio, database dumps, credentials and application logs private.
Publish reviewed measurements and reports under
`indexing/results/` or `recognition/results/`.
