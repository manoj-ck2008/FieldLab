# FieldLab

> **Your phone compass is not a radiation meter. Measure the room anyway, and prove what actually moved.**

[![CI](https://github.com/manoj-ck2008/FieldLab/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/manoj-ck2008/FieldLab/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android: API 31-37 | 16 KB](https://img.shields.io/badge/Android-API%2031--37%20%7C%2016%20KB-3DDC84.svg)](#build-flavors)
[![Core: C++20 | Kotlin](https://img.shields.io/badge/Core-C%2B%2B20%20%7C%20Kotlin-00599C.svg)](#under-the-hood)

I write trash prompts. Half of this started as me wondering whether I could get a model to actually understand what I meant, hold a hard engineering line, and build something real instead of demo code. Think of FieldLab as a stress test for that idea, and an offline Android room-survey tool that came out the other side.

## What It Actually Does

Most phone "EMF" or "room scanner" apps grab a jittery magnetometer reading, draw a scary red gauge, invent a safety score, and ask for internet and location access. FieldLab does the opposite.

You walk into a room, set your phone down on a spot (say your desk at `B3`), let it sit still for a few seconds, and record. Before FieldLab tells you `B3` changed, it checks the boring things that usually fool people:

- **Did the whole room drift?** If `B3` moved by `+3.4 uT` while your reference spot at `B2` moved by `+2.9 uT`, FieldLab shows you both instead of blaming the desk.
- **Did you hold the phone differently?** Flat on the table yesterday and upright on a stand today are not comparable. FieldLab refuses to subtract them.
- **Did you bump the phone or drop samples?** If the accelerometer catches motion or sensor timestamps go sideways, the reading gets flagged or rejected instead of smoothed over.
- **Do you actually have enough history?** A single baseline shows a plain difference, not a made-up score. Alerts stay off until real held-out surveys earn them.
- **Is your data staying yours?** Everything runs locally on the phone. The core app asks for no `INTERNET`, no `CAMERA`, no `RECORD_AUDIO`, and no location permission, with backups turned off. If you hit Clear on the export screen, Export locks shut instead of quietly dumping your entire database into a zip.

## Hard Scientific Boundaries

- **What it measures:** calibrated magnetic flux density (`uT`), passive Wi-Fi link info, ambient light, stationary motion checks, optional local comfort notes stored separately from sensor rows, and (only in the `optics` build) relative grayscale texture shifts computed in memory.
- **What it never claims:** radiation dose (`uSv/h`), SAR, RF power density, electric field strength, air quality, medical advice, or "safe room" badges.
- **What stays off on purpose:** alert triggers, spatial heatmap overlays, and learned models stay disabled until real physical room datasets prove they beat measured cells.

---

## Under the Hood

The top half is the plain version. Below is the technical layout for anyone reading the code, auditing the math, or building it locally.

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

All numerical kernels live in header-only scalar C++20 compiled with `-ffp-contract=off` (no fast-math) and cross-checked against independent Python/NumPy oracles down to `1e-14`. Deeper writeups live in [`docs/`](docs/):

- [docs/architecture.md](docs/architecture.md): layer boundaries, capture state machines, SQLite v3 integrity triggers, comparison rules, and `CaptureIntent` isolation
- [docs/exchange-v2.md](docs/exchange-v2.md): streaming ZIP v2 layout, fail-closed empty selection, explicit consent rules, sanitizer allowlists, and destination replay
- [docs/device-testing.md](docs/device-testing.md): exact physical handset validation gates still required before calling a build field-verified

| Directory | Contents |
|---|---|
| `core/` | Scalar C++20 kernels: `fieldlab.hpp` (magnetic quality + 50 Hz fit + 150 Hz alias check), `optics.hpp` (NCC + subpixel + robust affine), `map.hpp` (`ZoneMap` kriging + abstention guards) |
| `android/` | Kotlin + Jetpack Compose app, JNI bridge (`cpp/bridge.cpp`), SQLite v3 store, Exchange v2 codec, JVM and Android instrumented test suites |
| `tests/` | C++ check binaries (`check.cpp`, `optics_check.cpp`, `zonemap_check.cpp`), NumPy oracle (`oracle.py`), optics parity oracle (`optics_reference.py`), boundary checks |
| `tools/` | Host replay CLI (`replay.cpp`), microbenchmark (`bench.cpp`), CSV converter (`convert.py`), 7-mask spatial holdout harness (`survey_extended.py`) |
| `samples/` | Generated synthetic fixtures only (no real handset recordings committed) |

## Build Flavors

Both flavors package `arm64-v8a` and `x86_64`, ship uncompressed 16 KB page-aligned native libraries (`zipalign -P 16`, `0x4000` ELF `LOAD`, `GNU_RELRO`), and install side-by-side.

| Flavor | Application ID | Permissions Declared | Role |
|---|---|---|---|
| `core` | `dev.fieldlab.probe` | `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | Default permission-minimal room survey app. Live camera capture is disabled. |
| `optics` | `dev.fieldlab.probe.optics` | Above + `CAMERA` (optional hardware, on-demand prompt) | Engineering build wiring foreground Camera2 `OpticalSessionController` to `libfieldlab.so`. Camera frames stay in RAM and never touch disk. |

## Build and Test

### 1. Host C++20 Core, Sanitizers, and NumPy Oracles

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

Run the host CLI against bundled synthetic fixtures:

```bash
./build/replay mag samples/synthetic-tone50.csv
./build/replay mag samples/synthetic-alias150.csv
python3 tools/survey_extended.py build/replay samples/synthetic-spike.csv
```

Both generated tones report roughly `1 uT` RMS at the 50 Hz fit because 150 Hz aliases right onto 50 Hz at 200 samples/s. That is why FieldLab treats exploratory AC fits with explicit caveats instead of pretending certainty.

### 2. Android Unit Tests, Lint, and APKs

Requires JDK 17, Android SDK 37 (`minSdk 31`), Build Tools `36.0.0`, NDK `28.2.13676358`, and CMake `3.22.1`.

```bash
cd android

# Run all 45 JVM unit tests across both flavors
./gradlew :app:testCoreDebugUnitTest :app:testOpticsDebugUnitTest

# Run Release Lint (0 errors)
./gradlew :app:lintCoreRelease :app:lintOpticsRelease

# Assemble debug APKs
./gradlew :app:assembleCoreDebug :app:assembleOpticsDebug

# Run instrumented tests on a connected emulator or device
./gradlew :app:connectedCoreDebugAndroidTest
```

### Release Signing

Release tasks (`:app:assembleCoreRelease`, `:app:assembleOpticsRelease`) never embed passwords in Gradle files. Supply your own local keystore via gitignored `android/local.signing.properties` (`storePassword`, `keyPassword`, `keyAlias` paired with `android/local-test.jks`) or environment variables (`FIELDLAB_LOCAL_KS_PASS`, `FIELDLAB_LOCAL_KEY_PASS`, `FIELDLAB_LOCAL_KEY_ALIAS`). Keep all `.jks`, `.keystore`, and `.signing.properties` files out of Git.

## Verification and Hardware Status

FieldLab draws a hard line between what is proven in software/emulation and what still requires a physical phone. Nothing is faked, and no hardware gate is marked green without a real handset run.

| Gate | Status | Observed Result |
|---|---|---|
| Host C++20 + Sanitizers (GCC 13.3 & Clang 19.1) | Passing | 284 C++ checks (`147` magnetic, `37` optics, `100` ZoneMap), ASan/UBSan/LSan 0 leaks, NumPy oracle `5.77e-15 uT`, 11 C++/NumPy optics parity fixtures |
| Android JVM Suite (`core` + `optics`) | Passing | `45 / 45` passed, `0` failed, `0` skipped |
| Android Instrumented Suite (API 37 `x86_64` 16 KB Emulator) | Passing | `18 / 18` `coreDebug` across 9 suites + `2 / 2` `opticsDebug` (F01-F16, 12-combo privacy ZIP decode, F12 repeat isolation, 22-stop F06, 84-stop 9x9, W07 2-restart replay, populated v2->v3 recovery) |
| Signed Release Packaging & 16 KB Runtime Smoke | Passing | `zipalign -P 16` OK, `0x4000` ELF `LOAD` + `GNU_RELRO` on all 4 `.so`, `run-as` refused, v2 -> v3 -> v4 upgrade + live dark/1.3x font toggle + side-by-side `.optics` launch with `0` fatal logcat errors |
| Physical Handset & Human Gates (D1 / D2 / D3) | **Pending Hardware** | Physical handset probe baseline, motion/thermal controls, `arm64-v8a` runtime JNI, API 31 runtime, TalkBack traversal, optical sham trials, dense room surveys, and unfamiliar-user comprehension remain open until executed on a physical phone. See [docs/device-testing.md](docs/device-testing.md). |

## License

[MIT](LICENSE)
