# Baseline environment — 2026-12-13

This snapshot describes the [hourly baseline](2026-12-13-baseline-3600.md).
The test started at 17:00:11 UTC (18:00:11 Europe/Warsaw).
Use the [test protocol](../indexing-capacity.md) to repeat the procedure.

## Host and runtime

| Component | Measured value |
| --- | --- |
| Host OS | Windows 10 Pro, 64-bit, version 10.0.19045, build 19045 |
| CPU | Intel Core i5-12600KF, 10 physical cores, 16 logical processors |
| Host RAM | 68,539,142,144 bytes (63.83 GiB usable physical memory) |
| Runner | Python 3.13.5 on Windows, started from PowerShell |
| Docker Engine | 28.1.1, Linux containers in Docker Desktop through WSL2 |
| Docker kernel / architecture | 6.6.87.2-microsoft-standard-WSL2 / x86_64 |
| Docker resources | 16 logical processors, 33,565,102,080 bytes (31.26 GiB) visible RAM |
| Docker storage driver | overlayfs; named volumes inside the Docker Linux environment |
| Backend JVM | Java 21.0.12.1, 1 GiB maximum heap |
| Backend container | 2 GiB memory limit; no explicit CPU quota |
| Decoder | FFmpeg 8.0.1-3ubuntu2 |
| Database | PostgreSQL 17.12, postgres:17-alpine |
| Object storage | MinIO RELEASE.2025-09-07T16-13-09Z |

The Windows C: volume uses NTFS on a GIGABYTE GP-AG70S2TB-P NVMe SSD.
The source E: volume uses NTFS on a ST1000DM003-1CH162 SATA HDD.
The physical location and allocated size of the Docker VM disk image were not
captured. Container volume sizes do not describe that disk image.

## Input library

| Property | Value |
| --- | --- |
| Source directory | E:\Music\AAC256 |
| Source | Existing local music library, arranged in artist and album folders |
| Candidate files | 2456 M4A files, found recursively |
| Total candidate file size | 19,183,261,262 bytes (17.87 GiB) |
| Minimum / maximum file size | 587,463 / 71,458,676 bytes |
| Selection | Sort paths without case distinctions, then shuffle with seed 813 |
| Manifest SHA-256 | f5a57e2b46fe91fd8b12c08b2c9ac74c4f41ca9ef86a72dac839038eea1775d9 |

These are real songs, not generated test signals. The AAC256 folder is the
candidate pool; the test does not require indexing the whole folder. It admits
files in manifest order for 3600 seconds, then waits for the last job to finish.
Artwork, playlists, and other non-M4A files are excluded from selection.

The first manifest file was checked with FFprobe: AAC-LC, about 255 kb/s,
44.1 kHz, stereo, 130.54 seconds. This is one checked file, not a validation of
every file. The full library duration and codec distribution were not measured
before the run. There is no selection by genre or duration, and no fixed-length
clipping. File sizes and durations vary.

The local manifest records file order, byte size, and modification time. The
runner records SHA-256 for each admitted file. Preserve these local artifacts:
the seed alone cannot reproduce the same input after files are added or changed.
The private music files and individual paths are not included in the repository.

## Execution and measurement

The Windows runner reads a file from E:, calculates its checksum, then reads it
again for an authenticated multipart upload to localhost:18090. The Linux backend
stores retained audio in MinIO, decodes audio with FFmpeg, generates fingerprints,
and writes the index to PostgreSQL. The source folder is not mounted in the API
container. Host file reads and upload are part of the measured elapsed time.

The dedicated ht-capacity project starts with empty PostgreSQL and MinIO volumes.
The backend has one indexing worker. The runner submits one file and polls every
0.5 seconds until its job ends before it submits another. JVM startup and database
migrations finish before timing starts. No audio warm-up is used.

The spectral-v1 profile uses mono audio at 22050 Hz, an FFT window of 2048,
a frame hop of 512, fan-out 10, and at most 20 peaks per second. The complete
algorithm settings are stored in the local run.json. Profile ID:
`6c5fe55ae9937906f04eb7f7d22ada3959199695ad7d9731641c138ff27649e8`.

Audio retention, DEBUG pipeline logs, observability and benchmark profiles, and
100% trace sampling are enabled. These costs are part of this baseline. Grafana
is available at localhost:13090. CPU samples cover the backend container and its
FFmpeg processes; they exclude the Windows runner, database, storage, and
observability services. Disk scopes and sampling limits are in the test protocol.

The machine is also used for normal Windows work. Other applications and Docker
services can consume resources. There are no other ingestion requests to this
test stack, but the host is not fully isolated. This is a local serial-import
baseline; it does not measure concurrent imports or recognition accuracy.

## Build identity

| Artifact | SHA-256 |
| --- | --- |
| Copied backend JAR | 48c460587ebd31225f6ac0f9d43f572625678dcc131727e819ec33667b76288b |
| Backend image | 7ccf12fb689fa6514e2c40d9c495d85d1c19e9a0601949c2d7fff974ad8a791a |
| PostgreSQL image | f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73 |
| MinIO image | 14cea493d9a34af32f524e538b8346cf79f3321eff8e708c1e2960462bd8936e |

The runner started before the benchmark commits were rewritten. Its run.json
records revision `2160d959c634e4e9e471b92d9383a4b7720584e1`. The recreated
benchmark implementation is commit `263e9e0`; later edits changed documentation
and report wording. The measured backend code is from `b89b1f9`. The running JAR
was not replaced. Use its checksum to identify the measured binary; the JVM
reports its source revision as unknown.
