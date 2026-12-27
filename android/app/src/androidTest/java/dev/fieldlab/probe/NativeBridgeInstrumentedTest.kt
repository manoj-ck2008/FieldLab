package dev.fieldlab.probe

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.fieldlab.probe.capture.CameraInventory
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeBridge
import dev.fieldlab.probe.nativecore.QualityBits
import dev.fieldlab.probe.session.FailureCategory
import dev.fieldlab.probe.session.MagGate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class NativeBridgeInstrumentedTest {
    private fun makeToneBuffer(fs: Int, freqHz: Double, seconds: Int = 10, acc: Int = 3, zeroAxes: Boolean = false): Pair<ByteBuffer, Int> {
        val count = fs * seconds
        val buf = ByteBuffer.allocateDirect(count * 24).order(ByteOrder.nativeOrder())
        for (i in 0 until count) {
            val t = i.toDouble() / fs.toDouble()
            val ns = (t * 1e9).roundToLong()
            val angle = 2.0 * PI * freqHz * t
            val x: Float
            val y: Float
            val z: Float
            if (zeroAxes) {
                x = 0f; y = 0f; z = 0f
            } else {
                x = (33.0 + cos(angle)).toFloat()
                y = (12.0 + sin(angle)).toFloat()
                z = (5.0 + t * 0.002).toFloat()
            }
            buf.putLong(ns).putFloat(x).putFloat(y).putFloat(z).putInt(acc)
        }
        buf.flip()
        return buf to count
    }

    @Test
    fun abiLayoutMatchesContractExactly() {
        assertTrue(NativeBridge.isAvailable)
        val info = NativeBridge.abiInfo()
        assertNotNull(info)
        // [version=2, sizeof=24, ns=0, x=8, y=12, z=16, acc=20, maxCap=8192, v2Slots=24]
        assertArrayEquals(intArrayOf(2, 24, 0, 8, 12, 16, 20, 8192, 24), info)
    }

    @Test
    fun v1AndV2MatchHostReplayOnTone50AndAlias150() {
        val analyzer = NativeAnalyzer(NativeBridge)
        for (freq in listOf(50.0, 150.0)) {
            val (buf, count) = makeToneBuffer(fs = 200, freqHz = freq, seconds = 10)
            val v1 = analyzer.analyseBufferV1(buf, count)
            val v2 = analyzer.analyseBufferV2(buf, count, reuse = true)
            assertEquals(FailureCategory.NONE, v1.failure)
            assertEquals(FailureCategory.NONE, v2.failure)
            assertEquals(MagGate.OK, v1.gate)
            assertEquals(MagGate.OK, v2.gate)
            assertEquals(v1.rateHz, v2.rateHz, 1e-12)
            assertEquals(v1.totalMedianUt!!, v2.totalMedianUt!!, 1e-12)
            assertEquals(v1.fit50HzUt!!, v2.fit50HzUt!!, 1e-12)
            assertEquals(1.0, v2.fit50HzUt!!, 1e-5)
            assertEquals(5, v2.blockCount)
            assertEquals(1, v2.plansBuilt)
            assertEquals(35.4822036, v2.totalMedianUt!!, 1e-5)
        }
    }

    @Test
    fun gateOutcomesAndBoundaryCountsMatchNativeContract() {
        val analyzer = NativeAnalyzer(NativeBridge)
        // Count 4 rejected, count 5 accepted.
        val b4 = ByteBuffer.allocateDirect(4 * 24).order(ByteOrder.nativeOrder())
        assertEquals(FailureCategory.BAD_COUNT, analyzer.analyseBufferV2(b4, 4).failure)
        val b8193 = ByteBuffer.allocateDirect(8193 * 24).order(ByteOrder.nativeOrder())
        assertEquals(FailureCategory.BAD_COUNT, analyzer.analyseBufferV2(b8193, 8193).failure)

        val b5 = ByteBuffer.allocateDirect(5 * 24).order(ByteOrder.nativeOrder())
        for (i in 0 until 5) b5.putLong(i * 5_000_000L).putFloat(0f).putFloat(0f).putFloat(0f).putInt(3)
        b5.flip()
        val r5 = analyzer.analyseBufferV2(b5, 5)
        assertEquals(FailureCategory.NONE, r5.failure)
        assertEquals(MagGate.REPEATS, r5.gate)
        assertEquals(0.0, r5.totalMedianUt!!, 0.0) // Genuine zero total preserved!
        assertNull(r5.fit50HzUt)
        assertTrue((r5.qualityFlags and QualityBits.REPEATS) != 0)
        assertTrue((r5.qualityFlags and QualityBits.TOO_SHORT) != 0)

        // Slow rate (100 Hz)
        val (slowBuf, slowCount) = makeToneBuffer(fs = 100, freqHz = 50.0, seconds = 10)
        val slow = analyzer.analyseBufferV2(slowBuf, slowCount)
        assertEquals(MagGate.SLOW, slow.gate)
        assertNull(slow.fit50HzUt)
        assertTrue(slow.totalMedianUt!! > 30.0)

        // Unreliable accuracy 0
        val (badAccBuf, badAccCount) = makeToneBuffer(fs = 200, freqHz = 50.0, seconds = 10, acc = 0)
        val badAcc = analyzer.analyseBufferV2(badAccBuf, badAccCount)
        assertEquals(MagGate.UNRELIABLE, badAcc.gate)
        assertEquals(badAccCount, badAcc.unreliableCount)
        assertNull(badAcc.fit50HzUt)

        // Version rejection directly on JNI.
        val (okBuf, okCount) = makeToneBuffer(fs = 200, freqHz = 50.0, seconds = 10)
        val wrongVerArr = NativeBridge.analyseMagV2(99, okBuf, okCount, true)
        assertNotNull(wrongVerArr)
        assertEquals(FailureCategory.BAD_VERSION, analyzer.decodeV2(wrongVerArr!!).failure)

        // Non-direct heap buffer rejected directly on JNI.
        val heapBuf = ByteBuffer.allocate(10 * 24).order(ByteOrder.nativeOrder())
        val heapArr = NativeBridge.analyseMagV2(2, heapBuf, 10, true)
        assertNotNull(heapArr)
        assertEquals(FailureCategory.NON_DIRECT_BUFFER, analyzer.decodeV2(heapArr!!).failure)

        // Null buffer rejected directly on JNI.
        assertNull(NativeBridge.analyseV1(ByteBuffer.allocateDirect(4 * 24).order(ByteOrder.nativeOrder()), 4))

        // Full capacity 8192 accepted.
        val b8192 = ByteBuffer.allocateDirect(8192 * 24).order(ByteOrder.nativeOrder())
        for (i in 0 until 8192) {
            val t = i * 0.005
            b8192.putLong(i * 5_000_000L).putFloat(cos(2 * PI * 50 * t).toFloat()).putFloat(sin(2 * PI * 50 * t).toFloat()).putFloat(10f).putInt(3)
        }
        b8192.flip()
        val r8192 = analyzer.analyseBufferV2(b8192, 8192)
        assertEquals(FailureCategory.NONE, r8192.failure)
        assertEquals(8192, r8192.eventCount)
    }

    @Test
    fun opticsJniAndCameraInventoryWorkOnDevice() {
        val w = 320
        val h = 320
        fun makeImg(dx: Double, dy: Double, localAmp: Double): FloatArray {
            val out = FloatArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val ddx = x - 160.0
                    val ddy = y - 160.0
                    val g = if (localAmp > 0.0) kotlin.math.exp(-(ddx * ddx + ddy * ddy) / (2.0 * 35.0 * 35.0)) else 0.0
                    val sx = x + dx + localAmp * g
                    val sy = y + dy + localAmp * 0.6 * g
                    val v = 128.0 + 28.0 * sin(0.57 * sx + 0.19 * sy) + 24.0 * cos(0.41 * sy - 0.31 * sx) +
                        18.0 * sin(0.93 * sx - 0.77 * sy) + 15.0 * cos(1.13 * sx + 0.89 * sy)
                    out[y * w + x] = v.coerceIn(5.0, 250.0).toFloat()
                }
            }
            return out
        }
        val ref = makeImg(0.0, 0.0, 0.0)
        val same = NativeBridge.analyseOptics(w, h, ref, ref, ref)
        assertNotNull(same)
        assertEquals(0.0, same!![0], 0.0) // ComparisonStatus::ok
        assertEquals(121.0, same[1], 0.0) // all central patches valid
        assertTrue(same[4] < 1e-5)        // delta P90 ~ 0

        val local = makeImg(0.0, 0.0, 0.9)
        val locRes = NativeBridge.analyseOptics(w, h, ref, ref, local)
        assertNotNull(locRes)
        assertEquals(0.0, locRes!![0], 0.0)
        assertTrue(locRes[4] > 0.25)      // clear local residual above quiet baseline!

        // Camera2 inventory runs without crashing or needing CAMERA permission.
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val lenses = CameraInventory.enumerate(ctx)
        assertNotNull(lenses)
    }
}
