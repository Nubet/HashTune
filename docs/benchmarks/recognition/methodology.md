# Music recognition benchmark

For architecture comparisons use the [paired HTTP protocol](paired.md).
This page describes the single-run diagnostic tool. Its comparison mode
requires identical server runtime fields, including the storage mode.

Measure how often HashTune returns the right artist and song, and how long a
request takes. The [runner](../../../tools/benchmarks/recognition.py) sends
one WAV per request and scores only the top result. See the [pilot report](results/2026-12-13-presets.md)
for measured values and limits.

## 1. Prepare the backend

Use PowerShell from the repository root and Python 3.10 or later.

1. Use a clean backend checkout. Set `$env:BUILD_REVISION = git rev-parse HEAD`
   before running `.\backend\gradlew.bat -p backend bootJar`. For Docker, pass
   the same revision as the `BUILD_REVISION` build argument.
2. Start this build on an isolated stack with the `benchmark` Spring profile
   and the spectral engine. Use the [indexing procedure](../indexing/methodology.md)
   to prepare the catalog. Keep it fixed during measurement.
3. Set `HASHTUNE_ADMIN_TOKEN` in the shell to a valid admin JWT. Keep it out
   of scripts and reports. The runner reads `GET /api/v1/admin/benchmark-context`
   and sends multipart field `file` to `POST /api/v1/admin/benchmark-recognitions`.
4. Wait for indexing to finish. The runner requires a known revision, at least
   one indexed track, zero busy jobs and one compatible fingerprint profile.
   If a new build needs a new index, rebuild it before testing. Keep catalog
   IDs fixed.

## 2. Choose the input

**Repeat the pilot.** Reuse the seven preset folders from the
[private input archive](paired.md#preserve-and-restore-inputs).
Preserve the WAV files, manifests and catalog snapshot.
The [clip list](results/2026-12-13-clips.csv) contains hashes and measurements.
It contains no audio. A seed alone cannot restore a changed library.

**Start a new experiment.** Use the [dataset builder](../../../tools/audio-dataset-builder/README.md).
Use a folder of indexed tracks and a matching import report. The report maps
relative paths to IDs. It does not filter the source folder. Use a new output
root outside the library. Replace the example paths.

~~~powershell
$library = 'E:\Music\indexed-subset'
$report = 'E:\Benchmarks\import.jsonl'
$dataset = 'E:\Benchmarks\clips-42'
$presets = 'clean','light_noise','moderate_noise','heavy_noise','extreme_noise','phone_speaker','poor_microphone'
foreach ($preset in $presets) {
    uv run --locked --directory tools/audio-dataset-builder cli.py $library --report $report --output $dataset --preset $preset --limit 30 --count 1 --duration 5 --seed 42
    if ($LASTEXITCODE) { throw "Generation failed for $preset" }
}
~~~

Each selected file needs an import record with a relative `path`, status
`INDEXED` and a `trackId` UUID from the test catalog. Verify each source
SHA-256 against its indexed checksum. Check each `dataset.json` for a complete
batch, 30 tracks, 30 samples and zero failures.

The runner reads every `samples.jsonl` under the root. It joins each sample to
the adjacent `tracks.jsonl` by local `track_id`. The external `hashtune_track_id`
is the expected UUID. Keep artist and title for edition scoring. A positive
sample needs a UUID. A negative sample must set `expected.match` to `false`.
Use verified audio outside the catalog for negatives.

Check the seven paired groups before testing. For new input, change the path
and omit the final CSV comparison.

~~~powershell
@'
import csv
from collections import defaultdict
from pathlib import Path
from tools.benchmarks.recognition import load_dataset

samples, digest = load_dataset(Path("reports/local-presets-42"))
groups = defaultdict(set)
for s in samples:
    assert s["expected_track_id"] and s["artist"] and s["title"]
    assert s["duration_ms"] == 5000
    groups[s["preset"]].add((s["expected_track_id"], s["source_start_ms"]))
assert len(samples) == 210 and len(groups) == 7
assert all(group == groups["clean"] for group in groups.values())
assert len({key for key, offset in groups["clean"]}) == 30
print(digest)
with open("docs/benchmarks/recognition/results/2026-12-13-clips.csv") as f:
    reference = sorted((r["preset"], r["wav_sha256"]) for r in csv.DictReader(f))
assert sorted((s["preset"], s["checksum"]) for s in samples) == reference
'@ | python -
if ($LASTEXITCODE) { throw 'Input check failed' }
~~~

## 3. Run and compare

Record host CPU, memory, Docker limits, cache policy, telemetry, background
load and Python, Java and FFmpeg versions. Keep them fixed. Set the URL,
dataset and environment label to match the actual setup. Use an existing
output directory and a new filename for each run.

~~~powershell
$dataset = 'reports/local-presets-42'
$api = 'http://127.0.0.1:18090'
$machine = 'Windows host, Docker Linux, 16 logical CPUs, 1 GiB JVM heap, idle'
$run = 'baseline'
python tools/benchmarks/recognition.py --dataset $dataset --backend $api --output "reports/$run.jsonl" --label $run --environment $machine --seed 42 --repeat 1 --warmup 3 --concurrency 1 --timeout 60
if ($LASTEXITCODE) { throw 'Inspect the incomplete or invalid run' }
~~~

The runner sorts manifest paths, reads rows in file order, repeats the list,
then shuffles it with the run seed. The first three requests warm up the
backend. The full shuffled list then runs once, one request at a time.
Warm-ups do not count. The timeout is in seconds. There are no retries.

Deploy the candidate, set `$run = 'candidate'` and repeat the runner command.
Compare the two reports.

~~~powershell
python tools/benchmarks/recognition.py compare reports/baseline.jsonl reports/candidate.jsonl
~~~

Each JSONL report contains a header, warm-ups, measured samples and a summary.
Optional `--grafana URL` adds stage diagnostics where trace data is available.
Check diagnostic coverage. Request errors or changes in build, profile,
matching settings, catalog, index, runtime, telemetry or process during the
run invalidate the report. Check `valid` before using the results.

Comparison requires valid reports with the same scoring rules, dataset ID,
workload, environment label, client, catalog ID and server runtime. The dataset
ID includes manifest bytes, relative paths and WAV checksums. Renaming a folder
can change it. Builds and matching settings may differ between runs.
A latency ratio is candidate divided by baseline. Below 1 means lower latency.
Keep timeout and machine load fixed. The tool cannot verify them.

## 4. Interpret the scores

Rule `artist-title-v1` checks the UUID first. An exact UUID is a
`correct_match`. For a different UUID, both artist and title must match
after normalization to count as `alternate_edition`. Missing labels cannot
establish an edition match. Any other returned track is a `wrong_match`
for a positive sample. No result is a `no_match`.

Normalization uses Unicode NFC, case folding, straight apostrophes for U+2019
and collapsed whitespace. It removes trailing title labels for remaster,
remastered, single version and album version in parentheses, brackets or
after a spaced dash. Remaster labels may include a four-digit year.
Live, remix, cover and featured artist labels remain. Album names do not count.
Different recordings can share the same labels.

| Metric | Calculation |
| --- | --- |
| Song accuracy (primary), also `positive_accuracy` | Exact IDs plus alternate editions divided by all positive requests |
| Exact track accuracy | Exact IDs divided by all positives |
| False negative rate | Positive requests with no match divided by all positives |
| Wrong match rate | Positive requests with a different song divided by all positives |
| Negative false positive rate | Negative requests with any match divided by all negatives |
| Overall accuracy | Correct songs plus correct rejections divided by all requests |
| Offset error | Absolute difference between returned and source positions in ms, only for exact IDs with both positions |
| Latency | Client time from sending the prepared request through reading and parsing the response, excluding errors |
| Throughput | Measured requests divided by wall time in seconds, excluding warm-ups |

Rates use fractions from 0 to 1. A missing denominator gives `null`.
P50, P95 and P99 use linear interpolation at index `(n - 1) * p` in sorted
values. Report counts with percentages. Repeated clips do not increase the
number of independent songs.
