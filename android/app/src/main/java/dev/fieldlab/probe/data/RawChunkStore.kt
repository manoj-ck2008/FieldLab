package dev.fieldlab.probe.data

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class ChunkMetadata(
    val filename: String,
    val streamType: String,
    val unit: String,
    val clockDomain: String,
    val originNs: Long,
    val recordCount: Int,
    val recordBytes: Int,
    val totalFileBytes: Long,
    val payloadSha256: String
)

data class LoadedChunk(
    val meta: ChunkMetadata,
    val payload: ByteArray
)

enum class RawChunkStatus {
    AVAILABLE,
    EXPIRED,
    MISSING,
    CORRUPT
}

/**
 * Private immutable binary chunk store implementing P03.05 atomic staging:
 * 1. Write portable big-endian header + payload + SHA-256 to a unique `.tmp` file.
 * 2. Sync FD and close.
 * 3. Atomic same-directory rename to final `.flch` file.
 * 4. Reconcile staged/orphan files on startup and verify digest on read.
 */
class RawChunkStore(private val rootDir: File) {
    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    enum class FaultPoint {
        NONE,
        BEFORE_RENAME,
        AFTER_RENAME_BEFORE_COMMIT
    }

    fun stageWriteAndRename(
        chunkId: String,
        streamType: String,
        unit: String,
        clockDomain: String,
        originNs: Long,
        recordCount: Int,
        recordBytes: Int,
        payloadNativeEndian: ByteArray,
        faultPoint: FaultPoint = FaultPoint.NONE
    ): ChunkMetadata {
        require(chunkId.matches(Regex("^[a-zA-Z0-9_-]{1,80}$"))) { "Unsafe chunkId: $chunkId" }
        val expectedLen = recordCount.toLong() * recordBytes.toLong()
        require(payloadNativeEndian.size.toLong() == expectedLen) {
            "Payload size ${payloadNativeEndian.size} != expected $expectedLen"
        }

        // Convert native-endian 24-byte Sample records to portable big-endian when recordBytes==24.
        val portablePayload = if (recordBytes == 24) toPortableSamples(payloadNativeEndian, recordCount) else payloadNativeEndian.copyOf()
        val digestHex = sha256Hex(portablePayload)
        val finalName = "$chunkId.flch"
        val tmpFile = File(rootDir, "$chunkId.${System.nanoTime()}.tmp")
        val finalFile = File(rootDir, finalName)

        FileOutputStream(tmpFile).use { fos ->
            val dos = DataOutputStream(fos)
            dos.writeInt(MAGIC)
            dos.writeInt(FORMAT_VERSION)
            dos.writeUTF(streamType)
            dos.writeUTF(unit)
            dos.writeUTF(clockDomain)
            dos.writeLong(originNs)
            dos.writeInt(recordCount)
            dos.writeInt(recordBytes)
            dos.writeInt(portablePayload.size)
            dos.writeUTF(digestHex)
            dos.write(portablePayload)
            dos.flush()
            fos.fd.sync()
        }

        if (faultPoint == FaultPoint.BEFORE_RENAME) {
            throw IllegalStateException("Injected fault: BEFORE_RENAME")
        }

        if (!finalFile.exists()) {
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.delete()
                throw IllegalStateException("Atomic rename failed for $finalName")
            }
        } else {
            // Existing immutable chunk: verify digest matches (idempotent save).
            tmpFile.delete()
            val existing = verifyAndRead(finalName)
            if (existing.first != RawChunkStatus.AVAILABLE || existing.second?.meta?.payloadSha256 != digestHex) {
                throw IllegalStateException("Existing chunk $finalName conflicts with new digest")
            }
        }

        if (faultPoint == FaultPoint.AFTER_RENAME_BEFORE_COMMIT) {
            throw IllegalStateException("Injected fault: AFTER_RENAME_BEFORE_COMMIT")
        }

        return ChunkMetadata(
            filename = finalName,
            streamType = streamType,
            unit = unit,
            clockDomain = clockDomain,
            originNs = originNs,
            recordCount = recordCount,
            recordBytes = recordBytes,
            totalFileBytes = finalFile.length(),
            payloadSha256 = digestHex
        )
    }

    fun verifyAndRead(filename: String, expectedLength: Long? = null, expectedSha256: String? = null): Pair<RawChunkStatus, LoadedChunk?> {
        if (!filename.matches(Regex("^[a-zA-Z0-9_-]+\\.flch$"))) {
            return RawChunkStatus.CORRUPT to null
        }
        val file = File(rootDir, filename)
        if (!file.exists()) return RawChunkStatus.MISSING to null
        if (expectedLength != null && file.length() != expectedLength) {
            return RawChunkStatus.CORRUPT to null
        }
        return try {
            FileInputStream(file).use { fis ->
                val dis = DataInputStream(fis)
                if (dis.readInt() != MAGIC) return RawChunkStatus.CORRUPT to null
                if (dis.readInt() != FORMAT_VERSION) return RawChunkStatus.CORRUPT to null
                val streamType = dis.readUTF()
                val unit = dis.readUTF()
                val clockDomain = dis.readUTF()
                val originNs = dis.readLong()
                val recordCount = dis.readInt()
                val recordBytes = dis.readInt()
                val payloadLen = dis.readInt()
                val headerSha = dis.readUTF()
                if (recordCount < 0 || recordBytes <= 0 || payloadLen < 0 || payloadLen > MAX_CHUNK_BYTES) {
                    return RawChunkStatus.CORRUPT to null
                }
                if (payloadLen.toLong() != recordCount.toLong() * recordBytes.toLong()) {
                    return RawChunkStatus.CORRUPT to null
                }
                val payload = ByteArray(payloadLen)
                dis.readFully(payload)
                if (dis.read() != -1) return RawChunkStatus.CORRUPT to null
                val actualSha = sha256Hex(payload)
                if (actualSha != headerSha) return RawChunkStatus.CORRUPT to null
                if (expectedSha256 != null && actualSha != expectedSha256) return RawChunkStatus.CORRUPT to null
                RawChunkStatus.AVAILABLE to LoadedChunk(
                    meta = ChunkMetadata(
                        filename = filename,
                        streamType = streamType,
                        unit = unit,
                        clockDomain = clockDomain,
                        originNs = originNs,
                        recordCount = recordCount,
                        recordBytes = recordBytes,
                        totalFileBytes = file.length(),
                        payloadSha256 = actualSha
                    ),
                    payload = if (recordBytes == 24) fromPortableSamples(payload, recordCount) else payload
                )
            }
        } catch (_: Throwable) {
            RawChunkStatus.CORRUPT to null
        }
    }

    fun deleteFile(filename: String): Boolean {
        if (!filename.matches(Regex("^[a-zA-Z0-9_.-]+$"))) return false
        val f = File(rootDir, filename)
        return !f.exists() || f.delete()
    }

    fun listOwnedFiles(): List<String> =
        rootDir.listFiles()?.map { it.name }?.sorted() ?: emptyList()

    /** Removes abandoned `.tmp` staging files and any `.flch` not referenced by committed DB rows. */
    fun reclaimOrphans(referencedFilenames: Set<String>): Int {
        var removed = 0
        for (file in rootDir.listFiles() ?: emptyArray()) {
            if (file.name.endsWith(".tmp") || (file.name.endsWith(".flch") && file.name !in referencedFilenames)) {
                if (file.delete()) removed++
            }
        }
        return removed
    }

    companion object {
        private const val MAGIC = 0x464C4348 // "FLCH"
        private const val FORMAT_VERSION = 1
        private const val MAX_CHUNK_BYTES = 16 * 1024 * 1024

        fun sha256Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(bytes).joinToString("") { "%02x".format(it) }
        }

        private fun toPortableSamples(nativeBytes: ByteArray, count: Int): ByteArray {
            val src = ByteBuffer.wrap(nativeBytes).order(ByteOrder.nativeOrder())
            val dst = ByteBuffer.allocate(nativeBytes.size).order(ByteOrder.BIG_ENDIAN)
            repeat(count) {
                dst.putLong(src.long)
                dst.putFloat(src.float)
                dst.putFloat(src.float)
                dst.putFloat(src.float)
                dst.putInt(src.int)
            }
            return dst.array()
        }

        private fun fromPortableSamples(portableBytes: ByteArray, count: Int): ByteArray {
            val src = ByteBuffer.wrap(portableBytes).order(ByteOrder.BIG_ENDIAN)
            val dst = ByteBuffer.allocate(portableBytes.size).order(ByteOrder.nativeOrder())
            repeat(count) {
                dst.putLong(src.long)
                dst.putFloat(src.float)
                dst.putFloat(src.float)
                dst.putFloat(src.float)
                dst.putInt(src.int)
            }
            return dst.array()
        }
    }
}
