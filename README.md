# HashTune

HashTune is an audio recognition system that identifies songs from short audio recordings using acoustic fingerprinting.

Inspired by Shazam, it extracts distinctive spectral features from audio and generates fingerprints that are used to identify matching tracks in an indexed music library.

The system uses RocksDB for fast fingerprint lookups, PostgreSQL for relational data, and a Spring Boot backend that serves both web and mobile applications.

## Run locally

You need Docker with Compose, Node.js 20.9 or later, npm, and Python 3.10 or later.
Run these commands in PowerShell from the project root.

### 1. Start the API and data stores

```powershell
docker compose -f devenv/compose.yaml up -d --build --wait
```

Docker builds the Java app and starts PostgreSQL and RustFS. RocksDB runs
inside the Java app. Check [API health](http://localhost:8080/actuator/health/liveness)
for `UP`.

### 2. Add music

Start with a few songs. Replace the path below with your music folder.
The tool reads FLAC, M4A, MP4, and AAC files.

```powershell
python -m pip install -r tools/requirements-flac-importer.txt
python tools/flac_library_importer.py --root "C:\Music" --report reports/library.jsonl
```

> [!TIP]
> Run the same command to resume an import. The tool skips songs that the
> report marks as `INDEXED`. Use a new report file for a fresh database.

### 3. Find a song

```powershell
cd frontend
npm ci
npm run dev
```

Open [HashTune](http://localhost:3000/app). Play a song you added, start
listening in the app, and allow access to your microphone.

To stop the web app, press **Ctrl+C**. From the project root, run
`docker compose -f devenv/compose.yaml down` to stop the other services.

> [!WARNING]
> The `-v` flag deletes the data volumes, including your library and search index.

## Settings

The [Compose file](devenv/compose.yaml) sets the local defaults.

| Setting | Default | Use                                                         |
| --- | --- |-------------------------------------------------------------|
| `BACKEND_PORT` | `8080` | Set the API port on the host.                               |
| `BACKEND_URL` | `http://127.0.0.1:8080` | Set the API address in `frontend/.env.local`.               |
| `RETAIN_LIBRARY_AUDIO` | `false` | Set to `true` in Compose to keep a audio copy of each song. |

If you change the API port, update `BACKEND_URL` and pass the new URL to
the import tool with `--backend`.

## Project guide

- `backend/` holds the Spring Boot API and the code that matches songs.
- `frontend/` and `mobile-app/` hold the web and mobile apps.
- `devenv/` holds the local Docker setup.
- `tools/` holds the import and benchmark tools. See the [benchmark guide](docs/benchmarks/recognition/paired.md) to compare runs.