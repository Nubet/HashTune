# Audio Dataset Builder

Create labeled WAV clips for music recognition tests. The GUI and CLI use the same generator.

## Run

Install uv, Python 3.10+, FFmpeg and FFprobe. Add both executables to PATH.
The GUI requires Tkinter. Microphone recording also requires PortAudio.

Run these commands from the repository root. Choose the GUI or the CLI.

```powershell
cd tools/audio-dataset-builder
uv run --locked app.py
uv run --locked cli.py "E:\Music\AAC256" --limit 10 --count 2 --duration 5 --preset heavy_noise --seed 42 --csv
```

The example selects up to 10 tracks and saves two 5-second clips per track.
By default, the generator saves one clean 5-second clip per track for up to 10 tracks.

- Pass a folder or a single audio file. Use `--output` to change the default output folder (`~/HashTune Datasets`).
- Keep the input, seed, limit, count and duration fixed to compare presets on the same clips. Start times are unique per track. Clips can overlap.
- Use `--report` with a HashTune import report to link indexed tracks by relative path. Select the same library root used for import.
- To resume a batch, pass its `queue.sqlite` file instead of the audio source.

## Presets

| Preset | Effect |
| --- | --- |
| `clean` | No added effects |
| `light_noise` | Pink noise, 20 to 30 dB SNR |
| `moderate_noise` | Pink noise, 10 to 20 dB SNR |
| `heavy_noise` | Pink noise, 0 to 10 dB SNR |
| `extreme_noise` | Pink noise, -10 to 0 dB SNR |
| `phone_speaker` | 300 to 3400 Hz band and dynamic range compression |
| `poor_microphone` | 180 to 4200 Hz band, soft clipping and pink noise at 8 to 15 dB SNR |

## Output

Each batch gets a new folder. Send only the WAV files to the recognition engine.
Join the two manifests by `track_id` to check the results.

| File | Contents |
| --- | --- |
| `dataset.json` | Format version, settings, seed, counts and completion status |
| `tracks.jsonl` | Source paths, audio metadata and optional HashTune IDs |
| `samples.jsonl` | Clip paths, track IDs, offsets and durations in ms, presets and transformations |
| `samples/*.wav` | Mono PCM16 audio at 22,050 Hz without source tags |
| `samples.csv` | Optional export of the sample manifest |
| `errors.jsonl` | Failed tracks and error messages |

Each clip expects a match. Verify that the target catalog contains the source tracks.
The recognition benchmark requires a HashTune ID for each positive sample.
Its primary metric, `song_accuracy`, counts exact IDs and matches with the same
artist and title. It ignores case, repeated spaces and release labels such as
`(Remaster)` and `(Single Version)`. Live and remix labels stay in the title.
`exact_track_accuracy` counts only matching IDs. Both metrics use all positive
samples, including missed songs. Negative samples are scored separately.

Microphone mode uses a separate manifest with offsets relative to the saved recording.

Run tests with `uv run --locked python -m unittest`.
