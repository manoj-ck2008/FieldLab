# Device evidence record

**Initial status — no handset run.** Copy per phone and build. Keep raw files private. Remove identifiers before sharing.

## Build and conditions

| Item | Record |
|---|---|
| Commit, APK type, build time, compiler, flags | Pending |
| Android API, product family, OS build family, ABI, memory page size | Pending |
| AGP, Gradle, NDK, CMake, JDK, SDK, install and lint outcomes | Pending |
| Battery, charging, screen, radios, thermal state and capture modes | Pending |
| Physical pose, room alias, point spacing or landmark convention | Pending |
| Sensors, vendor/version, min delay, range, resolution and modes | Pending |
| Camera lens, dimensions, timestamp source, locks and actual result keys | Pending |
| Wi-Fi callback fields, freshness and redaction status | Pending |

## Initial probe sequence

Keep the same orientation. A means reference and B means a different point. Export after each visit. For each, replay the exact file, compare the two sets of numbers and explain missing results. The developer can reconcile the display with the CLI after rounding to screen precision.

| Visit | Hz | Events | P99 jitter | Worst gap | Median µT | Fit or reason | CLI agreement |
|---|---:|---:|---:|---:|---:|---|---|
| A1 | | | | | | | |
| A2 | | | | | | | |
| A3 | | | | | | | |
| B1 | | | | | | | |
| A4 return | | | | | | | |

- [ ] No supported compass. Absence is explicit. Remaining features are usable.
- [ ] Stop, resume, rotate and start a second visit. No stale callback can overwrite it.
- [ ] Interrupt export and record again. No UI freeze or silent data loss.
- [ ] Wi-Fi off, connected, redacted, multiple or switched links. No identifiers recorded.
- [ ] Denied permissions have a recovery message. No unrelated request at launch.
- [ ] Verify a known input via JNI and CLI. Include malformed length, byte order and null direct-buffer tests.
- [ ] Separate screen, radio and camera state controls. Record any systematic offset.
- [ ] Compare unchanged video, deliberate motion and sham. Keep optical claims disabled until implemented and validated.
- [ ] Check sensor listener teardown, network callbacks, screenshot privacy and logs.

## Performance and decision

| Metric | Cold | Warm | 20 min | Conditions and trace |
|---|---|---|---|---|
| Acquisition to result latency | | | | |
| Native analysis and JNI P50/P95/P99 | | | | |
| First and subsequent map inference | | | | |
| Camera comparison and optional model | | | | |
| Peak memory, allocations, CPU, dropped events | | | | |
| Power or battery delta and thermal state | | | | |

State the enabled, experimental, unavailable and rejected channels. Record what would change the decision. Include unexpected failures, run counts, raw unit conventions and whether the measurement was on a physical device.
