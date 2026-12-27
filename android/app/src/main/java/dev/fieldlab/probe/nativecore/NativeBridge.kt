package dev.fieldlab.probe.nativecore

import java.nio.ByteBuffer

interface NativeTransport {
    val isAvailable: Boolean
    fun abiInfo(): IntArray?
    fun analyseV1(buffer: ByteBuffer, count: Int): DoubleArray?
    fun analyseMagV2(expectedVersion: Int, buffer: ByteBuffer, count: Int, reuse: Boolean): DoubleArray?
    fun analyseMagV2Flags(expectedVersion: Int, buffer: ByteBuffer, count: Int): Int
    fun analyseOptics(width: Int, height: Int, ref: FloatArray, quiet: FloatArray, test: FloatArray): DoubleArray?
}

/**
 * Loads libfieldlab.so once and exposes the versioned v2 JNI entry points alongside frozen v1.
 * Missing native library returns isAvailable = false instead of crashing startup.
 */
object NativeBridge : NativeTransport {
    private val loaded: Boolean = try {
        System.loadLibrary("fieldlab")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    override val isAvailable: Boolean
        get() = loaded

    private external fun abiInfoNative(): IntArray?
    private external fun analyseV1Native(buffer: ByteBuffer, count: Int): DoubleArray?
    private external fun analyseMagV2Native(
        expectedVersion: Int,
        buffer: ByteBuffer,
        count: Int,
        reuse: Boolean
    ): DoubleArray?
    private external fun analyseMagV2FlagsNative(
        expectedVersion: Int,
        buffer: ByteBuffer,
        count: Int
    ): Int
    private external fun analyseOpticsNative(
        width: Int,
        height: Int,
        ref: FloatArray,
        quiet: FloatArray,
        test: FloatArray
    ): DoubleArray?

    override fun abiInfo(): IntArray? = if (!loaded) null else try {
        abiInfoNative()
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    override fun analyseV1(buffer: ByteBuffer, count: Int): DoubleArray? = if (!loaded) null else try {
        analyseV1Native(buffer, count)
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    override fun analyseMagV2(
        expectedVersion: Int,
        buffer: ByteBuffer,
        count: Int,
        reuse: Boolean
    ): DoubleArray? = if (!loaded) null else try {
        analyseMagV2Native(expectedVersion, buffer, count, reuse)
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    override fun analyseMagV2Flags(
        expectedVersion: Int,
        buffer: ByteBuffer,
        count: Int
    ): Int = if (!loaded) -1 else try {
        analyseMagV2FlagsNative(expectedVersion, buffer, count)
    } catch (_: UnsatisfiedLinkError) {
        -1
    }

    override fun analyseOptics(
        width: Int,
        height: Int,
        ref: FloatArray,
        quiet: FloatArray,
        test: FloatArray
    ): DoubleArray? = if (!loaded) null else try {
        analyseOpticsNative(width, height, ref, quiet, test)
    } catch (_: UnsatisfiedLinkError) {
        null
    }
}
