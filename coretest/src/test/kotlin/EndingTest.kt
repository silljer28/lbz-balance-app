import ca.silljer.lbzbalance.core.BalanceReader
import ca.silljer.lbzbalance.core.Direction
import ca.silljer.lbzbalance.core.ElmException
import ca.silljer.lbzbalance.core.ElmLink
import ca.silljer.lbzbalance.core.Lbz
import ca.silljer.lbzbalance.core.LinkException
import ca.silljer.lbzbalance.core.Reading
import ca.silljer.lbzbalance.core.RunListener
import ca.silljer.lbzbalance.core.TraceLog
import ca.silljer.lbzbalance.core.Transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Like SimAdapter, but busy while it works, the way the ELM327 data sheet describes it: a character that arrives
 * during a request stops that request and is thrown away. So a command sent too early loses its first letter.
 */
class BusyAdapter(private val busMs: Long = 60) : Transport {
    @Volatile override var onData: ((String) -> Unit)? = null
    private val chip = Executors.newSingleThreadScheduledExecutor { r -> Thread(r).apply { isDaemon = true } }
    private val line = StringBuilder()
    private var request: ScheduledFuture<*>? = null
    private var echo = true
    @Volatile private var raw = false
    @Volatile private var filtered = false
    @Volatile var keyOn = true
    @Volatile var connected = true

    /** How many requests were cut short by a character arriving too early. */
    @Volatile var interrupted = 0

    /** Back to normal for other apps. */
    val atDefaults get() = !raw && !filtered && echo

    fun powerDip() { echo = true; raw = false; filtered = false }
    fun leaveTyped(text: String) { line.append(text) }

    override suspend fun write(text: String) {
        if (!connected) throw LinkException("Not connected")
        chip.submit { text.forEach { receive(it) } }.get()
    }

    private fun receive(c: Char) {
        val r = request
        if (r != null && !r.isDone) {
            r.cancel(false)
            interrupted++
            say("STOPPED\r\r>")
            return
        }
        if (c != '\r') { line.append(c); return }
        val cmd = line.toString()
        line.setLength(0)
        val head = if (echo) "$cmd\r" else ""
        when {
            cmd == Lbz.RESET -> { powerDip(); say("${head}OK\r\r>") }
            cmd in Lbz.SETUP -> {
                if (cmd == "ATE0") echo = false
                if (cmd == "ATCAF0") raw = true
                if (cmd == "ATCF5E8") filtered = true
                say("${head}OK\r\r>")
            }
            cmd.startsWith("0") && cmd.length % 2 == 0 -> request = chip.schedule({ say(head + answer(cmd) + "\r>") }, busMs, TimeUnit.MILLISECONDS)
            else -> say("$head?\r\r>")
        }
    }

    private fun answer(cmd: String) = when {
        !keyOn || !raw -> "NO DATA\r"
        cmd == Lbz.SESSION -> "7E8 02 50 03 \r"
        cmd == Lbz.readCmd(Lbz.ENGINE) -> "5E8 FA 82 3F 0A A0 \r5E8 F9 0F 10 26 D7 \r5E8 F8 54 \r"
        cmd == Lbz.READ_BALANCE -> "5E8 FE 7F 93 7F F7 \r5E8 FD 80 82 7F D1 \r5E8 FC 80 17 80 A0 \r5E8 FB 7F 7F 7F E8 \r"
        else -> "7E8 02 6C ${cmd.substring(4, 6)} \r"
    }

    private fun say(text: String) {
        text.chunked(20).forEachIndexed { i, piece -> chip.schedule({ onData?.invoke(piece) }, 2L + i, TimeUnit.MILLISECONDS) }
    }
}

class Recorder(private val everyMs: Long = 100) : RunListener {
    @Volatile var readings = 0
    @Volatile var adapterReset: Boolean? = null
    @Volatile var last: Reading? = null
    override fun interval() = everyMs
    override fun status(message: String, error: Boolean) {}
    override fun reading(r: Reading) { readings++; last = r }
    override fun finished(adapterReset: Boolean) { this.adapterReset = adapterReset }
}

class EndingTest {

    @Test fun stopAtAnyMomentPutsTheAdapterBack() = runBlocking {
        // Every 25 ms from the first command, through setup, the defines and several readings.
        val results = (0 until 60).map { k ->
            async(Dispatchers.Default) {
                val adapter = BusyAdapter()
                val seen = Recorder()
                val job = launch { BalanceReader(ElmLink(adapter)).readUntilStopped(seen) }
                delay(1 + 25L * k)
                job.cancelAndJoin()
                delay(100) // anything the adapter was still going to do
                Triple(k, adapter.atDefaults && adapter.interrupted == 0, seen)
            }
        }.map { it.await() }
        val bad = results.filter { !it.second || it.third.adapterReset != true }
        assertTrue(bad.isEmpty(), "stops that cut a request short or left the adapter in raw mode: " + bad.map { it.first })
        assertTrue(results.any { it.third.readings > 1 }, "some stops landed among the readings")
    }

    @Test fun givingUpPutsTheAdapterBackAndSaysWhy() = runBlocking {
        val adapter = BusyAdapter(busMs = 5)
        val seen = Recorder(everyMs = 5)
        val run = async(Dispatchers.Default) { runCatching { BalanceReader(ElmLink(adapter)).readUntilStopped(seen) } }
        while (seen.readings == 0) delay(5)
        adapter.keyOn = false
        val e = run.await().exceptionOrNull()
        assertTrue(e is ElmException && e.message!!.contains("Stopped after 5") && e.message!!.contains("NO DATA"), "got: ${e?.message}")
        assertTrue(e !is LinkException, "a key turned off is not a reason to reconnect")
        assertTrue(adapter.atDefaults && seen.adapterReset == true, "adapter is back to its defaults")
    }

    @Test fun aFailedStartPutsTheAdapterBack() = runBlocking {
        val adapter = BusyAdapter(busMs = 5).apply { keyOn = false }
        val seen = Recorder()
        val e = runCatching { BalanceReader(ElmLink(adapter)).readUntilStopped(seen) }.exceptionOrNull()
        assertTrue(e is ElmException && e.message!!.contains("extended session: NO DATA"), "got: ${e?.message}")
        assertTrue(adapter.atDefaults && seen.adapterReset == true)
    }

    @Test fun givingUpOnASilentAdapterAsksForAReconnect() = runBlocking {
        val adapter = BusyAdapter(busMs = 5)
        val seen = Recorder(everyMs = 5)
        val run = async(Dispatchers.Default) { runCatching { BalanceReader(ElmLink(adapter)).readUntilStopped(seen) } }
        while (seen.readings == 0) delay(5)
        adapter.connected = false
        val e = run.await().exceptionOrNull()
        assertTrue(e is LinkException, "got: $e")
    }

    @Test fun aLostLinkIsNotReportedAsPutBack() = runBlocking {
        val adapter = BusyAdapter(busMs = 5)
        val seen = Recorder(everyMs = 5)
        val job = launch(Dispatchers.Default) { BalanceReader(ElmLink(adapter)).readUntilStopped(seen) }
        while (seen.readings == 0) delay(5)
        adapter.connected = false
        job.cancelAndJoin()
        assertEquals(false, seen.adapterReset)
        assertTrue(!adapter.atDefaults)
    }

    @Test fun readsAgainAfterTheAdapterResets() = runBlocking {
        val adapter = BusyAdapter(busMs = 5)
        val reader = BalanceReader(ElmLink(adapter))
        reader.setup()
        reader.define()
        assertNotNull(reader.sample())
        adapter.powerDip()
        val r = assertNotNull(reader.sample(), "one reading is enough to recover")
        assertEquals("adapter set up again", r.event)
    }

    @Test fun setupCopesWithHalfACommandFromAnotherApp() = runBlocking {
        val adapter = BusyAdapter(busMs = 5).apply { leaveTyped("01") }
        BalanceReader(ElmLink(adapter)).setup()
    }

    @Test fun traceHoldsBothDirectionsAndStaysSmall() = runBlocking {
        val f = File.createTempFile("trace", ".txt").apply { delete() }
        val trace = TraceLog(f, maxBytes = 2_000)
        val reader = BalanceReader(ElmLink(BusyAdapter(busMs = 5), { d, text -> trace.traffic(d, text) }))
        trace.event("start")
        reader.setup()
        reader.define()
        val first = trace.text()
        assertTrue(first.contains("-- start") && first.contains("TX ATCAF0\n") && first.contains("RX OK\\r"), first)
        assertTrue(first.trim().lines().all { Regex("^\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3} (TX|RX|--) .*").matches(it) }, first)
        repeat(100) { reader.sample() }
        trace.traffic(Direction.SENT, "last")
        assertTrue(trace.text().endsWith("TX last\n"), "the newest entry is kept")
        assertTrue(trace.text().length < 4_300, "rolls over instead of growing: ${trace.text().length}")
        assertTrue(!trace.text().contains("-- start"), "the oldest entries go first")
    }
}
