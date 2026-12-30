package ca.silljer.lbzbalance.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Every reading, kept in memory and appended to a file so it survives the app closing.
 * File lines are "epochMillis,c1,...,c8". Export turns them into local time.
 * Use it from one thread. Dates use SimpleDateFormat because java.time needs Android 8.
 */
class BalanceLog(private val file: File?, zone: TimeZone = TimeZone.getDefault()) {

    class Row(val t: Long, val v: DoubleArray)
    data class Jump(val t: Long, val cyl: Int, val from: Double, val to: Double)

    private val stampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = zone }

    val rows = ArrayList<Row>()
    val jumps = ArrayList<Jump>()

    init {
        file?.takeIf { it.exists() }?.forEachLine { line ->
            val p = line.split(',')
            if (p.size == 9) {
                val t = p[0].toLongOrNull()
                val v = p.drop(1).map { it.toDoubleOrNull() }
                if (t != null && v.all { it != null }) record(t, DoubleArray(8) { v[it]!! })
            }
        }
    }

    /** Adds a reading and returns any jumps it shows against the one before. */
    fun add(t: Long, v: DoubleArray): List<Jump> {
        val found = record(t, v)
        file?.let { f ->
            try {
                f.appendText(t.toString() + "," + v.joinToString(",") { String.format(Locale.US, "%.3f", it) } + "\n")
            } catch (_: Exception) {
            }
        }
        return found
    }

    private fun record(t: Long, v: DoubleArray): List<Jump> {
        val prev = rows.lastOrNull()
        val found = ArrayList<Jump>()
        if (prev != null && t - prev.t < 10 * 60 * 1000L) {
            for (i in 0 until 8) {
                if (abs(v[i] - prev.v[i]) >= Lbz.JUMP_MM3) found.add(Jump(t, i + 1, prev.v[i], v[i]))
            }
        }
        rows.add(Row(t, v.copyOf()))
        jumps.addAll(found)
        if (rows.size > 50_000) rows.subList(0, rows.size - 50_000).clear()
        return found
    }

    fun stamp(t: Long): String = stampFormat.format(Date(t))

    fun csv(): String {
        val sb = StringBuilder("time,cyl1,cyl2,cyl3,cyl4,cyl5,cyl6,cyl7,cyl8,sum\n")
        for (r in rows) {
            sb.append(stamp(r.t))
            for (x in r.v) sb.append(',').append(String.format(Locale.US, "%.2f", x))
            sb.append(',').append(String.format(Locale.US, "%.2f", r.v.sum())).append('\n')
        }
        return sb.toString()
    }

    fun clear() {
        rows.clear()
        jumps.clear()
        try {
            file?.delete()
        } catch (_: Exception) {
        }
    }
}
