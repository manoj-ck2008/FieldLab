package dev.fieldlab.probe

import android.app.Activity
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Engineering probe. A visit is kept in memory until replaced or destroyed.
 * No continuous service, active scans, network identifiers, file uploads or location.
 */
class ProbeActivity : Activity() {
    private external fun analyseNative(input: ByteBuffer, count: Int): DoubleArray?
    private val ui = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("FieldLabCapture")
    private lateinit var worker: Handler
    private lateinit var sensors: SensorManager
    private lateinit var connectivity: ConnectivityManager
    private lateinit var wifi: TextView
    private lateinit var status: TextView
    private lateinit var capture: Button
    private lateinit var export: Button
    private var generation = 0
    private var running = false
    private var snapshot: ByteBuffer? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var activeListener: SensorEventListener? = null // worker only
    private var activeFinish: Runnable? = null             // worker only
    private var writing = false
    private var nativeReady = false

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        nativeReady = try { System.loadLibrary("fieldlab"); true } catch (_: UnsatisfiedLinkError) { false }
        thread.start()
        worker = Handler(thread.looper)
        sensors = getSystemService(SensorManager::class.java)!!
        connectivity = getSystemService(ConnectivityManager::class.java)!!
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
        status = textView(if (nativeReady) "Ready. Export before starting another visit."
                          else "Native engine unavailable. Check ABI and packaging.")
        wifi = textView("Waiting for a Wi-Fi update.")
        val types = listOf("Compass" to Sensor.TYPE_MAGNETIC_FIELD, "Uncalibrated compass" to Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
            "Accel" to Sensor.TYPE_ACCELEROMETER, "Gyro" to Sensor.TYPE_GYROSCOPE, "Light" to Sensor.TYPE_LIGHT)
        textView("Reported capabilities", 20f)
        for ((label,type) in types) {
            val s = sensors.getDefaultSensor(type)
            textView(if (s == null) "$label — unavailable"
              else "$label — ${s.name}\nminDelay ${s.minDelay} µs   ·   resolution ${s.resolution}   ·   range ${s.maximumRange}", 14f)
        }
        textView("Capabilities are metadata. This probe records the calibrated compass only. Wi-Fi updates are event-driven and can be stale. Keep sensitive files local.",14f)
        setContentView(ScrollView(this).apply { addView(col) })
        refresh()
    }

    private fun refresh() {
        capture.isEnabled = nativeReady && !running && !writing &&
            sensors.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null
        export.isEnabled = snapshot != null && !running && !writing
    }
    private fun publish(token: Int, note: String, frozen: ByteBuffer? = null) {
        ui.post {
            if (token != generation || isDestroyed) return@post
            running = false
            snapshot = frozen
            status.text = note
            refresh()
        }
    }
    private fun cleanupWorker() {
        activeFinish?.let { worker.removeCallbacks(it) }
        activeListener?.let { sensors.unregisterListener(it) }
        activeListener = null
        activeFinish = null
    }
    private fun startVisit() {
        if (running || writing) return
        val compass = sensors.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) ?: return
        val token = ++generation
        snapshot = null
        running = true
        status.text = "Settle for 2 s, then keep still for 12 s…"
        refresh()
        worker.post {
            cleanupWorker()
            val buf = ByteBuffer.allocateDirect(8192 * 24).order(ByteOrder.nativeOrder())
            val start = SystemClock.elapsedRealtimeNanos() + 2_000_000_000L
            val end = start + 12_000_000_000L
            var overflow = false
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
                override fun onSensorChanged(e: SensorEvent) {
                    if (activeListener !== this || e.timestamp < start || e.timestamp >= end) return
                    if (buf.remaining() < 24) { overflow = true; return }
                    buf.putLong(e.timestamp - start)
                    buf.putFloat(e.values[0]).putFloat(e.values[1]).putFloat(e.values[2])
                    buf.putInt(e.accuracy)
                }
            }
            activeListener = listener
            val registered = try { sensors.registerListener(listener,compass,5000,0,worker) }
                             catch (_: SecurityException) { false }
            if (!registered) {
                cleanupWorker()
                publish(token,"Sensor registration failed.")
                return@post
            }
            val finish = Runnable {
                cleanupWorker()
                val count = buf.position()/24
                buf.flip()
                if (overflow || count<5) {
                    publish(token,"Capture failed. Buffer full or too few samples.")
                    return@Runnable
                }
                val out = try { analyseNative(buf, count) } catch (_: UnsatisfiedLinkError) { null }
                val readOnly = buf.asReadOnlyBuffer().order(ByteOrder.nativeOrder())
                if (out == null || out.size != 8) {
                    publish(token,"Invalid samples or unavailable JNI. Export for diagnosis.",readOnly)
                    return@Runnable
                }
                val reasons = listOf("exploratory","invalid","unreliable sensor flag","rate too low","irregular timing",
                    "sample gap","repeated samples","short window","unstable fit")
                val code = out[0].toInt()
                val fit = if (code == 0) "50 Hz fit %.4f µT RMS · unverified, aliases possible".format(Locale.US,out[7])
                    else "50 Hz withheld — " + (reasons.getOrNull(code) ?: "unknown")
                val note = "%d samples · %.1f/s\nTotal median %.3f µT\nP99 jitter %.1f%% · worst gap %.2f×\n%s"
                    .format(Locale.US,count,out[1],out[2],out[3]*100,out[4],fit)
                publish(token,note,readOnly)
            }
            activeFinish = finish
            worker.postDelayed(finish,14250L)
        }
    }

    override fun onStart() {
        super.onStart()
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            val readings = mutableMapOf<Network,String>()
            private fun render() {
                if(callback !== this) return
                wifi.text = when(readings.size) {
                    0 -> "Wi-Fi unavailable or no update."
                    1 -> readings.values.first()
                    else -> "Several Wi-Fi links. Comparison withheld."
                }
            }
            override fun onCapabilitiesChanged(n: Network,caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiInfo
                val ts = SystemClock.elapsedRealtime()/1000
                readings[n] = if (info == null) "Wi-Fi details unavailable." else {
                    val sig = info.rssi.takeIf { it in -126..-1 }?.toString() ?: "?"
                    val rx = info.rxLinkSpeedMbps.takeIf { it>0 }?.toString() ?: "?"
                    val freq = info.frequency.takeIf { it>0 }?.toString() ?: "?"
                    "Wi-Fi last callback at uptime ${ts}s\n$sig dBm · $freq MHz · Rx $rx Mbps\nNo interference or exposure determination."
                }
                render()
            }
            override fun onLost(n: Network) { readings.remove(n);render() }
        }
        wifi.text = "Wi-Fi unavailable or no callback yet."
        callback = cb
        try { connectivity.registerNetworkCallback(request,cb,ui) }
        catch (_: RuntimeException) {callback=null;wifi.text="Wi-Fi access unavailable."}
    }
    override fun onPause() {
        if (running) {
            ++generation
            running=false
            worker.post { cleanupWorker() }
            status.text="Visit cancelled when the screen lost focus."
            refresh()
        }
        super.onPause()
    }
    override fun onStop() {
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback=null
        super.onStop()
    }
    override fun onDestroy() {
        ++generation
        worker.post { cleanupWorker() }
        thread.quitSafely()
        super.onDestroy()
    }
    @Suppress("DEPRECATION")
    private fun chooseFile() {
        if (snapshot == null || writing) return
        writing=true
        refresh()
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type="text/csv"
                putExtra(Intent.EXTRA_TITLE,"fieldlab-magnetic.csv")
            },41)
        } catch (_: RuntimeException) { writing=false;refresh();status.text="No document picker available." }
    }
    @Deprecated("Small framework-only probe using the platform document picker")
    override fun onActivityResult(requestCode: Int,resultCode: Int,data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode!=41) return
        val uri=data?.data
        val raw=snapshot?.duplicate()?.order(ByteOrder.nativeOrder())
        if (uri==null || raw==null || resultCode!=RESULT_OK) {writing=false;refresh();return}
        val old=status.text.toString()
        worker.post {
            val ok=runCatching {
                requireNotNull(contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { out ->
                    out.write("t_ns,x_uT,y_uT,z_uT,accuracy\n")
                    while(raw.hasRemaining()){
                        val t=raw.long
                        val x=raw.float
                        val y=raw.float
                        val z=raw.float
                        val quality=raw.int
                        out.write("$t,$x,$y,$z,$quality\n")
                    }
                }
            }.isSuccess
            ui.post { if (!isDestroyed) { writing=false;refresh()
                status.text=old+if(ok)"\nCSV exported." else "\nExport failed. Discard any incomplete file."
            }}
        }
    }
}
