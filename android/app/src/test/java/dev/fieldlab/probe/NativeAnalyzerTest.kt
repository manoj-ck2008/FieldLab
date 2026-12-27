package dev.fieldlab.probe

import dev.fieldlab.probe.capture.FieldState
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.nativecore.NativeTransport
import dev.fieldlab.probe.nativecore.PresenceBits
import dev.fieldlab.probe.session.FailureCategory
import dev.fieldlab.probe.session.MagGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

private class FakeTransport(
    override val isAvailable: Boolean = true,
    var v1Out: DoubleArray? = null,
    var v2Out: DoubleArray? = null,
    var v2Flags: Int = 0
) : NativeTransport {
    override fun abiInfo(): IntArray? = intArrayOf(2, 24, 0, 8, 12, 16, 20, 8192, 24)
    override fun analyseV1(buffer: ByteBuffer, count: Int): DoubleArray? = v1Out
    override fun analyseMagV2(expectedVersion: Int, buffer: ByteBuffer, count: Int, reuse: Boolean): DoubleArray? = v2Out
    override fun analyseMagV2Flags(expectedVersion: Int, buffer: ByteBuffer, count: Int): Int = v2Flags
    override fun analyseOptics(width: Int, height: Int, ref: FloatArray, quiet: FloatArray, test: FloatArray): DoubleArray? = null
}

class NativeAnalyzerTest {
    private fun directBuf(count: Int, order: ByteOrder = ByteOrder.nativeOrder()): ByteBuffer =
        ByteBuffer.allocateDirect(count * 24).order(order)

    private fun validV2Array(gate: Int = 0, fit: Double = 0.0, presenceMask: Int = 0xF, status: Int = 0): DoubleArray =
        doubleArrayOf(
            2.0, status.toDouble(), presenceMask.toDouble(), gate.toDouble(),
            2000.0, 9_995_000_000.0, 200.0, 35.5,
            34.5, 36.5, 0.5, 33.0, 12.0, 5.0,
            0.0, 1.0, 0.0, 5.0, 1.0, fit,
            0.0, 0.0, 3.0, 3.0
        )

    @Test
    fun bufferValidationRejectsNullHeapShortWrongOrderAndBadCounts() {
        val analyzer = NativeAnalyzer(FakeTransport())
        assertEquals(FailureCategory.NULL_BUFFER, analyzer.validateDirectBuffer(null, 5).failure)
        assertEquals(FailureCategory.NON_DIRECT_BUFFER, analyzer.validateDirectBuffer(ByteBuffer.allocate(5 * 24).order(ByteOrder.nativeOrder()), 5).failure)
        assertEquals(FailureCategory.BAD_COUNT, analyzer.validateDirectBuffer(directBuf(4), 4).failure)
        assertEquals(FailureCategory.BAD_COUNT, analyzer.validateDirectBuffer(directBuf(8193), 8193).failure)
        assertTrue(analyzer.validateDirectBuffer(directBuf(5), 5).ok)
        assertTrue(analyzer.validateDirectBuffer(directBuf(8192), 8192).ok)
        val wrongOrder = if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        assertEquals(FailureCategory.BAD_BYTE_ORDER, analyzer.validateDirectBuffer(directBuf(5, wrongOrder), 5).failure)

        val shortBuf = directBuf(5).apply { limit(4 * 24 + 23) }
        assertEquals(FailureCategory.BAD_CAPACITY, analyzer.validateDirectBuffer(shortBuf, 5).failure)

        val nonZeroPos = directBuf(6).apply { position(24) }
        assertEquals(FailureCategory.BAD_CAPACITY, analyzer.validateDirectBuffer(nonZeroPos, 5).failure)
        // Bounded slice succeeds cleanly.
        val sliced = analyzer.sliceDirectIfBounded(nonZeroPos, 5)
        assertTrue(sliced.ok)
        assertEquals(0, sliced.safeBuffer!!.position())
        assertEquals(5 * 24, sliced.safeBuffer!!.remaining())
    }

    @Test
    fun decodeV1HandlesAllNineGatesAndPreservesRealZero() {
        val analyzer = NativeAnalyzer(FakeTransport())
        // Gate 0 with genuine 0.0 fit.
        val okZero = analyzer.decodeV1(doubleArrayOf(0.0, 200.0, 0.0, 0.0, 1.0, 0.0, 5.0, 0.0), 2000)
        assertEquals(FailureCategory.NONE, okZero.failure)
        assertEquals(MagGate.OK, okZero.gate)
        assertEquals(0.0, okZero.fit50HzUt!!, 0.0)
        assertEquals(0.0, okZero.totalMedianUt!!, 0.0)

        // Gate 1 means invalid.
        assertEquals(FailureCategory.INVALID_SAMPLES, analyzer.decodeV1(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), 2000).failure)

        // Gates 2..8 withhold fit (ignoring transport 0.0 or nonzero junk).
        for (code in 2..8) {
            val res = analyzer.decodeV1(doubleArrayOf(code.toDouble(), 100.0, 41.2, 0.05, 1.2, 0.02, 0.0, 99.0), 1000)
            assertEquals(FailureCategory.NONE, res.failure)
            assertEquals(MagGate.fromCode(code), res.gate)
            assertNull(res.fit50HzUt)
            assertEquals(41.2, res.totalMedianUt!!, 0.0)
            val fitCh = res.channels.first { it.quantity == "magnetic_50hz_fit" }
            assertEquals(FieldState.UNAVAILABLE, fitCh.fieldState)
            assertNull(fitCh.value)
        }

        // Bad length, bad enum, truncated int, NaN.
        assertEquals(FailureCategory.UNEXPECTED_ABI_OUTPUT, analyzer.decodeV1(doubleArrayOf(0.0, 1.0), 5).failure)
        assertEquals(FailureCategory.UNEXPECTED_ABI_OUTPUT, analyzer.decodeV1(doubleArrayOf(9.0, 200.0, 1.0, 0.0, 1.0, 0.0, 5.0, 0.0), 2000).failure)
        assertEquals(FailureCategory.UNEXPECTED_ABI_OUTPUT, analyzer.decodeV1(doubleArrayOf(0.5, 200.0, 1.0, 0.0, 1.0, 0.0, 5.0, 0.0), 2000).failure)
        assertEquals(FailureCategory.UNEXPECTED_ABI_OUTPUT, analyzer.decodeV1(doubleArrayOf(0.0, Double.NaN, 1.0, 0.0, 1.0, 0.0, 5.0, 0.0), 2000).failure)
    }

    @Test
    fun decodeV2EnforcesVersionPresenceMaskAndErrorCodes() {
        val analyzer = NativeAnalyzer(FakeTransport())
        // Valid with real zero.
        val ok = analyzer.decodeV2(validV2Array(gate = 0, fit = 0.0))
        assertEquals(FailureCategory.NONE, ok.failure)
        assertEquals(0.0, ok.fit50HzUt!!, 0.0)
        assertEquals(34.5, ok.totalQ10Ut!!, 0.0)
        assertEquals(36.5, ok.totalQ90Ut!!, 0.0)
        assertEquals(0.5, ok.totalMadUt!!, 0.0)

        // Fit bit absent -> fit is null even if gate == 0 and slot has 12.34.
        val noFitBit = analyzer.decodeV2(validV2Array(gate = 0, fit = 12.34, presenceMask = PresenceBits.CORE_SUMMARY))
        assertNull(noFitBit.fit50HzUt)

        // Wrong version rejected.
        val badVer = validV2Array().also { it[0] = 99.0 }
        assertEquals(FailureCategory.BAD_VERSION, analyzer.decodeV2(badVer).failure)

        // Distinct error status codes preserved.
        assertEquals(FailureCategory.BAD_CAPACITY, analyzer.decodeV2(validV2Array(status = 3)).failure)
        assertEquals(FailureCategory.INVALID_SAMPLES, analyzer.decodeV2(validV2Array(status = 6)).failure)

        // Missing library returns recoverable error without throwing.
        val offline = NativeAnalyzer(FakeTransport(isAvailable = false))
        assertFalse(offline.isAvailable())
        val r = offline.analyseBufferV2(directBuf(10), 10)
        assertEquals(FailureCategory.LIBRARY_UNAVAILABLE, r.failure)
        assertNotNull(r.diagnosticMessage)
    }
}
