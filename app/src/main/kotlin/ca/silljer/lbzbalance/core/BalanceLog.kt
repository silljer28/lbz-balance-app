package ca.silljer.lbzbalance.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Every reading, kept in memory and appended to a file so it survives the app closing.
 * File lines are "epochMillis,c1,...,c8,fuel,rpm,rail,railWanted,coolant,event", where anything after c8 can be
 * empty. Lines from the first version stop at c8 and still load. Export turns the time into local time.
 * Use it from one thread. Dates use SimpleDateFormat because java.time needs Android 8.
 */
class BalanceLog(private val file: File?, zone: TimeZone = TimeZone.getDefault()) {

    class Row(val t: Long, val reading: Reading) {
        val v get() = reading.balance

        /** The first reading after connecting, so there may be a gap before it. */
        val startsRun get() = reading.event == CONNECTED
    }

    /** [apartMs] is the time between the two readings: a jump across a gap could have happened at any point in it. */
    data class Jump(val t: Long, val cyl: Int, val from: Double, val to: Double, val apartMs: Long)

    private val stampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = zone }

    val rows = ArrayList<Row>()
    val jumps = ArrayList<Jump>()

    init {
        file?.takeIf { it.exists() }?.forEachLine { line -> parse(line)?.let { record(it) } }
    }

    private fun parse(line: String): Row? {
        val p = line.split(',')
        if (p.size != 9 && p.size != 15) return null
        val t = p[0].toLongOrNull() ?: return null
        val v = p.subList(1, 9).map { it.toDoubleOrNull() ?: return null }.toDoubleArray()
        if (p.size == 9) return Row(t, Reading(v))
        val e = p.subList(9, 14).map { it.toDoubleOrNull() }
        return Row(t, Reading(v, Engine(e[0], e[1], e[2], e[3], e[4]), p[14]))
    }

    /** Adds a reading and returns any jumps it shows against the one before. */
    fun add(t: Long, r: Reading): List<Jump> {
        val found = record(Row(t, r))
        file?.let { f ->
            try {
                f.appendText(t.toString() + "," + r.balance.joinToString(",") { num(it, 3) } + "," + engineColumns(r, 3) + "\n")
            } catch (_: Exception) {
            }
        }
        return found
    }

    private fun num(x: Double?, places: Int) = if (x == null) "" else String.format(Locale.US, "%.${places}f", x)

    private fun engineColumns(r: Reading, fuelPlaces: Int) = with(r.engine) {
        listOf(num(fuel, fuelPlaces), num(rpm, 0), num(railPsi, 0), num(railWantedPsi, 0), num(coolantC, 0), r.event).joinToString(",")
    }

    private fun record(row: Row): List<Jump> {
        val t = row.t
        val v = row.v
        val prev = rows.lastOrNull()
        val found = ArrayList<Jump>()
        if (prev != null && t - prev.t < 10 * 60 * 1000L) {
            for (i in 0 until 8) {
                if (abs(v[i] - prev.v[i]) >= Lbz.JUMP_MM3) found.add(Jump(t, i + 1, prev.v[i], v[i], t - prev.t))
            }
        }
        rows.add(row)
        jumps.addAll(found)
        if (rows.size > 50_000) rows.subList(0, rows.size - 50_000).clear()
        return found
    }

    fun stamp(t: Long): String = stampFormat.format(Date(t))

    fun csv(): String {
        val sb = StringBuilder(CSV_HEADER + "\n")
        for (r in rows) {
            sb.append(stamp(r.t))
            for (x in r.v) sb.append(',').append(num(x, 2))
            sb.append(',').append(num(r.v.sum(), 2)).append(',').append(engineColumns(r.reading, 2)).append('\n')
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

    companion object {
        const val CONNECTED = "connected"
        const val CSV_HEADER = "time,cyl1,cyl2,cyl3,cyl4,cyl5,cyl6,cyl7,cyl8,sum,fuel_mm3,rpm,rail_psi,rail_wanted_psi,coolant_c,event"
    }
}
