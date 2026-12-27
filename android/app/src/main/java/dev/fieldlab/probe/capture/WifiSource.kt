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
    val multiLinkAmbiguous: Boolean = false
)

/**
 * Passive foreground-only Wi-Fi observer (P06.01-P06.02).
 * Uses ConnectivityManager.NetworkCallback + NetworkCapabilities.transportInfo only.
 * Never opens sockets, never initiates active scans, never stores SSID/BSSID/IP/inventories.
 * Ephemeral Network identity exists ONLY in memory while registered and is cleared on loss/stop.
 */
class WifiSource(
    private val connectivity: ConnectivityManager,
    private val handler: Handler,
    private val clock: MonotonicClock = AndroidMonotonicClock(),
    private val maxInMemoryHistory: Int = 32
) {
    private var activeCallback: ConnectivityManager.NetworkCallback? = null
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

    fun start() {
        if (activeCallback != null) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private val activeNetworks = linkedMapOf<Network, WifiObservation>()
            private val history = ArrayDeque<WifiObservation>()

            private fun publish() {
                if (activeCallback !== this) return
                val nowState = when (activeNetworks.size) {
                    0 -> WifiLiveState(false, "Wi-Fi unavailable or no callback yet.")
                    1 -> {
                        val obs = activeNetworks.values.first()
                        val ageNote = if (obs.measurementAgeKnown) "age ${obs.measurementAgeMs} ms" else "measurement age unknown (receipt only)"
                        val rssiText = obs.rssiDbm?.let { "$it dBm" } ?: "?"
                        val freqText = obs.freqMhz?.let { "$it MHz" } ?: "?"
                        val rxText = obs.rxMbps?.let { "Rx $it Mbps" } ?: "Rx ?"
                        val txText = obs.txMbps?.let { "Tx $it Mbps" } ?: "Tx ?"
                        WifiLiveState(
                            available = true,
                            statusText = "$rssiText . $freqText . $rxText . $txText\n$ageNote. No interference or exposure claim.",
                            latest = obs,
                            recentHistory = history.toList(),
                            multiLinkAmbiguous = false
                        )
                    }
                    else -> WifiLiveState(
                        available = false,
                        statusText = "Several Wi-Fi links active. Comparison withheld.",
                        latest = null,
                        recentHistory = emptyList(),
                        multiLinkAmbiguous = true
                    )
                }
                current = nowState
                listeners.forEach { it(nowState) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (activeCallback !== this) return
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
                activeNetworks[network] = obs
                if (activeNetworks.size == 1 && !isVpnOnly && info != null) {
                    if (history.size >= maxInMemoryHistory) history.removeFirst()
                    history.addLast(obs)
                } else {
                    history.clear()
                }
                publish()
            }

            override fun onLost(network: Network) {
                if (activeCallback !== this) return
                activeNetworks.remove(network)
                history.clear()
                publish()
            }
        }
        activeCallback = cb
        current = WifiLiveState(false, "Waiting for a Wi-Fi update.")
        listeners.forEach { it(current) }
        try {
            connectivity.registerNetworkCallback(request, cb, handler)
        } catch (_: RuntimeException) {
            activeCallback = null
            current = WifiLiveState(false, "Wi-Fi access unavailable.")
            listeners.forEach { it(current) }
        }
    }

    fun stop() {
        activeCallback?.let {
            runCatching { connectivity.unregisterNetworkCallback(it) }
        }
        activeCallback = null
        current = WifiLiveState(false, "Wi-Fi observer stopped.")
        listeners.forEach { it(current) }
    }
}
