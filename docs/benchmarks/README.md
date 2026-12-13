# Benchmarks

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

Keep audio and raw logs local. Publish reviewed reports under
`indexing/results/` or `recognition/results/`.
