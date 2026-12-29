package dev.fieldlab.probe

import android.app.Activity
import android.content.Intent
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.fieldlab.probe.capture.AndroidCapabilitiesReader
import dev.fieldlab.probe.capture.AndroidMonotonicClock
import dev.fieldlab.probe.capture.AndroidSensorSource
import dev.fieldlab.probe.capture.CapabilityStatus
import dev.fieldlab.probe.capture.CaptureRequest
import dev.fieldlab.probe.capture.HandlerScheduler
import dev.fieldlab.probe.nativecore.NativeAnalyzer
import dev.fieldlab.probe.session.CaptureCoordinator
import dev.fieldlab.probe.session.CapturePhase
import dev.fieldlab.probe.session.CaptureSnapshot
import dev.fieldlab.probe.session.FrozenVisit
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Engineering probe preserved for P01 hardware baselines and P02 parity checks.
 * Routes capture and analysis through CaptureCoordinator, AndroidSensorSource and NativeAnalyzer.
 */
class ProbeActivity : Activity() {
    // Frozen v1 JNI export kept intact for parity verification against CLI replay.
    private external fun analyseNative(input: ByteBuffer, count: Int): DoubleArray?

    private val ui = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("FieldLabCapture")
    private val analysisExec = Executors.newSingleThreadExecutor()
    private val ioExec = Executors.newSingleThreadExecutor()

    private lateinit var coordinator: CaptureCoordinator
    private lateinit var capabilitiesReader: AndroidCapabilitiesReader
    private lateinit var connectivity: ConnectivityManager
    private lateinit var wifi: TextView
    private lateinit var status: TextView
    private lateinit var capture: Button
    private lateinit var export: Button

    private var lastFrozen: FrozenVisit? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var writing = false
    private var activeGen = 0L
    @Volatile
    private var inForeground = false

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        captureThread.start()
        val worker = Handler(captureThread.looper)
        val sensors = getSystemService(SensorManager::class.java)!!
        connectivity = getSystemService(ConnectivityManager::class.java)!!
        capabilitiesReader = AndroidCapabilitiesReader(sensors)
        val analyzer = NativeAnalyzer()

        coordinator = CaptureCoordinator(
            capabilities = capabilitiesReader,
            source = AndroidSensorSource(sensors, worker, AndroidMonotonicClock()),
            analyzer = analyzer,
            clock = AndroidMonotonicClock(),
            captureScheduler = HandlerScheduler(worker),
            analysisExecutor = { analysisExec.execute(it) },
            ioExecutor = { ioExec.execute(it) },
            uiDispatcher = { ui.post(it) },
            isForeground = { inForeground }
        )

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p + 90, p, p + 90)
        }
        fun textView(note: String, size: Float = 16f) = TextView(this).apply {
            text = note
            textSize = size
            setPadding(0, 14, 0, 14)
            setTextIsSelectable(true)
            col.addView(this)
        }
        textView("FieldLab   /   Device probe", 23f)
        textView("Unplug and rest the phone. Keep its pose fixed. A 2 s delay precedes a 12 s visit. The compass includes Earth's field and phone offsets. No dose or health conclusions.")
        capture = Button(this).apply {
            text = "Record one visit"
            setOnClickListener { startVisit() }
            col.addView(this)
        }
        export = Button(this).apply {
            text = "Export magnetic CSV"
            isEnabled = false
            setOnClickListener { chooseFile() }
            col.addView(this)
        }
        status = textView(
            if (analyzer.isAvailable()) "Ready. Export before starting another visit."
            else "Native engine unavailable. Check ABI and packaging."
        )
        wifi = textView("Waiting for a Wi-Fi update.")
        textView("Reported capabilities", 20f)
        for (info in capabilitiesReader.read()) {
            textView(
                if (info.status != CapabilityStatus.AVAILABLE) {
                    "${info.label} - unavailable (${info.reason ?: info.status.name.lowercase()})"
                } else {
                    "${info.label} - ${info.name}\nminDelay ${info.minDelayUs} us   .   resolution ${info.resolution}   .   range ${info.maximumRange}"
                },
                14f
            )
        }
        textView("Capabilities are metadata. This probe records calibrated compass plus optional IMU diagnostics. Wi-Fi updates are event-driven and can be stale. Keep sensitive files local.", 14f)
        setContentView(ScrollView(this).apply { addView(col) })

        coordinator.addListener(::renderSnapshot)
    }

    private fun renderSnapshot(snap: CaptureSnapshot) {
        if (isDestroyed) return
        activeGen = snap.generation
        val busy = when (snap.phase) {
            CapturePhase.CHECKING, CapturePhase.SETTLING, CapturePhase.RECORDING,
            CapturePhase.FREEZING, CapturePhase.VALIDATING, CapturePhase.ANALYSING, CapturePhase.SAVING -> true
            else -> false
        }
        if (snap.frozenVisit != null) {
            lastFrozen = snap.frozenVisit
        } else if (snap.phase == CapturePhase.SETTLING || snap.phase == CapturePhase.CHECKING) {
            lastFrozen = null
        }
        capture.isEnabled = !busy && !writing && capabilitiesReader.isMagneticAvailable()
        export.isEnabled = lastFrozen != null && !busy && !writing
        status.text = snap.message
    }

    private fun startVisit() {
        if (writing) return
        val cur = coordinator.snapshot()
        if (cur.phase == CapturePhase.REVIEW) {
            coordinator.discard(cur.generation)
        }
        val req = CaptureRequest(
            attemptId = UUID.randomUUID().toString(),
            sessionId = "probe-session",
            roomId = "probe-room",
            geometryRevision = 1,
            pointId = "probe-point",
            includeImu = false
        )
        coordinator.start(req)
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
    }

    override fun onStart() {
        super.onStart()
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            val readings = mutableMapOf<Network, String>()
            private fun render() {
                if (callback !== this) return
                wifi.text = when (readings.size) {
                    0 -> "Wi-Fi unavailable or no update."
                    1 -> readings.values.first()
                    else -> "Several Wi-Fi links. Comparison withheld."
                }
            }

            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiInfo
                val ts = SystemClock.elapsedRealtime() / 1000
                readings[n] = if (info == null) "Wi-Fi details unavailable." else {
                    val sig = info.rssi.takeIf { it in -126..-1 }?.toString() ?: "?"
                    val rx = info.rxLinkSpeedMbps.takeIf { it > 0 }?.toString() ?: "?"
                    val freq = info.frequency.takeIf { it > 0 }?.toString() ?: "?"
                    "Wi-Fi last callback at uptime ${ts}s\n$sig dBm . $freq MHz . Rx $rx Mbps\nNo interference or exposure determination."
                }
                render()
            }

            override fun onLost(n: Network) {
                readings.remove(n)
                render()
            }
        }
        wifi.text = "Wi-Fi unavailable or no callback yet."
        callback = cb
        try {
            connectivity.registerNetworkCallback(request, cb, ui)
        } catch (_: RuntimeException) {
            callback = null
            wifi.text = "Wi-Fi access unavailable."
        }
    }

    override fun onPause() {
        inForeground = false
        coordinator.cancelActive("Visit cancelled when the screen lost focus.")
        super.onPause()
    }

    override fun onStop() {
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
        super.onStop()
    }

    override fun onDestroy() {
        coordinator.cancelActive("Activity destroyed.")
        analysisExec.shutdown()
        ioExec.shutdown()
        captureThread.quitSafely()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun chooseFile() {
        if (lastFrozen == null || writing) return
        writing = true
        renderSnapshot(coordinator.snapshot())
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/csv"
                putExtra(Intent.EXTRA_TITLE, "fieldlab-magnetic.csv")
            }, 41)
        } catch (_: RuntimeException) {
            writing = false
            renderSnapshot(coordinator.snapshot())
            status.text = "No document picker available."
        }
    }

    @Deprecated("Small framework-only probe using the platform document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 41) return
        val uri = data?.data
        val frozen = lastFrozen
        if (uri == null || frozen == null || resultCode != RESULT_OK) {
            writing = false
            renderSnapshot(coordinator.snapshot())
            return
        }
        val old = status.text.toString()
        val raw = ByteBuffer.wrap(frozen.copySampleBytes()).order(ByteOrder.nativeOrder())
        ioExec.execute {
            val ok = runCatching {
                requireNotNull(contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { out ->
                    out.write("t_ns,x_uT,y_uT,z_uT,accuracy\n")
                    while (raw.hasRemaining()) {
                        val t = raw.long
                        val x = raw.float
                        val y = raw.float
                        val z = raw.float
                        val quality = raw.int
                        out.write("$t,$x,$y,$z,$quality\n")
                    }
                }
            }.isSuccess
            ui.post {
                if (!isDestroyed) {
                    writing = false
                    renderSnapshot(coordinator.snapshot())
                    status.text = old + if (ok) "\nCSV exported." else "\nExport failed. Discard any incomplete file."
                }
            }
        }
    }
}
