package ca.silljer.lbzbalance.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** A text link to the adapter. The Android app supplies the Bluetooth one; tests supply a simulator. */
interface Transport {
    /** Set by ElmLink. Called with each piece of text the adapter sends, from any thread. */
    var onData: ((String) -> Unit)?
    suspend fun write(text: String)
}

class ElmException(message: String) : Exception(message)

/** Sends one command at a time and returns the reply lines once the adapter shows its > prompt. */
class ElmLink(private val transport: Transport, private val onRaw: (String) -> Unit = {}) {
    private val lock = Any()
    private val buf = StringBuilder()
    private var waiter: CompletableDeferred<Unit>? = null
    private val mutex = Mutex()

    init {
        transport.onData = { text ->
            synchronized(lock) {
                buf.append(text)
                if (buf.indexOf(">") >= 0) waiter?.complete(Unit)
            }
            onRaw(text)
        }
    }

    suspend fun send(cmd: String, timeoutMs: Long = 2500): List<String> = mutex.withLock {
        val w = CompletableDeferred<Unit>()
        synchronized(lock) {
            buf.setLength(0)
            waiter = w
        }
        transport.write(cmd + "\r")
        val gotPrompt = withTimeoutOrNull(timeoutMs) { w.await(); true } ?: false
        val text = synchronized(lock) {
            waiter = null
            val cut = buf.indexOf(">")
            if (!gotPrompt || cut < 0) throw ElmException("No reply from the adapter to $cmd")
            val t = buf.substring(0, cut)
            buf.delete(0, cut + 1)
            t
        }
        text.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() && it.replace(" ", "") != cmd }
    }
}

/** Sets the adapter up, defines the four packets, and takes readings. */
class BalanceReader(private val link: ElmLink) {

    suspend fun setup() {
        for (c in Lbz.SETUP) {
            val r = link.send(c)
            if (r.none { it.contains("OK", ignoreCase = true) }) {
                throw ElmException("$c was not accepted: " + r.joinToString(" ").ifEmpty { "no reply" })
            }
        }
    }

    suspend fun define() {
        if (!Lbz.isSessionOk(link.send(Lbz.SESSION))) throw ElmException("The ECM did not open the extended session")
        for (p in Lbz.PACKETS) {
            val r = link.send(Lbz.defineCmd(p))
            if (!Lbz.isDefineOk(r, p)) throw ElmException("The ECM refused packet ${p.id}: " + r.joinToString(" ").ifEmpty { "no reply" })
        }
    }

    suspend fun readOnce(): DoubleArray? = Lbz.parseRead(link.send(Lbz.READ_CMD))

    /** One reading. If the packets have lapsed (the session timed out), define them again and retry once. */
    suspend fun sample(): DoubleArray? {
        var v = readOnce()
        if (v == null) {
            define()
            v = readOnce()
        }
        return v
    }

    suspend fun restore() {
        link.send(Lbz.RESTORE, 2000)
    }
}
