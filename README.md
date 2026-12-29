# FieldLab

> **A phone compass is not a radiation meter. Measure the room anyway, and prove what actually moved.**

[![CI](https://github.com/manoj-ck2008/FieldLab/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/manoj-ck2008/FieldLab/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android: API 31-37 | 16 KB](https://img.shields.io/badge/Android-API%2031--37%20%7C%2016%20KB-3DDC84.svg)](#build-flavors)
[![Core: C++20 | Kotlin](https://img.shields.io/badge/Core-C%2B%2B20%20%7C%20Kotlin-00599C.svg)](#architecture)

Offline Android room-survey instrument backed by a scalar C++20 math engine, SQLite v3, and deterministic evidence rules. A room survey tool should not need an account, a cloud call, or a made-up safety score to tell you spot B3 shifted by +3.4 uT while your reference spot at B2 moved by +2.9 uT.

Every core calculation runs locally on the phone with zero internet permission, zero cloud backups, and zero neural guesswork. When a sensor is missing, jittery, or unvalidated on hardware, FieldLab says so instead of fabricating a green badge.

## Why It Exists

- **Physics over guesswork:** Measures calibrated magnetic flux density (`uT`), separates the slow DC total from exploratory 50 Hz AC fits (calling out 150 Hz aliasing at 200 Hz sampling), tracks IMU handling windows, and checks your reference point before attributing a change to a spot.
- **Zero-trust privacy by default:** The core APK asks for no `INTERNET`, no `CAMERA`, no `RECORD_AUDIO`, and no location permission. Backups are off (`allowBackup=false`). Clearing an export selection disables preview and export at every layer so empty never widens to "export everything."
- **Match before you subtract:** Comparisons check room, geometry revision, point, device lineage, pose, handset marker, height, mounting, surface, settings, and processing revision. Different poses (`flat` vs `upright`) refuse to subtract. Single baselines show raw deltas and withhold standardized indices. Alerts stay off until held-out hardware surveys earn them.
- **Deterministic core, zero silent magic:** All numerical work lives in header-only C++20 (`-ffp-contract=off`), cross-checked against independent Python/NumPy oracles down to `1e-14`. Spatial interpolation overlays and learned models stay disabled until real room data proves they beat measured cells.

## Architecture

```mermaid
flowchart TD
    UI["Jetpack Compose UI (Off-UI-Thread StateFlow)"] --> CTRL["FieldLabController + Explicit CaptureIntent"]
    CTRL --> COORD["CaptureCoordinator (Monotonic ns, Foreground-Only)"]
    CTRL --> OPT["OpticalSessionController (Optics Flavor Only, In-Memory)"]
    CTRL --> AUX["Passive Wi-Fi 3-Leg / LuxTracker / Isolated Diary"]
    COORD --> JNI["JNI v2 Direct ByteBuffer Bridge (16 KB ELF Aligned)"]
    OPT --> JNI
    JNI --> CPP["Scalar C++20 Core: fieldlab.hpp / optics.hpp / map.hpp"]
    CTRL --> DB[("SQLite v3 + Atomic .flch Raw Chunks (24 h Opt-In)")]
    DB --> CMP["EligibilityPolicy + ComparisonEngine + EvidenceAssembler"]
    DB --> EX["Exchange v2 Streaming ZIP + Destination-Only Replay"]
```

| Directory | What Lives Here |
|---|---|
| `core/` | Scalar C++20 kernels: `fieldlab.hpp` (magnetic quality + 50 Hz fit), `optics.hpp` (NCC + subpixel + robust affine), `map.hpp` (`ZoneMap` kriging + abstention guards) |
| `android/` | Kotlin + Jetpack Compose app, JNI bridge (`cpp/bridge.cpp`), SQLite v3 store, Exchange v2 codec, JVM and Android instrumented suites |
| `tests/` | C++ test binaries (`check.cpp`, `optics_check.cpp`, `zonemap_check.cpp`), NumPy oracle (`oracle.py`), optics C++/NumPy parity (`optics_reference.py`), P04 boundary and scenario checks |
| `tools/` | Host replay CLI (`replay.cpp`), microbenchmark (`bench.cpp`), CSV converter (`convert.py`), 7-mask spatial holdout harness (`survey_extended.py`) |
| `samples/` | Generated synthetic inputs only (zero real handset recordings committed) |
| `docs/` | Concise deep dives: [architecture.md](docs/architecture.md), [exchange-v2.md](docs/exchange-v2.md), [device-testing.md](docs/device-testing.md) |

## Build Flavors

Both flavors package `arm64-v8a` and `x86_64`, use uncompressed 16 KB page-aligned native libraries (`zipalign -P 16`, `0x4000` ELF `LOAD`, `GNU_RELRO`), and install cleanly side-by-side.

| Flavor | Application ID | Permissions Declared | Intended Use |
|---|---|---|---|
| `core` | `dev.fieldlab.probe` | `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | Default permission-minimal room survey app. Live camera capture disabled. |
| `optics` | `dev.fieldlab.probe.optics` | Above + `CAMERA` (optional hardware, on-demand prompt) | Engineering build wiring foreground Camera2 `OpticalSessionController` to `libfieldlab.so`. Frames stay in memory and never touch disk. |

## Quickstart

### 1. Host C++20 Engine, Sanitizers, and NumPy Oracles

Requires a C++20 compiler (`g++` or `clang++`), GNU Make, Python 3.10+, and `numpy`. On Windows, run inside WSL.

```bash
make all
make test-all
ASAN_OPTIONS=detect_leaks=1 make sanitize-all
```

Observed output on Linux x86-64 (GCC 13.3 and Clang 19.1, Python 3.13 + NumPy 2.4.3):

```text
147 native checks passed
{"seed": 683075, "magnetic_runs": 30, "max_fit_error_uT": 5.773159728050814e-15, "max_norm_error_uT": 0.0, "malformed_files_rejected": 8}
14 P04 boundary, precedence, alias and converter checks passed
37 optics checks passed
100 zonemap checks passed
OK exact C++ vs Python/NumPy parity verified (11 fixtures)
```

Run the standalone CLI against bundled synthetic fixtures:

```bash
./build/replay mag samples/synthetic-tone50.csv
./build/replay mag samples/synthetic-alias150.csv
python3 tools/survey_extended.py build/replay samples/synthetic-spike.csv
```

Both generated tones produce ~1 uT RMS at the 50 Hz fit because 150 Hz aliases to 50 Hz at 200 samples/s. That is why FieldLab marks exploratory fits accordingly instead of claiming certainty.

### 2. Android Build, Unit Tests, and Lint

Requires JDK 17, Android SDK 37 (`minSdk 31`), Build Tools `36.0.0`, NDK `28.2.13676358`, and CMake `3.22.1`.

```bash
cd android

# Run all 45 JVM unit tests across both flavors
./gradlew :app:testCoreDebugUnitTest :app:testOpticsDebugUnitTest

# Run Release Lint (0 errors)
./gradlew :app:lintCoreRelease :app:lintOpticsRelease

# Assemble debug APKs
./gradlew :app:assembleCoreDebug :app:assembleOpticsDebug

# Run all instrumented tests on a connected emulator or device
./gradlew :app:connectedCoreDebugAndroidTest
```

### Release Signing

Release builds (`:app:assembleCoreRelease`, `:app:assembleOpticsRelease`) never embed keystore passwords in Gradle files. Supply a local keystore via gitignored `android/local.signing.properties` (`storePassword`, `keyPassword`, `keyAlias` paired with `android/local-test.jks`) or environment variables (`FIELDLAB_LOCAL_KS_PASS`, `FIELDLAB_LOCAL_KEY_PASS`, `FIELDLAB_LOCAL_KEY_ALIAS`). Keep all `.jks`, `.keystore`, and `.signing.properties` files out of Git.

## Verification & Honest Hardware Status

FieldLab separates what is verified in software/emulation from what still requires a physical handset. No hardware reading is fabricated, and no release gate is marked passed without physical proof.

| Gate | Status | Observed Result |
|---|---|---|
| Host C++20 + Sanitizers (GCC 13.3 & Clang 19.1) | Passing | 284 C++ checks (`147` magnetic, `37` optics, `100` ZoneMap), ASan/UBSan/LSan 0 leaks, NumPy oracle `5.77e-15 uT`, 11 C++/NumPy optics parity fixtures |
| Android JVM Suite (`core` + `optics`) | Passing | `45 / 45` passed, `0` failed, `0` skipped |
| Android Instrumented Suite (API 37 `x86_64` 16 KB Emulator) | Passing | `18 / 18` `coreDebug` across 9 suites + `2 / 2` `opticsDebug` (covers F01-F16, 12-combo privacy ZIP decode, F12 repeat isolation, 22-stop F06, 84-stop 9x9, W07 2-restart replay, populated v2->v3 recovery) |
| Signed Release Packaging & 16 KB Runtime Smoke | Passing | `zipalign -P 16` OK, `0x4000` ELF `LOAD` + `GNU_RELRO` on all 4 `.so`, `run-as` refused, v2 -> v3 -> v4 upgrade + live dark/1.3x font toggle + side-by-side `.optics` launch with `0` fatal logcat errors |
| Physical Handset & Human Gates (D1 / D2 / D3) | **Pending Hardware** | Physical handset probe baseline, motion/thermal controls, `arm64-v8a` runtime JNI, API 31 runtime, TalkBack traversal, optical sham trials, dense room surveys, and unfamiliar-user comprehension remain open until executed on a physical phone. See [docs/device-testing.md](docs/device-testing.md). |

## Hard Scientific Boundaries

- FieldLab measures local magnetic flux density, passive Wi-Fi link telemetry, ambient light, stationary accelerometer residuals, optional isolated comfort notes, and (in `optics`) relative grayscale texture shifts.
- It does **not** output radiation dose (`uSv/h`), SAR, RF power density, electric field strength, air quality, medical advice, or "safe room" scores.
- Spatial interpolation overlays (`ZoneMap` JNI) and learned models remain excluded by default because synthetic hidden-spike stress tests defeat smooth-field assumptions and zero real handset training datasets exist yet.

## License

[MIT](LICENSE)
