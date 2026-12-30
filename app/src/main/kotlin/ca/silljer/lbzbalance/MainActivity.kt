package ca.silljer.lbzbalance

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.location.LocationManager
import android.net.Uri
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
import ca.silljer.lbzbalance.core.Engine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Shows what the [Recorder] holds and passes on taps. Reading carries on without it. */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recorder by lazy { (application as LbzApp).recorder }

    private lateinit var engine: EngineView
    private lateinit var status: TextView
    private lateinit var engineInfo: TextView
    private lateinit var meta: TextView
    private lateinit var jumpsText: TextView
    private lateinit var logInfo: TextView
    private lateinit var adapterInfo: TextView
    private lateinit var traffic: TextView
    private lateinit var connectBtn: Button
    private lateinit var stopBtn: Button

    /** A scan to choose an adapter. */
    private var search: Job? = null
    private var showTraffic = false
    private var afterPermission: ((Boolean) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        // Fade the tiles when the last reading is old.
        scope.launch {
            while (isActive) {
                val last = recorder.log.rows.lastOrNull()?.t
                val stale = last != null && System.currentTimeMillis() - last > maxOf(3 * recorder.intervalMs, 15_000L)
                engine.alpha = if (stale) 0.45f else 1f
                delay(2_000)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        recorder.onChange = ::render
        recorder.onTrace = ::renderTrace
        render()
        renderTrace()
    }

    override fun onStop() {
        recorder.onChange = null
        recorder.onTrace = null
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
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
        setTextColor(whenOff(Palette.DIM, ink))
        if (tint != null) backgroundTintList = whenOff(Palette.LINE, tint)
        minHeight = dp(48)
    }

    /** A colour that changes when the button is switched off, so it does not look as if it would do something. */
    private fun whenOff(off: Int, on: Int) =
        ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(off, on))

    private fun buildUi() {
        window.statusBarColor = Palette.BG
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(text("LBZ balance rates", 22f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val every = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, Recorder.INTERVAL_LABELS).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(recorder.intervalChoice)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    recorder.intervalChoice = position
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        top.addView(every)
        connectBtn = button("Connect", Palette.OK, 0xFF06121C.toInt()).apply { setOnClickListener { onConnectClicked() } }
        stopBtn = button("Stop", Palette.BAD).apply { setOnClickListener { recorder.stop() } }
        top.addView(connectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        top.addView(stopBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        root.addView(top)

        status = text("", 15f, Palette.DIM)
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val metrics = resources.displayMetrics
        val landscape = metrics.widthPixels >= metrics.heightPixels
        val body = LinearLayout(this).apply { orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }

        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        engine = EngineView(this)
        left.addView(engine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        engineInfo = text("", 15f)
        left.addView(engineInfo)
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
        // Android 10 and newer can hand saved files straight to another app.
        if (Build.VERSION.SDK_INT >= 29) side.addView(button("Share log and trace").apply { setOnClickListener { share() } })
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
                renderTrace()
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

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun render() {
        status.text = recorder.status
        status.setTextColor(if (recorder.statusIsError) Palette.BAD else Palette.DIM)
        connectBtn.isEnabled = !busy()
        stopBtn.isEnabled = recorder.running && !recorder.stopping
        if (recorder.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        adapterInfo.text = recorder.adapterName ?: "None picked yet. Connect will look for it."

        val log = recorder.log
        val rows = log.rows
        engine.show(rows.takeLast(60))
        val last = rows.lastOrNull()
        engineInfo.text = describe(last?.reading?.engine)
        meta.text = if (last == null) "No readings yet." else
            "Last reading " + (if (recorder.running) log.stamp(last.t).substring(11) else log.stamp(last.t)) +
                ". Sum of all 8: " + signed(last.v.sum()) + " (should sit near zero)."
        logInfo.text = if (last == null) "Empty." else
            "${rows.size} readings, " + log.stamp(rows.first().t) + " to " + log.stamp(last.t).substring(11) + "."
        jumpsText.text = if (log.jumps.isEmpty()) "None yet." else log.jumps.takeLast(50).reversed().joinToString("\n") {
            log.stamp(it.t).substring(5, 16) + "   Cyl " + it.cyl + "   " + signed(it.from) + " to " + signed(it.to) + "   " + apart(it.apartMs)
        }
    }

    private fun renderTrace() {
        if (showTraffic) traffic.text = recorder.recentTrace
    }

    private fun describe(e: Engine?): String {
        fun part(name: String, x: Double?, format: String) = if (x == null) null else name + " " + String.format(Locale.US, format, x)
        if (e == null) return ""
        return listOfNotNull(
            part("Fuel", e.fuel, "%.2f mm\u00B3"),
            part("Engine", e.rpm, "%.0f rpm"),
            part("Rail", e.railPsi, "%,.0f psi"),
            part("wanted", e.railWantedPsi, "%,.0f"),
            part("Coolant", e.coolantC, "%.0f \u00B0C"),
        ).joinToString("   ")
    }

    /** How far apart the two readings behind a jump were. Minutes apart means it could have happened at any point between. */
    private fun apart(ms: Long) = if (ms < 100_000) "${(ms + 500) / 1000} s apart" else "${(ms + 30_000) / 60_000} min apart"

    // ---------- connecting ----------

    private fun busy() = recorder.running || search?.isCompleted == false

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
                !granted -> recorder.setStatus("Bluetooth permission was not given. Allow ${if (nearby) "Nearby devices" else "Location"} for LBZ Balance in Android settings.", true)
                !nearby && !locationOn() -> recorder.setStatus("Turn on Location in Android settings. This Android version hides Bluetooth devices from apps while it is off.", true)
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
            val name = recorder.adapterName
            if (name == null) chooseAdapter { recorder.start(it.name, it) } else recorder.start(name, null)
        }
    }

    private fun chooseAdapter(then: (AdapterScanner.Found) -> Unit) {
        if (busy()) return
        search = scope.launch {
            recorder.setStatus("Looking for Bluetooth adapters (6 seconds)...")
            val found = try {
                AdapterScanner(applicationContext).scan(6_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recorder.setStatus(e.message ?: "Bluetooth scan failed", true)
                return@launch
            }
            val list = found.sortedByDescending { it.name.contains("vlink", true) || it.name.contains("v-link", true) }
            if (list.isEmpty()) {
                recorder.setStatus("No Bluetooth adapters found. Is the vLinker plugged in, and Car Scanner closed?", true)
                return@launch
            }
            recorder.setStatus("Pick your adapter.")
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Pick your adapter")
                .setItems(list.map { it.name + "   " + it.device.address }.toTypedArray()) { _, i ->
                    recorder.adapterName = list[i].name
                    recorder.setStatus("Saved " + list[i].name + ". Connect will use it from now on.")
                    then(list[i])
                }
                .setNegativeButton("Cancel", null)
                .show()
        }.also { it.invokeOnCompletion { runOnUiThread { if (!isDestroyed) render() } } }
    }

    // ---------- log ----------

    private fun exportCsv() {
        if (recorder.log.rows.isEmpty()) toast("The log is empty.") else save(logFile())
    }

    private fun exportTrace() = save(traceFile())

    private class Export(val name: String, val mime: String, val text: String)

    private fun logFile() = Export("lbz_balance_" + fileStamp() + ".csv", "text/csv", recorder.log.csv())

    private fun traceFile() = Export("lbz_trace_" + fileStamp() + ".txt", "text/plain", recorder.trace.text())

    private fun fileStamp() = recorder.log.stamp(System.currentTimeMillis()).replace("-", "").replace(":", "").replace(" ", "_")

    /** Saves to the Download folder, then calls [then] with the files. Android 9 and older need permission for that. */
    private fun save(vararg files: Export, then: ((List<Uri>) -> Unit)? = null) {
        val needed = if (Build.VERSION.SDK_INT >= 29) emptyList() else listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        withPermissions(needed) { granted ->
            if (!granted) {
                toast("Storage permission was not given, so nothing was saved.")
                return@withPermissions
            }
            scope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) { files.map { writeDownload(it.name, it.mime, it.text.toByteArray()) } }
                    toast("Saved to Download: " + files.joinToString(" and ") { it.name })
                    then?.invoke(saved)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast("Export failed: " + e.message)
                }
            }
        }
    }

    /** Saves both files, then offers them to email, Drive or whatever else is installed. */
    private fun share() = save(logFile(), traceFile()) { files ->
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType("text/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Send the log and trace"))
    }

    private fun writeDownload(name: String, mime: String, bytes: ByteArray): Uri {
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
            return uri
        } else {
            @Suppress("DEPRECATION")
            val folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            folder.mkdirs()
            return Uri.fromFile(File(folder, name).apply { writeBytes(bytes) })
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("Clear the log?")
            .setMessage("This deletes all " + recorder.log.rows.size + " readings and the jump list. Export first if you want to keep them.")
            .setPositiveButton("Clear") { _, _ ->
                recorder.clearLog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
