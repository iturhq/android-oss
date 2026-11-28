# Itur Android Client

[![CI](https://github.com/iturhq/android-oss/actions/workflows/ci.yml/badge.svg)](https://github.com/iturhq/android-oss/actions/workflows/ci.yml)
[![codecov](https://codecov.io/gh/iturhq/android-oss/graph/badge.svg)](https://codecov.io/gh/iturhq/android-oss)
[![License: GPL v3](https://img.shields.io/badge/License-GPL%20v3-blue.svg)](https://www.gnu.org/licenses/gpl-3.0)
[![Min SDK 24](https://img.shields.io/badge/minSdk-24-brightgreen.svg)](https://developer.android.com/about/versions/nougat)
[![Kotlin 2.3](https://img.shields.io/badge/Kotlin-2.3-purple.svg)](https://kotlinlang.org/)

Android app for the **Itur** group activity tracking system.
Participants join a shared map session, see each other's real-time positions, and coordinate through a minimal, map-first interface.

## Features

- **Live map**: follows the user's position using [MapLibre](https://maplibre.org/).
- **Join via QR**: scan a QR code to join an ongoing activity.
- **Start & manage activities**: signed-in organisers start activities, share a QR for others to join, and end the session. Participants can request the organiser's attention; the app receives operator broadcasts.
- **Google Sign-In**: Firebase-backed authentication for a Firebase project configured with the Google provider. Signed-in users can become organisers.
- **Real-time positions**: participant and organiser locations synced through Firestore.
- **Local flavour**: development build that targets the Firebase Emulator Suite; it requires no production Firebase configuration.

## Tech stack

Written in [Kotlin](https://kotlinlang.org/), with a [multi-module Clean Architecture](https://developer.android.com/topic/modularization) layout and [Hilt](https://dagger.dev/hilt/) for dependency injection.
The UI is built entirely with [Jetpack Compose](https://developer.android.com/compose) and [Material 3](https://m3.material.io/), using [Jetpack Navigation](https://developer.android.com/guide/navigation) between screens.
Maps are rendered by the [MapLibre Android SDK](https://maplibre.org/maplibre-native/android/api/).
Authentication and live data sync run on [Firebase Auth](https://firebase.google.com/docs/auth) and [Cloud Firestore](https://firebase.google.com/docs/firestore).
User preferences are persisted with [Jetpack DataStore](https://developer.android.com/topic/libraries/architecture/datastore) using [Protocol Buffers](https://protobuf.dev/) (via [Wire](https://github.com/square/wire)).
QR codes are scanned with [ML Kit](https://developers.google.com/ml-kit/vision/barcode-scanning) and generated with [ZXing](https://github.com/zxing/zxing).
Code style is enforced by [KTLint](https://pinterest.github.io/ktlint/) via [Spotless](https://github.com/diffplug/spotless).

## Module structure

```
app/
core/
  auth/          Firebase authentication
  data-api/      Repository interfaces and backend contracts
  data-firebase/ Firebase repository implementations
  data-fake/     Deterministic repositories for tests
  data/          Application data wiring
  datastore/     User preferences (DataStore)
  datastore-proto-jvm/  Protocol Buffer schema and generated types
  domain/        Business logic, use cases
  location/      Location services
  model/         Shared data models
  ui/            Shared Compose components
feature/
  map/           Main map screen and ViewModels
```

## Build flavours

* `local`: Connects to the Firebase Emulator Suite supplied by the private administrator project. It uses bundled local Firebase placeholders and no-op observability.
* `prod`: Live Firebase backend, requires `local.properties` and `google-services.json`. Reports crashes/performance to Firebase.

Deterministic fake repositories are test infrastructure only; there is no installable demo flavour.

## Prerequisites

- Android Studio Meerkat or later
- JDK 17
- Android SDK with API 36 platform

## Getting started

### Local development build (no production Firebase configuration required)

Copy `local.properties.example` to `local.properties` and provide `MAPLIBRE_API_KEY` and
`MAPTILER_API_KEY`. To use Google Sign-In, also provide `GOOGLE_WEB_CLIENT_ID`; without it,
the app can run anonymously but cannot start an activity.

```bash
./gradlew assembleLocalDebug
```

Install the resulting APK on an Android Emulator:

```bash
./gradlew installLocalDebug
```

The local flavour reaches the host emulator suite through Android Emulator's `10.0.2.2` alias.
It is not configured for a physical device; that requires separate backend routing or a code change.

### Production build

1. Copy `local.properties.example` to `local.properties` and fill in your MapLibre and Google OAuth credentials.
2. Create a Firebase project, enable **Authentication** (Google provider) and **Firestore**, download `google-services.json`, and place it in `app/src/prod/`.
3. Build:

```bash
./gradlew assembleProdDebug
```

### Emulated backend (maintainers)

To test against the emulated backend without using production Firebase data, you need access to the private administrator project that owns the emulator configuration, Firestore rules, and Cloud Functions.

1. In that project, set up and run the Firebase Emulator Suite:
   ```bash
   cd <administrator-project>
   firebase emulators:start --only firestore,auth,functions
   ```

2. Copy `local.properties.example` to `local.properties` and fill in `MAPLIBRE_API_KEY` and `MAPTILER_API_KEY`. To test Google Sign-In, also supply `GOOGLE_WEB_CLIENT_ID`; otherwise the app remains usable as an anonymous participant only.

3. Build and run the `local` flavour:
   ```bash
   ./gradlew installLocalDebug
   ```

The `local` flavour connects to the Firebase Emulator Suite for full-system testing when the private administrator project is available.

## Running the tests

```bash
# Unit tests
./gradlew test

# All instrumented tests, one package at a time (requires a connected device or emulator)
./gradlew fullInstrumentedTest --no-parallel
```

### CI smoke and aplec-lab1 full suite

The `map-screen-instrumented-tests` CI job runs only
`cat.itur.app.feature.map.MapScreenTest` through
`:feature:map:connectedDebugAndroidTest`. It is the per-PR smoke check.

Every instrumented test is assigned to the full-suite lab bundle. From a clean,
committed checkout, push and run it on `aplec-lab1` with the shared lab's
`remote.sh` client:

```bash
hosts/aplec-lab1/remote.sh bundle /path/to/android-oss <40-hex-revision>
hosts/aplec-lab1/remote.sh run \
  /srv/lab/bundles/android-oss-<40-hex-revision> integration
```

The bundle compiles with the digest-pinned API 36 and Java 17 images named in
`lab/soak-d305/*-build-image.txt`, then uses two run-owned API 35 emulators.
The feature-map package runs alone on one emulator while the app and four core
packages run sequentially on the other; no emulator runs two packages at once.
The bundle records every package exit, the Gradle transcripts, the complete
instrumented-source inventory and the aggregate suite assertion in the retained
lab result.
It is used when Android changes need requalification, not for every PR.

## Code style

Spotless enforces KTLint formatting and the project copyright header on every
Kotlin file.  Run before committing:

```bash
./gradlew -I spotless/spotless.gradle.kts spotlessApply
```

## Licence

[GPL-3.0-or-later](https://www.gnu.org/licenses/gpl-3.0.html) — Itur © 2025 Max Noé \<code@itur.cat>

Contributions are accepted under the same public licence and require the
rights and provenance records described in [CONTRIBUTING.md](CONTRIBUTING.md).

---

This project was developed as the practical component of a final degree project at Universitat Oberta de Catalunya (UOC). The [associated academic paper](https://openaccess.uoc.edu/server/api/core/bitstreams/0ac923ef-e562-4ea5-a111-d57ac7154640/content) is available at the UOC's open access repository.
