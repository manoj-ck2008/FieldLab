package dev.fieldlab.probe.evidence

import kotlin.math.abs

/**
 * Passive Wi-Fi link observation (P06.01-P06.04).
 * Zero SSID, BSSID, IP, network inventory, or socket data allowed.
 */
data class WifiObservation(
    val receiptElapsedNs: Long,
    val measurementAgeKnown: Boolean,
    val measurementAgeMs: Long?, // null when Android does not expose freshness age
    val rssiDbm: Int?,           // null if sentinel/redacted/outside [-126, -1]
    val freqMhz: Int?,           // null if <= 0 or redacted
    val rxMbps: Int?,            // null if <= 0 or redacted
    val txMbps: Int?,            // null if <= 0 or redacted
    val linkKeyHashInMemory: String?, // ephemeral in-memory continuity key; NEVER persisted
    val isVpnOnly: Boolean = false,
    val multiLinkAmbiguous: Boolean = false
)

enum class WifiLegStatus {
    COMPARABLE,
    FRESHNESS_UNVERIFIED,
    INSUFFICIENT_OBSERVATIONS,
    UNAVAILABLE,
    MULTI_LINK_SPLIT,
    BAND_CHANGED
}

data class WifiLegSummary(
    val label: String,
    val status: WifiLegStatus,
    val count: Int,
    val freshCount: Int,
    val medianRssiDbm: Double?,
    val medianRxMbps: Double?,
    val rxQ10Mbps: Double?,
    val rxQ90Mbps: Double?,
    val medianTxMbps: Double?,
    val newestReceiptAgeMs: Long?,
    val bandMhz: Int?,
    val associationVerified: Boolean,
    val reason: String?
)

data class WifiComparisonOutcome(
    val trendEligible: Boolean,
    val statusReason: String,
    val reference: WifiLegSummary,
    val candidate: WifiLegSummary,
    val returnLeg: WifiLegSummary?,
    val rssiDeltaDb: Double?,          // candidate - reference (e.g., -70 - (-53) = -17 dB)
    val referenceReturnDeltaDb: Double?,
    val rxRateDeltaMbps: Double?,
    val explanation: String,
    val alternatives: List<String>
)

object LinkComparison {
    const val MIN_FRESH_OBS = 3
    private const val DEFAULT_RSSI_BAND_DB = 4.0
    private const val DEFAULT_RATE_DROP_FRAC = 0.25

    fun sanitizeRssi(raw: Int): Int? = raw.takeIf { it in -126..-1 }
    fun sanitizePositive(raw: Int): Int? = raw.takeIf { it > 0 }

    fun summarizeLeg(
        label: String,
        observations: List<WifiObservation>,
        nowElapsedNs: Long
    ): WifiLegSummary {
        if (observations.isEmpty()) {
            return WifiLegSummary(label, WifiLegStatus.UNAVAILABLE, 0, 0, null, null, null, null, null, null, null, false, "no_wifi_updates")
        }
        val valid = observations.filter { !it.isVpnOnly && !it.multiLinkAmbiguous }
        if (valid.isEmpty()) {
            val multi = observations.any { it.multiLinkAmbiguous }
            return WifiLegSummary(
                label, if (multi) WifiLegStatus.MULTI_LINK_SPLIT else WifiLegStatus.UNAVAILABLE,
                observations.size, 0, null, null, null, null, null, null, null, false,
                if (multi) "multiple_links_ambiguous" else "vpn_only_no_wifi_transport"
            )
        }
        val bands = valid.mapNotNull { it.freqMhz }.distinct()
        if (bands.size > 1) {
            return WifiLegSummary(label, WifiLegStatus.BAND_CHANGED, valid.size, 0, null, null, null, null, null, null, null, false, "band_changed_mid_leg")
        }
        val keys = valid.mapNotNull { it.linkKeyHashInMemory }.distinct()
        val assocVerified = keys.size == 1 && valid.all { it.linkKeyHashInMemory != null }
        if (keys.size > 1) {
            return WifiLegSummary(label, WifiLegStatus.MULTI_LINK_SPLIT, valid.size, 0, null, null, null, null, null, null, bands.firstOrNull(), false, "access_point_changed")
        }

        // Only count demonstrably fresh observations toward trend eligibility.
        val fresh = valid.filter { it.measurementAgeKnown && (it.measurementAgeMs ?: Long.MAX_VALUE) <= 5_000L }
        val newestAgeMs = valid.maxOf { (nowElapsedNs - it.receiptElapsedNs) / 1_000_000L }.coerceAtLeast(0L)
        val rssis = fresh.mapNotNull { it.rssiDbm?.toDouble() }
        val rxs = fresh.mapNotNull { it.rxMbps?.toDouble() }
        val txs = fresh.mapNotNull { it.txMbps?.toDouble() }

        val lastObs = valid.maxByOrNull { it.receiptElapsedNs }
        val status: WifiLegStatus
        val reason: String?
        when {
            fresh.isEmpty() -> {
                status = WifiLegStatus.FRESHNESS_UNVERIFIED
                reason = "measurement_age_unknown_showing_last_receipt_only"
            }
            fresh.size < MIN_FRESH_OBS -> {
                status = WifiLegStatus.INSUFFICIENT_OBSERVATIONS
                reason = "fewer_than_3_fresh_observations"
            }
            else -> {
                status = WifiLegStatus.COMPARABLE
                reason = if (assocVerified) null else "same_access_point_unverified"
            }
        }
        val rxMed = if (rxs.isNotEmpty()) MagneticQuality.median(rxs) else if (status != WifiLegStatus.COMPARABLE) lastObs?.rxMbps?.toDouble() else null
        val rssiMed = if (rssis.isNotEmpty()) MagneticQuality.median(rssis) else if (status != WifiLegStatus.COMPARABLE) lastObs?.rssiDbm?.toDouble() else null
        val txMed = if (txs.isNotEmpty()) MagneticQuality.median(txs) else if (status != WifiLegStatus.COMPARABLE) lastObs?.txMbps?.toDouble() else null
        return WifiLegSummary(
            label = label,
            status = status,
            count = valid.size,
            freshCount = fresh.size,
            medianRssiDbm = rssiMed,
            medianRxMbps = rxMed,
            rxQ10Mbps = if (rxs.size >= 2) quantile(rxs, 0.1) else null,
            rxQ90Mbps = if (rxs.size >= 2) quantile(rxs, 0.9) else null,
            medianTxMbps = txMed,
            newestReceiptAgeMs = newestAgeMs,
            bandMhz = bands.firstOrNull(),
            associationVerified = assocVerified,
            reason = reason
        )
    }

    fun compareLegs(
        reference: WifiLegSummary,
        candidate: WifiLegSummary,
        returnLeg: WifiLegSummary? = null,
        appStalledWhileRatesSteady: Boolean = false
    ): WifiComparisonOutcome {
        if (reference.status != WifiLegStatus.COMPARABLE || candidate.status != WifiLegStatus.COMPARABLE) {
            val why = if (reference.status != WifiLegStatus.COMPARABLE) reference.reason ?: reference.status.name.lowercase()
            else candidate.reason ?: candidate.status.name.lowercase()
            return WifiComparisonOutcome(
                trendEligible = false, statusReason = why,
                reference = reference, candidate = candidate, returnLeg = returnLeg,
                rssiDeltaDb = null, referenceReturnDeltaDb = null, rxRateDeltaMbps = null,
                explanation = "Trend withheld ($why). Showing permitted fields only; link speed is not app throughput.",
                alternatives = listOf("Collect at least 3 fresh observations per leg on the same band.")
            )
        }
        if (reference.bandMhz != null && candidate.bandMhz != null && reference.bandMhz != candidate.bandMhz) {
            return WifiComparisonOutcome(
                trendEligible = false, statusReason = "band_changed_between_legs",
                reference = reference, candidate = candidate, returnLeg = returnLeg,
                rssiDeltaDb = null, referenceReturnDeltaDb = null, rxRateDeltaMbps = null,
                explanation = "Band changed (${reference.bandMhz} vs ${candidate.bandMhz} MHz). Matched trend withheld.",
                alternatives = listOf("Repeat both points while staying on the same band.")
            )
        }
        if (!reference.associationVerified || !candidate.associationVerified) {
            return WifiComparisonOutcome(
                trendEligible = false, statusReason = "same_access_point_unverified",
                reference = reference, candidate = candidate, returnLeg = returnLeg,
                rssiDeltaDb = null, referenceReturnDeltaDb = null, rxRateDeltaMbps = null,
                explanation = "Same access point unverified. Matched trend withheld.",
                alternatives = listOf("Confirm association continuity before comparing link changes.")
            )
        }

        val rssiDelta = if (reference.medianRssiDbm != null && candidate.medianRssiDbm != null) {
            candidate.medianRssiDbm - reference.medianRssiDbm
        } else null
        val retDelta = if (reference.medianRssiDbm != null && returnLeg?.status == WifiLegStatus.COMPARABLE && returnLeg.medianRssiDbm != null) {
            returnLeg.medianRssiDbm - reference.medianRssiDbm
        } else null
        val rxDelta = if (reference.medianRxMbps != null && candidate.medianRxMbps != null) {
            candidate.medianRxMbps - reference.medianRxMbps
        } else null
        val rateDropFrac = if (reference.medianRxMbps != null && reference.medianRxMbps > 0 && rxDelta != null) {
            -rxDelta / reference.medianRxMbps
        } else 0.0

        val (expl, alts) = when {
            rssiDelta != null && rssiDelta < -DEFAULT_RSSI_BAND_DB && rateDropFrac >= DEFAULT_RATE_DROP_FRAC -> {
                "Signal changed by ${"%.1f".format(java.util.Locale.US, rssiDelta)} dB and Rx link rate fell. Check placement, body obstruction and roaming." to
                    listOf("placement", "body_obstruction", "roaming")
            }
            rssiDelta != null && abs(rssiDelta) <= DEFAULT_RSSI_BAND_DB && rateDropFrac >= DEFAULT_RATE_DROP_FRAC -> {
                "Signal stayed within +/-${DEFAULT_RSSI_BAND_DB.toInt()} dB while Rx link rate fell. Shared airtime, interference and rate adaptation all fit." to
                    listOf("contention", "interference", "link_adaptation")
            }
            appStalledWhileRatesSteady -> {
                "Local link rates held steady while the service stalled. Cause unresolved from local radio telemetry." to
                    listOf("upstream_network", "service_latency", "unresolved")
            }
            else -> {
                "Observed link difference recorded. Link rate reflects radio PHY negotiation, not application throughput or room safety." to
                    listOf("normal_variation")
            }
        }
        return WifiComparisonOutcome(
            trendEligible = true, statusReason = "ok",
            reference = reference, candidate = candidate, returnLeg = returnLeg,
            rssiDeltaDb = rssiDelta, referenceReturnDeltaDb = retDelta, rxRateDeltaMbps = rxDelta,
            explanation = expl, alternatives = alts
        )
    }

    private fun quantile(vals: List<Double>, p: Double): Double {
        val s = vals.sorted()
        val pos = p * (s.size - 1)
        val j = pos.toInt()
        return if (j + 1 >= s.size) s[j] else s[j] + (s[j + 1] - s[j]) * (pos - j)
    }
}
