package ca.silljer.lbzbalance.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A text link to the adapter. The Android app supplies the Bluetooth one; tests supply a simulator. */
interface Transport {
    /** Set by ElmLink. Called with each piece of text the adapter sends, from any thread. */
    var onData: ((String) -> Unit)?
    suspend fun write(text: String)
}

open class ElmException(message: String) : Exception(message)

/** The adapter itself could not be reached, as opposed to the ECM refusing something. Reconnecting may cure it. */
class LinkException(message: String) : ElmException(message)

enum class Direction { SENT, RECEIVED }

/** Sends one command at a time and returns the reply lines once the adapter shows its > prompt. */
class ElmLink(private val transport: Transport, private val onTraffic: (Direction, String) -> Unit = { _, _ -> }) {
    private val lock = Any()
    private val buf = StringBuilder()
    private var waiter: CompletableDeferred<Unit>? = null
    private val mutex = Mutex()

    init {
        transport.onData = { text ->
            onTraffic(Direction.RECEIVED, text)
            synchronized(lock) {
                buf.append(text)
                if (buf.indexOf(">") >= 0) waiter?.complete(Unit)
            }
        }
    }

    /**
     * A cancel takes effect before a command or after it, never part way through. A busy adapter treats the
     * next character it receives as an interrupt and throws it away, so walking off mid command would spoil
     * whatever is sent next, including the ATD that puts the adapter back to its defaults.
     */
    suspend fun send(cmd: String, timeoutMs: Long = 2500): List<String> {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) { mutex.withLock { exchange(cmd, timeoutMs) } }
    }

    private suspend fun exchange(cmd: String, timeoutMs: Long): List<String> {
        val w = CompletableDeferred<Unit>()
        synchronized(lock) {
            buf.setLength(0)
            waiter = w
        }
        onTraffic(Direction.SENT, cmd)
        transport.write(cmd + "\r")
        val gotPrompt = withTimeoutOrNull(timeoutMs) { w.await(); true } ?: false
        val text = synchronized(lock) {
            waiter = null
            val cut = buf.indexOf(">")
            if (!gotPrompt || cut < 0) throw LinkException("No reply from the adapter to $cmd")
            val t = buf.substring(0, cut)
            buf.delete(0, cut + 1)
            t
        }
        return text.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() && it.replace(" ", "") != cmd }
    }
}

/** What a run of readings tells the screen. */
interface RunListener {
    /** Milliseconds to wait before the next reading. */
    fun interval(): Long
    fun status(message: String, error: Boolean = false)
    fun reading(r: Reading)

    /** Last call of every run. False means the adapter may still be in raw mode. */
    fun finished(adapterReset: Boolean)
}

/** Sets the adapter up, defines the packets, and takes readings. Make a new one for each connection. */
class BalanceReader(private val link: ElmLink) {

    /** The engine packets this ECM accepted. */
    private var engine = emptyList<Lbz.Packet>()

    /** Goes out with the next good reading. */
    private var event = BalanceLog.CONNECTED

    suspend fun setup() {
        reset()?.let { throw ElmException("The adapter did not accept ${Lbz.RESET}: $it") }
        for (c in Lbz.SETUP) {
            val r = link.send(c)
            if (r.none { it.contains("OK", ignoreCase = true) }) throw ElmException("$c was not accepted: ${shown(r)}")
        }
    }

    suspend fun define() {
        val s = link.send(Lbz.SESSION)
        if (!Lbz.isSessionOk(s)) throw ElmException("The ECM did not open the extended session: ${shown(s)}")
        for (p in Lbz.BALANCE) {
            val r = link.send(Lbz.defineCmd(p))
            if (!Lbz.isDefineOk(r, p)) throw ElmException("The ECM refused packet ${p.id}: ${shown(r)}")
        }
        engine = Lbz.ENGINE.filter { p -> Lbz.isDefineOk(link.send(Lbz.defineCmd(p)), p) }
    }

    private suspend fun readBalance(): DoubleArray? = Lbz.parseBalance(link.send(Lbz.READ_BALANCE))

    /** Never costs us the balance rates that were just read: with no answer the engine values are left out. */
    private suspend fun readEngine(): Engine = try {
        if (engine.isEmpty()) Engine() else Lbz.parseEngine(link.send(Lbz.readCmd(engine)))
    } catch (_: ElmException) {
        Engine()
    }

    /**
     * One reading. If it comes back incomplete, the usual cause is that the session timed out, so define the
     * packets again. If even that fails, the adapter itself may have reset (a voltage dip while cranking can do
     * it) and lost its settings, so set it up from scratch before giving up on this reading.
     */
    suspend fun sample(): Reading? {
        val balance = readBalance() ?: run {
            try {
                define()
                happened("session reopened")
            } catch (e: ElmException) {
                if (e is LinkException) throw e
                setup()
                define()
                happened("adapter set up again")
            }
            readBalance()
        } ?: return null
        val r = Reading(balance, readEngine(), event)
        event = ""
        return r
    }

    /**
     * Sets up, then reads until cancelled (Stop) or until [giveUpAfter] readings in a row have failed, which
     * throws. However it ends, the adapter is put back to its defaults before this returns.
     */
    suspend fun readUntilStopped(listener: RunListener, giveUpAfter: Int = 5) {
        try {
            listener.status("Setting up the adapter...")
            setup()
            listener.status("Defining the balance rate packets...")
            define()
            var fails = 0
            while (true) {
                val problem = try {
                    val r = sample()
                    if (r != null) listener.reading(r)
                    if (r == null) ElmException("No complete reading, is the engine running?") else null
                } catch (e: ElmException) {
                    e
                }
                if (problem == null) {
                    fails = 0
                    listener.status("Reading every " + listener.interval() / 1000 + " s.")
                } else {
                    fails++
                    if (fails >= giveUpAfter) {
                        val message = "Stopped after $fails failed readings. Last problem: ${problem.message}"
                        throw if (problem is LinkException) LinkException(message) else ElmException(message)
                    }
                    listener.status("${problem.message} ($fails in a row)", true)
                }
                delay(listener.interval())
            }
        } finally {
            withContext(NonCancellable) { listener.finished(restore()) }
        }
    }

    /** The first event before a reading is the one worth keeping: "connected" already explains the rest. */
    private fun happened(what: String) {
        if (event.isEmpty()) event = what
    }

    /** Puts the adapter back to its defaults so other apps work. True only once the adapter has confirmed it. */
    suspend fun restore(): Boolean = reset() == null

    /**
     * Null once the adapter has answered OK, otherwise what went wrong. It can take a second try: the first ATD
     * may land on top of half a command left by another app, or interrupt a reply that is still on its way.
     */
    private suspend fun reset(): String? {
        var problem: String? = null
        repeat(3) {
            problem = try {
                val r = link.send(Lbz.RESET, 1500)
                if (r.any { it == "OK" }) return null
                shown(r)
            } catch (e: ElmException) {
                e.message
            }
        }
        return problem ?: "no reply"
    }

    private fun shown(reply: List<String>) = reply.joinToString(" ").ifEmpty { "no reply" }
}
