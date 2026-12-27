# FieldLab | Engineering handoff

**26 December 2026 · Android first · OnePlus Nord CE4 · Phone sensors only**

Give the next engineer this document and the source archive together. Start at [First implementation session](#first-implementation-session). Keep the [release checklist](#release-checklist) open. The first product milestone is a repeatable two-visit room survey running locally on a physical phone.

### Where to start

| If you are working on | Read first |
|---|---|
| The first working phone survey | [Initial commands](#first-implementation-session) and [execution backlog](#8-execution-backlog) |
| Android capture and permissions | [Runtime design](#2-runtime-design-and-ownership) and [measurement specifications](#3-measurement-specifications) |
| Reconstruction and training | [Spatial model](#4-spatial-reconstruction-and-evidence) and [training programme](#5-training-programme) |
| Performance claims | [Native measurements](#6-native-performance-and-precision) and the raw results in the source archive |
| Product and QA | [Experience and privacy](#7-product-experience-and-privacy) and [release checklist](#release-checklist) |
| Delegating implementation | [Agent start instruction](#agent-start-instruction) |

## 1. Product decision

Build a tool that answers four questions for someone standing in a room.

1. What did this phone actually sense here, in what units and at what time?
2. How unusual is that value compared with repeated visits to the same spot?
3. Which explanations fit the evidence, and what short repeat test would distinguish them?
4. Which parts of a map are observed, which are estimates and where should I measure next?

A useful result might read **“The magnetic reading at B3 changed by 3.4 µT. Your centre reference also moved by 2.9 µT. Recheck B3 and the centre before attributing this to the location.”** These are example values. The answer should stay useful when half the sensors are missing.

Use **Kotlin for Android access and UI, C++20 for numerical processing and on-device inference, Python for independent references, data preparation and optional training**. Keep the runtime offline, with no account, server, accessory, external sensor, second phone, printed calibration target or modified operating system required. More training compute is welcome. An inference must still run on the target handset.

### Scientific limits that shape the design

- A compass reports local magnetic flux density, including Earth, nearby metal and the phone itself. It cannot measure an electric field or the GHz Wi-Fi waveform. A 50 Hz fit can reflect an aliased frequency, device noise or movement. Its numerical precision says nothing about the physical calibration.
- A camera sees light. A shifting texture can reveal apparent optical displacement. A single view cannot independently recover the actual 3D ray path, depth, air temperature distribution, air velocity or RF source. Never infer Wi-Fi radiation from camera bands. The CE4 infrared blaster transmits remote-control patterns. [1, 6, 10–12]
- Wi-Fi telemetry describes an existing radio link. Congestion, reflections, obstruction and adaptation can look alike. A weak link is not evidence of a dangerous room. [7–9, 13]
- Do not output a universal radiation reading, µSv/h, ionising dose, electric-field strength, total RF power density, SAR, air quality, a diagnosis or a “safe room” score. These targets have no validated measurement chain in this design. A camera responding to some high-energy events under laboratory conditions does not qualify as a background dosimeter. [13–15]
- Personal comfort is a separate, optional observation. Ask for it before showing sensor data. Never infer illness or a medical cause. Never suppress a person’s report because a sensor looks quiet.

These limits apply to charts, notifications, exports, training labels, store copy and demos. No model may convert a missing measurement into a measured fact.

### What exists at handoff

| Component | Current state | Evidence and remaining work |
|---|---|---|
| Earlier Room-Field-Lab.html and Phone-Only-Field-Guide.pdf | Reference design in the original conversation | CSV comparison, optical still/video experiment and manual grid. Keep unchanged for comparison. The starter works independently. |
| C++20 magnetic kernel, host CLI | Built and tested on Linux x86-64 | Strict input contracts, timing checks, median total field, 50 Hz projection and reuse of identical time grids. Physical frequency response unknown. |
| C++20 spatial estimator | Built and tested on Linux x86-64 | One scalar per grid, ordinary kriging, bounded interpolation and missing-value handling. Experimental. No deployment approval. |
| Android probe | Kotlin, manifest, Gradle configuration, CMake and JNI source supplied | Records one calibrated magnetometer visit, invokes native analysis, exports CSV and displays Wi-Fi callbacks. No Android build or device verification in the authoring environment. |
| Full Android app | Planned | Survey persistence, motion screening, optics, automated Wi-Fi comparisons, comfort diary, exports and field validation remain open. |
| Learned models | No production weights | A spatial estimator already runs without a neural network. No real room dataset was available. Train only against measured targets after the baseline tests below. |

## First implementation session

The archive root is `FieldLab/`. Extract the whole directory. The Android CMake target includes headers from the adjacent `core/` directory. All paths below are relative to that root.

1. Read `README.md`, `results/host.txt` and `results/bench.json`. Leave generated build products outside source control. Run the host checks before changing an algorithm.
2. Use Android Studio with JDK 17, SDK 37, Build Tools 36.0.0, NDK 28.2.13676358 and CMake 3.22.1. The source selects AGP 9.4.0, built-in Kotlin and Gradle 9.6.0, minimum API 31, target 37. These are proposed build pins from the compatibility documentation, not a verified Android build. Generate the wrapper with the matching Gradle distribution and commit it after verification. [16–18]
3. Build the debug app. Record the complete command, versions and result. Correct actual build errors before adding features. Start on the CE4. An x86-64 emulator can exercise UI and unavailable states. It cannot validate this phone’s physical sensors.
4. Record three stationary visits at one point, one visit at a second point and one return to the original. Save each CSV before starting the next. Keep pose, screen, charging and accessories consistent. The probe waits 2 s and records for 12 s. It cancels an in-progress visit when it loses focus.
5. Compare the on-screen value to host replay of the exported file. On-device use remains independent of a computer. Host replay is a developer check. Verify that denied or missing sensors yield explicit states and that Wi-Fi off leaves magnetic capture usable.
6. Fill `specs/DEVICE-REPORT.md`. The first commit after the build should add reproducible evidence or a precise blocked step. The probe CSV uses nanoseconds. For compatibility with the earlier HTML viewer, use the conversion command in README.md. Do not optimise around assumed CE4 rates. A phone that fails the timing gate can still ship the slow-field and survey features.

~~~sh
make -j3 all
make test
make bench
./build/replay mag samples/synthetic-tone50.csv
python3 tools/survey.py build/replay samples/synthetic-spike.csv

cd android
gradle wrapper --gradle-version 9.6.0
./gradlew :app:assembleDebug :app:lintDebug
./gradlew :app:installDebug
~~~

On Windows use `gradlew.bat` after creating the wrapper. Host tests can run in WSL. A connected phone is needed only for device tests and installation. For a personal build, installing the app locally is sufficient. Do not publish, sign with a production key or upload a dataset as part of this handoff.

## 2. Runtime design and ownership

Start with one Android app and one native library. Add packages at the boundaries below. Split Gradle modules only when build time, reuse or independent testing justifies it. The starter Activity deliberately uses framework widgets so the capture path can be verified first. Move the product UI to Compose after the probe passes.

| Package or directory | Owns | Must never do |
|---|---|---|
| Android capture | SensorManager, Camera2, ConnectivityManager, optional AudioRecord, lifecycle, permissions, hardware metadata | Block callbacks on disk, model inference or rendering |
| Session coordinator | State machine, monotonic clocks, queues, dropped-event counters, consent | Fill gaps silently or mix unrelated sessions |
| Native core | Unit-aware checks, timing, projections, optical displacement, grid prediction, numerical diagnostics | Depend on Activity state or make network calls |
| Evidence layer | Repeatability, matched controls, competing explanations, suggested repeat tests | Assign medical meaning or overwrite raw observations |
| Local storage | Transactional visits, private binary chunks, schema migrations, export and deletion | Persist identifiers or raw media by default |
| Compose UI | Guided capture, results, actual measurements, opt-in estimates, accessibility | Treat placeholders, stale values or predictions as current readings |
| Offline training | Immutable splits, baselines, evaluation, calibration, export and parity | Use future visits, hidden labels or test statistics at inference |

### Capture and data flow

- State order is idle → capability check → settle → record → freeze → validate → analyse → review → save or discard. A cancellation invalidates its generation token before draining listeners. Late callbacks cannot mutate a later session.
- Keep a single active owner of sensors. Put acquisition on a HandlerThread. Use a bounded single-producer/single-consumer buffer per high-rate source, a dedicated analysis worker and a UI stream capped at 5–10 updates/s. Start with whole-visit copies. Introduce streaming only if measured latency requires it.
- Use signed 64-bit integer nanoseconds relative to the start of a visit. Subtract integer origins before converting to doubles. Use the sensor event clock, never UI arrival time. Retain receipt time separately to diagnose batching. [2–4]
- Camera2 REALTIME timestamps can share the elapsed realtime clock when the configured output preserves that source. UNKNOWN timestamps stay in their own domain. Inspect actual timestamps, presentation timestamps and output settings. Do not correlate individual frames with the IMU until clock alignment is established. For audio request BOOTTIME timestamps where supported. Wi-Fi callback times are receipt times without proof of a fresh measurement. [5, 7, 19]
- Keep asynchronous modalities at native rates. Attach time range, timebase, quality, age and availability to every feature. Allow session-level comparisons when fine alignment is impossible. A Wi-Fi report received once per second must never become 200 independent observations by repetition.
- Drop the oldest unprocessed camera frame under pressure, close each Image promptly and record a frame loss. For sensor overflow, mark the affected segment invalid. Export a reason. If storage is full, preserve earlier committed sessions, discard the partial write and notify the user.
- Separate camera, magnetometer and optional audio capture until paired idle/active tests quantify phone self-interference. A single phone can survey several modes sequentially. Simultaneity requires evidence.

### Contracts and provenance

Use a schema version on every export. Keep `visit_id`, `session_id`, `point_id`, anonymised device profile, app build, algorithm revision and settings revision. Database keys are local. Never use Wi-Fi names or coordinates as subject IDs.

| Record | Required fields in addition to IDs |
|---|---|
| Device profile | Android API, build family, sensor name/vendor/version, min delay, resolution, maximum range, reporting mode, camera capabilities and optional feature states |
| Session | Room alias, grid or landmark geometry, height convention, phone orientation, capture mode, local time range, battery/charging state, thermal state, display/camera/speaker state |
| Sample chunk | Stream, unit, origin, timebase, event count, expected layout, values, accuracy flag if present, dropped count, software transforms |
| Visit summary | Time interval, counts, usable duration, central value, spread, baseline IDs, raw difference, quality reasons and source of each field |
| Estimate | Target quantity, support point IDs, estimator revision, parameters, estimate, interval if calibrated, reason for abstention and output mask |
| Experiment label | Intentional intervention, actual start/stop, observer confirmation, sham/control designation, confounds, exclusion reason |
| Comfort | Optional self-report 1–5, activity, time, willingness to repeat and optional note. Store separately from automatic features. |

Use `observed`, `derived`, `estimated`, `unavailable` and `rejected` as distinct states. Sensor availability and quality have separate fields. A valid reading of zero must remain distinguishable from missing. The map’s “observed” cells refer to measured locations even when the per-visit summary is derived. Carry both facts into the export.

~~~json
{
  "schema": 1,
  "example_only": true,
  "point_id": "B3",
  "quantity": "magnetic_50hz_fit",
  "unit": "uT_rms",
  "state": "unavailable",
  "value": null,
  "reason": "rate_below_policy",
  "rate_hz": 99.8,
  "model_id": null,
  "support_points": [],
  "interval": null
}
~~~

The starter uses a fixed binary transport inside JNI. Each record is 24 native-endian bytes with int64 time at byte 0, float32 x/y/z at 8/12/16, int32 accuracy at 20. JNI checks direct capacity and record count, makes one typed copy and returns eight doubles. Index 0 is the gate, then rate, total, P99 timing deviation, worst gap ratio, duplicate fraction, number of blocks, fit. Read the final slot only when the gate is zero. Store null externally for withheld results. Migrate the positional result to a versioned typed wrapper before adding outputs. Include count, bounds, enum and ABI round-trip tests.

## 3. Measurement specifications

### Magnetic readings and movement

1. Probe both calibrated and uncalibrated magnetometers. Log three axes in µT. The latter can include estimated hard-iron bias in three additional values and is still subject to hardware processing. Never subtract bias twice or combine different modes within one baseline. Start with the calibrated stream. [2, 3]
2. Use the observed median of √(x² + y² + z²) for the slow-field map. Save Q10, Q90, median absolute deviation (MAD), per-axis medians and valid counts. Compare magnitudes when orientation varies. Only compare rotated vectors with validated attitude and recorded uncertainty. Magnetic north is unreliable near the very disturbance being studied.
3. Record gyroscope and accelerometer for motion rejection. Learn the stationary distribution from unchanged visits. Mark windows with handling, abrupt pose changes, saturation, stale samples, accuracy resets or unexpected bias jumps. Repeat an attempted failed visit. Keep the reason for data-quality evaluation.
4. Android can cap ordinary callbacks at 200/s. Compatibility requirements do not guarantee enough samples to resolve 50 Hz. Probe at 5,000 µs first. Request a higher rate only in a measured experiment with the appropriate manifest declaration. OS privacy toggles and hardware limits still apply. Never interpolate a low-rate recording into eligibility. [2, 4]
5. The starter checks 5–8,192 ordered events, finite values, sensor quality and time deltas. It requires both effective rate and inverse median interval near or above 180/s, a maximum gap of 1.6 median intervals, P99 relative interval error ≤10%, identical triples ≤10%, and at least three full two-second windows, each with at least 350 samples. These are conservative engineering choices inherited from the earlier experiment. Real data may justify tightening or revising them. Freeze and version any change before a held-out evaluation.
6. For each axis in each window fit `c + d·t + a·cos(2πft) + b·sin(2πft)` at f = 50 Hz using actual times. Use the square root of half the sum of squared cosine and sine coefficients across axes. Report the median window RMS. Combining magnitudes before fitting can hide or double a frequency. The C++ plan removes the intercept and slope from both basis vectors before solving a 2×2 system. Compare against an independent full least-squares solver.
7. A later diagnostic may compare fixed, prespecified nearby frequencies to estimate a local background. A frequency search must also run on null trials to account for the increased false alarm rate. Never label the largest bin “mains” by default. At 200 samples/s an unfiltered 150 Hz tone can yield the same fitted RMS as a 50 Hz tone. Unknown internal filtering cannot be repaired with more digits or an AI prior. [20]

**Phone self-test.** Repeat stationary capture on battery at two display levels, with and without the camera active, after the device has warmed, and with radio state recorded. Do not change unrelated settings. If operating the phone changes the baseline materially, isolate those modes or downgrade the affected quantity. Test orientation sensitivity in place. Keep the reference marker on the same part of the handset because the magnetic sensor sits at an unknown internal offset.

### Wi-Fi signal and possible interference

Use the existing connection if one is available. The CE4 specification lists 2.4 and 5 GHz Wi-Fi. No special transmitter or second device is required. With no link, show unavailable. Never infer RF intensity from the phone compass, camera, IR emitter or signal bars. [1, 7–10, 13]

- Use ConnectivityManager with a Wi-Fi transport request and read WifiInfo from the supplied NetworkCapabilities. The probe declares ACCESS_NETWORK_STATE and ACCESS_WIFI_STATE. It displays the latest callback only, including its receipt time, frequency, RSSI and receive link rate. It stores no identifiers and never opens a network socket.
- In the product add Tx rate if exposed. A link speed in Mbps differs from application throughput. Exclude invalid sentinel values, redactions, ambiguous multiple links, VPN-only views and unexplained band switches. If association identity is hidden, say “same access point unverified”. Do not represent repeated reads of cached information as independent samples.
- Compare a reference, candidate point and return under similar traffic. Use at least three demonstrably fresh observations where available. Otherwise show the last sample and leave trend classification unavailable. Report the median change in dB, rate spread and the number and age of updates. A signal change from −53 to −70 dBm is a 17 dB drop.
- If signal and rate fall together, first check placement, body obstruction, band and roaming. If signal remains within its own repeatability band but rate falls repeatedly, list contention, interference and link adaptation as alternatives. If rate stays steady while an online application stalls, local radio evidence is inconclusive.
- Keep active scans outside the default workflow. If later enabled, follow the exact OS and target-SDK permissions for scanning, including fine location and the location setting where required. Nearby Wi-Fi access alone does not grant scan results. Respect throttling and mark cached observations. Do not build on privileged hardware counters, monitor mode or raw CSI. [7–9]
- Optional only if beacon information is available and permitted, decode a valid BSS Load element. The utilisation byte represents the access point’s observed busy fraction scaled to 255. Confirm packet layout and freshness. It does not identify a particular interference source. Missing data stays missing. [21]

### Optical deviation and changing light

The useful optical question is whether a stationary texture shifts beyond its quiet variation. Background-oriented schlieren imaging has worked with some phones in controlled experiments, and failed with others. A natural wall and warm air above a hand are a harder test. [5, 6, 11, 12]

1. Use a stable phone position, an existing finely textured stationary background and steady diffuse light. Keep people and identifying material out of the crop. Start with 1080p if supported. Try an unchanged 12–15 s video, then a second run holding a palm below the sightline after 7 s. Keep the hand and shadow out of view. Match it with an off-axis sham motion. Use no laser, flame or extra hardware.
2. Inventory lens, output sizes, exposure control, stabilisation, focus controls and timestamp source. Lock settings only if the capture result confirms them. Preset separate modes for motion and light variation. Fixed exposure helps compare brightness. Antibanding can suppress the very signal being tested. Record actual changes.
3. Match the existing viewer first with reference, quiet and test frames at 2, 5 and 10 seconds. Later compare multiple nonoverlapping quiet/test intervals. Extract the Y plane respecting row and pixel strides, orientation, crop and range. Use the same crop for all frames. Converted YUV luma and browser RGB-derived luma may differ. Feed identical grayscale fixtures for algorithm comparisons.
4. Split the central crop into 15 × 15 patches. Use normalised cross-correlation in a small search radius followed by gradient-based subpixel refinement. Reject low texture, ambiguous peaks, ill-conditioned gradients, clipped regions and motion outside the search. Start from the viewer’s correlation threshold of 0.83 and ±3-pixel search with boundary hits rejected. Treat these as test settings.
5. Fit the shared affine motion on the outer two rings using robust rejection. Predict where every patch should have moved. Compute residual vectors in pixels. Require at least 75 central patches usable in both comparisons and broad border support. If the border is disturbed or the camera refocuses, reject the run. Never hide instability behind image smoothing.
6. Output the paired central P90 residual lengths, their difference, rejected fraction, edge residuals and a vector overlay with scale. P90 is a summary, not a probability. Uniform optical shifts may be removed by registration. The single-view result is path-integrated. No unique 3D ray follows from one pair of images.
7. Compute brightness changes and variation of row/column differences separately. Patterns may arise from rolling shutter, exposure, oscillating lights, shadows or compression. Keep values in image units. Do not convert stripe spacing to frequency without measured line timing and mode-specific validation. A light sensor, when present, reports its own lux values and may update only on change. [5, 6, 22]

### Other observations and well-being

Use the IMU first as a quality check. Offer a stationary vibration summary only for equal mounting conditions and known sample timing. For optional sound, require a separate explicit microphone action and permission. Store local RMS, clipping and spectral summaries only. Use a documented input path, check actual processing and gain, and report relative dBFS change rather than certified dBA. Disable when conditions cannot be matched. Do not record conversations. [19, 23]

A person can log comfort, interruptions and activity. Keep that page separate from the instrument plots. Show trends only with paired observations and counts. Do not train a health-risk model from these ratings. Time, sleep, expectations and changing occupancy are potential confounders.

## 4. Spatial reconstruction and evidence

### Survey protocol

Begin with nine labelled landmarks and measured cells only. Record orientation and height convention. Keep a centre or doorway reference and revisit it at the beginning, middle and end. Reverse or randomise traversal on the next visit. Collect local stationary samples before moving. Mark inaccessible locations explicitly. The phone measures points over time, so a changing room can otherwise look like a spatial pattern.

For a metric map, use equal spacing or a validated coordinate system. Uneven landmarks are a labelled table, with no metric interpolation. A user-entered distance is an assumption. If adding camera-based pose tracking, record tracking quality, loop-closure drift and alignment to stable landmarks. Keep coordinates in local grid units until scale has been independently established. Never assume a compass-derived heading is correct in a magnetic disturbance.

Per quantity, compare the same device, operating state, point and pose. Use median visit summaries. Estimate a reference trend from repeats. Display both the raw difference and movement of that reference. Only subtract reference drift if it is consistent across several controls. Otherwise ask for another visit.

~~~text
delta        = current value − median of matched baseline visits
robust scale = max(1.4826 × MAD of baseline visits, repeatability floor)
change index = delta / robust scale
~~~

Obtain the floor from paired, unchanged visits in the same mode and device family, considering sensor resolution. With too few visits or a zero/unknown scale, show only the raw difference. The change index is a ranking statistic within one channel. It is not a universal probability. Set alert cutoffs on held-out unchanged surveys using the largest statistic per survey, so checking many cells does not silently multiply alarms.

### Native estimator supplied

The reference implementation uses ordinary kriging with a Matérn 3/2 covariance. It learns the local mean and coefficients from the available cells of a single scalar map. Fit one model per channel, visit condition and coordinate system. It has no pretrained room knowledge. [24–26]

| Property | Starter behaviour |
|---|---|
| Input | One observed finite value per coordinate, integer x and y from 0 to 8. Up to 81 locations. Reject duplicates. Aggregate repeat visits separately before import. |
| Support | At a missing cell, require observed points left, right, above and below on the same row/column, each within two grid steps by default. Edge gaps and unsupported interiors stay unavailable. |
| Prior | Unit process scale, length 1.5 grid steps and noise-to-signal standard deviation ratio 0.1 are fixtures. Fit or select parameters per quantity on training rooms only before real deployment. |
| Numerical path | Build a dense covariance and diagonal noise term, factor with Cholesky, solve triangular systems, estimate a constant mean and predict. Reject invalid inputs and unstable pivots. No explicit inverse. |
| Output | Observations are returned unchanged. Missing supported locations get a conditional mean and a model standard deviation. This standard deviation is a relative diagnostic until scale and coverage are calibrated. It is not a measurement error bar. |
| Cost | O(n³) factorisation, O(n²) uncertainty per query. Reuse the factorisation for one fixed mask and parameter set. Refit after geometry, mask or parameter changes. |

For distance d and scale ℓ, use `r = √3 d / ℓ` and `k(d) = (1+r) exp(−r)`. Let K include diagonal noise variance, k be the target covariance vector and 1 the vector of ones. Compute `a = solve(K,y)`, `b = solve(K,1)`, `m = sum(a)/sum(b)`, then `prediction = m + kᵀ(a − mb)`. The ordinary-kriging latent variance factor is `1 − kᵀsolve(K,k) + (1 − kᵀb)² / sum(b)`. Include measurement noise separately if predicting a future noisy observation.

Production adds a wall and zone mask, same-epoch checks, scale calibration, high-gradient warnings, cross-validation, abstention and export provenance. Never allow interpolated cells to serve as training observations for later interpolations. Do not interpolate across doors, partitions, material changes or unmeasured floors. Prefer the strongest eligible baseline for each supported quantity.

### Make reconstruction testable

Measure a denser 5 × 5 or 9 × 9 map for development. Hide entire cells, 2 × 2 blocks, strips, time intervals and complete modalities before feature calculation. Predict only from retained inputs. Compare against the hidden values. Include isolated spikes and sharp boundaries, where smooth estimators tend to fail. Score error and abstention together. A method that declines every difficult case has no practical advantage.

The included `tools/survey.py` holds out single cells and coordinate-aligned blocks independently. It compares the same accepted query set against the training median, nearest point and inverse-square weighting. Results are in arbitrary synthetic units. This is a within-map experiment, not an estimate of accuracy in unseen buildings.

| Generated 9 × 9 fixture | Mask | Estimated / 81 | Kriging MAE | Inverse-square MAE | Worst kriging miss |
|---|---|---:|---:|---:|---:|
| Smooth | One cell | 49 | 0.049 | 0.776 | 0.138 |
| Smooth | 2 × 2 | 36 | 0.133 | 1.039 | 0.263 |
| Hidden 25-unit spike | One cell | 49 | 1.708 | 1.351 | 25.025 |
| Hidden 25-unit spike | 2 × 2 | 36 | 2.426 | 1.695 | 25.042 |

**Decision.** The model cannot certify the absence of a hidden peak. Default to measured cells. An optional overlay must show the mask, support, uncertainty and method. For the next visit, prioritise accessible unmeasured points, boundaries, disagreement between methods, poor reference stability and high gradients. Include occasional exploratory points even where the model predicts little variation. Never render a neutral colour for unknown data.

### Cause ranking

Use a small auditable rule table before learning. Every suggestion must include the observations, alternatives and the shortest useful control. Evidence across unrelated sensors should never be summed into a single score.

| Observation | Candidate explanations | Next check |
|---|---|---|
| Repeatable total-field difference, quiet IMU, stable reference | Local magnetic material, geometry, phone bias | Rotate in place, restore pose, revisit and compare reference |
| Narrow magnetic fit with dissimilar sample rates | Oscillation, alias or processing | Repeat at a second genuine supported rate. If the apparent tone moves, flag aliasing. Stability alone does not prove source. |
| Image-wide motion and gyro excursion | Device movement or stabilisation | Repeat with a steady phone and unchanged scene |
| Local optical shift while edges stay stable | Refraction, local motion or compression | Repeat the hand test and sham with exposure locked |
| Light bands and shifting exposure metadata | Lighting modulation or automatic camera settings | Hold exposure steady and compare another capture mode |
| Similar signal and lower Wi-Fi rate | Contention, interference or normal rate adaptation | Match link, traffic and channel, then revisit. Keep the source unresolved. |
| Comfort changes without stable environmental evidence | Unmeasured or mixed factors | Preserve the self-report without generating a causal explanation |

Only use a specific source name when the experiment actually labelled and isolated it. When the phone cannot separate explanations, return “cause unresolved” and state what data would be needed.

## 5. Training programme

### Phase A — prove a measurable target

Training is optional. Start with deterministic quality checks, repeat visits and the native estimator. Use the available GPUs to accelerate synthetic stress tests, grouped validation, ablations and teacher training after a target is defined. Do not train a language model to infer sensor values from text descriptions.

| Task | Input at prediction time | Target acquired without new hardware | Primary competitor |
|---|---|---|---|
| Quality screening | Timing, clipping, IMU, exposure changes, match scores | Deliberately corrupted and independently reviewed clean windows | Deterministic gates |
| Spatial reconstruction | Measured values, geometry, support and noise at other points | Real observations withheld at the target and neighbouring points | Median, nearest, inverse-square, native kriging |
| Short gap recovery | Available history and explicit missing mask | Hidden contiguous segment from a clean recording | Last value, linear interpolation for offline mode, causal filter for live mode |
| Optical motion | Paired luminance patches, borders, exposure and IMU | Known synthetic warps and repeatable controlled visual changes | Correlation plus gradient refinement |
| Event description | Aligned features and action history | Verified actions such as phone motion or illumination changes | Rule table and small tree ensemble |
| Wi-Fi degradation | Recent permitted link observations, freshness and band | Later observed signal or rate drop on a comparable link | Rolling median or persistence |

No target in this table validates external EM intensity, a particular hidden transmitter, 3D airflow, unseen radio waveforms, ambient radiation dose or clinical well-being. A deliberately withheld value can validate reconstruction of what the phone would have reported. It cannot establish absolute physical truth.

### Phase B — build an evidence set

1. **Screen the device.** In one room collect five unchanged and five controlled trials per enabled mode on two days. Record the actual state change and a sham. A negative result is a reason to revise the experiment, not to relabel the data.
2. **Pilot.** Use several rooms with different geometry and surfaces. A proposed starting design is 6 rooms × 3 days × 2 passes × 9 points = 324 visits. Only one phone is needed. A 14-second settle/capture cycle gives about 76 minutes of acquisition before walking and setup. Record optics as a separate subset. Include ordinary usage noise, thermal drift, body shielding and disconnected Wi-Fi.
3. **Map study.** Record some denser maps for testing block holdouts. Repeat a subset immediately and on later days. Establish the floor for each unit from paired visits. Note moving metal, display state, camera state, battery and orientation. Do not infer calibration from sensor resolution alone.
4. **Scale only after the pilot.** Add independent buildings, days and consenting phone owners if broader support is needed. No single diagnosis should depend on another device. If all measurements come from a CE4, scope conclusions to that device profile. Estimate required sample counts from pilot variance and the target error, not GPU capacity.
5. **Provenance.** Track capture protocol, versions, time domain, point, units, masks, intervention, consent, device group, session group, labeller and exclusion reason. Keep all derivatives of a capture with the original split. Save an immutable dataset manifest and a separate correction log.
6. **Split before processing.** Use development, validation, calibration and locked test groups separated by physical room or building, with later-day tests. With few groups use nested leave-one-room-out evaluation and reserve a genuinely new room. Hold out phone families only when enough exist. Adjacent frames and overlapping windows must never cross splits. Fit normalisation, parameter selection and feature transforms on training data only. [26]

### Phase C — a small multimodal model, if the data earns it

Treat this as a candidate architecture to falsify. An input channel must have a defined observable relationship to the chosen target. Fusion is optional per task.

- **Magnetic and IMU branch.** Use two-second time windows with actual time deltas, raw axes, quality flags, residual statistics and missing masks. Preserve the high-rate raw path for spectral calculations. Resample lower-frequency features only after a documented antialias filter. Never create a missing band by upsampling.
- **Optical branch.** Feed 15 × 15 arrays of residual x/y, correlation, valid indicator, gradient conditioning and frame metadata into a small convolutional encoder. Ignore invalid patches explicitly. Use raw cropped luminance only when a held-out comparison beats the feature branch and the privacy budget allows it.
- **Context branch.** Encode recent lux, vibration, optional audio summaries and Wi-Fi events as feature, timestamp, age, mask, quality and change relative to that device’s baseline. Keep comfort out of physical predictions.
- **Spatial branch.** For each retained point, encode position, measured value, within-point variability, age and zone. Begin with a small shared MLP and distance-weighted pooling or a permutation-invariant set encoder. Compute the residual correction to the strongest baseline at query points. No extrapolation outside the support mask.
- **Fusion.** Start with a depthwise temporal encoder and 32–64-dimensional per-modality embeddings, masked gating and separate regression, uncertainty and quality heads. A proposed student limit is 1 million parameters. Use modality dropout, random contiguous masks and real missingness patterns. When every relevant channel is absent, bypass the model and abstain.
- **No target leakage.** Remove target features and every derivative of them, including target-containing summaries and normalisers, before computing the input. For live predictions, feeds end at the decision time. An offline two-sided smoother is a separately labelled mode.

Use a robust per-unit regression loss on hidden valid targets and a separate quality loss on verified labels. Train lower and upper quantiles with pinball loss when useful. Normalise losses so a high-rate channel does not dominate. Start with AdamW, learning rates 0.0003 and 0.001, three seeds, early stopping on held-out groups and a small search over widths, context and modality dropout. Keep these as experiment settings. A larger teacher must beat the compact student and physical baselines on unseen groups before distillation.

Keep a run ledger with data version, split IDs, model graph, input contract, software versions, seed, metrics by room and device, calibration artifact, latency trace and rejection reason. Do not silently replace failures with synthetic training samples. Use synthetic data for known perturbations and rare faults. Real held-out measurements decide release.

### Promotion criteria

These are starting engineering criteria, not published accuracy claims. Revise them from the pilot, document the justification, then lock them before opening the test set.

| Decision | Proposed acceptance rule |
|---|---|
| Learned map versus strongest eligible baseline | At least 10% lower held-out MAE on the same locations at comparable coverage. Cluster-bootstrap whole rooms, not frames. The paired error improvement must be positive at the lower 95% confidence bound. No material worsening of P95 error or spike misses. |
| Quality/event classifier | Compare per-class precision, recall, macro-F1, directional confusion and false alerts per unchanged visit. Require a predeclared false-alert target and a useful advantage over rules at matched acceptance. |
| Uncertainty | Estimate held-out residual quantiles on a separate calibration split. Evaluate 90% intervals by room, device, support and mask size, including width. Suppress numerical coverage claims when groups are too few or shift breaks the assumptions. [27] |
| Unknown conditions | Test unseen devices, unusual illumination, motion, unobserved rooms, sparse grids, stale link values and missing channels. Abstain when the capability, input range or support check fails. |
| Compression | FP32 CPU first. Try FP16 or INT8 only if task errors, coverage and decisions stay within frozen tolerances on real captures. Reject any configuration that weakens missing-input or safety behaviour. |

For a false-alarm budget of 1% per independent quiet survey, zero alarms in 30 trials is weak evidence. Under a simple binomial model, zero failures in 299 independent trials gives a one-sided 95% upper bound just below 1%, using `1 − 0.05^(1/n)`. Correlated visits reduce the effective evidence. The pilot cannot certify this rate.

## 6. Native performance and precision

### Numerical contract

- Keep raw float32 sensor values and integer timestamps. Use float64 for subtraction of close quantities, moments, least-squares solves, phase and covariance calculations. Recompute the critical path in an independent reference. Round only at display time according to repeatability and device resolution.
- Protect against invalid timestamps, clock discontinuities, NaN, infinity, duplicate points, overflow, weak texture, degenerate matrices, mismatched units and stale caches. Do not use global fast-math. Build an explicitly controlled alternative for any relaxed operation and test it separately.
- The projection cache key is the complete vector of integer time offsets within a block. Reuse only after exact matching. If frequency, preprocessing or window policy becomes configurable, include them in the key. A rounded sampling rate is not a valid key.
- Allocate a workspace once per analysis worker. The benchmarked C++ hot path uses bounded arrays. The JNI starter allocates one workspace and one typed input copy per completed capture for simplicity. Profile that boundary separately. Switch to a pooled, ownership-checked worker only when the data shows a benefit.
- Begin on ARM64 with scalar reference tests, compiler vectorisation reports and hardware counters where available. Try Neon for luma gradients, correlation, reductions and pointwise operations. Check unaligned rows, tails, row strides and signedness. Keep a scalar comparison path. Avoid maintaining a second Rust engine unless a specific cross-platform requirement emerges. [28, 29]
- If a neural model wins, package its exact operator set, normalisers, masks, version and test vectors. Use a bundled offline runtime such as LiteRT’s C++ API. Benchmark CPU before GPU/NPU backends. Verify actual delegation, tensor copies, cold compilation and fallback on the physical handset. Keep CPU or the deterministic baseline available with no network. [30]

### Reproducible host results

Linux x86-64, AMD EPYC 9V74 virtual host, GCC 14.2.0, C++20, `-O3 -ffp-contract=off`. Each run takes 301 batch averages after warm-up. The entries are medians of the respective quantiles across five runs. Microseconds per operation. Batch averaging smooths tails, so these are kernel comparisons only. Replay excludes file parsing, Android, JNI, radio, camera and UI costs.

| Operation | Batch | P50 µs | P95 µs | P99 µs |
|---|---:|---:|---:|---:|
| Rebuild projection and fit 400 samples | 8 | 6.893 | 21.818 | 47.454 |
| Verify identical times and reuse projection | 32 | 1.080 | 2.636 | 5.615 |
| Analyse 2,000 regular events, no reuse | 2 | 52.004 | 129.556 | 285.136 |
| Analyse 2,000 regular events, reuse | 2 | 22.114 | 57.006 | 106.420 |
| Analyse 2,000 jittered events | 2 | 46.010 | 109.440 | 283.278 |
| Fit 65 map anchors and query one cell | 1 | 53.831 | 130.607 | 224.639 |
| Query a fitted 65-anchor model | 32 | 1.716 | 4.715 | 16.985 |

Matched batch sizes for the full analysis give about **2.35× median speedup on regular timestamps**. Do not quote that as an Android speedup. Jitter can erase most of the gain. A 12-second acquisition still takes 12 seconds. The workspace is 262,344 bytes and the map object 55,144 bytes on this host. Compiler and ABI can change these sizes.

The native suite passed 122 checks with release flags and again under AddressSanitizer and UndefinedBehaviorSanitizer. LeakSanitizer could not run under this host’s tracing environment. Repeat leak checks on an untraced host. The independent NumPy reference exercised 30 synthetic captures, 30 estimated cells, 134 preserved observations and eight invalid files. Maximum absolute disagreement was about 6.0 × 10⁻¹⁵ µT for the fit and 6.4 × 10⁻¹⁴ synthetic units for estimated means. A converted 2,000-event fixture also produced a 1.000 µT RMS fit in both the earlier HTML algorithm and the native CLI. These comparisons establish arithmetic agreement on shared inputs. They imply no physical sensitivity at those scales.

### Physical benchmark protocol

Use a non-debuggable release-like benchmark variant, a real CE4 and at least one other Android device only if available for generalisation tests. Record OS, ABI, compiler, build, runtime, battery, display brightness, thermal status and input sizes. Use AndroidX Microbenchmark for kernels and JNI. Use Macrobenchmark and Perfetto for navigation, first results, dropped frames, scheduling, GC and memory. Measure directly on the device. [31, 32]

1. Evaluate a cold launch separately from five warmed runs. Record raw, individual latency samples with monotonic timers and retain P50/P95/P99, sample count and variability. Include preprocessing and postprocessing alongside pure inference.
2. Test regular, genuinely jittered and low-rate traces, missing sensor paths, corrupted inputs, a 9 × 9 grid and dense camera motion. Compare reference and optimised outputs on identical captures. Inspect battery and thermal behaviour over a 20-minute repeated-use loop and after cooldown.
3. Proposed starting budgets are P95 ≤5 ms for one 2,000-event summary including JNI, ≤15 ms for 81 grid queries plus one factorisation, ≤50 ms per selected optical comparison at the agreed crop resolution, and ≤20 ms for a compact optional model. Target a first result within 300 ms after capture closes. Measure peaks and failures as well as medians. These targets are unverified.
4. If a budget fails, inspect traces first. Reduce optical update frequency, crop or model complexity before compromising correctness. Under heat, disable optional inference and preview effects first. Report dropped work and preserve timestamps. Do not alter quality thresholds to improve a performance chart.

## 7. Product experience and privacy

### Primary flows

- **Start.** Show capability rows for compass, motion, optics, light and Wi-Fi. Each row has a reason when unavailable, e.g. “The phone supplied 99.8 readings/s. The slow magnetic map is available. The 50 Hz fit is withheld.” Offer a two-point quick test before a full map.
- **Survey.** Choose an existing room alias or a local name. Select a point, see pose and stillness guidance, then a quiet countdown. Use visual or accessibility cues. Suppress haptics and audio during measurements because they can contaminate the result.
- **Compare.** Show visits A and B, reference movement, per-unit delta, spread, repetitions and missing fields. A tap opens raw timing and sensor metadata. Use a small time plot with real timestamps and visible gaps. Distinguish “small change”, “unable to resolve” and “capture rejected”.
- **Room map.** Keep a single unit per layer. Show measured cells with solid markers, estimates with hatching, gaps with empty outlines and rejected cells with a retake symbol. Offer a scale lock across surveys. For Wi-Fi show both dBm and changes in dB. Never make red/green colours mean danger or safety.
- **Optics.** Show the unchanged and changed images with the same displacement scale and valid-patch count. Magnified arrows represent apparent image shift. Display control movement beside the result. Give one concrete recapture instruction when the test fails.
- **Evidence card.** Present the observation, reliability, alternative explanations and one next action. Example — “Wi-Fi signal held steady but the reported receive rate fell. Shared airtime and normal adaptation both fit. Repeat on the same band.” Avoid speculative notifications.
- **History and settings.** Allow repeat, rename, compare, export and delete. Include large-text layouts, TalkBack labels and non-colour status cues. Test offline, battery saver, interrupted capture, rotation, dark mode and low storage.

### Data control

- Use app-private storage and atomic writes. A saved visit must reference only complete chunks. Keep compact summaries by default. Raw capture retention is opt-in for engineering. Use a short documented expiry and a delete-all control. Exclude private research files from Android backups and verify migration behaviour. [33]
- Ask for runtime permissions when entering a feature. The compass path should still work when location, microphone, camera or Wi-Fi features are declined. Do not collect nearby network inventories in the base app. No passive surveillance, packet capture, root access, hidden API, active traffic generation or background monitoring is required.
- Process crops and audio in memory by default. No raw media, room names, exact location, Wi-Fi identifiers or health notes in crash logs. Diagnostic exports use synthetic data by default. Raw sensor exports require user selection and a visible file destination. Warn that a chosen document provider can sync files independently.
- The production export should include a schema manifest, units, measured/estimated flags, support references, quality, timestamps, processing version, consent and chosen CSV/JSON files. Reject oversized archives, unsafe paths, nonfinite values, unknown units, undeclared versions and inconsistent lengths. Never silently cast seconds to nanoseconds.
- Default to bundled, versioned inference assets. Disable an invalid model locally. Keep the previous tested version and the deterministic path available. Do not upload data to a training service automatically. An optional personal-assistant integration may read a user-approved local summary without microphone samples, video, location or identifiers.

## 8. Execution backlog

Land changes as small reviewable pull requests. Each item has an observable completion condition. The priority order protects the measurement loop even if advanced optics or learning prove infeasible.

| ID | Depends on | Implementation and completion evidence |
|---|---|---|
| P00 | Starter | Generate and verify Gradle wrapper. Build, lint and install debug. Record source revision and tool versions. Host tests pass from a clean checkout. |
| P01 | P00 | Run probe on CE4. Save sensor profile and anonymised quality report, raw parity checks, camera capability inventory and Wi-Fi-off behaviour. No invented handset numbers. |
| P02 | P01 | Extract acquisition owner and typed result wrapper. Test stop/pause, stale callback, empty source, overflow and repeated capture. Confirm listener release and correct direct-buffer offsets. |
| P03 | P02 | Add private session storage, per-point IDs, export/import, migrations, incomplete-write recovery and deletion. Replayed counts and units match the original. |
| P04 | P02, P03 | Add IMU stillness checks, quality flags, reference visits, stationary repeatability report and a clear low-rate path. Controlled motion is withheld. |
| P05 | P04 | Build the Compose two-visit flow and measured-only 3 × 3 map. Ship the first internal demo. Inaccessible sensors leave a useful partial survey. |
| P06 | P03, P05 | Add optional Wi-Fi observations, age and association checks, paired signal/rate plots and bounded explanations. Test no signal, permission denial, stale reports and band changes. |
| P07 | P04, P05 | Add ambient light and vibration summaries, then separate self-report. Optional audio comes later behind consent and gain validation. |
| P08 | P02, P03 | Port optical analysis in stages. First reproduce grayscale fixtures, then test real Camera2 capture with quiet controls. Reject unstable scenes. Disable refraction claims if the sham is indistinguishable. |
| P09 | P05 | Collect dense surveys. Run blocked single-cell and multi-cell comparisons. Only add an opt-in reconstruction layer when its support, uncertainty and errors are acceptable in held-out rooms. |
| P10 | P05–P09 as available | Add the evidence rules, next-point recommendation and counterexample tests. No causal diagnosis, fabricated measurements or interpolation across partitions. |
| P11 | P09, P10 | Decide on training from documented error analysis. Publish an internal model card and grouped metrics, or record a reasoned decision to keep the deterministic version. |
| P12 | P05 onward | Add on-device performance traces and CI budgets. Measure arithmetic parity, allocations, battery and sustained heat before merging SIMD or delegate changes. |
| P13 | Core path plus enabled options | Run privacy, accessibility, interruption, backup, export, upgrade and offline checks. Verify native packaging, including 16 KB page support, and prepare a reproducible local release candidate. [18] |

**Smallest useful release.** P00–P05 plus core checks from P12 and P13. Wi-Fi and optics remain planned deliverables even when hardware limits require an explicit unavailable state. Do not delay the measured-map release for a neural model. No timeline is credible until P01 supplies real device behaviour.

### CI and reproducibility

- Host pull requests must build the CLI and tests, run numerical oracles and malformed-input scenarios, and evaluate the generated maps. Add a second compiler and sanitizers on a regular Linux runner. Run leak detection there. No floating tolerance should change without an error analysis.
- Android jobs must compile and lint, run JVM unit tests, test JNI buffer boundaries, and exercise instrumentation with missing sensors and permission denial. Use fake data only in labelled fixtures. Verify JNI symbol retention if shrinking is enabled.
- Hardware jobs record callback timing, peak resident memory, CPU, dropped frames, thermal transitions and per-event latency. Compare like-for-like builds under the same protocol. A shared CI runner is suitable for regression hints, not phone performance claims.
- Freeze a golden replay set containing regular and jittered samples, slow hardware, large offsets, duplicate timestamps, zero or missing inputs, alias collisions, calibration jumps, dense plateaus, a hidden spike, a moving camera and fresh/stale Wi-Fi pairs. Keep private recordings out of the repository.
- Store any future model under a manifest with model ID, dataset revision, quantisation, normalisation constants, input/output shape, supported device profiles, minimum runtime, licence, benchmark report, parity tolerance and rollback pointer.

## Release checklist

- [ ] Clean Android build and install on the target. Device, OS, actual sample rates and failure modes recorded.
- [ ] Two visits can be captured, compared, saved, exported, deleted and replayed offline.
- [ ] Sensor absence, denied permissions, stale streams and failed timing never turn into zero measurements.
- [ ] Repeated stationary controls and deliberate movement demonstrate the claimed capability. Failed modes are labelled or disabled.
- [ ] Every graph shows unit, origin, time, quality and a comparable scale. All estimates are visually and structurally separate.
- [ ] Wi-Fi claims stay within the permitted radio data. No health, radiation clearance or unverified source claims anywhere.
- [ ] Privacy defaults verified, including no background capture, no unsolicited network calls and no unexpected backup or raw media retention.
- [ ] Host parity and target-device timing, energy, thermal and memory evidence are attached. Include adverse runs.
- [ ] Every enabled model passes the locked group tests or is removed. The fallback works with no model asset.
- [ ] An unfamiliar person can complete a survey and explain which readings were direct, derived, uncertain or missing.

## Agent start instruction

Copy this section into the coding agent with the archive and this document.

> Work in the existing FieldLab source tree. Read HANDOFF.md, README.md, the device report template and test results. Preserve the phone-only, offline measurement boundary. Inspect the environment, then start at P00 and implement the backlog in order with small, reviewable changes. Treat P01 hardware values as unknown until measured. If device access is missing, leave those fields pending, continue independent software work with identified fixtures and produce exact reproduction steps. Avoid hidden APIs, invented readings and simulated production data. Run tests after each change. Show what changed, evidence, failure cases and the next dependency. Keep functioning features available when optional ones fail. Optimise only with measured evidence and arithmetic parity. Train only when a locked experiment can decide whether the model improves the intended target. Never represent a predicted value as measured. Do not publish, upload private data or enable external services.

## Evidence and implementation references

Official pages and primary studies checked for this handoff. The project budgets, numerical gates and pilot sizes above are design proposals. The reported arithmetic and timing results come from the included local experiments.

1. [OnePlus India · Nord CE4 hardware specifications](https://www.oneplus.in/nord-ce4-5g/specs)
2. [Android · Sensor delivery, availability and rate limits](https://developer.android.com/develop/sensors-and-location/sensors/sensors_overview)
3. [Android · Calibrated and uncalibrated magnetometers](https://developer.android.com/develop/sensors-and-location/sensors/sensors_position) and [SensorEvent time and units](https://developer.android.com/reference/android/hardware/SensorEvent)
4. [Android 16 compatibility definition · §7.3.2 magnetometer](https://source.android.com/docs/compatibility/16/android-16-cdd)
5. [Camera2 · Timestamp sources and capabilities](https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics)
6. [Camera2 · Capture controls](https://developer.android.com/reference/android/hardware/camera2/CaptureRequest) and [capture results](https://developer.android.com/reference/android/hardware/camera2/CaptureResult)
7. [Android · WifiInfo fields and redaction](https://developer.android.com/reference/android/net/wifi/WifiInfo)
8. [Android · WifiManager and connection information](https://developer.android.com/reference/android/net/wifi/WifiManager) and [ConnectivityManager](https://developer.android.com/reference/android/net/ConnectivityManager)
9. [Android · Wi-Fi scan requirements and throttling](https://developer.android.com/develop/connectivity/wifi/wifi-scan) and [permissions](https://developer.android.com/develop/connectivity/wifi/wifi-permissions)
10. [Android · ConsumerIrManager](https://developer.android.com/reference/android/hardware/ConsumerIrManager)
11. [Mercier et al. · Educational background-oriented schlieren using smartphone cameras](https://www.lisbonsymposia.org/20thlxsymp/background-oriented-schlieren/82)
12. [DLR · Background-oriented schlieren principle](https://www.dlr.de/en/as/about-us/departments/experimental-methods/background-oriented-schlieren-method-bos) and [Mier et al. · Optical geometry](https://www.nmt.edu/academics/mecheng/faculty/mhargather/docs/Mier2016.pdf)
13. [ITU-T K.91 · Assessment of human exposure to radio frequency fields](https://www.itu.int/epublications/publication/itu-t-k-91-2024-01-guidance-for-assessment-evaluation-and-monitoring-of-human-exposure-to-radio-frequency-electromagnetic-fields) and [IEC 61786-1 · Low-frequency measuring instruments](https://webstore.iec.ch/en/publication/98656)
14. [Van Hoey et al. · Radiation dosimetry properties of smartphone CMOS sensors](https://pubmed.ncbi.nlm.nih.gov/26041476/)
15. [WHO · Electromagnetic fields and reported symptoms](https://www.who.int/teams/environment-climate-change-and-health/radiation-and-health/non-ionizing/hypersensitivity)
16. [Android · AGP 9.4 release notes and compatibility](https://developer.android.com/build/releases/agp-9-4-0-release-notes)
17. [Android · Built-in Kotlin](https://developer.android.com/build/migrate-to-built-in-kotlin)
18. [Android · Native code with CMake](https://developer.android.com/studio/projects/add-native-code) and [16 KB page sizes](https://developer.android.com/guide/practices/page-sizes)
19. [Android · Audio timestamps and clock selection](https://developer.android.com/reference/android/media/AudioTimestamp)
20. [Analog Devices · Why sampling needs an input filter](https://www.analog.com/en/resources/faqs/faq_antialiasing_filter.html)
21. [IEEE 802.11-2012 · BSS Load element](https://mrncciew.com/wp-content/uploads/2014/10/ieee-802-11-2012.pdf#page=665) and [Android · InformationElement](https://developer.android.com/reference/android/net/wifi/ScanResult.InformationElement)
22. [Android · Environment sensors](https://developer.android.com/develop/sensors-and-location/sensors/sensors_environment)
23. [Android · Media capture and unprocessed inputs](https://developer.android.com/media/platform/mediarecorder) and [NIOSH · Smartphone noise measurement limits](https://www.cdc.gov/niosh/noise/about/app.html)
24. [Rasmussen and Williams · Gaussian processes for regression](https://gaussianprocess.org/gpml/chapters/RW2.pdf)
25. [Scikit-learn · Gaussian processes and kernels](https://scikit-learn.org/stable/modules/gaussian_process.html) and [analysis of magnetic field measurements for indoor positioning](https://pmc.ncbi.nlm.nih.gov/articles/PMC9183029/)
26. [Roberts et al. · Cross-validation with spatial and temporal structure](https://uni-freiburg.de/enr-biometry/wp-content/uploads/sites/386/Roberts_et_al-2017-Ecography.pdf)
27. [Angelopoulos and Bates · Conformal prediction and distribution-free uncertainty quantification](https://arxiv.org/abs/2107.07511)
28. [Android NDK · JNI and memory ownership](https://developer.android.com/ndk/guides/jni-tips)
29. [Android NDK · Neon and ARM ABIs](https://developer.android.com/ndk/guides/cpu-arm-neon)
30. [Google AI Edge · LiteRT CompiledModel C++ API](https://developers.google.com/edge/litert/next/cpp)
31. [Android · Microbenchmark methodology](https://developer.android.com/topic/performance/benchmarking/microbenchmark-overview)
32. [Android · Thermal API](https://developer.android.com/games/optimize/adpf/thermal)
33. [Android · Security recommendations for backups](https://developer.android.com/privacy-and-security/risks/backup-best-practices)
