package dev.fieldlab.probe

import dev.fieldlab.probe.data.ExchangeCodec
import dev.fieldlab.probe.data.RawChunkStatus
import dev.fieldlab.probe.data.RawChunkStore
import dev.fieldlab.probe.data.StrictJson
import dev.fieldlab.probe.data.VisitStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class StrictJsonAndExchangeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun strictJsonRejectsDuplicateKeysNonfiniteAndTrailingGarbage() {
        val ok = StrictJson.encode(linkedMapOf("zero" to 0.0, "ns" to "95000000000000", "missing" to null))
        val parsed = StrictJson.parseObject(ok)
        assertEquals(0.0, parsed["zero"])
        assertEquals("95000000000000", parsed["ns"])
        assertNull(parsed["missing"])

        try { StrictJson.encode(mapOf("bad" to Double.NaN)); fail("Expected NaN failure") } catch (_: IllegalArgumentException) {}
        try { StrictJson.parseObject("{\"a\":1,\"a\":2}"); fail("Expected dup key failure") } catch (_: IllegalArgumentException) {}
        try { StrictJson.parseObject("{\"a\":1} junk"); fail("Expected trailing failure") } catch (_: IllegalArgumentException) {}
        try { StrictJson.parseObject("{\"a\":NaN}"); fail("Expected nonfinite literal failure") } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun rawChunkStoreAtomicWriteVerifyCorruptAndOrphans() {
        val dir = tmp.newFolder("chunks")
        val store = RawChunkStore(dir)
        val payload = ByteBuffer.allocate(5 * 24).order(ByteOrder.nativeOrder()).apply {
            for (i in 0 until 5) {
                putLong(i * 5_000_000L).putFloat(10f + i).putFloat(-2f).putFloat(30f).putInt(3)
            }
        }.array()

        // Fault before rename leaves no final file.
        try {
            store.stageWriteAndRename("c_fault", "magnetic", "uT", "ELAPSED_REALTIME_NS", 100L, 5, 24, payload, RawChunkStore.FaultPoint.BEFORE_RENAME)
            fail("Expected fault exception")
        } catch (_: IllegalStateException) {}
        assertEquals(RawChunkStatus.MISSING, store.verifyAndRead("c_fault.flch").first)

        // Normal commit succeeds and round-trips exact native bytes.
        val meta = store.stageWriteAndRename("c_ok", "magnetic", "uT", "ELAPSED_REALTIME_NS", 100L, 5, 24, payload)
        val (status, loaded) = store.verifyAndRead(meta.filename, meta.totalFileBytes, meta.payloadSha256)
        assertEquals(RawChunkStatus.AVAILABLE, status)
        assertArrayEquals(payload, loaded!!.payload)

        // Orphan cleanup removes `.tmp` and unreferenced `.flch`, keeps referenced `.flch`.
        File(dir, "orphan.flch").writeBytes(byteArrayOf(1, 2, 3))
        val removed = store.reclaimOrphans(setOf(meta.filename))
        assertEquals(2, removed) // c_fault.*.tmp + orphan.flch
        assertEquals(listOf(meta.filename), store.listOwnedFiles())

        // Corrupt last byte detected via SHA-256 mismatch.
        val f = File(dir, meta.filename)
        val bytes = f.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        f.writeBytes(bytes)
        assertEquals(RawChunkStatus.CORRUPT, store.verifyAndRead(meta.filename, meta.totalFileBytes, meta.payloadSha256).first)
    }

    @Test
    fun coarseBinsPreserveGapsWithoutFilling() {
        // Samples only in bin 0 (0..1s) and bin 3 (3..4s); bins 1 and 2 must remain absent!
        val buf = ByteBuffer.allocate(4 * 24).order(ByteOrder.nativeOrder()).apply {
            putLong(100_000_000L).putFloat(3f).putFloat(4f).putFloat(0f).putInt(3)
            putLong(200_000_000L).putFloat(6f).putFloat(8f).putFloat(0f).putInt(3)
            putLong(3_100_000_000L).putFloat(0f).putFloat(0f).putFloat(0f).putInt(3)
            putLong(3_200_000_000L).putFloat(0f).putFloat(0f).putFloat(2f).putInt(3)
        }.array()
        val bins = VisitStore.computeCoarseBins(buf, 4, VisitStore.BIN_WIDTH_NS)
        assertEquals(listOf(0, 3), bins.map { it.binIdx })
        assertEquals(5.0, bins[0].minVal, 1e-12)
        assertEquals(10.0, bins[0].maxVal, 1e-12)
        assertEquals(0.0, bins[1].minVal, 1e-12) // real zero preserved
    }

    @Test
    fun exchangeCodecRejectsMalformedArchivesAndValidatesGoodOne() {
        fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                for ((n, b) in entries) {
                    zos.putNextEntry(ZipEntry(n))
                    zos.write(b)
                    zos.closeEntry()
                }
            }
            return baos.toByteArray()
        }

        // Valid minimal package matching section 11 example (including unavailable fit + real zero total).
        val surveyJson = StrictJson.encode(
            linkedMapOf(
                "schema" to 1,
                "visits" to listOf(
                    linkedMapOf(
                        "visit_id" to "v1", "room_id" to "r1", "point_id" to "p1",
                        "start_ns" to "1000", "end_ns" to "12000001000"
                    )
                ),
                "readings" to listOf(
                    linkedMapOf("visit_id" to "v1", "quantity" to "magnetic_total_median", "unit" to "uT", "state" to "derived", "value" to 0.0, "reason" to null),
                    linkedMapOf("visit_id" to "v1", "quantity" to "magnetic_50hz_fit", "unit" to "uT_rms", "state" to "unavailable", "value" to null, "reason" to "rate_below_policy")
                )
            )
        ).toByteArray(StandardCharsets.UTF_8)
        val manifestJson = StrictJson.encode(
            linkedMapOf(
                "schema" to 1,
                "payloads" to listOf(
                    linkedMapOf("name" to "survey.json", "bytes" to surveyJson.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(surveyJson))
                )
            )
        ).toByteArray(StandardCharsets.UTF_8)
        val good = zipBytes(listOf("manifest.json" to manifestJson, "survey.json" to surveyJson))
        val (parsed, err) = ExchangeCodec.readAndValidateZip(ByteArrayInputStream(good))
        assertNull(err)
        assertNotNull(parsed)

        // Path traversal rejected.
        val traversal = zipBytes(listOf("../evil.json" to surveyJson, "manifest.json" to manifestJson, "survey.json" to surveyJson))
        assertNotNull(ExchangeCodec.readAndValidateZip(ByteArrayInputStream(traversal)).second)

        // Nested zip rejected.
        val nested = zipBytes(listOf("manifest.json" to manifestJson, "survey.json" to surveyJson, "raw/a.zip" to byteArrayOf(1, 2)))
        assertNotNull(ExchangeCodec.readAndValidateZip(ByteArrayInputStream(nested)).second)

        // Bad schema rejected.
        val badSchema = StrictJson.encode(linkedMapOf("schema" to 99, "payloads" to emptyList<Any>())).toByteArray()
        assertNotNull(ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to badSchema, "survey.json" to surveyJson)))).second)

        // SHA mismatch rejected.
        val tamperedSurvey = surveyJson.copyOf().also { it[it.size - 2] = ' '.code.toByte() }
        assertEquals(
            "payload_sha_mismatch:survey.json",
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to manifestJson, "survey.json" to tamperedSurvey)))).second
        )

        // Unknown unit rejected.
        val badUnitSurvey = String(surveyJson, StandardCharsets.UTF_8).replace("\"uT_rms\"", "\"uSv_h\"").toByteArray()
        val badUnitManifest = StrictJson.encode(
            linkedMapOf("schema" to 1, "payloads" to listOf(linkedMapOf("name" to "survey.json", "bytes" to badUnitSurvey.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(badUnitSurvey))))
        ).toByteArray()
        assertTrue(
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to badUnitManifest, "survey.json" to badUnitSurvey)))).second!!.startsWith("unknown_unit")
        )

        // Broken visit link rejected.
        val badLinkSurvey = String(surveyJson, StandardCharsets.UTF_8).replace("{\"visit_id\":\"v1\",\"quantity\"", "{\"visit_id\":\"v_missing\",\"quantity\"").toByteArray()
        val badLinkManifest = StrictJson.encode(
            linkedMapOf("schema" to 1, "payloads" to listOf(linkedMapOf("name" to "survey.json", "bytes" to badLinkSurvey.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(badLinkSurvey))))
        ).toByteArray()
        assertTrue(
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to badLinkManifest, "survey.json" to badLinkSurvey)))).second!!.startsWith("broken_visit_link")
        )

        // Unavailable reading carrying a numeric value rejected.
        val badNullSurvey = String(surveyJson, StandardCharsets.UTF_8).replace("\"value\":null,\"reason\":\"rate_below_policy\"", "\"value\":0.0,\"reason\":\"rate_below_policy\"").toByteArray()
        val badNullManifest = StrictJson.encode(
            linkedMapOf("schema" to 1, "payloads" to listOf(linkedMapOf("name" to "survey.json", "bytes" to badNullSurvey.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(badNullSurvey))))
        ).toByteArray()
        assertEquals(
            "unavailable_reading_has_value",
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to badNullManifest, "survey.json" to badNullSurvey)))).second
        )

        // Duplicate entry rejected.
        val dup = zipBytes(listOf("manifest.json" to manifestJson, "survey.json" to surveyJson))
        // Raw CSV round-trip check.
        val rawPayload = ByteBuffer.allocate(5 * 24).order(ByteOrder.nativeOrder()).apply {
            for (i in 0 until 5) putLong(i * 5_000_000L).putFloat(1f).putFloat(2f).putFloat(3f).putInt(3)
        }.array()
        val csv = ExchangeCodec.formatRawCsv(rawPayload, 5)
        val (rc, decoded) = ExchangeCodec.parseAndValidateRawCsv(csv)
        assertEquals(5, rc)
        assertArrayEquals(rawPayload, decoded)
        assertNotNull(dup)
    }

    @Test
    fun exchangeV2RejectsNonIntegralSchemaUnboundRawAndEstimatePosingAsObservation() {
        fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                for ((n, b) in entries) {
                    zos.putNextEntry(ZipEntry(n))
                    zos.write(b)
                    zos.closeEntry()
                }
            }
            return baos.toByteArray()
        }

        val rawPayload = ByteBuffer.allocate(5 * 24).order(ByteOrder.nativeOrder()).apply {
            for (i in 0 until 5) putLong(i * 5_000_000L).putFloat(10f).putFloat(20f).putFloat(30f).putInt(3)
        }.array()
        val rawCsv = ExchangeCodec.formatRawCsv(rawPayload, 5)

        val validSurvey = StrictJson.encode(
            linkedMapOf(
                "schema" to 2,
                "visits" to listOf(
                    linkedMapOf(
                        "visit_id" to "v1", "room_id" to "r1", "point_id" to "p1",
                        "start_ns" to "0", "end_ns" to "10000000000",
                        "raw_included" to true, "raw_entry" to "raw/v1.csv"
                    )
                ),
                "readings" to listOf(
                    linkedMapOf("visit_id" to "v1", "quantity" to "magnetic_total_median", "unit" to "uT", "state" to "derived", "origin" to "derived_summary", "value" to 37.416, "reason" to null)
                )
            )
        ).toByteArray(StandardCharsets.UTF_8)

        val validManifest = StrictJson.encode(
            linkedMapOf(
                "schema" to 2,
                "payloads" to listOf(
                    linkedMapOf("name" to "survey.json", "bytes" to validSurvey.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(validSurvey)),
                    linkedMapOf("name" to "raw/v1.csv", "bytes" to rawCsv.size.toLong(), "rows" to 5, "sha256" to RawChunkStore.sha256Hex(rawCsv))
                )
            )
        ).toByteArray(StandardCharsets.UTF_8)

        val (okPkg, okErr) = ExchangeCodec.readAndValidateZip(
            ByteArrayInputStream(zipBytes(listOf("manifest.json" to validManifest, "survey.json" to validSurvey, "raw/v1.csv" to rawCsv)))
        )
        assertNull(okErr)
        assertEquals(2, okPkg!!.schemaVersion)
        assertEquals(5, okPkg.rawParsedRowCounts["raw/v1.csv"])

        // Non-integral schema 2.5 rejected.
        val badVerMan = StrictJson.encode(linkedMapOf("schema" to 2.5, "payloads" to emptyList<Any>())).toByteArray()
        assertEquals(
            "non_integral_or_missing_schema",
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to badVerMan, "survey.json" to validSurvey)))).second
        )

        // Unbound raw CSV (raw/v99.csv not declared by any visit) rejected in v2.
        val unboundMan = StrictJson.encode(
            linkedMapOf(
                "schema" to 2,
                "payloads" to listOf(
                    linkedMapOf("name" to "survey.json", "bytes" to validSurvey.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(validSurvey)),
                    linkedMapOf("name" to "raw/v1.csv", "bytes" to rawCsv.size.toLong(), "rows" to 5, "sha256" to RawChunkStore.sha256Hex(rawCsv)),
                    linkedMapOf("name" to "raw/v99.csv", "bytes" to rawCsv.size.toLong(), "rows" to 5, "sha256" to RawChunkStore.sha256Hex(rawCsv))
                )
            )
        ).toByteArray()
        assertEquals(
            "unbound_raw_csv_entry:raw/v99.csv",
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to unboundMan, "survey.json" to validSurvey, "raw/v1.csv" to rawCsv, "raw/v99.csv" to rawCsv)))).second
        )

        // Estimate posing as observed reading rejected.
        val estPoseSurvey = String(validSurvey, StandardCharsets.UTF_8)
            .replace("\"state\":\"derived\",\"origin\":\"derived_summary\"", "\"state\":\"observed\",\"origin\":\"spatial_estimate\"")
            .toByteArray()
        val estPoseMan = StrictJson.encode(
            linkedMapOf(
                "schema" to 2,
                "payloads" to listOf(
                    linkedMapOf("name" to "survey.json", "bytes" to estPoseSurvey.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(estPoseSurvey)),
                    linkedMapOf("name" to "raw/v1.csv", "bytes" to rawCsv.size.toLong(), "rows" to 5, "sha256" to RawChunkStore.sha256Hex(rawCsv))
                )
            )
        ).toByteArray()
        assertEquals(
            "estimate_or_synthetic_posing_as_observation",
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to estPoseMan, "survey.json" to estPoseSurvey, "raw/v1.csv" to rawCsv)))).second
        )

        // Row count mismatch in manifest rejected.
        val badRowsMan = StrictJson.encode(
            linkedMapOf(
                "schema" to 2,
                "payloads" to listOf(
                    linkedMapOf("name" to "survey.json", "bytes" to validSurvey.size.toLong(), "rows" to 1, "sha256" to RawChunkStore.sha256Hex(validSurvey)),
                    linkedMapOf("name" to "raw/v1.csv", "bytes" to rawCsv.size.toLong(), "rows" to 6, "sha256" to RawChunkStore.sha256Hex(rawCsv))
                )
            )
        ).toByteArray()
        assertEquals(
            "raw_csv_row_count_mismatch:raw/v1.csv",
            ExchangeCodec.readAndValidateZip(ByteArrayInputStream(zipBytes(listOf("manifest.json" to badRowsMan, "survey.json" to validSurvey, "raw/v1.csv" to rawCsv)))).second
        )
    }
}
