# FieldLab starter

A source handoff for phone-only room surveys. Read **HANDOFF.md** for the implementation backlog, evidence, limitations and agent start instruction. There is no prebuilt APK or trained neural network in this archive.

| Path | Contents |
|---|---|
| `android/` | Kotlin engineering probe. Foreground magnetic visit, capability list, Wi-Fi callback, JNI and user-initiated export. Source only. |
| `core/fieldlab.hpp` | C++20 quality checks and single-frequency, three-axis least-squares fit |
| `core/map.hpp` | C++20 ordinary kriging for a small scalar grid with support checks |
| `tools/` | CSV replay, synthetic data generator, conversion, blocked survey evaluation and benchmark runner |
| `tests/` | C++ checks, independent NumPy oracles and end-to-end scenarios |
| `samples/` | Generated inputs only. Nothing was collected from a handset. |
| `results/` | Recorded x86-64 numeric tests, benchmarks and two reconstruction stress cases |
| `specs/` | Blank device report for real measurements |

## Reproduce the host checks

Use a C++20 compiler, GNU Make, Python 3.10+ and NumPy. The recorded run used GCC 14.2 and NumPy 2.3.5. Run commands from this directory. Use a Python environment of your choice. Only the independent oracle requires NumPy. On Windows these commands work in a suitable WSL environment.

~~~sh
make -j3 all
make test
make bench
python3 tools/bench_runs.py build/bench > build/new-bench.json
make sanitize
~~~

An untraced Linux runner is recommended for the leak checker. Under a debugger or traced sandbox, LeakSanitizer may fail before reporting. The recorded address/undefined-behaviour checks used `ASAN_OPTIONS=detect_leaks=0 make sanitize` in that situation. Do a separate leak check before release.

## Exercise actual inference

~~~sh
./build/replay mag samples/synthetic-tone50.csv
./build/replay mag samples/synthetic-alias150.csv
./build/replay map samples/synthetic-smooth.csv > build/map.csv
python3 tools/survey.py build/replay samples/synthetic-smooth.csv
python3 tools/survey.py build/replay samples/synthetic-spike.csv
~~~

Both generated tones yield about 1 µT RMS at the 50 Hz fit. One is really 150 Hz, illustrating an ambiguity at 200 samples/s. The full example grid has no holes. To see a single prediction, remove one interior point or run this example.

~~~sh
printf 'x,y,value\n1,0,10\n0,1,10\n2,1,10\n1,2,10\n' > build/cross.csv
./build/replay map build/cross.csv | grep '^1,1,'
~~~

The centre should be estimated at 10. The map CLI always prints all 81 possible cells, including blanks for unsupported queries. Use one quantity and one visit condition per file. `model_sd` is in default covariance units. It has no calibrated coverage. The CLI does not know the physical geometry of your room.

## Android probe

Keep the whole tree intact. Open `android/` in Android Studio. Use JDK 17, Gradle 9.6.0, Android SDK platform 37, SDK Build Tools 36.0.0, NDK 28.2.13676358 and CMake 3.22.1. The Gradle wrapper binary and SDK are not bundled. With a matching Gradle installation, run the following from `android/`.

~~~sh
gradle wrapper --gradle-version 9.6.0
./gradlew :app:assembleDebug :app:lintDebug
./gradlew :app:installDebug
~~~

Windows uses `gradlew.bat`. Building may require standard Android dependency downloads. Runtime sensing requires no account or internet service. The app has no INTERNET permission. The original authoring environment lacked the Android toolchain. Verify the actual build and fill `specs/DEVICE-REPORT.md` before treating it as working on a handset.

Set the phone down, start one visit and leave it untouched. The app waits 2 s and records for 12 s. Save the CSV before starting another visit. Leaving the Activity during recording cancels it. Rotation, process death and Activity recreation can discard the in-memory sample. The probe is deliberately transient. The handset's system document picker controls where an export goes. Prefer a local destination.

## Input formats

- Native probe — `t_ns,x_uT,y_uT,z_uT,accuracy`. Time is integer nanoseconds from the capture origin. Accuracy is Android’s 0–3 status. The replay code reserves −1 for unavailable metadata. An unreliable 0 withholds the 50 Hz fit. The total remains a raw diagnostic.
- Viewer — `time_s,x_uT,y_uT,z_uT`. Relative seconds and three microtesla values. The original browser lab does not consume the native five-column format. Convert with `python3 tools/convert.py captures/visit.csv build/viewer.csv`. The converter rejects unreliable or unknown accuracy and refuses to overwrite an existing file. The standalone CLI also reads this four-column format.
- Grid — `x,y,value`. Integer cell coordinates 0–8, finite scalar, no duplicate cells. Omit unknowns. Do not use zero as a missing value.
- These replay formats are narrow, comma-delimited, unquoted and use decimal points. Keep reference and test files separate. The native limit is 8,192 samples per visit. A rejected file returns a nonzero process status. A withheld frequency result returns successful JSON with `fit50_uT` set to null.

## Scope

The probe does not yet capture video, audio or motion, run neural inference, save a permanent map, or detect interference causes. Only the magnetic core is currently connected to JNI. The spatial code is tested on the host. Porting it into the product requires the support and validation steps in the handoff. Never use these experiments for radiation safety, health advice or emergency decisions.
