package dev.fieldlab.probe

import dev.fieldlab.probe.capture.CameraInventory
import dev.fieldlab.probe.capture.CaptureResultMetadata
import dev.fieldlab.probe.capture.ClockDomain
import dev.fieldlab.probe.capture.FrameResultMatcher
import dev.fieldlab.probe.capture.OpticalAnalysisSummary
import dev.fieldlab.probe.capture.OpticalBackend
import dev.fieldlab.probe.capture.OpticalBackendCallbacks
import dev.fieldlab.probe.capture.OpticalBackendCapabilities
import dev.fieldlab.probe.capture.OpticalBackendHandle
import dev.fieldlab.probe.capture.OpticalControlRequest
import dev.fieldlab.probe.capture.OpticalSessionConfig
import dev.fieldlab.probe.capture.OpticalSessionController
import dev.fieldlab.probe.capture.OpticalSessionState
import dev.fieldlab.probe.capture.YCropExtraction
import dev.fieldlab.probe.capture.YPlaneExtractResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class W12OpticalControllerTest {
    private fun makeCrop(w: Int = 4, h: Int = 4, fill: Float = 100f): YCropExtraction =
        YCropExtraction(
            width = w,
            height = h,
            luma = FloatArray(w * h) { fill + it.toFloat() },
            fullRange = true,
            rotationDeg = 0,
            sourceCropLeft = 0,
            sourceCropTop = 0,
            sourceCropWidth = w,
            sourceCropHeight = h
        )

    private fun goodMeta(ts: Long, expNs: Long = 10_000_000L, iso: Int = 200, focus: Float = 0.5f) =
        CaptureResultMetadata(
            timestampNs = ts,
            exposureTimeNs = expNs,
            isoSensitivity = iso,
            focusDistance = focus,
            frameDurationNs = 33_333_333L,
            aeLocked = true,
            awbLocked = true,
            afMode = 0,
            oisMode = 0,
            eisMode = 0
        )

    private class FakeHandle : OpticalBackendHandle {
        val closeCalls = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        override val isClosed: Boolean get() = closeCalls.get() > 0
        override fun stopRepeating() {
            stopCalls.incrementAndGet()
        }
        override fun close() {
            closeCalls.incrementAndGet()
        }
    }

    private class FakeBackend(
        var permissionGranted: Boolean = true,
        var cameraAvailable: Boolean = true,
        var openReturnsNull: Boolean = false
    ) : OpticalBackend {
        val openCalls = AtomicInteger(0)
        var lastGen: Long = 0L
        var lastCallbacks: OpticalBackendCallbacks? = null
        val handles = mutableListOf<FakeHandle>()

        override fun hasPermission(): Boolean = permissionGranted
        override fun isCameraAvailable(): Boolean = cameraAvailable
        override fun openAndConfigure(
            generation: Long,
            config: OpticalSessionConfig,
            callbacks: OpticalBackendCallbacks
        ): OpticalBackendHandle? {
            openCalls.incrementAndGet()
            lastGen = generation
            lastCallbacks = callbacks
            if (openReturnsNull) return null
            val h = FakeHandle()
            handles.add(h)
            return h
        }

        fun emitOpened(
            gen: Long = lastGen,
            domain: ClockDomain = ClockDomain.CAMERA_REALTIME_NS,
            framePeriodNs: Long = 33_333_333L,
            w: Int = 1920,
            h: Int = 1080,
            fallbackReason: String? = null
        ) {
            lastCallbacks?.onOpened(
                gen,
                OpticalBackendCapabilities(
                    available = true,
                    cameraId = "0",
                    selectedWidth = w,
                    selectedHeight = h,
                    fallbackReason = fallbackReason,
                    clockDomain = domain,
                    framePeriodNs = framePeriodNs
                )
            )
        }
    }

    @Test
    fun yPlaneExtractionHandlesStridesCropRotationLimitedRangeAndBufferWindow() {
        val sw = 10
        val sh = 8
        val pStride = 2
        val rStride = 28
        val prefix = 7
        val trailing = 5
        val raw = ByteArray(prefix + sh * rStride + trailing)
        for (y in 0 until sh) {
            for (x in 0 until sw) {
                raw[prefix + y * rStride + x * pStride] = (16 + y * 10 + x).toByte()
            }
        }
        val pos = prefix
        val lim = prefix + sh * rStride

        // 90 deg CW rotation with limited-to-full luma scaling
        val r90 = CameraInventory.extractYCropFromPlaneBytes(
            bufferBytes = raw,
            bufferPosition = pos,
            bufferLimit = lim,
            imageWidth = sw,
            imageHeight = sh,
            rowStride = rStride,
            pixelStride = pStride,
            cropLeft = 2,
            cropTop = 1,
            cropRight = 6,
            cropBottom = 4,
            rotationDeg = 90,
            fullRange = false
        )
        assertTrue(r90 is YPlaneExtractResult.Ok)
        val c90 = (r90 as YPlaneExtractResult.Ok).crop
        assertEquals(3, c90.width)
        assertEquals(4, c90.height)
        val expected = ((28.0 - 16.0) * (255.0 / 219.0)).toFloat()
        assertEquals(expected, c90.luma[0 * 3 + 2], 1e-3f)

        // 0, 180, 270 deg rotations
        val r0 = CameraInventory.extractYCropFromPlaneBytes(raw, pos, lim, sw, sh, rStride, pStride, 2, 1, 6, 4, 0, true)
        assertTrue(r0 is YPlaneExtractResult.Ok)
        val c0 = (r0 as YPlaneExtractResult.Ok).crop
        assertEquals(4, c0.width)
        assertEquals(3, c0.height)
        assertEquals(28f, c0.luma[0], 1e-5f)

        val r180 = CameraInventory.extractYCropFromPlaneBytes(raw, pos, lim, sw, sh, rStride, pStride, 2, 1, 6, 4, 180, true)
        assertTrue(r180 is YPlaneExtractResult.Ok)
        val c180 = (r180 as YPlaneExtractResult.Ok).crop
        assertEquals(28f, c180.luma[(3 - 1) * 4 + (4 - 1)], 1e-5f)

        val r270 = CameraInventory.extractYCropFromPlaneBytes(raw, pos, lim, sw, sh, rStride, pStride, 2, 1, 6, 4, 270, true)
        assertTrue(r270 is YPlaneExtractResult.Ok)
        val c270 = (r270 as YPlaneExtractResult.Ok).crop
        assertEquals(3, c270.width)
        assertEquals(4, c270.height)
        assertEquals(28f, c270.luma[(4 - 1) * 3 + 0], 1e-5f)

        // ByteBuffer wrapper must not mutate caller position/limit
        val bb = ByteBuffer.wrap(raw)
        bb.position(pos)
        bb.limit(lim)
        val fromBuf = CameraInventory.extractYCropFromPlaneBuffer(bb, sw, sh, rStride, pStride, 2, 1, 6, 4, 0, true)
        assertTrue(fromBuf is YPlaneExtractResult.Ok)
        assertEquals(pos, bb.position())
        assertEquals(lim, bb.limit())
    }

    @Test
    fun yPlaneExtractionRejectsInvalidStridesBoundsAndWideOverflow() {
        val small = ByteArray(100)
        // Negative/zero strides
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(small, 0, 100, 4, 4, -1, 1) is YPlaneExtractResult.Error)
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(small, 0, 100, 4, 4, 4, 0) is YPlaneExtractResult.Error)
        // Invalid rotation
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(small, 0, 100, 4, 4, 4, 1, rotationDeg = 45) is YPlaneExtractResult.Error)
        // Invalid crop rect
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(small, 0, 100, 4, 4, 4, 1, 0, 0, 5, 4) is YPlaneExtractResult.Error)
        // Invalid buffer window
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(small, -1, 100, 4, 4, 4, 1) is YPlaneExtractResult.Error)
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(small, 50, 40, 4, 4, 4, 1) is YPlaneExtractResult.Error)
        // Short by 1 byte
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(ByteArray(15), 0, 15, 4, 4, 4, 1) is YPlaneExtractResult.Error)
        // Position offset makes buffer 1 byte short
        assertTrue(CameraInventory.extractYCropFromPlaneBytes(ByteArray(16), 1, 16, 4, 4, 4, 1) is YPlaneExtractResult.Error)
        // Wide Long stride calculation rejects huge stride cleanly without overflow
        val huge = CameraInventory.extractYCropFromPlaneBytes(
            small, 0, small.size, 4, 4, Int.MAX_VALUE, Int.MAX_VALUE, 0, 0, 4, 4
        )
        assertTrue(huge is YPlaneExtractResult.Error)
    }

    @Test
    fun frameResultMatcherHandlesReversedArrivalMonotonicityEvictionAndSeparateCounters() {
        val matcher = FrameResultMatcher(
            clockDomain = ClockDomain.CAMERA_REALTIME_NS,
            maxPendingEntries = 2,
            evictionWindowNs = 100_000_000L,
            initialFramePeriodNs = 33_333_333L
        )
        assertTrue(matcher.imuAlignmentAllowed)

        // Reversed arrival: metadata first, then image
        assertNull(matcher.onMetadata(goodMeta(1_000_000_000L)))
        val m1 = matcher.onImage(1_000_000_000L, makeCrop(fill = 10f))
        assertNotNull(m1)
        assertTrue(m1!!.settingsMatched)

        // Non-monotonic image rejected and buffer cleared
        val badCrop = makeCrop(fill = 77f)
        assertNull(matcher.onImage(999_000_000L, badCrop))
        assertTrue(badCrop.luma.all { it == 0f })

        // Image arrives before metadata
        assertNull(matcher.onImage(1_033_333_333L, makeCrop(fill = 20f)))
        val m2 = matcher.onMetadata(goodMeta(1_033_333_333L))
        assertNotNull(m2)

        // Large timestamp gap (> 1.5 * period) counted separately from processing drops & missing metadata
        assertNull(matcher.onImage(1_200_000_000L, makeCrop(fill = 30f)))
        matcher.recordProcessingDrop()

        // Eviction clears image buffer and increments missingMetadataCount
        val willEvict = makeCrop(fill = 40f)
        assertNull(matcher.onImage(1_400_000_000L, willEvict))
        matcher.evictOlderThan(1_700_000_000L)
        assertTrue(willEvict.luma.all { it == 0f })

        val diag = matcher.diagnostics()
        assertEquals(2, diag.matchedCount)
        assertEquals(1, diag.nonMonotonicCount)
        assertTrue(diag.timestampGapCount >= 1)
        assertEquals(1, diag.processingDropCount)
        assertEquals(2, diag.missingMetadataCount)
        assertEquals(2, diag.evictedImageCount)
    }

    @Test
    fun frameResultMatcherChecksClockDomainAndAppliedSettingsDrift() {
        val unknownMatcher = FrameResultMatcher(
            clockDomain = ClockDomain.CAMERA_UNKNOWN,
            controlRequest = OpticalControlRequest()
        )
        assertFalse(unknownMatcher.imuAlignmentAllowed)

        val base = goodMeta(1000L, expNs = 10_000_000L, iso = 200, focus = 0.5f)
        unknownMatcher.setLockedBaseline(base)
        val okFrame = unknownMatcher.onImage(1000L, makeCrop())
        assertNull(okFrame)
        val matchedBase = unknownMatcher.onMetadata(base)
        assertNotNull(matchedBase)
        assertTrue(matchedBase!!.settingsMatched)

        // Exposure drift + ISO drift + OIS on -> settingsMatched false
        val driftedMeta = CaptureResultMetadata(
            timestampNs = 34_000_000L,
            exposureTimeNs = 20_000_000L,
            isoSensitivity = 400,
            focusDistance = 0.8f,
            frameDurationNs = 33_333_333L,
            aeLocked = false,
            awbLocked = false,
            afMode = 1,
            oisMode = 1,
            eisMode = 1
        )
        unknownMatcher.onMetadata(driftedMeta)
        val drifted = unknownMatcher.onImage(34_000_000L, makeCrop())
        assertNotNull(drifted)
        assertFalse(drifted!!.settingsMatched)
        assertTrue(drifted.settingsWarnings.contains("exposure_drift"))
        assertTrue(drifted.settingsWarnings.contains("iso_drift"))
        assertTrue(drifted.settingsWarnings.contains("focus_drift"))
        assertTrue(drifted.settingsWarnings.contains("ois_not_off"))
        assertTrue(drifted.settingsWarnings.contains("eis_not_off"))
        assertTrue(drifted.settingsWarnings.contains("ae_not_locked"))
        assertTrue(drifted.settingsWarnings.contains("awb_not_locked"))
        assertTrue(drifted.settingsWarnings.contains("af_not_off"))
        assertEquals(1, unknownMatcher.diagnostics().settingsMismatchCount)
    }

    @Test
    fun opticalSessionControllerFullLifecycleAnd74Vs75CentralPatchBoundary() {
        val states = mutableListOf<OpticalSessionState>()
        val backend = FakeBackend()
        var reportedCentralCount = 75
        val controller = OpticalSessionController(
            backend = backend,
            canAcquireOptical = { true },
            analyzer = { _, _, _ ->
                OpticalAnalysisSummary(
                    ok = true,
                    status = "ok",
                    matchedCentralCount = reportedCentralCount,
                    quietP90Px = 0.02,
                    testP90Px = 0.41,
                    deltaP90Px = 0.39
                )
            },
            onStateChanged = { states.add(it.state) }
        )

        assertTrue(controller.start())
        val gen = backend.lastGen
        backend.emitOpened(gen)
        backend.lastCallbacks!!.onConfigured(gen)
        val origin = 10_000_000_000L
        backend.lastCallbacks!!.onLocked(gen, goodMeta(origin))
        controller.setOrigin(gen, origin)

        // Emit frames near 2s, 5s, 10s
        for (offNs in listOf(0L, 2_005_000_000L, 5_010_000_000L, 10_005_000_000L)) {
            val ts = origin + offNs
            backend.lastCallbacks!!.onCaptureResult(gen, goodMeta(ts))
            backend.lastCallbacks!!.onImageAvailable(gen, ts, makeCrop(fill = (offNs / 1_000_000L).toFloat()))
        }

        // 75 central patches -> accepted
        assertTrue(controller.completeAcquisition(gen))
        val review75 = controller.snapshot()
        assertEquals(OpticalSessionState.REVIEW, review75.state)
        assertTrue(review75.analysis!!.ok)
        assertEquals(75, review75.analysis!!.matchedCentralCount)
        assertTrue(review75.selectionLedger!!.allAccepted)
        assertTrue(review75.framesPurged)
        assertEquals(0, controller.retainedFrameCount())
        assertEquals(1, backend.handles[0].closeCalls.get())
        assertTrue(controller.acceptReview())
        assertEquals(OpticalSessionState.CLOSED, controller.snapshot().state)

        // Exact ordered lifecycle states observed
        val expectedOrder = listOf(
            OpticalSessionState.PERMISSION,
            OpticalSessionState.OPENING,
            OpticalSessionState.CONFIGURING,
            OpticalSessionState.STABILIZING,
            OpticalSessionState.LOCKED,
            OpticalSessionState.ACQUIRING,
            OpticalSessionState.PROCESSING,
            OpticalSessionState.REVIEW,
            OpticalSessionState.CLOSED
        )
        assertEquals(expectedOrder, states)

        // 74 central patches -> rejected even if analyzer returned ok=true
        reportedCentralCount = 74
        assertTrue(controller.start())
        val gen2 = backend.lastGen
        backend.emitOpened(gen2)
        backend.lastCallbacks!!.onConfigured(gen2)
        backend.lastCallbacks!!.onLocked(gen2, goodMeta(origin))
        controller.setOrigin(gen2, origin)
        for (offNs in listOf(2_000_000_000L, 5_000_000_000L, 10_000_000_000L)) {
            val ts = origin + offNs
            backend.lastCallbacks!!.onImageAvailable(gen2, ts, makeCrop())
            backend.lastCallbacks!!.onCaptureResult(gen2, goodMeta(ts))
        }
        assertTrue(controller.completeAcquisition(gen2))
        val review74 = controller.snapshot()
        assertEquals(OpticalSessionState.REVIEW, review74.state)
        assertFalse(review74.analysis!!.ok)
        assertEquals("insufficient_central_patches", review74.analysis!!.status)
    }

    @Test
    fun opticalSessionControllerCoversAllF14FailureTeardownAndMutualExclusionCases() {
        // 1. Mutual exclusion blocks start when magnetic capture is active
        val busyBackend = FakeBackend()
        val busyCtrl = OpticalSessionController(busyBackend, canAcquireOptical = { false })
        assertFalse(busyCtrl.start())
        assertEquals(OpticalSessionState.FAILED, busyCtrl.snapshot().state)
        assertEquals("capture_mutual_exclusion_busy", busyCtrl.snapshot().failureReason)
        assertEquals(0, busyBackend.openCalls.get())

        // 2. Permission denied
        val noPermBackend = FakeBackend(permissionGranted = false)
        val noPermCtrl = OpticalSessionController(noPermBackend, canAcquireOptical = { true })
        assertFalse(noPermCtrl.start())
        assertEquals(OpticalSessionState.FAILED, noPermCtrl.snapshot().state)
        assertEquals("camera_permission_denied", noPermCtrl.snapshot().failureReason)

        // 3. Camera unavailable
        val noCamBackend = FakeBackend(cameraAvailable = false)
        val noCamCtrl = OpticalSessionController(noCamBackend, canAcquireOptical = { true })
        assertFalse(noCamCtrl.start())
        assertEquals(OpticalSessionState.FAILED, noCamCtrl.snapshot().state)
        assertEquals("camera_unavailable", noCamCtrl.snapshot().failureReason)

        // 4. Invalid plane closes handle once and purges buffers
        val planeBackend = FakeBackend()
        val planeCtrl = OpticalSessionController(planeBackend, canAcquireOptical = { true })
        assertTrue(planeCtrl.start())
        planeBackend.emitOpened()
        planeBackend.lastCallbacks!!.onPlaneError(planeBackend.lastGen, "plane_buffer_out_of_bounds")
        assertEquals(OpticalSessionState.FAILED, planeCtrl.snapshot().state)
        assertEquals(1, planeBackend.handles[0].closeCalls.get())
        assertTrue(planeCtrl.snapshot().framesPurged)

        // 5. Late frame beyond 1 measured frame period rejected cleanly
        val lateBackend = FakeBackend()
        val lateCtrl = OpticalSessionController(
            lateBackend,
            canAcquireOptical = { true },
            analyzer = { _, _, _ -> OpticalAnalysisSummary(true, "ok", 90) }
        )
        assertTrue(lateCtrl.start())
        val lg = lateBackend.lastGen
        lateBackend.emitOpened(lg, domain = ClockDomain.CAMERA_UNKNOWN, framePeriodNs = 33_333_333L)
        lateBackend.lastCallbacks!!.onConfigured(lg)
        val o = 5_000_000_000L
        lateBackend.lastCallbacks!!.onLocked(lg, goodMeta(o))
        lateCtrl.setOrigin(lg, o)
        for (offNs in listOf(2_000_000_000L, 5_500_000_000L, 10_000_000_000L)) {
            val ts = o + offNs
            lateBackend.lastCallbacks!!.onCaptureResult(lg, goodMeta(ts))
            lateBackend.lastCallbacks!!.onImageAvailable(lg, ts, makeCrop())
        }
        lateBackend.lastCallbacks!!.onProcessingDrop(lg)
        assertTrue(lateCtrl.completeAcquisition(lg))
        val lateSnap = lateCtrl.snapshot()
        assertFalse(lateSnap.imuAlignmentAllowed)
        assertEquals(ClockDomain.CAMERA_UNKNOWN, lateSnap.clockDomain)
        assertFalse(lateSnap.selectionLedger!!.allAccepted)
        assertFalse(lateSnap.analysis!!.ok)
        assertEquals(1, lateSnap.matcherDiagnostics!!.processingDropCount)

        // 6. Exposure drift rejects comparison in REVIEW
        val driftBackend = FakeBackend()
        val driftCtrl = OpticalSessionController(
            driftBackend,
            canAcquireOptical = { true },
            analyzer = { _, _, _ -> OpticalAnalysisSummary(true, "ok", 100) }
        )
        assertTrue(driftCtrl.start())
        val dg = driftBackend.lastGen
        driftBackend.emitOpened(dg)
        driftBackend.lastCallbacks!!.onConfigured(dg)
        driftBackend.lastCallbacks!!.onLocked(dg, goodMeta(o, expNs = 10_000_000L))
        driftCtrl.setOrigin(dg, o)
        driftBackend.lastCallbacks!!.onCaptureResult(dg, goodMeta(o + 2_000_000_000L, expNs = 10_000_000L))
        driftBackend.lastCallbacks!!.onImageAvailable(dg, o + 2_000_000_000L, makeCrop())
        driftBackend.lastCallbacks!!.onCaptureResult(dg, goodMeta(o + 5_000_000_000L, expNs = 10_000_000L))
        driftBackend.lastCallbacks!!.onImageAvailable(dg, o + 5_000_000_000L, makeCrop())
        driftBackend.lastCallbacks!!.onCaptureResult(dg, goodMeta(o + 10_000_000_000L, expNs = 25_000_000L))
        driftBackend.lastCallbacks!!.onImageAvailable(dg, o + 10_000_000_000L, makeCrop())
        assertTrue(driftCtrl.completeAcquisition(dg))
        assertEquals("settings_mismatch", driftCtrl.snapshot().analysis!!.status)
        assertFalse(driftCtrl.snapshot().analysis!!.ok)

        // 7. Cancel, pause, revoke, disconnect close handle exactly once & retire generation
        val tearBackend = FakeBackend()
        val tearCtrl = OpticalSessionController(tearBackend, canAcquireOptical = { true })
        assertTrue(tearCtrl.start())
        val oldGen = tearBackend.lastGen
        tearBackend.emitOpened(oldGen)
        tearCtrl.onPause()
        tearCtrl.cancel()
        assertEquals(OpticalSessionState.CANCELLED, tearCtrl.snapshot().state)
        assertEquals(1, tearBackend.handles[0].closeCalls.get())

        // Start a new generation and verify old-generation callback cannot touch it
        assertTrue(tearCtrl.start())
        val newGen = tearBackend.lastGen
        tearBackend.emitOpened(newGen)
        tearBackend.lastCallbacks!!.onError(oldGen, "stale_error")
        assertEquals(OpticalSessionState.CONFIGURING, tearCtrl.snapshot().state)
        tearCtrl.onPermissionRevoked()
        assertEquals(OpticalSessionState.CANCELLED, tearCtrl.snapshot().state)
        assertEquals(1, tearBackend.handles[1].closeCalls.get())

        assertTrue(tearCtrl.start())
        val g3 = tearBackend.lastGen
        tearBackend.emitOpened(g3)
        tearBackend.lastCallbacks!!.onDisconnected(g3)
        tearBackend.lastCallbacks!!.onDisconnected(g3)
        assertEquals(OpticalSessionState.FAILED, tearCtrl.snapshot().state)
        assertEquals("camera_disconnected", tearCtrl.snapshot().failureReason)
        assertEquals(1, tearBackend.handles[2].closeCalls.get())
    }
}
