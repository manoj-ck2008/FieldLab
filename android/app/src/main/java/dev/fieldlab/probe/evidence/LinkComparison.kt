package dev.fieldlab.probe.evidence

import kotlin.math.abs

/**
 * Passive Wi-Fi link observation (P06.01-P06.04, W10).
 * Zero SSID, BSSID, IP, network inventory, or socket data allowed.
 */
data class WifiObservation(
    val receiptElapsedNs: Long,
    val measurementAgeKnown: Boolean,
    val measurementAgeMs: Long?, // Age at receipt; null when Android does not expose freshness age
    val rssiDbm: Int?,           // null if sentinel/redacted/outside [-126, -1]
    val freqMhz: Int?,           // null if <= 0 or redacted
    val rxMbps: Int?,            // null if <= 0 or redacted
    val txMbps: Int?,            // null if <= 0 or redacted
    val linkKeyHashInMemory: String?, // ephemeral in-memory continuity key; NEVER persisted
    val isVpnOnly: Boolean = false,
    val multiLinkAmbiguous: Boolean = false,
    val observationKey: String? = null // optional callback/event dedup key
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
    val reason: String?,
    val freshRssiCount: Int = freshCount,
    val freshRxCount: Int = freshCount,
    val duplicateDroppedCount: Int = 0,
    val continuityKeyInMemory: String? = null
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
    val alternatives: List<String>,
    val threeLegComplete: Boolean = false
)

enum class WifiLegRole {
    REFERENCE,
    CANDIDATE,
    RETURN
}

enum class WifiSessionPhase {
    IDLE,
    CAPTURING,
    COMPLETED,
    STOPPED
}

data class WifiLegRecord(
    val role: WifiLegRole,
    val startElapsedNs: Long,
    val endElapsedNs: Long?,
    val trafficContext: String,
    val stopReason: String?,
    val observations: List<WifiObservation>,
    val summary: WifiLegSummary?
)

data class WifiSessionResult(
    val reference: WifiLegSummary?,
    val candidate: WifiLegSummary?,
    val returnLeg: WifiLegSummary?,
    val threeLegComplete: Boolean,
    val trafficMatched: Boolean,
    val comparison: WifiComparisonOutcome?,
    val incompleteReason: String?
)

/**
 * Pure explicit Reference -> Candidate -> Return leg capture session (W10).
 * Tracks start/end boundaries, traffic context, stop reasons, and clears
 * ephemeral association state on loss, VPN-only, multi-link, switch, or restart.
 * A missing or stale return precludes a completed 3-leg claim.
 */
class WifiLegSession {
    var phase: WifiSessionPhase = WifiSessionPhase.IDLE
        private set
    var activeRole: WifiLegRole? = null
        private set
    var activeStartElapsedNs: Long? = null
        private set
    var activeTrafficContext: String? = null
        private set
    var ephemeralAssociationKey: String? = null
        private set
    var lastStopReason: String? = null
        private set

    private var sessionInvalidatedReason: String? = null
    private val activeBuffer = mutableListOf<WifiObservation>()
    private val legs = linkedMapOf<WifiLegRole, WifiLegRecord>()

    fun legRecord(role: WifiLegRole): WifiLegRecord? = legs[role]

    fun startLeg(role: WifiLegRole, startElapsedNs: Long, trafficContext: String = "idle") {
        // Clear any prior record of this role when explicitly starting it again.
        if (role == WifiLegRole.REFERENCE) {
            legs.clear()
            sessionInvalidatedReason = null
        } else {
            legs.remove(role)
            if (role == WifiLegRole.CANDIDATE) legs.remove(WifiLegRole.RETURN)
        }
        activeRole = role
        activeStartElapsedNs = startElapsedNs
        activeTrafficContext = trafficContext.trim().ifEmpty { "unspecified" }
        activeBuffer.clear()
        lastStopReason = null
        phase = WifiSessionPhase.CAPTURING
    }

    fun recordObservation(obs: WifiObservation) {
        if (phase != WifiSessionPhase.CAPTURING) return
        val startNs = activeStartElapsedNs ?: return
        if (obs.receiptElapsedNs < startNs) return

        when {
            obs.isVpnOnly -> {
                clearEphemeralAssociation("vpn_only")
                activeBuffer.add(obs)
                return
            }
            obs.multiLinkAmbiguous -> {
                clearEphemeralAssociation("multi_link_ambiguous")
                activeBuffer.add(obs)
                return
            }
        }
        val key = obs.linkKeyHashInMemory
        if (key != null) {
            if (ephemeralAssociationKey != null && ephemeralAssociationKey != key) {
                clearEphemeralAssociation("link_switched")
                activeBuffer.add(obs)
                return
            }
            ephemeralAssociationKey = key
        } else {
            // Unverified association clears continuity tracking.
            ephemeralAssociationKey = null
        }
        activeBuffer.add(obs)
    }

    fun onLinkLostOrReset(reason: String, nowElapsedNs: Long) {
        clearEphemeralAssociation(reason)
        if (phase == WifiSessionPhase.CAPTURING) {
            endLeg(nowElapsedNs, stopReason = reason)
        }
    }

    fun onRestart() {
        ephemeralAssociationKey = null
        activeBuffer.clear()
        activeRole = null
        activeStartElapsedNs = null
        activeTrafficContext = null
        lastStopReason = "restarted"
        sessionInvalidatedReason = "restarted"
        phase = WifiSessionPhase.STOPPED
    }

    private fun clearEphemeralAssociation(reason: String) {
        ephemeralAssociationKey = null
        sessionInvalidatedReason = reason
        lastStopReason = reason
    }

    fun endLeg(endElapsedNs: Long, stopReason: String? = null): WifiLegSummary {
        val role = activeRole ?: return WifiLegSummary(
            label = "none",
            status = WifiLegStatus.UNAVAILABLE,
            count = 0,
            freshCount = 0,
            medianRssiDbm = null,
            medianRxMbps = null,
            rxQ10Mbps = null,
            rxQ90Mbps = null,
            medianTxMbps = null,
            newestReceiptAgeMs = null,
            bandMhz = null,
            associationVerified = false,
            reason = "no_active_leg"
        )
        val startNs = activeStartElapsedNs ?: endElapsedNs
        val traffic = activeTrafficContext ?: "unspecified"
        val obsCopy = activeBuffer.toList()
        val summary = LinkComparison.summarizeLeg(role.name.lowercase(), obsCopy, endElapsedNs)
        legs[role] = WifiLegRecord(
            role = role,
            startElapsedNs = startNs,
            endElapsedNs = endElapsedNs,
            trafficContext = traffic,
            stopReason = stopReason,
            observations = obsCopy,
            summary = summary
        )
        activeBuffer.clear()
        activeRole = null
        activeStartElapsedNs = null
        activeTrafficContext = null
        if (stopReason != null) {
            lastStopReason = stopReason
            phase = WifiSessionPhase.STOPPED
        } else {
            phase = WifiSessionPhase.COMPLETED
        }
        return summary
    }

    fun evaluate(nowElapsedNs: Long, appStalledWhileRatesSteady: Boolean = false): WifiSessionResult {
        val refRec = legs[WifiLegRole.REFERENCE]
        val candRec = legs[WifiLegRole.CANDIDATE]
        val retRec = legs[WifiLegRole.RETURN]

        // Reference and candidate are evaluated at their respective leg end times so a normal
        // walk between locations does not invalidate an earlier captured leg.
        // The return leg is evaluated at nowElapsedNs so a stale return precludes a completed 3-leg claim.
        val refSummary = refRec?.let { it.summary ?: LinkComparison.summarizeLeg("reference", it.observations, it.endElapsedNs ?: nowElapsedNs) }
        val candSummary = candRec?.let { it.summary ?: LinkComparison.summarizeLeg("candidate", it.observations, it.endElapsedNs ?: nowElapsedNs) }
        val retSummary = retRec?.let { LinkComparison.summarizeLeg("return", it.observations, maxOf(it.endElapsedNs ?: nowElapsedNs, nowElapsedNs)) }

        val comparison = if (refSummary != null && candSummary != null) {
            LinkComparison.compareLegs(
                reference = refSummary,
                candidate = candSummary,
                returnLeg = retSummary,
                appStalledWhileRatesSteady = appStalledWhileRatesSteady
            )
        } else null

        val trafficMatched = refRec != null && candRec != null && retRec != null &&
            refRec.trafficContext == candRec.trafficContext &&
            refRec.trafficContext == retRec.trafficContext

        val incompleteReason = when {
            sessionInvalidatedReason != null -> sessionInvalidatedReason
            refRec == null -> "missing_reference_leg"
            candRec == null -> "missing_candidate_leg"
            retRec == null -> "missing_return_leg"
            refRec.stopReason != null -> "reference_stopped:${refRec.stopReason}"
            candRec.stopReason != null -> "candidate_stopped:${candRec.stopReason}"
            retRec.stopReason != null -> "return_stopped:${retRec.stopReason}"
            !trafficMatched -> "traffic_context_mismatch"
            comparison == null || !comparison.trendEligible -> comparison?.statusReason ?: "legs_not_comparable"
            retSummary?.status != WifiLegStatus.COMPARABLE -> "return_leg_not_comparable:${retSummary?.reason ?: retSummary?.status?.name?.lowercase()}"
            !comparison.threeLegComplete -> "three_leg_continuity_unverified"
            else -> null
        }

        return WifiSessionResult(
            reference = refSummary,
            candidate = candSummary,
            returnLeg = retSummary,
            threeLegComplete = incompleteReason == null,
            trafficMatched = trafficMatched,
            comparison = comparison,
            incompleteReason = incompleteReason
        )
    }
}

object LinkComparison {
    const val MIN_FRESH_OBS = 3
    const val MAX_FRESH_AGE_MS = 5_000L
    private const val DEFAULT_RSSI_BAND_DB = 4.0
    private const val DEFAULT_RATE_DROP_FRAC = 0.25

    fun sanitizeRssi(raw: Int): Int? = raw.takeIf { it in -126..-1 }
    fun sanitizePositive(raw: Int): Int? = raw.takeIf { it > 0 }

    /**
     * Computes actual measurement age at [nowElapsedNs] by adding elapsed time since receipt
     * to the age reported at receipt. Returns null if age is unknown, negative, or clock went backwards.
     */
    fun adjustedMeasurementAgeMs(obs: WifiObservation, nowElapsedNs: Long): Long? {
        if (!obs.measurementAgeKnown) return null
        val ageAtReceipt = obs.measurementAgeMs ?: return null
        if (ageAtReceipt < 0L) return null
        if (nowElapsedNs < obs.receiptElapsedNs) return null
        val elapsedSinceReceiptMs = (nowElapsedNs - obs.receiptElapsedNs) / 1_000_000L
        return if (Long.MAX_VALUE - ageAtReceipt < elapsedSinceReceiptMs) {
            Long.MAX_VALUE
        } else {
            ageAtReceipt + elapsedSinceReceiptMs
        }
    }

    private fun dedupObservations(observations: List<WifiObservation>): Pair<List<WifiObservation>, Int> {
        val seenKeys = HashSet<String>()
        val seenPayloads = HashSet<String>()
        val out = ArrayList<WifiObservation>(observations.size)
        var dropped = 0
        for (obs in observations) {
            val obsKey = obs.observationKey
            if (obsKey != null && !seenKeys.add(obsKey)) {
                dropped++
                continue
            }
            val payloadSig = "${obs.receiptElapsedNs}|${obs.rssiDbm}|${obs.freqMhz}|${obs.rxMbps}|${obs.txMbps}|${obs.linkKeyHashInMemory}|${obs.measurementAgeKnown}|${obs.measurementAgeMs}|${obs.isVpnOnly}|${obs.multiLinkAmbiguous}"
            if (!seenPayloads.add(payloadSig)) {
                dropped++
                continue
            }
            out.add(obs)
        }
        return out to dropped
    }

    fun summarizeLeg(
        label: String,
        observations: List<WifiObservation>,
        nowElapsedNs: Long
    ): WifiLegSummary {
        if (observations.isEmpty()) {
            return WifiLegSummary(label, WifiLegStatus.UNAVAILABLE, 0, 0, null, null, null, null, null, null, null, false, "no_wifi_updates")
        }
        val (deduped, dupDropped) = dedupObservations(observations)
        val valid = deduped.filter { !it.isVpnOnly && !it.multiLinkAmbiguous }
        if (valid.isEmpty()) {
            val multi = deduped.any { it.multiLinkAmbiguous }
            return WifiLegSummary(
                label, if (multi) WifiLegStatus.MULTI_LINK_SPLIT else WifiLegStatus.UNAVAILABLE,
                deduped.size, 0, null, null, null, null, null, null, null, false,
                if (multi) "multiple_links_ambiguous" else "vpn_only_no_wifi_transport",
                freshRssiCount = 0, freshRxCount = 0, duplicateDroppedCount = dupDropped
            )
        }
        val bands = valid.mapNotNull { it.freqMhz }.distinct()
        if (bands.size > 1) {
            return WifiLegSummary(
                label, WifiLegStatus.BAND_CHANGED, valid.size, 0, null, null, null, null, null, null, null, false,
                "band_changed_mid_leg",
                freshRssiCount = 0, freshRxCount = 0, duplicateDroppedCount = dupDropped
            )
        }
        val keys = valid.mapNotNull { it.linkKeyHashInMemory }.distinct()
        val assocVerified = keys.size == 1 && valid.all { it.linkKeyHashInMemory != null }
        val continuityKey = if (assocVerified) keys.first() else null
        if (keys.size > 1) {
            return WifiLegSummary(
                label, WifiLegStatus.MULTI_LINK_SPLIT, valid.size, 0, null, null, null, null, null, null,
                bands.firstOrNull(), false, "access_point_changed",
                freshRssiCount = 0, freshRxCount = 0, duplicateDroppedCount = dupDropped
            )
        }

        val maxReceiptNs = valid.maxOf { it.receiptElapsedNs }
        if (nowElapsedNs < maxReceiptNs) {
            return WifiLegSummary(
                label = label,
                status = WifiLegStatus.FRESHNESS_UNVERIFIED,
                count = valid.size,
                freshCount = 0,
                medianRssiDbm = null,
                medianRxMbps = null,
                rxQ10Mbps = null,
                rxQ90Mbps = null,
                medianTxMbps = null,
                newestReceiptAgeMs = null,
                bandMhz = bands.firstOrNull(),
                associationVerified = assocVerified,
                reason = "clock_backwards_receipt_in_future",
                freshRssiCount = 0,
                freshRxCount = 0,
                duplicateDroppedCount = dupDropped,
                continuityKeyInMemory = continuityKey
            )
        }

        // Compute newest receipt age from the LARGEST valid receiptElapsedNs.
        val newestAgeMs = (nowElapsedNs - maxReceiptNs) / 1_000_000L

        // Keep actual measurementAgeMs separate: add elapsed time since receipt before testing <= 5000 ms.
        val fresh = valid.filter { obs ->
            val adjAge = adjustedMeasurementAgeMs(obs, nowElapsedNs)
            adjAge != null && adjAge <= MAX_FRESH_AGE_MS
        }
        val rssis = fresh.mapNotNull { it.rssiDbm?.toDouble() }
        val rxs = fresh.mapNotNull { it.rxMbps?.toDouble() }
        val txs = fresh.mapNotNull { it.txMbps?.toDouble() }

        val lastObs = valid.maxByOrNull { it.receiptElapsedNs }
        val status: WifiLegStatus
        val reason: String?
        when {
            fresh.isEmpty() -> {
                val anyAgeKnown = valid.any { it.measurementAgeKnown && it.measurementAgeMs != null }
                status = WifiLegStatus.FRESHNESS_UNVERIFIED
                reason = if (anyAgeKnown) {
                    "measurements_stale_over_5000ms"
                } else {
                    "measurement_age_unknown_showing_last_receipt_only"
                }
            }
            fresh.size < MIN_FRESH_OBS || rssis.size < MIN_FRESH_OBS || rxs.size < MIN_FRESH_OBS -> {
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
            reason = reason,
            freshRssiCount = rssis.size,
            freshRxCount = rxs.size,
            duplicateDroppedCount = dupDropped,
            continuityKeyInMemory = continuityKey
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
                alternatives = listOf("Collect at least 3 fresh observations per leg on the same band."),
                threeLegComplete = false
            )
        }
        if (reference.bandMhz == null || candidate.bandMhz == null) {
            return WifiComparisonOutcome(
                trendEligible = false, statusReason = "band_unverified_between_legs",
                reference = reference, candidate = candidate, returnLeg = returnLeg,
                rssiDeltaDb = null, referenceReturnDeltaDb = null, rxRateDeltaMbps = null,
                explanation = "Frequency band missing on one or both legs. Matched trend withheld.",
                alternatives = listOf("Repeat both points with reported band frequency."),
                threeLegComplete = false
            )
        }
        if (reference.bandMhz != candidate.bandMhz) {
            return WifiComparisonOutcome(
                trendEligible = false, statusReason = "band_changed_between_legs",
                reference = reference, candidate = candidate, returnLeg = returnLeg,
                rssiDeltaDb = null, referenceReturnDeltaDb = null, rxRateDeltaMbps = null,
                explanation = "Band changed (${reference.bandMhz} vs ${candidate.bandMhz} MHz). Matched trend withheld.",
                alternatives = listOf("Repeat both points while staying on the same band."),
                threeLegComplete = false
            )
        }
        if (!reference.associationVerified || !candidate.associationVerified) {
            return WifiComparisonOutcome(
                trendEligible = false, statusReason = "same_access_point_unverified",
                reference = reference, candidate = candidate, returnLeg = returnLeg,
                rssiDeltaDb = null, referenceReturnDeltaDb = null, rxRateDeltaMbps = null,
                explanation = "Same access point unverified. Matched trend withheld.",
                alternatives = listOf("Confirm association continuity before comparing link changes."),
                threeLegComplete = false
            )
        }
        if (reference.continuityKeyInMemory != null && candidate.continuityKeyInMemory != null &&
            reference.continuityKeyInMemory != candidate.continuityKeyInMemory
        ) {
            return WifiComparisonOutcome(
                trendEligible = false, statusReason = "access_point_changed_between_legs",
                reference = reference, candidate = candidate, returnLeg = returnLeg,
                rssiDeltaDb = null, referenceReturnDeltaDb = null, rxRateDeltaMbps = null,
                explanation = "Wi-Fi link changed between reference and candidate legs. Matched trend withheld.",
                alternatives = listOf("Repeat both points on the same access point."),
                threeLegComplete = false
            )
        }

        val returnComparable = returnLeg != null &&
            returnLeg.status == WifiLegStatus.COMPARABLE &&
            returnLeg.bandMhz == reference.bandMhz &&
            returnLeg.associationVerified &&
            (reference.continuityKeyInMemory == null || returnLeg.continuityKeyInMemory == reference.continuityKeyInMemory)

        val rssiDelta = if (reference.medianRssiDbm != null && candidate.medianRssiDbm != null) {
            candidate.medianRssiDbm - reference.medianRssiDbm
        } else null
        val retDelta = if (returnComparable && reference.medianRssiDbm != null && returnLeg?.medianRssiDbm != null) {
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
            explanation = expl, alternatives = alts,
            threeLegComplete = returnComparable
        )
    }

    private fun quantile(vals: List<Double>, p: Double): Double {
        val s = vals.sorted()
        val pos = p * (s.size - 1)
        val j = pos.toInt()
        return if (j + 1 >= s.size) s[j] else s[j] + (s[j + 1] - s[j]) * (pos - j)
    }
}
