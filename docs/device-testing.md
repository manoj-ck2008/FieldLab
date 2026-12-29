# Physical Device Testing & Safe Install Protocol

All host, JVM, debug instrumented, and signed release smoke checks pass on Linux x86-64 and the API 37 `x86_64` 16 KB emulator. Physical handset validation remains intentionally open until run on real phone hardware (primary target: OnePlus Nord CE4, plus an API 31 environment).

## Before Installing Any APK on a Physical Phone

Never run an unqualified `adb install` over an existing installation. Starter baseline builds (debug-signed) and local release candidates (signed with a local-test keystore) share application ID `dev.fieldlab.probe` with different certificates.

1. Check serial, existing package, version, and signer first:
   ```bash
   adb devices -l
   adb -s <SERIAL> shell pm list packages dev.fieldlab.probe
   adb -s <SERIAL> shell dumpsys package dev.fieldlab.probe | grep -E "versionCode|versionName|signingDetails"
   ```
2. If an existing installation holds real captures, export an Exchange v2 ZIP archive first and never clear user data or force a downgrade (`-d`).
3. Run the isolated starter baseline probe ONLY on a clean secondary Android user/profile or disposable target (`adb -s <SERIAL> install --user <USER_ID> ...`).
4. For populated upgrade tests (`v2 -> v3 -> v4`), keep the matching release signing certificate across all upgrades (`adb -s <SERIAL> install -r ...`).
5. Install the `optics` build (`dev.fieldlab.probe.optics`) side-by-side without touching `dev.fieldlab.probe`.

## Open Physical & Human Gates

1. **D1 (Internal Demo on Handset)**
   - Record real hardware report in `specs/DEVICE-REPORT.md` (sensors, delays, ranges, page size, Wi-Fi/camera capabilities).
   - Capture `A1, A2, A3, B1, A4` with CSV exports and verify host `./build/replay` agreement at display precision.
   - Collect still vs handling (`pickup`, `tap`, `rotate`, `reset`) and state-isolation (`display`, `charging`, `radio`, `camera`, `thermal`) controls before flipping `validatedOnDevice` from `false` to `true`.
   - Complete offline B3 repeat + cold restart, A-B-A contrast, Forward 11 + Reverse 11 passes, blocked stop, Exchange v2 export/import/replay, and full deletion.
2. **D2 (Core Release Candidate)**
   - Run `arm64-v8a` JNI parity on the phone and runtime checks on an API 31 environment.
   - Measure cold, warm, and 20-minute sustained load + cooldown traces (latency, peak RSS, battery delta, thermal state, dropped samples).
   - Verify TalkBack navigation, landscape layout, and unfamiliar-user task comprehension without facilitator rescue.
3. **D3 (Full Closeout)**
   - Run physical `optics` quiet, disturbed, intervention, and off-axis sham trials before enabling any optical interpretation.
   - Collect real dense `5x5` / `9x9` room maps before considering `ZoneMap` overlays.
   - Keep the NO-TRAINING decision for learned models unless real grouped pilot data beats the deterministic core.
