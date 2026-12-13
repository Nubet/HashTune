import argparse
import sqlite3
import sys
import threading
from pathlib import Path

import audio
import dataset


def main():
    parser = argparse.ArgumentParser(description="HashTune Dataset Lab")
    parser.add_argument("source", type=Path, help="Folder, plik audio albo queue.sqlite")
    parser.add_argument("--output", type=Path, default=Path.home() / "HashTune Datasets")
    parser.add_argument("--preset", choices=audio.PRESETS, default="clean")
    parser.add_argument("--limit", type=int, default=10)
    parser.add_argument("--count", type=int, default=1)
    parser.add_argument("--duration", type=float, default=5)
    parser.add_argument("--seed", type=int)
    parser.add_argument("--report", type=Path)
    parser.add_argument("--csv", action="store_true")
    args = parser.parse_args()
    source = args.source.resolve()
    stop = threading.Event()

    def progress(done, total, label):
        print(f"[{done}/{total}] {label}", file=sys.stderr)

    try:
        if source.name == "queue.sqlite":
            result = dataset.run_queue(source, stop, progress)
        else:
            config = dataset.settings(args.preset, args.duration, args.count, args.limit, args.seed, args.csv)
            library, files = (source.parent, [source]) if source.is_file() else (source, [])
            result = dataset.queue_tracks(args.output.resolve(), library, files, config, args.report, stop, progress)
        print(result)
        return int(bool(result.failures))
    except (ValueError, OSError, sqlite3.Error) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    sys.exit(main())
