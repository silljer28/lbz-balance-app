package ca.silljer.lbzbalance

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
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
import ca.silljer.lbzbalance.core.ElmLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs by lazy { getSharedPreferences("lbz", Context.MODE_PRIVATE) }

    private lateinit var log: BalanceLog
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

    private var ble: BleTransport? = null
    private var reader: BalanceReader? = null
    private var pollJob: Job? = null
    private var lastT = 0L
    private val rawBuf = StringBuilder()
    private var showTraffic = false
    private var afterPermission: (() -> Unit)? = null

    private val intervals = longArrayOf(3_000, 10_000, 60_000)
    private val intervalLabels = arrayOf("Every 3 s", "Every 10 s", "Every 60 s")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log = BalanceLog(File(filesDir, "balance_log.csv"))
        buildUi()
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

    override fun onDestroy() {
        scope.cancel()
        ble?.close()
        super.onDestroy()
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
            setOnClickListener { if (pollJob?.isActive != true) withPermissions { chooseAdapter { } } }
        })
        side.addView(text("Close Car Scanner first: only one app can use the vLinker at a time.", 12f, Palette.DIM),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        traffic = text("", 11f, Palette.DIM).apply { typeface = Typeface.MONOSPACE; visibility = View.GONE }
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
        val addr = prefs.getString("addr", null)
        adapterInfo.text = if (addr == null) "None picked yet. Connect will look for it." else "$name ($addr)"
    }

    private fun addRaw(s: String) {
        rawBuf.append(s.replace('\r', '\n'))
        if (rawBuf.length > 6000) rawBuf.delete(0, rawBuf.length - 4000)
        if (showTraffic) traffic.text = rawBuf
    }

    // ---------- connecting ----------

    private fun withPermissions(then: () -> Unit) {
        val needed = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) then() else {
            afterPermission = then
            requestPermissions(missing.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val next = afterPermission
        afterPermission = null
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) next?.invoke()
        else setStatus("Bluetooth permission was not given. Allow Nearby devices for LBZ Balance in Android settings.", true)
    }

    private fun onConnectClicked() {
        if (pollJob?.isActive == true) return
        withPermissions {
            val addr = prefs.getString("addr", null)
            if (addr == null) chooseAdapter { startSession(it) } else startSession(addr)
        }
    }

    private fun chooseAdapter(then: (String) -> Unit) {
        val found = ArrayList<AdapterScanner.Found>()
        setStatus("Looking for Bluetooth adapters (6 seconds)...")
        connectBtn.isEnabled = false
        AdapterScanner(this).scan(6, { found.add(it) }) { err ->
            connectBtn.isEnabled = true
            val list = found.sortedByDescending { it.name.contains("vlink", true) || it.name.contains("v-link", true) }
            if (err != null) {
                setStatus(err, true)
            } else if (list.isEmpty()) {
                setStatus("No Bluetooth adapters found. Is the vLinker plugged in, and Car Scanner closed?", true)
            } else {
                setStatus("Pick your adapter.")
                AlertDialog.Builder(this)
                    .setTitle("Pick your adapter")
                    .setItems(list.map { it.name + "   " + it.address }.toTypedArray()) { _, i ->
                        prefs.edit().putString("addr", list[i].address).putString("name", list[i].name).apply()
                        refreshAdapterInfo()
                        setStatus("Saved " + list[i].name + ". Connect will use it from now on.")
                        then(list[i].address)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun startSession(address: String) {
        if (pollJob?.isActive == true) return
        connectBtn.isEnabled = false
        val transport = BleTransport(this)
        ble = transport
        transport.onDisconnected = {
            runOnUiThread {
                if (pollJob?.isActive == true) {
                    pollJob?.cancel()
                    afterStop("Bluetooth link dropped. Tap Connect to reconnect.", true)
                }
            }
        }
        pollJob = scope.launch {
            try {
                setStatus("Connecting to " + (prefs.getString("name", null) ?: "the adapter") + "...")
                transport.connect(address)
                val r = BalanceReader(ElmLink(transport) { s -> runOnUiThread { addRaw(s) } })
                reader = r
                setStatus("Setting up the adapter...")
                r.setup()
                setStatus("Defining the balance rate packets...")
                r.define()
                stopBtn.isEnabled = true
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                var fails = 0
                while (isActive) {
                    try {
                        val v = r.sample()
                        if (v != null) {
                            val now = System.currentTimeMillis()
                            val jumps = log.add(now, v)
                            showReading(v, now)
                            if (jumps.isNotEmpty()) refreshJumps()
                            refreshLogInfo()
                            fails = 0
                            setStatus("Reading every " + interval() / 1000 + " s.")
                        } else {
                            fails++
                            setStatus("No complete reading ($fails in a row). Is the engine running?", true)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fails++
                        setStatus((e.message ?: "Reading failed") + " ($fails in a row)", true)
                    }
                    if (fails >= 5) {
                        transport.close()
                        afterStop("Stopped after 5 failed readings. Tap Connect to try again.", true)
                        return@launch
                    }
                    delay(interval())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                transport.close()
                afterStop(e.message ?: "Could not connect", true)
            }
        }
    }

    /** Stop reading, put the adapter back to its defaults for other apps, and let go of Bluetooth. */
    private fun onStopClicked() {
        val job = pollJob ?: return
        stopBtn.isEnabled = false
        scope.launch {
            job.cancelAndJoin()
            try {
                reader?.restore()
            } catch (_: Exception) {
            }
            ble?.close()
            afterStop("Stopped. The adapter is back to its defaults.", false)
        }
    }

    private fun afterStop(msg: String, error: Boolean) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        connectBtn.isEnabled = true
        stopBtn.isEnabled = false
        setStatus(msg, error)
    }

    // ---------- log ----------

    private fun exportCsv() {
        if (log.rows.isEmpty()) {
            toast("The log is empty.")
            return
        }
        val name = "lbz_balance_" + log.stamp(System.currentTimeMillis()).replace("-", "").replace(":", "").replace(" ", "_") + ".csv"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("could not create the file")
                val out = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("could not open the file")
                out.use { it.write(log.csv().toByteArray()) }
                toast("Saved to Download/$name")
            } else {
                val f = File(getExternalFilesDir(null) ?: filesDir, name)
                f.writeText(log.csv())
                toast("Saved to " + f.absolutePath)
            }
        } catch (e: Exception) {
            toast("Export failed: " + e.message)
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
