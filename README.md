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

The default local setup supports imports without a token.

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

## Authentication

The default Compose setup uses a local identity with admin access. It does not
need a Supabase project or an access token. Use it for local development.

| Mode | Backend settings | Import access |
| --- | --- | --- |
| Local development | `IDENTITY_PROVIDER_ENABLED=false`, `IDENTITY_PROVIDER_DEVELOPMENT_FALLBACK_ENABLED=true` | No token needed. |
| Supabase sign-in | `IDENTITY_PROVIDER_ENABLED=true`, `IDENTITY_PROVIDER_DEVELOPMENT_FALLBACK_ENABLED=false` | Admin user access token needed. |

Exactly one mode must be enabled. For a local web run, leave the
`NEXT_PUBLIC_SUPABASE_*` values unset in `frontend/.env.local` and restart
Next.js. The backend uses one shared local identity for history and rate limits.

For a setup with user sign-in, Supabase handles authentication. HashTune keeps its app data in local PostgreSQL and
stores fingerprints in RocksDB. Set up a Supabase project with anonymous sign-in
and email sign-in enabled.

Create `frontend/.env.local` with your project URL and publishable key.

```dotenv
NEXT_PUBLIC_SUPABASE_URL=https://<project-ref>.supabase.co
NEXT_PUBLIC_SUPABASE_PUBLISHABLE_KEY=<publishable-key>
```

In `devenv/compose.yaml`, set these values under `backend.environment`.

```yaml
IDENTITY_PROVIDER_ENABLED: "true"
IDENTITY_PROVIDER_DEVELOPMENT_FALLBACK_ENABLED: "false"
IDENTITY_PROVIDER_ISSUER_URI: https://<project-ref>.supabase.co/auth/v1
IDENTITY_PROVIDER_JWK_SET_URI: https://<project-ref>.supabase.co/auth/v1/.well-known/jwks.json
IDENTITY_PROVIDER_AUDIENCE: authenticated
```

The backend accepts ES256 tokens. Use an ES256 signing key in Supabase.
Restart the frontend and run the Compose start command again after these changes.
Compose does not load `backend/.env` into the container by default.

### Admin access

Create an email user in Supabase. Set its trusted `app_metadata.role` to `admin`
through the Supabase dashboard or Admin API. A Custom Access Token hook must copy
this value into a top-level `roles` claim. Run this SQL in the Supabase SQL Editor.

```sql
create or replace function public.custom_access_token_hook(event jsonb)
returns jsonb language plpgsql stable as $$
declare claims jsonb := event->'claims';
begin
  claims := jsonb_set(claims, '{roles}',
    case when claims->'app_metadata'->>'role' = 'admin'
      then '["admin"]'::jsonb else '[]'::jsonb end, true);
  return jsonb_build_object('claims', claims);
end;
$$;
grant usage on schema public to supabase_auth_admin;
grant execute on function public.custom_access_token_hook(jsonb) to supabase_auth_admin;
revoke execute on function public.custom_access_token_hook(jsonb) from anon, authenticated, public;
```

Enable this function under **Authentication → Hooks → Custom Access Token**.
Sign in again to get a new token. The backend checks `roles: ["admin"]` for
imports and other admin actions.

Pass the user's access token to the import tool through `HASHTUNE_ACCESS_TOKEN`.
This applies only when JWT authentication is enabled.

```powershell
$env:HASHTUNE_ACCESS_TOKEN = "<admin user access token>"
```

A publishable key does not grant admin access. Never put a service role key in
the frontend or Git.

> [!IMPORTANT]
> In Supabase mode, imports need a user token with the admin role.
> In local development mode, the API grants admin access without a token.

## Project guide

- `backend/` holds the Spring Boot API and the code that matches songs.
- `frontend/` and `mobile-app/` hold the web and mobile apps.
- `devenv/` holds the local Docker setup.
- `tools/` holds the import and benchmark tools. See the [benchmark guide](docs/benchmarks/recognition/paired.md) to compare runs.
