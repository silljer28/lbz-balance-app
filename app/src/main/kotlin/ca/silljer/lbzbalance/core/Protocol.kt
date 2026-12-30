package ca.silljer.lbzbalance.core

/**
 * How the LBZ (E35A ECM) gives up injector balance rates.
 *
 * The E35A has no Mode 22, so balance rates come through GMLAN dynamic packets:
 *   $10 03   open the extended session
 *   $2C      define a packet (DPID) holding two PIDs
 *   $AA 01   ask for the packets once; each comes back as a raw frame on CAN ID 5E8
 *
 * PIDs 162F to 1636 are cylinders 1 to 8 (cylinder number order, from EFILive's E35A list).
 * Scaling: ((A*256+B) - 32768) / 64, in mm3. Positive means the ECM is adding fuel to that cylinder.
 *
 * The 5E8 frames have no ISO-TP length byte, so the adapter runs with formatting off (ATCAF0)
 * and every request carries its own length byte (the leading 02, 06 and so on).
 */
object Lbz {
    data class Packet(val id: String, val pids: List<String>, val cyls: List<Int>)

    val PACKETS = listOf(
        Packet("FE", listOf("162F", "1630"), listOf(1, 2)),
        Packet("FD", listOf("1631", "1632"), listOf(3, 4)),
        Packet("FC", listOf("1633", "1634"), listOf(5, 6)),
        Packet("FB", listOf("1635", "1636"), listOf(7, 8)),
    )

    /** Back to the adapter's defaults: sent before setup, and again at the end so other apps (Car Scanner) work normally. */
    const val RESET = "ATD"

    /** Formatting off and a filter that passes both 7E8 (replies) and 5E8 (packets). */
    val SETUP = listOf("ATE0", "ATL0", "ATS1", "ATH1", "ATSP6", "ATSH7E0", "ATCAF0", "ATCF5E8", "ATCM5FF")

    const val SESSION = "021003"
    val READ_CMD = "06AA01" + PACKETS.joinToString("") { it.id }

    /** A change this big between two readings is listed as a jump. */
    const val JUMP_MM3 = 2.0

    fun defineCmd(p: Packet) = "062C" + p.id + p.pids.joinToString("")

    fun balance(hi: Int, lo: Int): Double = ((hi * 256 + lo) - 32768) / 64.0

    data class Frame(val id: String, val bytes: List<Int>)

    /** "5E8 FE 7F 93 7F F7" or "5E8FE7F937FF7" into its CAN ID and data bytes. */
    fun splitLine(line: String): Frame? {
        val s = line.replace(Regex("\\s+"), "").uppercase()
        if (s.length < 3 || !s.all { it in '0'..'9' || it in 'A'..'F' }) return null
        val bytes = ArrayList<Int>()
        var i = 3
        while (i + 2 <= s.length) {
            bytes.add(s.substring(i, i + 2).toInt(16)); i += 2
        }
        return Frame(s.substring(0, 3), bytes)
    }

    /** All 8 cylinders from one read, or null if any packet is missing or empty. */
    fun parseRead(lines: List<String>): DoubleArray? {
        val vals = arrayOfNulls<Double>(8)
        for (line in lines) {
            val f = splitLine(line) ?: continue
            if (f.id != "5E8" || f.bytes.size < 5) continue
            val p = PACKETS.firstOrNull { it.id.toInt(16) == f.bytes[0] } ?: continue
            vals[p.cyls[0] - 1] = balance(f.bytes[1], f.bytes[2])
            vals[p.cyls[1] - 1] = balance(f.bytes[3], f.bytes[4])
        }
        if (vals.any { it == null }) return null
        return DoubleArray(8) { vals[it]!! }
    }

    fun isSessionOk(lines: List<String>) =
        lines.mapNotNull { splitLine(it) }.any { it.id == "7E8" && it.bytes.size >= 3 && it.bytes[1] == 0x50 && it.bytes[2] == 0x03 }

    fun isDefineOk(lines: List<String>, p: Packet) =
        lines.mapNotNull { splitLine(it) }.any { it.id == "7E8" && it.bytes.size >= 3 && it.bytes[1] == 0x6C && it.bytes[2] == p.id.toInt(16) }
}
