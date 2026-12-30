package ca.silljer.lbzbalance.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A timed record of everything said to and by the adapter, plus app events, so a failed run on the truck can be
 * worked out later. Kept in a file that rolls over to a second one, so it holds at least [maxBytes] of recent
 * history and never more than about twice that. Safe to call from any thread.
 */
class TraceLog(
    private val file: File,
    private val maxBytes: Long = 2_000_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val older = File(file.path + ".old")
    private val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun event(text: String) = line("--", text)

    fun traffic(direction: Direction, text: String) = line(if (direction == Direction.SENT) "TX" else "RX", text)

    /** Carriage returns are shown as \r, so each entry stays on one line and the exact bytes can be read. */
    @Synchronized
    private fun line(tag: String, text: String): String {
        val body = tag + " " + text.replace("\r", "\\r").replace("\n", "\\n")
        try {
            if (file.length() > maxBytes) {
                older.delete()
                file.renameTo(older)
            }
            file.appendText(time.format(Date(now())) + " " + body + "\n")
        } catch (_: Exception) {
            // Tracing must never get in the way of a reading.
        }
        return body
    }

    @Synchronized
    fun text(): String = listOf(older, file).filter { it.exists() }.joinToString("") { it.readText() }
}
