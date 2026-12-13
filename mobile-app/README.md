# HashTune Mobile

Native iOS and Android client built with Expo SDK 57, React Native 0.86, React 19, Expo Router and TypeScript. 

## Features

- Anonymous Supabase session persisted in Expo SecureStore.
- Native microphone capture with a 12-second cap, stop/identify and cancel.
- Upload of a finalized AAC/M4A sample to the Spring Boot API.
- Matched, no-match and invalid-audio results.
- Owner-scoped recognition history, pagination, refresh and confirmed clear-all.
- Authenticated sample download with token refresh and local-file playback, paused when leaving the screen or backgrounding. Temporary playback files are removed when the player unmounts.
- Public library browsing for tracks, albums and artists, with search and source filters.
- System light/dark mode, scalable text, accessible buttons and reduced-motion animations.

## Start with Expo Go

Requirements: Node.js compatible with Expo SDK 57, npm, a matching Expo Go version and a reachable HashTune backend with Supabase JWT validation enabled.

Run these commands from `mobile-app/`:

```sh
npm ci
npm start
```

Before starting, create `mobile-app/.env` from `.env.example` and provide your own public values:

```dotenv
EXPO_PUBLIC_API_URL=http://192.168.1.100:8080
EXPO_PUBLIC_SUPABASE_URL=https://your-project.supabase.co
EXPO_PUBLIC_SUPABASE_PUBLISHABLE_KEY=your-publishable-key
```

Restart Expo after changing these variables. The API URL must be an origin, without `/api/v1`, query parameters or embedded credentials. It is inlined into the JavaScript bundle at build time.

| Device                            | Local API URL                   |
| --------------------------------- | ------------------------------- |
| Physical phone                    | `http://<computer-LAN-IP>:8080` |
| Android Studio emulator           | `http://10.0.2.2:8080`          |
| iOS simulator on the backend host | `http://127.0.0.1:8080`         |
| Preview/production build          | Reachable HTTPS API origin      |

The phone and computer must be able to reach each other, port 8080 must be published/listening and the firewall must allow the connection. `localhost` on a phone is the phone, not the computer. On Windows, use PowerShell's `Get-NetIPAddress -AddressFamily IPv4` to identify the LAN address.

```sh
npm run android
npm run ios
```

Android emulator support requires Android SDK/ADB. The iOS simulator requires macOS/Xcode; a physical iPhone can use Expo Go from this Windows-hosted project.

`npx expo start --go --tunnel` tunnels Metro's bundle server only. It does not expose the backend or rewrite artwork URLs. The configured API origin must remain reachable independently.

## Backend authentication

Use the same Supabase project as the backend. Enable anonymous sign-ins and configure the backend's issuer, JWKS and audience. Turn the development fallback identity off when testing real identity isolation.

The app restores the existing anonymous identity before creating a new one. Refresh is serialized through Supabase's process lock and follows native foreground/background lifecycle. An HTTP 401 triggers one token refresh; uncertain recognition POSTs are not automatically replayed. Rate-limit errors expose the backend's `Retry-After` and recognition waits before another attempt.

History belongs to `issuer + subject`, not to a physical device identifier. Browser and phone anonymous sessions have independent histories. Losing the anonymous session can make prior history inaccessible. No account login or cross-device synchronization is implemented.

Supabase provides authentication only. Tracks, fingerprints, recognitions and recordings remain on the HashTune backend. Recordings are saved with recognition history by the server. Clear-all deletes this session's history and associated recordings. No single-entry deletion or full-track playback endpoint exists.

## Architecture

```text
mobile-app/
  app/                    Expo Router routes and layouts
  assets/                 Generated HashTune logos and native icons
  src/
    components/           Shared native UI
    features/
      recognition/        Recording session, native audio adapter, result UI
      history/            Owner-scoped queries, entries and sample playback
      library/            Search, filters and paginated resource lists
    lib/
      api/                HTTP transport, Zod contracts, endpoint adapter
      auth/               Anonymous session and secure provider adapter
      config.ts           Public environment validation
    theme/                Frontend-aligned colors and font roles
  docs/                   Contract, reference analysis and acceptance checklist
  scripts/                Reproducible brand asset generation
```

Routes do not implement business workflows. Feature hooks compose native capabilities and API calls; components render state. The recording coordinator has injected ports and can be tested without React Native. Server authorization and recognition rules remain server-side. There is no duplicate local SQL database or domain framework.

## Checks

```sh
npm run check
npx expo-doctor
npx expo install --check
npm run export:native
```

`check` runs strict TypeScript, ESLint with zero warnings, Prettier and Vitest. Tests cover transport errors and cancellation, session preservation and initialization races, multipart/endpoint contracts, recognition cancellation/cooldowns and theme alignment. Native export produces Hermes bundles for iOS and Android; it is not an APK/IPA build or a phone test.

```sh
npm run generate:brand
```

This regenerates native assets from the existing logos in `../frontend/public/`. Generated assets are committed so starting the app does not depend on running this script.

## Native builds

Start in Expo Go. When validating app-specific permissions, splash screens and signing, use the prepared EAS profiles. Log in to your Expo account and link the project before building:

```sh
npx eas-cli@latest login
npx eas-cli@latest init
```

Set the three `EXPO_PUBLIC_*` values in the selected EAS environment. They are public bundle configuration, not server credentials. Preview and production JavaScript require HTTPS. Production native config also disables development cleartext access.

```sh
npx eas-cli@latest build --profile development --platform android
npm run start:dev-client
npx eas-cli@latest build --profile preview --platform android
npx eas-cli@latest build --profile preview --platform ios
```

The development profile includes `expo-dev-client`; preview is an installable internal build and Android produces an APK. iOS internal distribution needs the relevant Apple account, signing and registered devices. Production targets app-store builds. Project linking, cloud builds, signing and store submissions have not been performed here.
