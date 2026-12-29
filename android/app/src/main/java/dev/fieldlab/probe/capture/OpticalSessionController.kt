package dev.fieldlab.probe.capture

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest as Camera2CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class OpticalSessionState {
    IDLE,
    PERMISSION,
    OPENING,
    CONFIGURING,
    STABILIZING,
    LOCKED,
    ACQUIRING,
    PROCESSING,
    REVIEW,
    CLOSED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == CLOSED || this == FAILED || this == CANCELLED
}

data class CaptureResultMetadata(
    val timestampNs: Long,
    val exposureTimeNs: Long? = null,
    val isoSensitivity: Int? = null,
    val focusDistance: Float? = null,
    val frameDurationNs: Long? = null,
    val aeLocked: Boolean? = null,
    val awbLocked: Boolean? = null,
    val afMode: Int? = null,
    val oisMode: Int? = null,
    val eisMode: Int? = null
)

data class OpticalControlRequest(
    val requestAeLock: Boolean = true,
    val requestAwbLock: Boolean = true,
    val requestAfOff: Boolean = true,
    val requestOisOff: Boolean = true,
    val requestEisOff: Boolean = true,
    val exposureToleranceRel: Double = 0.02,
    val isoToleranceAbs: Int = 0,
    val focusToleranceAbs: Float = 0.01f,
    val frameDurationToleranceRel: Double = 0.05
)

data class MatchedOpticalFrame(
    val timestampNs: Long,
    val metadata: CaptureResultMetadata,
    val crop: YCropExtraction,
    val clockDomain: ClockDomain,
    val settingsWarnings: List<String>,
    val settingsMatched: Boolean
) {
    fun clear() {
        crop.clear()
    }
}

data class MatcherDiagnostics(
    val clockDomain: ClockDomain,
    val imuAlignmentAllowed: Boolean,
    val matchedCount: Int,
    val timestampGapCount: Int,
    val processingDropCount: Int,
    val missingMetadataCount: Int,
    val nonMonotonicCount: Int,
    val evictedImageCount: Int,
    val evictedMetadataCount: Int,
    val settingsMismatchCount: Int,
    val estimatedFramePeriodNs: Long?,
    val framePeriodJitterNs: Long?
)

/**
 * Pure JVM-testable bounded timestamp matcher pairing Image Y-plane crops with CaptureResult metadata.
 * Handles reversed arrival order, monotonicity checks, clock-domain isolation (never aligns
 * CAMERA_UNKNOWN with IMU), applied-vs-requested setting checks, and separate loss counters.
 */
class FrameResultMatcher(
    val clockDomain: ClockDomain,
    private val maxPendingEntries: Int = 16,
    private val evictionWindowNs: Long = 2_000_000_000L,
    private val controlRequest: OpticalControlRequest = OpticalControlRequest(),
    initialFramePeriodNs: Long? = null
) {
    private val lock = Any()
    private val pendingImages = TreeMap<Long, YCropExtraction>()
    private val pendingMetadata = TreeMap<Long, CaptureResultMetadata>()
    private var baselineMetadata: CaptureResultMetadata? = null

    private var lastReceivedImageTsNs: Long? = null
    private var lastMatchedTsNs: Long? = null
    private val observedDeltasNs = ArrayList<Long>()
    private val initialFramePeriodNs: Long? = initialFramePeriodNs?.takeIf { it > 0L }
    private var estimatedPeriodNs: Long? = initialFramePeriodNs?.takeIf { it > 0L }

    private var matchedCount = 0
    private var timestampGapCount = 0
    private var processingDropCount = 0
    private var missingMetadataCount = 0
    private var nonMonotonicCount = 0
    private var evictedImageCount = 0
    private var evictedMetadataCount = 0
    private var settingsMismatchCount = 0

    val imuAlignmentAllowed: Boolean
        get() = clockDomain == ClockDomain.CAMERA_REALTIME_NS

    fun setLockedBaseline(metadata: CaptureResultMetadata?) {
        synchronized(lock) {
            baselineMetadata = metadata
        }
    }

    fun recordProcessingDrop() {
        synchronized(lock) {
            processingDropCount++
        }
    }

    fun onImage(timestampNs: Long, crop: YCropExtraction): MatchedOpticalFrame? {
        synchronized(lock) {
            val prev = lastReceivedImageTsNs
            if (prev != null && timestampNs <= prev) {
                nonMonotonicCount++
                crop.clear()
                return null
            }
            if (prev != null) {
                val delta = timestampNs - prev
                recordDeltaLocked(delta)
            }
            lastReceivedImageTsNs = timestampNs

            val meta = pendingMetadata.remove(timestampNs)
            if (meta != null) {
                return finalizeMatchLocked(timestampNs, crop, meta)
            }

            // Replace any duplicate pending image safely, clearing its pixel buffer.
            pendingImages.put(timestampNs, crop)?.clear()
            evictLocked(timestampNs)
            return null
        }
    }

    fun onMetadata(metadata: CaptureResultMetadata): MatchedOpticalFrame? {
        synchronized(lock) {
            val ts = metadata.timestampNs
            val crop = pendingImages.remove(ts)
            if (crop != null) {
                return finalizeMatchLocked(ts, crop, metadata)
            }
            pendingMetadata[ts] = metadata
            evictLocked(ts)
            return null
        }
    }

    fun evictOlderThan(currentTimestampNs: Long) {
        synchronized(lock) {
            evictLocked(currentTimestampNs)
        }
    }

    fun diagnostics(): MatcherDiagnostics {
        synchronized(lock) {
            val medPeriod = estimatedPeriodNs
            val jitter = if (observedDeltasNs.size >= 2 && medPeriod != null) {
                val devs = observedDeltasNs.map { abs(it - medPeriod) }.sorted()
                devs[devs.size / 2]
            } else {
                null
            }
            return MatcherDiagnostics(
                clockDomain = clockDomain,
                imuAlignmentAllowed = imuAlignmentAllowed,
                matchedCount = matchedCount,
                timestampGapCount = timestampGapCount,
                processingDropCount = processingDropCount,
                missingMetadataCount = missingMetadataCount,
                nonMonotonicCount = nonMonotonicCount,
                evictedImageCount = evictedImageCount,
                evictedMetadataCount = evictedMetadataCount,
                settingsMismatchCount = settingsMismatchCount,
                estimatedFramePeriodNs = medPeriod,
                framePeriodJitterNs = jitter
            )
        }
    }

    fun pendingImageCount(): Int = synchronized(lock) { pendingImages.size }

    fun pendingMetadataCount(): Int = synchronized(lock) { pendingMetadata.size }

    fun flushAndClear() {
        synchronized(lock) {
            while (pendingImages.isNotEmpty()) {
                val first = pendingImages.pollFirstEntry() ?: break
                first.value.clear()
                evictedImageCount++
                missingMetadataCount++
            }
            evictedMetadataCount += pendingMetadata.size
            pendingMetadata.clear()
        }
    }

    fun clear() {
        synchronized(lock) {
            for (crop in pendingImages.values) {
                crop.clear()
            }
            pendingImages.clear()
            pendingMetadata.clear()
            baselineMetadata = null
        }
    }

    private fun recordDeltaLocked(deltaNs: Long) {
        if (deltaNs <= 0L) return
        val knownPeriod = estimatedPeriodNs
        if (knownPeriod != null && deltaNs > (knownPeriod * 3L) / 2L) {
            timestampGapCount++
        }
        observedDeltasNs.add(deltaNs)
        if (observedDeltasNs.size > 128) {
            observedDeltasNs.removeAt(0)
        }
        if (observedDeltasNs.size >= 5 || (initialFramePeriodNs == null && observedDeltasNs.size >= 2)) {
            val sorted = observedDeltasNs.sorted()
            estimatedPeriodNs = sorted[sorted.size / 2]
        }
    }

    private fun finalizeMatchLocked(
        timestampNs: Long,
        crop: YCropExtraction,
        metadata: CaptureResultMetadata
    ): MatchedOpticalFrame {
        val last = lastMatchedTsNs
        if (last != null && timestampNs <= last) {
            nonMonotonicCount++
        } else {
            lastMatchedTsNs = timestampNs
        }

        if (baselineMetadata == null) {
            baselineMetadata = metadata
        }
        val warnings = evaluateSettingsLocked(metadata)
        val settingsMatched = warnings.none { it in CRITICAL_SETTING_WARNINGS }
        if (!settingsMatched) {
            settingsMismatchCount++
        }
        matchedCount++
        return MatchedOpticalFrame(
            timestampNs = timestampNs,
            metadata = metadata,
            crop = crop,
            clockDomain = clockDomain,
            settingsWarnings = warnings,
            settingsMatched = settingsMatched
        )
    }

    private fun evaluateSettingsLocked(meta: CaptureResultMetadata): List<String> {
        val warnings = mutableListOf<String>()
        if (controlRequest.requestAeLock) {
            when (meta.aeLocked) {
                false -> warnings.add("ae_not_locked")
                null -> warnings.add("ae_lock_unknown")
                true -> Unit
            }
        }
        if (controlRequest.requestAwbLock) {
            when (meta.awbLocked) {
                false -> warnings.add("awb_not_locked")
                null -> warnings.add("awb_lock_unknown")
                true -> Unit
            }
        }
        if (controlRequest.requestAfOff && meta.afMode != null && meta.afMode != 0) {
            warnings.add("af_not_off")
        }
        if (controlRequest.requestOisOff && meta.oisMode != null && meta.oisMode != 0) {
            warnings.add("ois_not_off")
        }
        if (controlRequest.requestEisOff && meta.eisMode != null && meta.eisMode != 0) {
            warnings.add("eis_not_off")
        }

        val base = baselineMetadata
        if (base != null && base !== meta) {
            if (base.exposureTimeNs != null && meta.exposureTimeNs != null && base.exposureTimeNs > 0L) {
                val rel = abs(meta.exposureTimeNs - base.exposureTimeNs).toDouble() / base.exposureTimeNs.toDouble()
                if (rel > controlRequest.exposureToleranceRel) {
                    warnings.add("exposure_drift")
                }
            }
            if (base.isoSensitivity != null && meta.isoSensitivity != null) {
                if (abs(meta.isoSensitivity - base.isoSensitivity) > controlRequest.isoToleranceAbs) {
                    warnings.add("iso_drift")
                }
            }
            if (base.focusDistance != null && meta.focusDistance != null) {
                if (abs(meta.focusDistance - base.focusDistance) > controlRequest.focusToleranceAbs) {
                    warnings.add("focus_drift")
                }
            }
            if (base.frameDurationNs != null && meta.frameDurationNs != null && base.frameDurationNs > 0L) {
                val rel = abs(meta.frameDurationNs - base.frameDurationNs).toDouble() / base.frameDurationNs.toDouble()
                if (rel > controlRequest.frameDurationToleranceRel) {
                    warnings.add("frame_duration_drift")
                }
            }
        }
        return warnings
    }

    private fun evictLocked(referenceTsNs: Long) {
        val cutoff = referenceTsNs - evictionWindowNs
        while (pendingImages.isNotEmpty() &&
            (pendingImages.size > maxPendingEntries || pendingImages.firstKey() < cutoff)
        ) {
            val evicted = pendingImages.pollFirstEntry() ?: break
            evicted.value.clear()
            evictedImageCount++
            missingMetadataCount++
        }
        while (pendingMetadata.isNotEmpty() &&
            (pendingMetadata.size > maxPendingEntries || pendingMetadata.firstKey() < cutoff)
        ) {
            pendingMetadata.pollFirstEntry() ?: break
            evictedMetadataCount++
        }
    }

    companion object {
        private val CRITICAL_SETTING_WARNINGS = setOf(
            "exposure_drift",
            "iso_drift",
            "focus_drift",
            "ois_not_off",
            "eis_not_off",
            "af_not_off"
        )
    }
}

data class OpticalSessionConfig(
    val cameraId: String? = null,
    val preferredWidth: Int = 1920,
    val preferredHeight: Int = 1080,
    val maxImages: Int = 4,
    val settleDurationNs: Long = 2_000_000_000L,
    val targetOffsetsSec: List<Pair<String, Long>> = listOf("ref" to 2L, "quiet" to 5L, "test" to 10L),
    val controls: OpticalControlRequest = OpticalControlRequest(),
    val rotationDeg: Int = 0,
    val fullRange: Boolean = true,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val cropRight: Int? = null,
    val cropBottom: Int? = null
)

data class OpticalBackendCapabilities(
    val available: Boolean,
    val cameraId: String? = null,
    val selectedWidth: Int = 0,
    val selectedHeight: Int = 0,
    val fallbackReason: String? = null,
    val clockDomain: ClockDomain = ClockDomain.CAMERA_UNKNOWN,
    val framePeriodNs: Long = 33_333_333L
)

interface OpticalBackendCallbacks {
    fun onOpened(generation: Long, capabilities: OpticalBackendCapabilities)
    fun onConfigured(generation: Long)
    fun onLocked(generation: Long, baselineMetadata: CaptureResultMetadata?)
    fun onImageAvailable(generation: Long, timestampNs: Long, crop: YCropExtraction)
    fun onCaptureResult(generation: Long, metadata: CaptureResultMetadata)
    fun onPlaneError(generation: Long, reason: String)
    fun onProcessingDrop(generation: Long)
    fun onError(generation: Long, reason: String)
    fun onDisconnected(generation: Long)
}

interface OpticalBackendHandle : AutoCloseable {
    val isClosed: Boolean
    fun stopRepeating()
    override fun close()
}

interface OpticalBackend {
    fun hasPermission(): Boolean
    fun isCameraAvailable(): Boolean
    fun openAndConfigure(
        generation: Long,
        config: OpticalSessionConfig,
        callbacks: OpticalBackendCallbacks
    ): OpticalBackendHandle?
}

data class OpticalAnalysisSummary(
    val ok: Boolean,
    val status: String,
    val matchedCentralCount: Int? = null,
    val quietP90Px: Double? = null,
    val testP90Px: Double? = null,
    val deltaP90Px: Double? = null,
    val reason: String? = null
)

/**
 * Immutable UI-safe session snapshot. Contains NO image arrays or recoverable camera frames.
 */
data class OpticalSessionSnapshot(
    val state: OpticalSessionState,
    val generation: Long,
    val clockDomain: ClockDomain,
    val imuAlignmentAllowed: Boolean,
    val selectedWidth: Int,
    val selectedHeight: Int,
    val fallbackReason: String?,
    val failureReason: String?,
    val cancelReason: String?,
    val selectionLedger: OpticalSelectionLedger?,
    val matcherDiagnostics: MatcherDiagnostics?,
    val analysis: OpticalAnalysisSummary?,
    val resourcesClosedCount: Int,
    val framesPurged: Boolean
)

/**
 * Foreground optical session state machine:
 * IDLE -> PERMISSION -> OPENING -> CONFIGURING -> STABILIZING -> LOCKED -> ACQUIRING -> PROCESSING -> REVIEW -> CLOSED
 * with explicit FAILED / CANCELLED exits from every non-terminal state.
 * Protected by a generation token and mutual-exclusion callback so camera and magnetic capture cannot overlap.
 */
class OpticalSessionController(
    private val backend: OpticalBackend,
    private val canAcquireOptical: () -> Boolean,
    private val analyzer: (ref: YCropExtraction, quiet: YCropExtraction, test: YCropExtraction) -> OpticalAnalysisSummary =
        { _, _, _ -> OpticalAnalysisSummary(ok = false, status = "no_analyzer", reason = "optical_analyzer_not_configured") },
    private val onStateChanged: (OpticalSessionSnapshot) -> Unit = {}
) {
    private val lock = Any()
    private val generationSeq = AtomicLong(0L)

    private var activeGeneration = 0L
    private var state = OpticalSessionState.IDLE
    private var activeConfig: OpticalSessionConfig? = null
    private var activeHandle: OnceCloseHandle? = null
    private var matcher: FrameResultMatcher? = null
    private var capabilities: OpticalBackendCapabilities? = null

    private var originNs: Long? = null
    private var framePeriodNs: Long = 33_333_333L
    private val observedTimestampsNs = ArrayList<Long>()
    private val bestCandidates = LinkedHashMap<String, MatchedOpticalFrame>()
    private var anySettingsMismatch = false

    private var failureReason: String? = null
    private var cancelReason: String? = null
    private var selectionLedger: OpticalSelectionLedger? = null
    private var lastMatcherDiagnostics: MatcherDiagnostics? = null
    private var analysisSummary: OpticalAnalysisSummary? = null
    private var resourcesClosedCount = 0
    private var framesPurged = true

    private val callbacks = object : OpticalBackendCallbacks {
        override fun onOpened(generation: Long, capabilities: OpticalBackendCapabilities) =
            handleOpened(generation, capabilities)

        override fun onConfigured(generation: Long) =
            handleConfigured(generation)

        override fun onLocked(generation: Long, baselineMetadata: CaptureResultMetadata?) =
            handleLocked(generation, baselineMetadata)

        override fun onImageAvailable(generation: Long, timestampNs: Long, crop: YCropExtraction) =
            handleImageAvailable(generation, timestampNs, crop)

        override fun onCaptureResult(generation: Long, metadata: CaptureResultMetadata) =
            handleCaptureResult(generation, metadata)

        override fun onPlaneError(generation: Long, reason: String) =
            handleFailure(generation, "invalid_plane:$reason")

        override fun onProcessingDrop(generation: Long) {
            synchronized(lock) {
                if (generation != activeGeneration || state.isTerminal) return
                matcher?.recordProcessingDrop()
            }
        }

        override fun onError(generation: Long, reason: String) =
            handleFailure(generation, reason)

        override fun onDisconnected(generation: Long) =
            handleFailure(generation, "camera_disconnected")
    }

    fun snapshot(): OpticalSessionSnapshot = synchronized(lock) { buildSnapshotLocked() }

    fun retainedFrameCount(): Int = synchronized(lock) {
        bestCandidates.size + (matcher?.pendingImageCount() ?: 0)
    }

    fun start(config: OpticalSessionConfig = OpticalSessionConfig()): Boolean {
        val prevHandle: OnceCloseHandle?
        val gen: Long
        val snapPerm: OpticalSessionSnapshot
        synchronized(lock) {
            if (!state.isTerminal && state != OpticalSessionState.IDLE) {
                return false
            }
            if (!canAcquireOptical()) {
                resetSessionDataLocked()
                state = OpticalSessionState.FAILED
                failureReason = "capture_mutual_exclusion_busy"
                val snap = buildSnapshotLocked()
                prevHandle = null
                gen = -1L
                snapPerm = snap
            } else {
                prevHandle = activeHandle
                activeHandle = null
                resetSessionDataLocked()
                gen = generationSeq.incrementAndGet()
                activeGeneration = gen
                activeConfig = config
                state = OpticalSessionState.PERMISSION
                snapPerm = buildSnapshotLocked()
            }
        }
        prevHandle?.closeOnce()
        emit(snapPerm)
        if (gen < 0L) return false

        if (!backend.hasPermission()) {
            handleFailure(gen, "camera_permission_denied")
            return false
        }
        if (!backend.isCameraAvailable()) {
            handleFailure(gen, "camera_unavailable")
            return false
        }

        val openingSnap = synchronized(lock) {
            if (gen != activeGeneration || state != OpticalSessionState.PERMISSION) return false
            state = OpticalSessionState.OPENING
            buildSnapshotLocked()
        }
        emit(openingSnap)

        val rawHandle = try {
            backend.openAndConfigure(gen, config, callbacks)
        } catch (e: RuntimeException) {
            handleFailure(gen, "camera_open_exception:${e.javaClass.simpleName}")
            return false
        }

        if (rawHandle == null) {
            handleFailure(gen, "camera_open_failed")
            return false
        }

        val wrapped = OnceCloseHandle(rawHandle)
        val shouldCloseImmediately = synchronized(lock) {
            if (gen != activeGeneration || state.isTerminal || state == OpticalSessionState.REVIEW) {
                true
            } else {
                activeHandle = wrapped
                false
            }
        }
        if (shouldCloseImmediately) {
            // Retired generation closes its own resource only.
            wrapped.closeOnce()
            return false
        }
        return true
    }

    fun cancel(reason: String = "cancelled_by_user") =
        terminate(OpticalSessionState.CANCELLED, reason, isCancel = true)

    fun onPause() =
        terminate(OpticalSessionState.CANCELLED, "paused_backgrounded", isCancel = true)

    fun onPermissionRevoked() =
        terminate(OpticalSessionState.CANCELLED, "camera_permission_revoked", isCancel = true)

    fun close() =
        terminate(OpticalSessionState.CLOSED, null, isCancel = false)

    fun acceptReview(): Boolean {
        val (handleToClose, snap) = synchronized(lock) {
            if (state != OpticalSessionState.REVIEW) return false
            val h = activeHandle
            activeHandle = null
            purgeBuffersLocked()
            state = OpticalSessionState.CLOSED
            if (h != null) resourcesClosedCount++
            h to buildSnapshotLocked()
        }
        handleToClose?.closeOnce()
        emit(snap)
        return true
    }

    fun setOrigin(generation: Long, originTimestampNs: Long) {
        synchronized(lock) {
            if (generation != activeGeneration || state.isTerminal) return
            originNs = originTimestampNs
        }
    }

    /**
     * Finalizes frame selection and runs optical analysis away from capture callbacks.
     * Purges all retained frame arrays before entering REVIEW.
     */
    fun completeAcquisition(generation: Long? = null): Boolean {
        val selectedTriplet: Triple<YCropExtraction, YCropExtraction, YCropExtraction>?
        val ledger: OpticalSelectionLedger
        val diag: MatcherDiagnostics
        val mismatchDetected: Boolean
        val handleToClose: OnceCloseHandle?
        val processingSnap: OpticalSessionSnapshot
        val gen: Long

        synchronized(lock) {
            gen = generation ?: activeGeneration
            if (gen != activeGeneration) return false
            if (state != OpticalSessionState.ACQUIRING && state != OpticalSessionState.LOCKED) {
                return false
            }
            val cfg = activeConfig ?: return false
            val m = matcher ?: return false
            m.flushAndClear()
            diag = m.diagnostics()
            lastMatcherDiagnostics = diag
            val effectivePeriod = diag.estimatedFramePeriodNs ?: framePeriodNs
            val origin = originNs ?: observedTimestampsNs.firstOrNull() ?: 0L
            ledger = CameraInventory.selectTargetFrames(
                frameTimestampsNs = observedTimestampsNs.toList(),
                originNs = origin,
                measuredFramePeriodNs = effectivePeriod,
                clockDomain = m.clockDomain,
                droppedFrames = diag.processingDropCount,
                targetsSec = cfg.targetOffsetsSec
            )
            selectionLedger = ledger
            mismatchDetected = anySettingsMismatch || diag.settingsMismatchCount > 0

            val labels = cfg.targetOffsetsSec.map { it.first }
            val ref = labels.getOrNull(0)?.let { bestCandidates[it]?.crop }
            val quiet = labels.getOrNull(1)?.let { bestCandidates[it]?.crop }
            val test = labels.getOrNull(2)?.let { bestCandidates[it]?.crop }

            selectedTriplet = if (ledger.allAccepted && !mismatchDetected && ref != null && quiet != null && test != null) {
                Triple(copyCrop(ref), copyCrop(quiet), copyCrop(test))
            } else {
                null
            }

            // Stop repeating and release camera resources before review.
            handleToClose = activeHandle
            activeHandle = null
            if (handleToClose != null) resourcesClosedCount++
            // Purge candidate storage now that copies are isolated for analysis.
            purgeBuffersLocked()
            state = OpticalSessionState.PROCESSING
            processingSnap = buildSnapshotLocked()
        }

        handleToClose?.closeOnce()
        emit(processingSnap)

        val outcome = try {
            when {
                mismatchDetected -> OpticalAnalysisSummary(
                    ok = false,
                    status = "settings_mismatch",
                    reason = "applied_controls_changed_during_acquisition"
                )
                !ledger.allAccepted -> {
                    val bad = ledger.selections.firstOrNull { !it.accepted }
                    OpticalAnalysisSummary(
                        ok = false,
                        status = "selection_incomplete",
                        reason = bad?.reason ?: "missing_target_frame"
                    )
                }
                selectedTriplet == null -> OpticalAnalysisSummary(
                    ok = false,
                    status = "missing_candidate_frames",
                    reason = "missing_target_frame"
                )
                else -> {
                    val raw = analyzer(selectedTriplet.first, selectedTriplet.second, selectedTriplet.third)
                    if (raw.ok && raw.matchedCentralCount != null && raw.matchedCentralCount < MIN_MATCHED_CENTRAL) {
                        raw.copy(ok = false, status = "insufficient_central_patches", reason = "below_75_central_patches")
                    } else {
                        raw
                    }
                }
            }
        } catch (e: RuntimeException) {
            OpticalAnalysisSummary(
                ok = false,
                status = "analyzer_error",
                reason = e.javaClass.simpleName
            )
        } finally {
            selectedTriplet?.let {
                it.first.clear()
                it.second.clear()
                it.third.clear()
            }
        }

        val reviewSnap = synchronized(lock) {
            if (gen != activeGeneration || state != OpticalSessionState.PROCESSING) {
                return false
            }
            analysisSummary = outcome
            state = OpticalSessionState.REVIEW
            framesPurged = true
            buildSnapshotLocked()
        }
        emit(reviewSnap)
        return true
    }

    private fun handleOpened(generation: Long, caps: OpticalBackendCapabilities) {
        if (!caps.available) {
            handleFailure(generation, caps.fallbackReason ?: "camera_unavailable")
            return
        }
        val snap = synchronized(lock) {
            if (generation != activeGeneration || state != OpticalSessionState.OPENING) return
            val cfg = activeConfig ?: OpticalSessionConfig()
            capabilities = caps
            framePeriodNs = caps.framePeriodNs.coerceAtLeast(1L)
            matcher = FrameResultMatcher(
                clockDomain = caps.clockDomain,
                controlRequest = cfg.controls,
                initialFramePeriodNs = framePeriodNs
            )
            state = OpticalSessionState.CONFIGURING
            buildSnapshotLocked()
        }
        emit(snap)
    }

    private fun handleConfigured(generation: Long) {
        val snap = synchronized(lock) {
            if (generation != activeGeneration || state != OpticalSessionState.CONFIGURING) return
            state = OpticalSessionState.STABILIZING
            buildSnapshotLocked()
        }
        emit(snap)
    }

    private fun handleLocked(generation: Long, baselineMetadata: CaptureResultMetadata?) {
        val snap = synchronized(lock) {
            if (generation != activeGeneration || state != OpticalSessionState.STABILIZING) return
            matcher?.setLockedBaseline(baselineMetadata)
            state = OpticalSessionState.LOCKED
            buildSnapshotLocked()
        }
        emit(snap)
    }

    private fun handleImageAvailable(generation: Long, timestampNs: Long, crop: YCropExtraction) {
        val matched: MatchedOpticalFrame?
        val acquiringSnap: OpticalSessionSnapshot?
        synchronized(lock) {
            if (generation != activeGeneration ||
                (state != OpticalSessionState.STABILIZING &&
                    state != OpticalSessionState.LOCKED &&
                    state != OpticalSessionState.ACQUIRING)
            ) {
                crop.clear()
                return
            }
            if (state == OpticalSessionState.STABILIZING) {
                // Keep settling frames out of candidate pool; clear immediately.
                crop.clear()
                return
            }
            acquiringSnap = if (state == OpticalSessionState.LOCKED) {
                state = OpticalSessionState.ACQUIRING
                if (originNs == null) originNs = timestampNs
                buildSnapshotLocked()
            } else {
                null
            }
            val m = matcher
            if (m == null) {
                crop.clear()
                return
            }
            matched = m.onImage(timestampNs, crop)
            if (matched != null) {
                retainBestCandidateLocked(matched)
            }
            framesPurged = bestCandidates.isEmpty() && m.pendingImageCount() == 0
        }
        if (acquiringSnap != null) emit(acquiringSnap)
    }

    private fun handleCaptureResult(generation: Long, metadata: CaptureResultMetadata) {
        synchronized(lock) {
            if (generation != activeGeneration ||
                (state != OpticalSessionState.STABILIZING &&
                    state != OpticalSessionState.LOCKED &&
                    state != OpticalSessionState.ACQUIRING)
            ) {
                return
            }
            if (state == OpticalSessionState.STABILIZING) {
                return
            }
            val m = matcher ?: return
            val matched = m.onMetadata(metadata)
            if (matched != null) {
                retainBestCandidateLocked(matched)
            }
        }
    }

    private fun retainBestCandidateLocked(matched: MatchedOpticalFrame) {
        observedTimestampsNs.add(matched.timestampNs)
        if (!matched.settingsMatched) {
            anySettingsMismatch = true
        }
        val origin = originNs ?: matched.timestampNs.also { originNs = it }
        val cfg = activeConfig ?: run {
            matched.clear()
            return
        }
        val actualOffset = matched.timestampNs - origin
        var kept = false
        for ((label, sec) in cfg.targetOffsetsSec) {
            val targetOffset = sec * 1_000_000_000L
            val delta = abs(actualOffset - targetOffset)
            val existing = bestCandidates[label]
            val existingDelta = existing?.let { abs((it.timestampNs - origin) - targetOffset) }
            if (existing == null || delta < (existingDelta ?: Long.MAX_VALUE)) {
                if (!kept) {
                    val displaced = bestCandidates.put(label, matched)
                    if (displaced != null && displaced !== matched) {
                        displaced.clear()
                    }
                    kept = true
                } else {
                    val copy = MatchedOpticalFrame(
                        timestampNs = matched.timestampNs,
                        metadata = matched.metadata,
                        crop = copyCrop(matched.crop),
                        clockDomain = matched.clockDomain,
                        settingsWarnings = matched.settingsWarnings,
                        settingsMatched = matched.settingsMatched
                    )
                    val displaced = bestCandidates.put(label, copy)
                    if (displaced != null && displaced !== copy) {
                        displaced.clear()
                    }
                }
            }
        }
        if (!kept) {
            matched.clear()
        }
    }

    private fun handleFailure(generation: Long, reason: String) {
        val (handleToClose, snap) = synchronized(lock) {
            if (generation != activeGeneration || state.isTerminal) return
            val h = activeHandle
            activeHandle = null
            if (h != null) resourcesClosedCount++
            lastMatcherDiagnostics = matcher?.diagnostics()
            purgeBuffersLocked()
            state = OpticalSessionState.FAILED
            failureReason = reason
            h to buildSnapshotLocked()
        }
        handleToClose?.closeOnce()
        emit(snap)
    }

    private fun terminate(targetState: OpticalSessionState, reason: String?, isCancel: Boolean) {
        val (handleToClose, snap) = synchronized(lock) {
            if (state == targetState) return
            if (state.isTerminal && state != OpticalSessionState.CLOSED) return
            activeGeneration = generationSeq.incrementAndGet() // retire any in-flight callbacks
            val h = activeHandle
            activeHandle = null
            if (h != null) resourcesClosedCount++
            lastMatcherDiagnostics = matcher?.diagnostics()
            purgeBuffersLocked()
            state = targetState
            if (isCancel) {
                cancelReason = reason
            }
            h to buildSnapshotLocked()
        }
        handleToClose?.closeOnce()
        emit(snap)
    }

    private fun purgeBuffersLocked() {
        for (frame in bestCandidates.values) {
            frame.clear()
        }
        bestCandidates.clear()
        matcher?.clear()
        observedTimestampsNs.clear()
        framesPurged = true
    }

    private fun resetSessionDataLocked() {
        purgeBuffersLocked()
        capabilities = null
        matcher = null
        originNs = null
        anySettingsMismatch = false
        failureReason = null
        cancelReason = null
        selectionLedger = null
        lastMatcherDiagnostics = null
        analysisSummary = null
        framesPurged = true
    }

    private fun buildSnapshotLocked(): OpticalSessionSnapshot {
        val domain = capabilities?.clockDomain ?: ClockDomain.UNKNOWN
        val diag = lastMatcherDiagnostics ?: matcher?.diagnostics()
        return OpticalSessionSnapshot(
            state = state,
            generation = activeGeneration,
            clockDomain = domain,
            imuAlignmentAllowed = domain == ClockDomain.CAMERA_REALTIME_NS,
            selectedWidth = capabilities?.selectedWidth ?: 0,
            selectedHeight = capabilities?.selectedHeight ?: 0,
            fallbackReason = capabilities?.fallbackReason,
            failureReason = failureReason,
            cancelReason = cancelReason,
            selectionLedger = selectionLedger,
            matcherDiagnostics = diag,
            analysis = analysisSummary,
            resourcesClosedCount = resourcesClosedCount,
            framesPurged = framesPurged
        )
    }

    private fun emit(snapshot: OpticalSessionSnapshot) {
        runCatching { onStateChanged(snapshot) }
    }

    private fun copyCrop(src: YCropExtraction): YCropExtraction = src.copy(luma = src.luma.copyOf())

    private class OnceCloseHandle(private val delegate: OpticalBackendHandle) {
        private val closed = AtomicBoolean(false)
        fun closeOnce() {
            if (closed.compareAndSet(false, true)) {
                runCatching { delegate.stopRepeating() }
                runCatching { delegate.close() }
            }
        }
    }

    companion object {
        const val MIN_MATCHED_CENTRAL = 75
    }
}

/**
 * Real foreground Camera2 acquisition adapter (P08 / W12).
 * Uses ImageReader (YUV_420_888, maxImages=4 by default) on a dedicated HandlerThread,
 * copies only a bounded candidate crop, closes every Image immediately in finally,
 * and never saves camera frames to disk.
 * Retired-generation callbacks close only their own resources.
 */
class Camera2OpticalBackend(private val context: Context) : OpticalBackend {
    override fun hasPermission(): Boolean =
        context.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun isCameraAvailable(): Boolean {
        val mgr = context.getSystemService(CameraManager::class.java) ?: return false
        return runCatching { mgr.cameraIdList.isNotEmpty() }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun openAndConfigure(
        generation: Long,
        config: OpticalSessionConfig,
        callbacks: OpticalBackendCallbacks
    ): OpticalBackendHandle? {
        val mgr = context.getSystemService(CameraManager::class.java) ?: run {
            callbacks.onError(generation, "camera_manager_unavailable")
            return null
        }

        val cameraId = selectCameraId(mgr, config.cameraId) ?: run {
            callbacks.onError(generation, "camera_unavailable")
            return null
        }

        val chars = runCatching { mgr.getCameraCharacteristics(cameraId) }.getOrElse {
            callbacks.onError(generation, "camera_characteristics_failed")
            return null
        }

        val tsSrc = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val clockDomain = when (tsSrc) {
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> ClockDomain.CAMERA_REALTIME_NS
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> ClockDomain.CAMERA_UNKNOWN
            else -> ClockDomain.UNKNOWN
        }

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
        val (selectedSize, fallbackReason) = selectSize(yuvSizes, config.preferredWidth, config.preferredHeight)
        if (selectedSize == null) {
            callbacks.onError(generation, "no_yuv_output_size")
            return null
        }

        val minFrameNs = runCatching {
            map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, selectedSize)
        }.getOrNull()?.takeIf { it > 0L } ?: 33_333_333L

        val thread = HandlerThread("FieldLabOptical-$generation")
        thread.start()
        val handler = Handler(thread.looper)

        val reader = ImageReader.newInstance(
            selectedSize.width,
            selectedSize.height,
            ImageFormat.YUV_420_888,
            config.maxImages.coerceIn(2, 8)
        )

        val handle = Camera2Handle(thread, reader)
        val cropRect = if (config.cropRight != null && config.cropBottom != null) {
            Rect(config.cropLeft, config.cropTop, config.cropRight, config.cropBottom)
        } else {
            null
        }

        reader.setOnImageAvailableListener({ r ->
            val img = try {
                r.acquireLatestImage()
            } catch (_: IllegalStateException) {
                callbacks.onProcessingDrop(generation)
                null
            } catch (_: RuntimeException) {
                null
            } ?: return@setOnImageAvailableListener

            if (handle.isClosed) {
                runCatching { img.close() }
                return@setOnImageAvailableListener
            }

            val tsNs = img.timestamp
            when (val res = CameraInventory.extractYPlaneCropAndClose(
                image = img,
                cropRect = cropRect,
                rotationDeg = config.rotationDeg,
                fullRange = config.fullRange
            )) {
                is YPlaneExtractResult.Ok -> callbacks.onImageAvailable(generation, tsNs, res.crop)
                is YPlaneExtractResult.Error -> callbacks.onPlaneError(generation, res.reason)
            }
        }, handler)

        val aeLockAvail = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false
        val awbLockAvail = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()

        val stateCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (handle.isClosed) {
                    runCatching { camera.close() }
                    return
                }
                handle.attachDevice(camera)
                callbacks.onOpened(
                    generation,
                    OpticalBackendCapabilities(
                        available = true,
                        cameraId = cameraId,
                        selectedWidth = selectedSize.width,
                        selectedHeight = selectedSize.height,
                        fallbackReason = fallbackReason,
                        clockDomain = clockDomain,
                        framePeriodNs = minFrameNs
                    )
                )
                configureSession(
                    camera = camera,
                    reader = reader,
                    handler = handler,
                    handle = handle,
                    generation = generation,
                    config = config,
                    aeLockAvail = aeLockAvail,
                    awbLockAvail = awbLockAvail,
                    afOffAvail = afModes.contains(CameraCharacteristics.CONTROL_AF_MODE_OFF),
                    oisOffAvail = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_OFF),
                    eisOffAvail = eisModes.contains(CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_OFF),
                    callbacks = callbacks
                )
            }

            override fun onDisconnected(camera: CameraDevice) {
                val alreadyClosed = handle.isClosed
                handle.attachDevice(camera)
                handle.close()
                if (!alreadyClosed) callbacks.onDisconnected(generation)
            }

            override fun onError(camera: CameraDevice, error: Int) {
                val alreadyClosed = handle.isClosed
                handle.attachDevice(camera)
                handle.close()
                if (!alreadyClosed) callbacks.onError(generation, "camera_device_error:$error")
            }
        }

        return try {
            mgr.openCamera(cameraId, stateCallback, handler)
            handle
        } catch (e: SecurityException) {
            handle.close()
            callbacks.onError(generation, "camera_permission_denied")
            null
        } catch (e: RuntimeException) {
            handle.close()
            callbacks.onError(generation, "camera_open_failed:${e.javaClass.simpleName}")
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun configureSession(
        camera: CameraDevice,
        reader: ImageReader,
        handler: Handler,
        handle: Camera2Handle,
        generation: Long,
        config: OpticalSessionConfig,
        aeLockAvail: Boolean,
        awbLockAvail: Boolean,
        afOffAvail: Boolean,
        oisOffAvail: Boolean,
        eisOffAvail: Boolean,
        callbacks: OpticalBackendCallbacks
    ) {
        val surface = reader.surface
        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
            private var lockedNotified = false
            private var firstResultNs: Long? = null

            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: Camera2CaptureRequest,
                result: TotalCaptureResult
            ) {
                if (handle.isClosed) return
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                val meta = CaptureResultMetadata(
                    timestampNs = ts,
                    exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    isoSensitivity = result.get(CaptureResult.SENSOR_SENSITIVITY),
                    focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                    frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
                    aeLocked = result.get(CaptureResult.CONTROL_AE_LOCK),
                    awbLocked = result.get(CaptureResult.CONTROL_AWB_LOCK),
                    afMode = result.get(CaptureResult.CONTROL_AF_MODE),
                    oisMode = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE),
                    eisMode = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
                )
                if (!lockedNotified) {
                    val startNs = firstResultNs ?: ts.also { firstResultNs = it }
                    if (ts - startNs >= config.settleDurationNs) {
                        lockedNotified = true
                        callbacks.onLocked(generation, meta)
                    }
                }
                callbacks.onCaptureResult(generation, meta)
            }
        }

        try {
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (handle.isClosed) {
                            runCatching { session.close() }
                            return
                        }
                        handle.attachSession(session)
                        callbacks.onConfigured(generation)
                        try {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                if (config.controls.requestAeLock && aeLockAvail) {
                                    set(Camera2CaptureRequest.CONTROL_AE_LOCK, true)
                                }
                                if (config.controls.requestAwbLock && awbLockAvail) {
                                    set(Camera2CaptureRequest.CONTROL_AWB_LOCK, true)
                                }
                                if (config.controls.requestAfOff && afOffAvail) {
                                    set(Camera2CaptureRequest.CONTROL_AF_MODE, Camera2CaptureRequest.CONTROL_AF_MODE_OFF)
                                }
                                if (config.controls.requestOisOff && oisOffAvail) {
                                    set(Camera2CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, Camera2CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                                }
                                if (config.controls.requestEisOff && eisOffAvail) {
                                    set(Camera2CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, Camera2CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                                }
                            }
                            session.setRepeatingRequest(req.build(), captureCallback, handler)
                        } catch (e: RuntimeException) {
                            callbacks.onError(generation, "repeating_request_failed:${e.javaClass.simpleName}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                        if (!handle.isClosed) {
                            callbacks.onError(generation, "session_configure_failed")
                        }
                    }
                },
                handler
            )
        } catch (e: RuntimeException) {
            callbacks.onError(generation, "create_session_failed:${e.javaClass.simpleName}")
        }
    }

    private fun selectCameraId(mgr: CameraManager, preferredId: String?): String? {
        val ids = runCatching { mgr.cameraIdList }.getOrDefault(emptyArray())
        if (preferredId != null && ids.contains(preferredId)) return preferredId
        return ids.firstOrNull { id ->
            runCatching {
                mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        } ?: ids.firstOrNull()
    }

    private fun selectSize(sizes: Array<Size>, prefW: Int, prefH: Int): Pair<Size?, String?> {
        if (sizes.isEmpty()) return null to "no_yuv_sizes"
        val exact = sizes.firstOrNull { it.width == prefW && it.height == prefH }
        if (exact != null) return exact to null
        val fallback = sizes
            .filter { it.width <= prefW && it.height <= prefH && it.width >= 320 && it.height >= 240 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.minByOrNull { abs(it.width.toLong() * it.height.toLong() - prefW.toLong() * prefH.toLong()) }
        return fallback to "fallback_from_${prefW}x${prefH}_to_${fallback?.width}x${fallback?.height}"
    }

    private class Camera2Handle(
        private val thread: HandlerThread,
        private val reader: ImageReader
    ) : OpticalBackendHandle {
        private val closedFlag = AtomicBoolean(false)
        @Volatile private var session: CameraCaptureSession? = null
        @Volatile private var device: CameraDevice? = null

        override val isClosed: Boolean get() = closedFlag.get()

        fun attachDevice(cam: CameraDevice) {
            if (closedFlag.get()) {
                runCatching { cam.close() }
            } else {
                device = cam
            }
        }

        fun attachSession(sess: CameraCaptureSession) {
            if (closedFlag.get()) {
                runCatching { sess.close() }
            } else {
                session = sess
            }
        }

        override fun stopRepeating() {
            session?.let { runCatching { it.stopRepeating() } }
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            val s = session
            session = null
            s?.let {
                runCatching { it.stopRepeating() }
                runCatching { it.close() }
            }
            val d = device
            device = null
            d?.let { runCatching { it.close() } }
            runCatching { reader.close() }
            runCatching { thread.quitSafely() }
        }
    }
}
