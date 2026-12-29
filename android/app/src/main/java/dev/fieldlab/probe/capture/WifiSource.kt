package dev.fieldlab.probe.capture

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Handler
import dev.fieldlab.probe.evidence.LinkComparison
import dev.fieldlab.probe.evidence.WifiObservation
import java.util.concurrent.CopyOnWriteArrayList

data class WifiLiveState(
    val available: Boolean,
    val statusText: String,
    val latest: WifiObservation? = null,
    val recentHistory: List<WifiObservation> = emptyList(),
    val multiLinkAmbiguous: Boolean = false,
    val receiptAgeMs: Long? = null,
    val lastStopReason: String? = null
)

/**
 * Passive foreground-only Wi-Fi observer (P06.01-P06.02, W10).
 * Uses ConnectivityManager.NetworkCallback + NetworkCapabilities.transportInfo only.
 * Never opens sockets, never initiates active scans, never stores SSID/BSSID/IP/MAC/inventories.
 * Ephemeral Network identity exists ONLY in memory while registered and is cleared on loss/VPN/multi-link/switch/stop.
 */
class WifiSource(
    private val connectivity: ConnectivityManager,
    private val handler: Handler,
    private val clock: MonotonicClock = AndroidMonotonicClock(),
    private val maxInMemoryHistory: Int = 32
) {
    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private var generation: Long = 0L
    private val listeners = CopyOnWriteArrayList<(WifiLiveState) -> Unit>()

    @Volatile
    private var current = WifiLiveState(false, "Wi-Fi observer stopped.")

    fun state(): WifiLiveState = current

    fun addListener(listener: (WifiLiveState) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun removeListener(listener: (WifiLiveState) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Recomputes displayed receipt age from the last received observation without fabricating samples.
     * Safe to invoke from a visible UI timer while foregrounded.
     */
    fun refreshReceiptAge(nowElapsedNs: Long = clock.elapsedRealtimeNanos()): WifiLiveState {
        val cur = current
        val obs = cur.latest ?: return cur
        val ageMs = if (nowElapsedNs >= obs.receiptElapsedNs) {
            (nowElapsedNs - obs.receiptElapsedNs) / 1_000_000L
        } else {
            null
        }
        val updated = cur.copy(
            statusText = formatSingleStateText(obs, ageMs),
            receiptAgeMs = ageMs
        )
        if (activeCallback != null) {
            current = updated
            listeners.forEach { it(updated) }
        }
        return updated
    }

    private fun formatSingleStateText(obs: WifiObservation, receiptAgeMs: Long?): String {
        val ageNote = if (obs.measurementAgeKnown) {
            val receiptText = receiptAgeMs?.let { "${it} ms ago" } ?: "clock backwards"
            "age ${obs.measurementAgeMs} ms at receipt (received $receiptText)"
        } else {
            val receiptText = receiptAgeMs?.let { "${it} ms ago" } ?: "age unknown (clock backwards)"
            "measurement age unknown (receipt $receiptText)"
        }
        val rssiText = obs.rssiDbm?.let { "$it dBm" } ?: "?"
        val freqText = obs.freqMhz?.let { "$it MHz" } ?: "?"
        val rxText = obs.rxMbps?.let { "Rx $it Mbps" } ?: "Rx ?"
        val txText = obs.txMbps?.let { "Tx $it Mbps" } ?: "Tx ?"
        return "$rssiText . $freqText . $rxText . $txText\n$ageNote. No interference or exposure claim."
    }

    fun start() {
        if (activeCallback != null) return
        val myGen = ++generation
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private val activeNetworks = linkedMapOf<Network, WifiObservation>()
            private val history = ArrayDeque<WifiObservation>()
            private var lastNetwork: Network? = null

            private fun isCurrent(): Boolean = generation == myGen && activeCallback === this

            private fun clearTransientState() {
                activeNetworks.clear()
                history.clear()
                lastNetwork = null
            }

            private fun publish(stopReason: String? = null) {
                if (!isCurrent()) return
                val nowNs = clock.elapsedRealtimeNanos()
                val nowState = when (activeNetworks.size) {
                    0 -> WifiLiveState(
                        available = false,
                        statusText = "Wi-Fi unavailable or no callback yet.",
                        latest = null,
                        recentHistory = emptyList(),
                        multiLinkAmbiguous = false,
                        receiptAgeMs = null,
                        lastStopReason = stopReason
                    )
                    1 -> {
                        val obs = activeNetworks.values.first()
                        if (obs.isVpnOnly) {
                            WifiLiveState(
                                available = false,
                                statusText = "VPN transport only; no Wi-Fi link metadata available.",
                                latest = null,
                                recentHistory = emptyList(),
                                multiLinkAmbiguous = false,
                                receiptAgeMs = null,
                                lastStopReason = "vpn_only"
                            )
                        } else {
                            val ageMs = if (nowNs >= obs.receiptElapsedNs) {
                                (nowNs - obs.receiptElapsedNs) / 1_000_000L
                            } else {
                                null
                            }
                            WifiLiveState(
                                available = obs.rssiDbm != null || obs.freqMhz != null || obs.rxMbps != null || obs.txMbps != null,
                                statusText = formatSingleStateText(obs, ageMs),
                                latest = obs,
                                recentHistory = history.toList(),
                                multiLinkAmbiguous = false,
                                receiptAgeMs = ageMs,
                                lastStopReason = stopReason
                            )
                        }
                    }
                    else -> WifiLiveState(
                        available = false,
                        statusText = "Several Wi-Fi links active. Comparison withheld.",
                        latest = null,
                        recentHistory = emptyList(),
                        multiLinkAmbiguous = true,
                        receiptAgeMs = null,
                        lastStopReason = "multi_link_ambiguous"
                    )
                }
                if (!isCurrent()) return
                current = nowState
                listeners.forEach { it(nowState) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (!isCurrent()) return
                val nowNs = clock.elapsedRealtimeNanos()
                val isVpnOnly = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val info = caps.transportInfo as? WifiInfo
                val obs = if (info == null || isVpnOnly) {
                    WifiObservation(
                        receiptElapsedNs = nowNs,
                        measurementAgeKnown = false,
                        measurementAgeMs = null,
                        rssiDbm = null,
                        freqMhz = null,
                        rxMbps = null,
                        txMbps = null,
                        linkKeyHashInMemory = null,
                        isVpnOnly = isVpnOnly
                    )
                } else {
                    // Android NetworkCapabilities does not guarantee fresh RF measurement age on callbacks.
                    // Never fabricate freshness; mark measurementAgeKnown=false unless API exposes a verified age.
                    val inMemoryKey = Integer.toHexString(System.identityHashCode(network))
                    WifiObservation(
                        receiptElapsedNs = nowNs,
                        measurementAgeKnown = false,
                        measurementAgeMs = null,
                        rssiDbm = LinkComparison.sanitizeRssi(info.rssi),
                        freqMhz = LinkComparison.sanitizePositive(info.frequency),
                        rxMbps = LinkComparison.sanitizePositive(info.rxLinkSpeedMbps),
                        txMbps = LinkComparison.sanitizePositive(info.txLinkSpeedMbps),
                        linkKeyHashInMemory = inMemoryKey,
                        isVpnOnly = false
                    )
                }
                val switched = lastNetwork != null && lastNetwork != network
                if (switched || isVpnOnly || info == null) {
                    history.clear()
                }
                activeNetworks[network] = obs
                val stopReason = when {
                    isVpnOnly -> "vpn_only"
                    switched -> "link_switched"
                    else -> null
                }
                if (activeNetworks.size == 1 && !isVpnOnly && info != null) {
                    lastNetwork = network
                    if (history.size >= maxInMemoryHistory) history.removeFirst()
                    history.addLast(obs)
                } else {
                    lastNetwork = null
                    history.clear()
                }
                publish(stopReason)
            }

            override fun onLost(network: Network) {
                if (!isCurrent()) return
                activeNetworks.remove(network)
                clearTransientState()
                publish("link_lost")
            }
        }
        activeCallback = cb
        current = WifiLiveState(false, "Waiting for a Wi-Fi update.")
        listeners.forEach { it(current) }
        try {
            connectivity.registerNetworkCallback(request, cb, handler)
        } catch (_: RuntimeException) {
            if (generation == myGen && activeCallback === cb) {
                activeCallback = null
                current = WifiLiveState(false, "Wi-Fi access unavailable.", lastStopReason = "registration_failed")
                listeners.forEach { it(current) }
            }
        }
    }

    fun stop() {
        generation++
        val cb = activeCallback
        activeCallback = null
        cb?.let {
            runCatching { connectivity.unregisterNetworkCallback(it) }
        }
        current = WifiLiveState(false, "Wi-Fi observer stopped.", lastStopReason = "stopped")
        listeners.forEach { it(current) }
    }
}
