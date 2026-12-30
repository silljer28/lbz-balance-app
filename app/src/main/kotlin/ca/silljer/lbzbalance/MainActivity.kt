package ca.silljer.lbzbalance

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import ca.silljer.lbzbalance.core.BalanceLog
import ca.silljer.lbzbalance.core.BalanceReader
import ca.silljer.lbzbalance.core.ElmException
import ca.silljer.lbzbalance.core.ElmLink
import ca.silljer.lbzbalance.core.RunListener
import ca.silljer.lbzbalance.core.TraceLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs by lazy { getSharedPreferences("lbz", Context.MODE_PRIVATE) }

    private lateinit var log: BalanceLog
    private lateinit var trace: TraceLog
    private lateinit var engine: EngineView
    private lateinit var status: TextView
    private lateinit var meta: TextView
    private lateinit var jumpsText: TextView
    private lateinit var logInfo: TextView
    private lateinit var adapterInfo: TextView
    private lateinit var traffic: TextView
    private lateinit var connectBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var every: Spinner

    /** The run from Connect until the adapter has been let go of again. */
    private var session: Job? = null
    private var search: Job? = null
    private var lastT = 0L
    private val rawBuf = StringBuilder()
    private var showTraffic = false
    private var afterPermission: ((Boolean) -> Unit)? = null

    private val intervals = longArrayOf(3_000, 10_000, 60_000)
    private val intervalLabels = arrayOf("Every 3 s", "Every 10 s", "Every 60 s")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log = BalanceLog(File(filesDir, "balance_log.csv"))
        trace = TraceLog(File(filesDir, "trace.txt"))
        buildUi()
        note(aboutThisDevice())
        log.rows.lastOrNull()?.let { showReading(it.v, it.t) }
        refreshJumps()
        refreshLogInfo()
        refreshAdapterInfo()
        // Fade the tiles when the last reading is old.
        scope.launch {
            while (isActive) {
                val stale = lastT != 0L && System.currentTimeMillis() - lastT > maxOf(3 * interval(), 15_000L)
                engine.alpha = if (stale) 0.45f else 1f
                delay(2_000)
            }
        }
    }

    /** Cancelling the session is enough: it still puts the adapter back and lets go of Bluetooth on its way out. */
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** The version numbers here come from Android itself. Head units can show a made up one on their settings screen. */
    private fun aboutThisDevice(): String {
        val app = packageManager.getPackageInfo(packageName, 0).versionName
        val le = packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        return "LBZ Balance $app started. Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
            "${Build.MANUFACTURER} ${Build.MODEL}, build ${Build.DISPLAY}, Bluetooth LE ${if (le) "yes" else "no"}"
    }

    // ---------- screen ----------

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun text(s: String, sp: Float, color: Int = Palette.INK, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(s: String, tint: Int? = null, ink: Int = Palette.INK) = Button(this).apply {
        text = s
        isAllCaps = false
        textSize = 16f
        setTextColor(ink)
        if (tint != null) backgroundTintList = ColorStateList.valueOf(tint)
        minHeight = dp(48)
    }

    private fun buildUi() {
        window.statusBarColor = Palette.BG
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(text("LBZ balance rates", 22f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        every = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, intervalLabels).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(prefs.getInt("every", 0).coerceIn(0, intervals.size - 1))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    prefs.edit().putInt("every", position).apply()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        top.addView(every)
        connectBtn = button("Connect", Palette.OK, 0xFF06121C.toInt()).apply { setOnClickListener { onConnectClicked() } }
        stopBtn = button("Stop", Palette.BAD).apply { isEnabled = false; setOnClickListener { onStopClicked() } }
        top.addView(connectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        top.addView(stopBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        root.addView(top)

        status = text("Truck idling in park, then tap Connect.", 15f, Palette.DIM)
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val metrics = resources.displayMetrics
        val landscape = metrics.widthPixels >= metrics.heightPixels
        val body = LinearLayout(this).apply { orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }

        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        engine = EngineView(this)
        left.addView(engine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        meta = text("No readings yet.", 13f, Palette.DIM)
        left.addView(meta)
        left.addView(text("Within 2 mm³ is normal, 2 to 4 is worth watching, beyond 4 is outside GM's spec. Positive means the ECM is adding fuel to that cylinder.", 12f, Palette.DIM))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sideScroll = ScrollView(this).apply { addView(side) }

        side.addView(text("Jumps of 2 mm³ or more", 17f, bold = true))
        jumpsText = text("None yet.", 15f)
        side.addView(jumpsText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        side.addView(text("Log", 17f, bold = true))
        logInfo = text("Empty.", 14f, Palette.DIM)
        side.addView(logInfo)
        val logRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        logRow.addView(button("Export CSV").apply { setOnClickListener { exportCsv() } })
        logRow.addView(button("Clear log").apply { setOnClickListener { confirmClear() } },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        side.addView(logRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        side.addView(text("Adapter", 17f, bold = true))
        adapterInfo = text("None picked yet.", 14f, Palette.DIM)
        side.addView(adapterInfo)
        side.addView(button("Choose adapter").apply {
            setOnClickListener { if (!busy()) withBluetooth { chooseAdapter { } } }
        })
        side.addView(text("Close Car Scanner first: only one app can use the vLinker at a time.", 12f, Palette.DIM),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        traffic = text("", 11f, Palette.DIM).apply { typeface = Typeface.MONOSPACE; visibility = View.GONE }
        side.addView(button("Export trace").apply { setOnClickListener { exportTrace() } })
        side.addView(button("Show adapter traffic").apply {
            setOnClickListener {
                showTraffic = !showTraffic
                traffic.visibility = if (showTraffic) View.VISIBLE else View.GONE
                text = if (showTraffic) "Hide adapter traffic" else "Show adapter traffic"
                if (showTraffic) traffic.text = rawBuf
            }
        })
        side.addView(traffic)

        if (landscape) {
            body.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3f))
            body.addView(sideScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f).apply { marginStart = dp(16) })
        } else {
            body.addView(left, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f))
            body.addView(sideScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f).apply { topMargin = dp(12) })
        }
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun setStatus(msg: String, error: Boolean = false) {
        if (msg != status.text.toString()) note("Status: $msg")
        status.text = msg
        status.setTextColor(if (error) Palette.BAD else Palette.DIM)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun interval(): Long = intervals[every.selectedItemPosition.coerceIn(0, intervals.size - 1)]

    private fun showReading(v: DoubleArray, t: Long) {
        engine.values = v
        engine.history = log.rows.takeLast(60).map { it.v }
        engine.invalidate()
        lastT = t
        meta.text = "Last reading " + log.stamp(t).substring(11) + ". Sum of all 8: " + signed(v.sum()) + " (should sit near zero)."
    }

    private fun refreshJumps() {
        val list = log.jumps.takeLast(50).reversed()
        jumpsText.text = if (list.isEmpty()) "None yet." else list.joinToString("\n") {
            log.stamp(it.t).substring(5, 16) + "   Cyl " + it.cyl + "   " + signed(it.from) + " to " + signed(it.to)
        }
    }

    private fun refreshLogInfo() {
        val r = log.rows
        logInfo.text = if (r.isEmpty()) "Empty." else
            "${r.size} readings, " + log.stamp(r.first().t) + " to " + log.stamp(r.last().t).substring(11) + "."
    }

    private fun refreshAdapterInfo() {
        val name = prefs.getString("name", null)
        adapterInfo.text = if (name == null) "None picked yet. Connect will look for it." else name
    }

    /** Puts an app event in the trace. Safe to call from any thread. */
    private fun note(text: String) = showTrace(trace.event(text))

    private fun showTrace(line: String) = runOnUiThread {
        rawBuf.append(line).append('\n')
        if (rawBuf.length > 6000) rawBuf.delete(0, rawBuf.length - 4000)
        if (showTraffic) traffic.text = rawBuf
    }

    // ---------- connecting ----------

    /** True until the last run or search has fully finished, including putting the adapter back after a Stop. */
    private fun busy() = session?.isCompleted == false || search?.isCompleted == false

    private fun withPermissions(needed: List<String>, then: (Boolean) -> Unit) {
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) then(true) else {
            afterPermission = then
            requestPermissions(missing.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val next = afterPermission
        afterPermission = null
        next?.invoke(grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED })
    }

    /** Android 11 and older treat a Bluetooth scan as a way to find your location, so they ask for that instead. */
    private fun withBluetooth(then: () -> Unit) {
        val nearby = Build.VERSION.SDK_INT >= 31
        val needed = if (nearby) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        withPermissions(needed) { granted ->
            when {
                !granted -> setStatus("Bluetooth permission was not given. Allow ${if (nearby) "Nearby devices" else "Location"} for LBZ Balance in Android settings.", true)
                !nearby && !locationOn() -> setStatus("Turn on Location in Android settings. This Android version hides Bluetooth devices from apps while it is off.", true)
                else -> then()
            }
        }
    }

    private fun locationOn(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    private fun onConnectClicked() {
        if (busy()) return
        withBluetooth {
            val name = prefs.getString("name", null)
            if (name == null) chooseAdapter { startSession(it.name, it) } else startSession(name, null)
        }
    }

    private fun chooseAdapter(then: (AdapterScanner.Found) -> Unit) {
        if (busy()) return
        connectBtn.isEnabled = false
        setStatus("Looking for Bluetooth adapters (6 seconds)...")
        search = scope.launch {
            val found = try {
                AdapterScanner(applicationContext).scan(6_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connectBtn.isEnabled = true
                setStatus(e.message ?: "Bluetooth scan failed", true)
                return@launch
            }
            connectBtn.isEnabled = true
            val list = found.sortedByDescending { it.name.contains("vlink", true) || it.name.contains("v-link", true) }
            if (list.isEmpty()) {
                setStatus("No Bluetooth adapters found. Is the vLinker plugged in, and Car Scanner closed?", true)
                return@launch
            }
            setStatus("Pick your adapter.")
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Pick your adapter")
                .setItems(list.map { it.name + "   " + it.device.address }.toTypedArray()) { _, i ->
                    prefs.edit().putString("name", list[i].name).apply()
                    refreshAdapterInfo()
                    setStatus("Saved " + list[i].name + ". Connect will use it from now on.")
                    then(list[i])
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /**
     * The saved adapter, found by name with a fresh scan. The vLinker MC+ takes a new Bluetooth address each time
     * it is powered up, so a saved address would stop working once it had been unplugged.
     */
    private suspend fun findAdapter(name: String): AdapterScanner.Found {
        val found = AdapterScanner(applicationContext).scan(10_000) { it.name == name }
        return found.firstOrNull { it.name == name }
            ?: throw ElmException("Could not find $name. Is it plugged in, and is Car Scanner closed? To use a different adapter, tap Choose adapter.")
    }

    /** Finds the adapter unless it was [picked] just now, connects, and reads until something ends the run. */
    private fun startSession(name: String, picked: AdapterScanner.Found?) {
        if (busy()) return
        connectBtn.isEnabled = false
        stopBtn.isEnabled = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        session = scope.launch {
            val transport = BleTransport(applicationContext) { note(it) }
            var end = "Stopped."
            var error = false
            var putBack: Boolean? = null // null until there is something to put back
            var dropped = false
            val run = coroutineContext.job
            transport.onDisconnected = {
                runOnUiThread {
                    dropped = true
                    run.cancel()
                }
            }
            try {
                setStatus("Looking for $name...")
                val adapter = picked ?: findAdapter(name)
                setStatus("Connecting to $name...")
                transport.connect(adapter.device)
                putBack = false
                val link = ElmLink(transport) { direction, text -> showTrace(trace.traffic(direction, text)) }
                BalanceReader(link).readUntilStopped(object : RunListener {
                    override fun interval() = this@MainActivity.interval()
                    override fun status(message: String, error: Boolean) = setStatus(message, error)
                    override fun reading(v: DoubleArray) = onReading(v)
                    override fun finished(adapterReset: Boolean) { putBack = adapterReset }
                })
            } catch (e: CancellationException) {
                if (dropped) {
                    end = "Bluetooth link dropped. Tap Connect to reconnect."
                    error = true
                }
                throw e
            } catch (e: Exception) {
                end = e.message ?: "Could not connect"
                error = true
            } finally {
                transport.close()
                onSessionEnded(end, error, putBack)
            }
        }
    }

    private fun onReading(v: DoubleArray) {
        val now = System.currentTimeMillis()
        val jumps = log.add(now, v)
        showReading(v, now)
        if (jumps.isNotEmpty()) refreshJumps()
        refreshLogInfo()
    }

    /** The session does the tidying up itself: puts the adapter back to its defaults, then lets go of Bluetooth. */
    private fun onStopClicked() {
        stopBtn.isEnabled = false
        setStatus("Stopping...")
        session?.cancel()
    }

    private fun onSessionEnded(msg: String, error: Boolean, adapterReset: Boolean?) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        connectBtn.isEnabled = true
        stopBtn.isEnabled = false
        setStatus(
            msg.trimEnd('.') + "." + when (adapterReset) {
                null -> ""
                true -> " The adapter is back to its defaults."
                false -> " The adapter did not confirm its reset. Before using Car Scanner, tap Connect then Stop, or unplug the vLinker and plug it back in."
            },
            error || adapterReset == false,
        )
    }

    // ---------- log ----------

    private fun exportCsv() {
        if (log.rows.isEmpty()) {
            toast("The log is empty.")
            return
        }
        export("lbz_balance_" + fileStamp() + ".csv", "text/csv", log.csv())
    }

    private fun exportTrace() = export("lbz_trace_" + fileStamp() + ".txt", "text/plain", trace.text())

    private fun fileStamp() = log.stamp(System.currentTimeMillis()).replace("-", "").replace(":", "").replace(" ", "_")

    /** Saves to the Download folder. Android 9 and older need permission for that. */
    private fun export(name: String, mime: String, content: String) {
        val needed = if (Build.VERSION.SDK_INT >= 29) emptyList() else listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        withPermissions(needed) { granted ->
            if (!granted) {
                toast("Storage permission was not given, so nothing was saved.")
                return@withPermissions
            }
            scope.launch {
                val result = try {
                    withContext(Dispatchers.IO) { writeDownload(name, mime, content.toByteArray()) }
                    "Saved to Download/$name"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "Export failed: " + e.message
                }
                toast(result)
            }
        }
    }

    private fun writeDownload(name: String, mime: String, bytes: ByteArray) {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("could not create the file")
            val out = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("could not open the file")
            out.use { it.write(bytes) }
        } else {
            @Suppress("DEPRECATION")
            val folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            folder.mkdirs()
            File(folder, name).writeBytes(bytes)
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("Clear the log?")
            .setMessage("This deletes all " + log.rows.size + " readings and the jump list. Export first if you want to keep them.")
            .setPositiveButton("Clear") { _, _ ->
                log.clear()
                refreshJumps()
                refreshLogInfo()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
