package ca.silljer.lbzbalance.core

/** What the engine was doing when a reading was taken. Null means the ECM did not say. */
data class Engine(
    val fuel: Double? = null,
    val rpm: Double? = null,
    val railPsi: Double? = null,
    val railWantedPsi: Double? = null,
    val coolantC: Double? = null,
)

/** One set of balance rates. [event] says if something other than a plain read led up to it. */
class Reading(val balance: DoubleArray, val engine: Engine = Engine(), val event: String = "")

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
 * PID 1638 is the calculated fuel rate, the fuel per injection that the balance rates are added to, with the same
 * scaling. PID 163D is the desired rail pressure, raw / 256 in MPa. Both were found on the truck on Dec 29 2026 by
 * stepping through PIDs and matching 163D against the actual rail pressure. 000C, 0023 and 0005 are the standard
 * engine speed, rail pressure and coolant PIDs.
 *
 * The 5E8 frames have no ISO-TP length byte, so the adapter runs with formatting off (ATCAF0)
 * and every request carries its own length byte (the leading 02, 06 and so on).
 */
object Lbz {
    /** A dynamic packet. One request can define at most two PIDs and one read can ask for at most five packets. */
    data class Packet(val id: String, val pids: List<String>)

    /** Cylinders 1 to 8, two to a packet. */
    val BALANCE = listOf(
        Packet("FE", listOf("162F", "1630")),
        Packet("FD", listOf("1631", "1632")),
        Packet("FC", listOf("1633", "1634")),
        Packet("FB", listOf("1635", "1636")),
    )

    /** What the engine was doing at the time. Useful, but a reading still counts without it. */
    val ENGINE = listOf(
        Packet("FA", listOf("1638", "000C")),
        Packet("F9", listOf("0023", "163D")),
        Packet("F8", listOf("0005")),
    )

    /** Back to the adapter's defaults: sent before setup, and again at the end so other apps (Car Scanner) work normally. */
    const val RESET = "ATD"

    /** Formatting off and a filter that passes both 7E8 (replies) and 5E8 (packets). */
    val SETUP = listOf("ATE0", "ATL0", "ATS1", "ATH1", "ATSP6", "ATSH7E0", "ATCAF0", "ATCF5E8", "ATCM5FF")

    const val SESSION = "021003"
    val READ_BALANCE = readCmd(BALANCE)

    /** A change this big between two readings is listed as a jump. */
    const val JUMP_MM3 = 2.0

    fun defineCmd(p: Packet) = withLength("2C" + p.id + p.pids.joinToString(""))

    fun readCmd(packets: List<Packet>) = withLength("AA01" + packets.joinToString("") { it.id })

    /** With the adapter's formatting off, each request has to start with its own length in bytes. */
    private fun withLength(hex: String) = (hex.length / 2).toString(16).uppercase().padStart(2, '0') + hex

    /** Balance rates and the fuel rate share this scaling, in mm3 per injection. */
    fun signedFuel(raw: Int): Double = (raw - 32768) / 64.0

    private const val PSI_PER_MPA = 145.0377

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

    /** The data bytes of each packet in a reply, by packet ID. */
    private fun packetData(lines: List<String>): Map<String, List<Int>> =
        lines.mapNotNull { splitLine(it) }.filter { it.id == "5E8" && it.bytes.isNotEmpty() }
            .associate { hex2(it.bytes[0]) to it.bytes.drop(1) }

    private fun hex2(n: Int) = n.toString(16).uppercase().padStart(2, '0')

    private fun word(d: List<Int>?, at: Int): Int? = if (d != null && d.size >= at + 2) d[at] * 256 + d[at + 1] else null

    /** All 8 cylinders from one read, or null if any packet is missing or empty. */
    fun parseBalance(lines: List<String>): DoubleArray? {
        val data = packetData(lines)
        val v = BALANCE.flatMap { p -> listOf(word(data[p.id], 0), word(data[p.id], 2)) }
        return if (v.any { it == null }) null else DoubleArray(8) { signedFuel(v[it]!!) }
    }

    /** Whatever the engine packets hold. Anything missing is null. */
    fun parseEngine(lines: List<String>): Engine {
        val data = packetData(lines)
        return Engine(
            fuel = word(data["FA"], 0)?.let { signedFuel(it) },
            rpm = word(data["FA"], 2)?.let { it / 4.0 },
            railPsi = word(data["F9"], 0)?.let { it * 0.01 * PSI_PER_MPA },
            railWantedPsi = word(data["F9"], 2)?.let { it / 256.0 * PSI_PER_MPA },
            coolantC = data["F8"]?.firstOrNull()?.let { it - 40.0 },
        )
    }

    fun isSessionOk(lines: List<String>) =
        lines.mapNotNull { splitLine(it) }.any { it.id == "7E8" && it.bytes.size >= 3 && it.bytes[1] == 0x50 && it.bytes[2] == 0x03 }

    fun isDefineOk(lines: List<String>, p: Packet) =
        lines.mapNotNull { splitLine(it) }.any { it.id == "7E8" && it.bytes.size >= 3 && it.bytes[1] == 0x6C && it.bytes[2] == p.id.toInt(16) }
}
