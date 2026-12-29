package com.rishaan.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.rishaan.jarvis.obd.BleTransport
import com.rishaan.jarvis.obd.ClassicTransport
import com.rishaan.jarvis.obd.Dtc
import com.rishaan.jarvis.obd.Elm327
import com.rishaan.jarvis.obd.ModuleException
import com.rishaan.jarvis.obd.ModuleResult
import com.rishaan.jarvis.obd.ObdTransport
import com.rishaan.jarvis.obd.Pids
import com.rishaan.jarvis.obd.VwModule
import com.rishaan.jarvis.obd.VwScanner
import com.rishaan.jarvis.ui.ArcReactorView
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/** Shown in shared logs so I know which build produced them. */
private object BuildConfigInfo {
    const val VERSION = "1.2"
}

@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity(), Jarvis.Listener {

    companion object {
        /** Change this to your name. */
        const val OWNER = "Rishaan"

        private const val REQ_PERMS = 1
        private const val REQ_BT_ON = 2
        private const val REQ_VOICE = 3
        private const val ALERT_COOLDOWN_MS = 120_000L
    }

    private class Gauge(val key: String, val label: String, val unit: String, val decimals: Int)

    private val gauges = listOf(
        Gauge("rpm", "RPM", "rpm", 0),
        Gauge("speed", "SPEED", "km/h", 0),
        Gauge("coolant", "COOLANT", "°C", 0),
        Gauge("oil", "OIL TEMP", "°C", 0),
        Gauge("boost", "BOOST", "bar", 2),
        Gauge("battery", "BATTERY", "V", 1),
        Gauge("load", "LOAD", "%", 0),
        Gauge("runtime", "ENGINE ON", "min", 1),
        Gauge("iat", "INTAKE AIR", "°C", 0),
        Gauge("rail", "FUEL RAIL", "bar", 0),
        Gauge("maf", "AIRFLOW", "g/s", 1),
        Gauge("egr", "EGR", "%", 0)
    )

    private lateinit var jarvis: Jarvis
    private lateinit var reactor: ArcReactorView
    private lateinit var statusText: TextView
    private lateinit var connectBtn: Button
    private lateinit var logText: TextView
    private val tiles = HashMap<String, TextView>()

    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val tasks = ConcurrentLinkedQueue<(Elm327) -> Unit>()
    private val state = CarState()
    private val lastAlert = HashMap<String, Long>()   // worker thread only
    private val logLines = ArrayDeque<String>()

    @Volatile private var running = false     // a session is active (connecting or connected)
    @Volatile private var connected = false   // talking to the car
    @Volatile private var transport: ObdTransport? = null

    private var onlineText = ""
    private var lastScanLog = ""
    private var afterPermission: (() -> Unit)? = null
    private var afterBtOn: (() -> Unit)? = null

    private val recorder by lazy { MarkRecorder(File(filesDir, "marks.txt")) }
    private val prefs by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }
    private val btAdapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        reactor = findViewById(R.id.reactor)
        statusText = findViewById(R.id.statusText)
        connectBtn = findViewById(R.id.connectBtn)
        logText = findViewById(R.id.logText)
        buildTiles(findViewById(R.id.gaugeGrid))

        jarvis = Jarvis(this, this)

        reactor.setOnClickListener { listen() }
        connectBtn.setOnClickListener { onConnectClicked() }
        connectBtn.setOnLongClickListener {
            if (!running) withBluetooth { pickDevice() }
            true
        }
        findViewById<Button>(R.id.fullScanBtn).setOnClickListener { fullScan(speak = false) }
        findViewById<Button>(R.id.scanBtn).setOnClickListener { scanFaults(speak = false) }
        findViewById<Button>(R.id.clearBtn).setOnClickListener { confirmClear() }
        findViewById<Button>(R.id.markBtn).setOnClickListener { markNow() }
        findViewById<Button>(R.id.marksBtn).setOnClickListener { showMarks() }
        findViewById<Button>(R.id.allDataBtn).setOnClickListener { showAllData() }

        setStatus("Offline • tap CONNECT (long-press to choose adapter)")
        addLog("Jarvis ready. Plug in the adapter and switch the ignition ON.")
        handler.postDelayed({ jarvis.say("${greeting()} Jarvis online.") }, 600)
    }

    override fun onDestroy() {
        running = false
        connected = false
        try {
            transport?.close()
        } catch (ignored: Exception) {
        }
        io.shutdownNow()
        jarvis.shutdown()
        super.onDestroy()
    }

    override fun onSpeakingChanged(speaking: Boolean) {
        runOnUiThread { reactor.active = speaking }
    }

    // ------------------------------------------------------------------ UI helpers

    private fun buildTiles(grid: GridLayout) {
        val dp = resources.displayMetrics.density
        for (g in gauges) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.tile_bg)
                setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            }
            box.addView(TextView(this).apply {
                text = g.label
                setTextColor(getColor(R.color.dim))
                textSize = 10f
                letterSpacing = 0.1f
            })
            val value = TextView(this).apply {
                text = "--"
                setTextColor(getColor(R.color.cyan))
                textSize = 22f
                typeface = Typeface.MONOSPACE
            }
            box.addView(value)
            box.addView(TextView(this).apply {
                text = g.unit
                setTextColor(getColor(R.color.dim))
                textSize = 10f
            })
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            ).apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                val m = (4 * dp).toInt()
                setMargins(m, m, m, m)
            }
            grid.addView(box, lp)
            tiles[g.key] = value
        }
    }

    private fun refreshTiles() {
        for (g in gauges) {
            val tv = tiles[g.key] ?: continue
            val v = state[g.key]
            tv.text = if (v == null) "--" else VoiceCommands.fmt(v, g.decimals)
            tv.setTextColor(getColor(if (isWarning(g.key, v)) R.color.red else R.color.cyan))
        }
    }

    private fun isWarning(key: String, v: Double?): Boolean {
        if (v == null) return false
        return when (key) {
            "coolant" -> v >= 105
            "oil" -> v >= 130
            "battery" -> if (state.running) v < 13.0 || v > 15.0 else v < 12.0
            else -> false
        }
    }

    private fun setStatus(s: String) {
        statusText.text = s
    }

    private fun status(s: String) = runOnUiThread { setStatus(s) }

    private fun addLog(s: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logLines.addLast("$time  $s")
        while (logLines.size > 40) logLines.removeFirst()
        logText.text = logLines.reversed().joinToString("\n")
    }

    /** Jarvis says something and it's written to the log. Main thread only. */
    private fun reply(text: String, queue: Boolean = false) {
        addLog("Jarvis: $text")
        jarvis.say(text, queue)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun dialog(title: String, msg: String) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun greeting(): String {
        val part = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        return "$part, $OWNER."
    }

    // ------------------------------------------------------------------ permissions & Bluetooth

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun withBluetooth(action: () -> Unit) {
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            afterPermission = { withBluetooth(action) }
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
            return
        }
        val a = btAdapter
        if (a == null) {
            toast("This phone has no Bluetooth.")
            return
        }
        if (!a.isEnabled) {
            afterBtOn = action
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ON)
            return
        }
        action()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val next = afterPermission
        afterPermission = null
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            next?.invoke()
        } else {
            toast("Jarvis needs the Bluetooth permission to talk to your car.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_BT_ON -> {
                val next = afterBtOn
                afterBtOn = null
                if (resultCode == RESULT_OK) next?.invoke()
            }
            REQ_VOICE -> {
                if (resultCode != RESULT_OK) return
                val heard = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
                addLog("You: $heard")
                respond(heard)
            }
        }
    }

    // ------------------------------------------------------------------ choosing the adapter

    private class Found(val name: String, val device: BluetoothDevice, val fromBleScan: Boolean)

    private fun pickDevice() {
        val a = btAdapter ?: return
        val found = LinkedHashMap<String, Found>()
        a.bondedDevices?.forEach { d -> found[d.address] = Found(d.name ?: "Unknown", d, false) }

        val scanner = a.bluetoothLeScanner
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                val n = result.scanRecord?.deviceName ?: d.name ?: return
                if (!found.containsKey(d.address)) found[d.address] = Found(n, d, true)
            }
        }
        setStatus("Searching for OBD adapters…")
        try {
            scanner?.startScan(cb)
        } catch (e: Exception) {
            addLog("Bluetooth LE scan unavailable: ${e.message}")
        }
        handler.postDelayed({
            try {
                scanner?.stopScan(cb)
            } catch (ignored: Exception) {
            }
            showPicker(found.values.toList())
        }, 6000)
    }

    private fun showPicker(list: List<Found>) {
        setStatus("Offline • tap CONNECT")
        if (list.isEmpty()) {
            dialog(
                "No adapter found",
                "• Plug the adapter into the OBD port (under the dashboard, driver's side, near the fuse box).\n" +
                    "• Switch the ignition ON.\n" +
                    "• Pair it first in Android Settings → Bluetooth: iCar Pro 2S shows as \"Android-Vlink\", PIN 1234.\n" +
                    "• Then come back and tap CONNECT again."
            )
            return
        }
        val obdWords = listOf("obd", "link", "vgate", "icar", "elm", "car", "scan", "ios")
        val sorted = list.sortedBy { f ->
            val n = f.name.lowercase(Locale.ROOT)
            when {
                n.contains("android-vlink") && !f.fromBleScan -> 0 // iCar Pro 2S, paired: best choice on Android
                obdWords.any { n.contains(it) } -> 1
                else -> 2
            }
        }
        val labels = sorted.map { "${it.name}\n${it.device.address}  •  ${if (it.fromBleScan) "BLE" else "paired"}" }
            .toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Choose your OBD adapter")
            .setItems(labels) { _, which ->
                val f = sorted[which]
                val edit = prefs.edit().putString("addr", f.device.address).putString("name", f.name)
                if (f.fromBleScan) edit.putString("type_${f.device.address}", "ble")
                edit.apply()
                startSession(f.device, f.name)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ session

    private fun onConnectClicked() {
        if (running) {
            disconnect()
            return
        }
        withBluetooth {
            val addr = prefs.getString("addr", null)
            val a = btAdapter
            if (addr != null && a != null) {
                startSession(a.getRemoteDevice(addr), prefs.getString("name", null) ?: "adapter")
            } else {
                pickDevice()
            }
        }
    }

    private fun disconnect() {
        running = false
        setStatus("Disconnecting…")
        // Closing the link makes the background thread's next read fail, which ends the session.
        try {
            transport?.close()
        } catch (ignored: Exception) {
        }
    }

    private fun startSession(device: BluetoothDevice, name: String) {
        if (running) return
        running = true
        tasks.clear()
        state.clear()
        connectBtn.text = "DISCONNECT"
        setStatus("Connecting to $name…")
        addLog("Connecting to $name (${device.address})")
        io.execute { session(device) }
    }

    /** Runs on the background thread for as long as we're connected. */
    private fun session(device: BluetoothDevice) {
        var t: ObdTransport? = null
        try {
            t = openTransport(device)
            status("Linked • waking the car's computer…")
            val elm = Elm327(t)
            elm.initialise()
            if (!running) return
            connected = true
            runOnUiThread {
                reactor.connected = true
                onlineText = "ONLINE • ${elm.protocolName()} • ${elm.version}"
                setStatus(onlineText)
                reply("Connected to your Polo. Monitoring all systems.")
            }

            var cycle = 0
            while (running) {
                while (true) {
                    val task = tasks.poll() ?: break
                    try {
                        task(elm)
                    } catch (e: IOException) {
                        throw e
                    } catch (e: Exception) {
                        runOnUiThread { addLog("Task failed: ${e.message}") }
                    }
                }
                pollFast(elm)
                if (cycle % 5 == 0) pollSlow(elm)
                recorder.addSample(state.values)
                val saved = recorder.finishDue()
                if (saved.isNotEmpty()) runOnUiThread { saved.forEach { reply(it, queue = true) } }
                runOnUiThread { refreshTiles() }
                checkAlerts()
                cycle++
            }
        } catch (e: Exception) {
            val wasConnected = connected
            val userStopped = !running
            runOnUiThread {
                addLog("Stopped: ${e.message}")
                if (!userStopped) {
                    reply(
                        if (wasConnected) "I've lost the connection to the car."
                        else "I couldn't connect. ${e.message ?: ""}"
                    )
                }
            }
        } finally {
            val saved = recorder.flush()
            if (saved.isNotEmpty()) runOnUiThread { saved.forEach { addLog(it) } }
            connected = false
            running = false
            tasks.clear()
            try {
                t?.close()
            } catch (ignored: Exception) {
            }
            transport = null
            runOnUiThread {
                reactor.connected = false
                connectBtn.text = getString(R.string.connect)
                setStatus("Offline • tap CONNECT (long-press to choose adapter)")
            }
        }
    }

    /** Classic Bluetooth for the iCar Pro BT 3.0, Bluetooth LE for the iCar Pro 2S. Remembers what worked. */
    private fun openTransport(device: BluetoothDevice): ObdTransport {
        val key = "type_${device.address}"
        val order = when {
            prefs.getString(key, null) == "ble" -> listOf("ble", "classic")
            prefs.getString(key, null) == "classic" -> listOf("classic", "ble")
            device.type == BluetoothDevice.DEVICE_TYPE_LE -> listOf("ble")
            device.type == BluetoothDevice.DEVICE_TYPE_CLASSIC -> listOf("classic")
            else -> listOf("classic", "ble")
        }
        var last: Exception? = null
        for (kind in order) {
            if (!running) break
            status(if (kind == "ble") "Connecting over Bluetooth LE…" else "Connecting over Bluetooth…")
            val tr: ObdTransport = if (kind == "ble") BleTransport(this, device) else ClassicTransport(device)
            transport = tr
            try {
                tr.connect()
                prefs.edit().putString(key, kind).apply()
                return tr
            } catch (e: Exception) {
                last = e
                try {
                    tr.close()
                } catch (ignored: Exception) {
                }
            }
        }
        throw IOException(last?.message ?: "Connection cancelled", last)
    }

    private fun pollFast(elm: Elm327) {
        state.put("rpm", elm.query(Pids.RPM))
        state.put("speed", elm.query(Pids.SPEED))
        state.put("coolant", elm.query(Pids.COOLANT))
        state.put("load", elm.query(Pids.LOAD))
        elm.query(Pids.MAP)?.let { map ->
            val baro = state.baro ?: 100.0
            state.put("boost", max(0.0, (map - baro) / 100.0))
        }
    }

    private fun pollSlow(elm: Elm327) {
        elm.query(Pids.BARO)?.let { state.baro = it }
        state.put("iat", elm.query(Pids.IAT))
        state.put("maf", elm.query(Pids.MAF))
        state.put("rail", elm.query(Pids.RAIL))
        state.put("battery", elm.batteryVoltage())
        state.put("oil", elm.query(Pids.OIL))
        state.put("runtime", elm.query(Pids.RUNTIME))
        state.put("egr", elm.query(Pids.EGR_CMD))
        elm.readStatus()?.let { (mil, count) ->
            val was = state.mil
            state.mil = mil
            state.dtcCount = count
            if (mil && !was) {
                runOnUiThread {
                    reply(
                        "The check engine light is on. $count fault code${if (count == 1) "" else "s"} stored. " +
                            "Say 'any faults' for details.", queue = true
                    )
                }
            }
        }
    }

    private fun checkAlerts() {
        val now = SystemClock.elapsedRealtime()
        fun alert(key: String, msg: String) {
            val last = lastAlert[key]
            if (last != null && now - last < ALERT_COOLDOWN_MS) return
            lastAlert[key] = now
            runOnUiThread {
                addLog("⚠ $msg")
                jarvis.say("Warning. $msg", queue = true)
            }
        }
        state["coolant"]?.let { if (it >= 105) alert("hot", "Engine temperature is ${it.roundToInt()} degrees. Pull over safely.") }
        state["battery"]?.let { v ->
            val txt = VoiceCommands.fmt(v, 1)
            if (state.running && v < 13.0) alert("charge", "Charging voltage is low at $txt volts.")
            if (state.running && v > 15.0) alert("over", "Charging voltage is too high at $txt volts.")
            if (!state.running && v < 11.8) alert("batt", "Battery is low at $txt volts.")
        }
    }

    // ------------------------------------------------------------------ fault codes

    private fun scanFaults(speak: Boolean) {
        if (!connected) {
            toast("Connect to the car first.")
            return
        }
        addLog("Scanning engine fault codes…")
        tasks.add { elm ->
            val stored = elm.readStoredDtcs()
            val pending = elm.readPendingDtcs()
            state.dtcCount = stored.size
            runOnUiThread {
                val report = faultReport(stored, pending)
                addLog(report.replace("\n", " | "))
                dialog("Engine fault scan", report)
                if (speak) jarvis.say(spokenFaults(stored, pending), queue = true)
            }
        }
    }

    private fun faultReport(stored: List<String>, pending: List<String>): String {
        if (stored.isEmpty() && pending.isEmpty()) return "No engine fault codes. All clear ✔"
        val sb = StringBuilder()
        if (stored.isNotEmpty()) {
            sb.append("STORED (${stored.size})\n")
            stored.forEach { sb.append("$it — ${Dtc.describe(it)}\n") }
        }
        if (pending.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append("PENDING (${pending.size}) — seen once, not confirmed yet\n")
            pending.forEach { sb.append("$it — ${Dtc.describe(it)}\n") }
        }
        return sb.toString().trimEnd()
    }

    private fun spokenFaults(stored: List<String>, pending: List<String>): String {
        if (stored.isEmpty() && pending.isEmpty()) return "Scan complete. No engine fault codes. All clear."
        val all = stored + pending.filter { it !in stored }
        val sb = StringBuilder("I found ${all.size} fault code${if (all.size == 1) "" else "s"}. ")
        all.take(3).forEach { sb.append("${VoiceCommands.spell(it)}: ${Dtc.describe(it)}. ") }
        if (all.size > 3) sb.append("The rest are on screen.")
        return sb.toString()
    }

    private fun confirmClear() {
        if (!connected) {
            toast("Connect to the car first.")
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Clear fault codes?")
            .setMessage(
                "This erases the engine fault codes and turns off the check-engine light.\n\n" +
                    "Only do this after the problem is fixed, otherwise the light will come back.\n\n" +
                    "Engine OFF, ignition ON."
            )
            .setPositiveButton("Clear") { _, _ ->
                tasks.add { elm ->
                    val ok = elm.clearDtcs()
                    if (ok) {
                        state.mil = false
                        state.dtcCount = 0
                    }
                    runOnUiThread {
                        reply(if (ok) "Fault codes cleared." else "The car didn't accept the clear command. Make sure the engine is off.")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ full VW module scan

    private fun fullScan(speak: Boolean) {
        if (!connected) {
            toast("Connect to the car first.")
            return
        }
        addLog("Full VW scan started (${VwScanner.MODULES.size} modules). Keep the ignition ON.")
        tasks.add { elm ->
            elm.startLog()
            val results = try {
                VwScanner(elm).scanAll { i, total, m -> status("Scanning ${m.label} (${i + 1}/$total)…") }
            } catch (e: ModuleException) {
                lastScanLog = elm.stopLog()
                runOnUiThread {
                    setStatus(onlineText)
                    reply(e.message ?: "A full scan isn't possible on this car.")
                }
                return@add
            }
            val log = elm.stopLog()
            runOnUiThread {
                lastScanLog = log
                setStatus(onlineText)
                val found = results.filter { it.found }
                addLog("Full scan: ${found.size} modules found, ${found.sumOf { it.faults.size }} faults")
                showModuleReport(results)
                if (speak) jarvis.say(spokenModuleSummary(results), queue = true)
            }
        }
    }

    private fun showModuleReport(results: List<ModuleResult>) {
        val found = results.filter { it.found }
        val missing = results.filter { !it.found }
        val faulty = found.filter { it.faults.isNotEmpty() }
        val unread = found.count { it.error != null }
        val sb = StringBuilder()
        sb.append("${found.size} modules found • ${found.sumOf { it.faults.size }} faults")
        if (unread > 0) sb.append(" • $unread couldn't be read")
        sb.append("\n\n")
        for (r in found) {
            sb.append(r.module.label.uppercase(Locale.ROOT))
            if (r.faults.isEmpty() && r.error == null) sb.append("   ✔ OK")
            sb.append("\n   ").append(r.protocol)
            if (r.partNumber.isNotEmpty()) sb.append(" • ").append(r.partNumber)
            sb.append("\n")
            for (f in r.faults) sb.append("   ⚠ ${f.code}\n      ${f.description} (${f.detail})\n")
            r.error?.let { sb.append("   ? $it\n") }
            sb.append("\n")
        }
        if (missing.isNotEmpty()) {
            sb.append("Not found / not fitted: ").append(missing.joinToString(", ") { it.module.label })
        }
        val builder = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Full VW scan")
            .setMessage(sb.toString().trim())
            .setPositiveButton("OK", null)
        if (faulty.isNotEmpty()) {
            builder.setNeutralButton("Clear module faults") { _, _ -> confirmClearModules(faulty) }
        }
        builder.setNegativeButton("Share log") { _, _ -> shareScanLog(sb.toString()) }
        builder.show()
    }

    /** Sends the scan report and the raw adapter conversation to another app (WhatsApp, Claude, email...). */
    private fun shareScanLog(report: String) {
        val text = buildString {
            append("JARVIS full VW scan log\n")
            append("App ${BuildConfigInfo.VERSION}\n\n")
            append(report.trim())
            append("\n\n--- adapter conversation ---\n")
            append(lastScanLog.takeLast(200_000))
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Jarvis scan log")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(send, "Share scan log"))
        } catch (e: ActivityNotFoundException) {
            toast("No app available to share with.")
        }
    }

    private fun spokenModuleSummary(results: List<ModuleResult>): String {
        val found = results.filter { it.found }
        if (found.isEmpty()) {
            return "I couldn't reach the VW modules. Make sure the ignition is on and try the full scan again."
        }
        val faulty = found.filter { it.faults.isNotEmpty() }
        val unread = found.filter { it.error != null }
        if (faulty.isEmpty() && unread.isNotEmpty()) {
            return "Full scan complete. I found ${found.size} modules, but couldn't read the faults in " +
                unread.joinToString(", ") { it.module.name } + ". Try the scan again."
        }
        if (faulty.isEmpty()) {
            return "Full scan complete. ${found.size} modules checked and no faults stored. All systems nominal."
        }
        val total = faulty.sumOf { it.faults.size }
        return "Full scan complete. ${found.size} modules checked. I found $total fault${if (total == 1) "" else "s"} in " +
            faulty.joinToString(", ") { it.module.name } + ". The details are on screen."
    }

    private fun confirmClearModules(faulty: List<ModuleResult>) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Clear module faults?")
            .setMessage(
                "This erases the stored faults in:\n" +
                    faulty.joinToString("\n") { "• " + it.module.label } +
                    "\n\nOnly do this after the problem is fixed. If a fault is still there " +
                    "(for example an airbag connector), it will come back.\n\nEngine OFF, ignition ON."
            )
            .setPositiveButton("Clear") { _, _ ->
                addLog("Clearing module faults…")
                tasks.add { elm ->
                    val cleared = try {
                        VwScanner(elm).clear(faulty) { m -> status("Clearing ${m.label}…") }
                    } catch (e: ModuleException) {
                        emptyList<VwModule>()
                    }
                    runOnUiThread {
                        setStatus(onlineText)
                        reply(
                            if (cleared.isEmpty()) "No module accepted the clear command. Make sure the engine is off."
                            else "Cleared the faults in ${cleared.joinToString(", ") { it.name }}. Run a full scan to confirm."
                        )
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ MARK recorder & all data

    private fun markNow() {
        if (!connected) {
            toast("Connect to the car first, so Jarvis can record.")
            return
        }
        recorder.mark()
        reply("Marked. Recording the next 30 seconds.")
    }

    private fun showMarks() {
        val text = recorder.readSummaries()
        if (text.isEmpty()) {
            dialog(
                "Marks",
                "No marks yet.\n\nWhen the oil light (or any warning) comes on, tap ⚑ MARK or say \"Jarvis, mark\". " +
                    "Jarvis saves the 60 seconds before and 30 seconds after, so we can see what the car was doing."
            )
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Marks (${recorder.count()})")
            .setMessage(text)
            .setPositiveButton("OK", null)
            .setNeutralButton("Share") { _, _ -> shareText("Jarvis marks", recorder.readAll()) }
            .setNegativeButton("Delete all") { _, _ ->
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Delete all marks?")
                    .setMessage("Share them first if you want to keep them.")
                    .setPositiveButton("Delete") { _, _ ->
                        recorder.clear()
                        toast("Marks deleted.")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .show()
    }

    private fun showAllData() {
        if (!connected) {
            toast("Connect to the car first.")
            return
        }
        addLog("Reading all live data…")
        tasks.add { elm ->
            val lines = ArrayList<String>()
            var missing = 0
            elm.batteryVoltage()?.let { lines.add("Battery (at OBD port): ${VoiceCommands.fmt(it, 1)} V") }
            for (p in Pids.ALL) {
                if (elm.supportListKnown && !elm.isSupported(p.pid)) {
                    missing++
                    continue
                }
                val v = elm.query(p)
                if (v == null) {
                    missing++
                    continue
                }
                val unit = if (p.unit.isEmpty()) "" else " " + p.unit
                lines.add("${p.name}: ${VoiceCommands.fmt(v, p.decimals)}$unit")
            }
            runOnUiThread {
                val msg = lines.joinToString("\n") +
                    "\n\n$missing other standard readings aren't reported by your engine."
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("All live data")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Refresh") { _, _ -> showAllData() }
                    .setNegativeButton("Share") { _, _ -> shareText("Jarvis live data", msg) }
                    .show()
            }
        }
    }

    private fun shareText(subject: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text.takeLast(300_000))
        }
        try {
            startActivity(Intent.createChooser(send, "Share"))
        } catch (e: ActivityNotFoundException) {
            toast("No app available to share with.")
        }
    }

    // ------------------------------------------------------------------ voice

    private fun listen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Yes, $OWNER?")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try {
            startActivityForResult(i, REQ_VOICE)
        } catch (e: ActivityNotFoundException) {
            toast("Voice input needs the Google app. Install or enable it, then try again.")
        }
    }

    private fun respond(text: String) {
        val cmd = VoiceCommands.interpret(text)
        val offlineOk = cmd == VoiceCommand.GREETING || cmd == VoiceCommand.TIME ||
            cmd == VoiceCommand.HELP || cmd == VoiceCommand.UNKNOWN
        if (!offlineOk && !connected) {
            reply("I'm not connected to your Polo yet. Tap connect and I'll take a look.")
            return
        }
        when (cmd) {
            VoiceCommand.MARK -> markNow()
            VoiceCommand.FULL_SCAN -> {
                reply("Starting a full scan of every module. This takes about a minute.")
                fullScan(speak = true)
            }
            VoiceCommand.FAULTS -> {
                reply("Running a fault scan now.")
                scanFaults(speak = true)
            }
            VoiceCommand.CLEAR -> reply("For safety, please use the Clear faults button on screen, with the engine off.")
            else -> reply(VoiceCommands.answer(cmd, state, OWNER))
        }
    }
}
