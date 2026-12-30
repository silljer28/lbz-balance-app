package ca.silljer.lbzbalance

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import ca.silljer.lbzbalance.core.BalanceLog
import ca.silljer.lbzbalance.core.BalanceReader
import ca.silljer.lbzbalance.core.ElmLink
import ca.silljer.lbzbalance.core.LinkException
import ca.silljer.lbzbalance.core.Reading
import ca.silljer.lbzbalance.core.RunListener
import ca.silljer.lbzbalance.core.TraceLog
import ca.silljer.lbzbalance.core.keepGoing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File

/**
 * Connects, reads and logs, whether or not the app is on screen. The screen starts and stops it and shows what it
 * holds. Use it from the main thread; only [note] and the trace are touched by Bluetooth's own threads.
 */
class Recorder(private val app: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("lbz", Context.MODE_PRIVATE)
    private var session: Job? = null

    val log = BalanceLog(File(app.filesDir, "balance_log.csv"))
    val trace = TraceLog(File(app.filesDir, "trace.txt"))

    /** The last part of the trace, for the screen. */
    val recentTrace = StringBuilder()

    /** Called after anything here changes, other than the trace. The screen sets both while it is showing. */
    var onChange: (() -> Unit)? = null
    var onTrace: (() -> Unit)? = null

    var status = "Truck idling in park, then tap Connect."
        private set
    var statusIsError = false
        private set

    /** True from Connect until the adapter has been put back and let go of. */
    val running get() = session?.isCompleted == false
    var stopping = false
        private set

    var adapterName: String?
        get() = prefs.getString("name", null)
        set(value) {
            prefs.edit().putString("name", value).apply()
            onChange?.invoke()
        }

    var intervalChoice: Int
        get() = prefs.getInt("every", 0).coerceIn(INTERVALS.indices)
        set(value) = prefs.edit().putInt("every", value).apply()

    val intervalMs get() = INTERVALS[intervalChoice]

    init {
        note(aboutThisDevice())
    }

    /** The version numbers here come from Android itself. Head units can show a made up one on their settings screen. */
    private fun aboutThisDevice(): String {
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName
        val le = app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        return "LBZ Balance $version started. Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
            "${Build.MANUFACTURER} ${Build.MODEL}, build ${Build.DISPLAY}, Bluetooth LE ${if (le) "yes" else "no"}"
    }

    /** Puts an app event in the trace. Safe to call from any thread. */
    fun note(text: String) = show(trace.event(text))

    private fun show(line: String) {
        main.post {
            recentTrace.append(line).append('\n')
            if (recentTrace.length > 6000) recentTrace.delete(0, recentTrace.length - 4000)
            onTrace?.invoke()
        }
    }

    fun setStatus(message: String, error: Boolean = false) {
        if (message != status) note("Status: $message")
        status = message
        statusIsError = error
        onChange?.invoke()
    }

    fun clearLog() {
        log.clear()
        onChange?.invoke()
    }

    /** Connects to the adapter called [name], or straight to [picked] if it was just chosen, and reads until stopped. */
    fun start(name: String, picked: AdapterScanner.Found?) {
        if (running) return
        stopping = false
        ReadingService.start(app)
        session = scope.launch {
            var end = "Stopped."
            var error = false
            val leg = Leg(name, picked)
            try {
                keepGoing(::setStatus, run = leg::run)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                end = e.message ?: "Could not connect"
                error = true
            } finally {
                finished(end, error, leg.adapterReset)
            }
        }.also { it.invokeOnCompletion { main.post { onChange?.invoke() } } }
        onChange?.invoke()
    }

    /** The session does the tidying up itself: puts the adapter back to its defaults, then lets go of Bluetooth. */
    fun stop() {
        if (!running || stopping) return
        stopping = true
        setStatus("Stopping...")
        session?.cancel()
    }

    private fun finished(end: String, error: Boolean, adapterReset: Boolean?) {
        ReadingService.stop(app)
        setStatus(
            end.trimEnd('.') + "." + when (adapterReset) {
                null -> ""
                true -> " The adapter is back to its defaults."
                false -> " The adapter did not confirm its reset. Before using Car Scanner, tap Connect then Stop, or unplug the vLinker and plug it back in."
            },
            error || adapterReset == false,
        )
    }

    /** One connection after another to the same adapter, for [keepGoing]. */
    private inner class Leg(private val name: String, private val picked: AdapterScanner.Found?) {
        private var known = picked

        /** Null until there is something to put back. */
        var adapterReset: Boolean? = null

        suspend fun run(tries: Int, gotReading: () -> Unit) {
            setStatus("Looking for $name...")
            // Going straight back to the same device needs no scan, which Android can hold back while the app is off
            // screen. If that fails, the vLinker may have been unplugged and changed its address, so look for it.
            val adapter = known.takeIf { tries == 0 || tries % 2 == 1 } ?: find()
            val transport = BleTransport(app, ::note)
            val lost = CompletableDeferred<Unit>()
            transport.onDisconnected = { lost.complete(Unit) }
            try {
                setStatus("Connecting to $name...")
                transport.connect(adapter.device)
                known = adapter
                adapterReset = false
                val link = ElmLink(transport) { direction, text -> show(trace.traffic(direction, text)) }
                coroutineScope {
                    val watch = launch {
                        lost.await()
                        throw LinkException("Bluetooth link dropped")
                    }
                    try {
                        BalanceReader(link).readUntilStopped(listener(gotReading))
                    } finally {
                        watch.cancel()
                    }
                }
            } finally {
                transport.close()
            }
        }

        /**
         * Finds the adapter by name with a fresh scan. The vLinker MC+ takes a new Bluetooth address each time it is
         * powered up, so a saved address would stop working once it had been unplugged.
         */
        private suspend fun find(): AdapterScanner.Found =
            AdapterScanner(app).scan(10_000) { it.name == name }.firstOrNull { it.name == name }
                ?: throw LinkException("Could not find $name. Is it plugged in, and is Car Scanner closed? To use a different adapter, tap Choose adapter.")

        private fun listener(gotReading: () -> Unit) = object : RunListener {
            override fun interval() = intervalMs
            override fun status(message: String, error: Boolean) = setStatus(message, error)
            override fun reading(r: Reading) {
                gotReading()
                log.add(System.currentTimeMillis(), r)
                onChange?.invoke()
            }

            override fun finished(adapterReset: Boolean) {
                this@Leg.adapterReset = adapterReset
            }
        }
    }

    companion object {
        private val INTERVALS = longArrayOf(3_000, 10_000, 60_000)
        val INTERVAL_LABELS = arrayOf("Every 3 s", "Every 10 s", "Every 60 s")
    }
}
