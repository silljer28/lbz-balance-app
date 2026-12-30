import ca.silljer.lbzbalance.core.BalanceLog
import ca.silljer.lbzbalance.core.BalanceReader
import ca.silljer.lbzbalance.core.ElmException
import ca.silljer.lbzbalance.core.ElmLink
import ca.silljer.lbzbalance.core.Lbz
import ca.silljer.lbzbalance.core.Transport
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Answers like the vLinker (STN1151) on the E35A: chunked replies, a > prompt, sessions that lapse. */
class SimAdapter(private val sessionMs: Long = 250, private val refuse: String? = null) : Transport {
    override var onData: ((String) -> Unit)? = null
    var caf = true; var cf: Int? = null; var cm: Int? = null; var echo = true
    var sessionUntil = 0L
    val dpids = HashMap<String, List<Int>>()
    val sent = ArrayList<String>()
    var cyl4High = true
    var dropNext = false
    private var partial = StringBuilder()

    private fun hx(n: Int) = n.toString(16).uppercase().padStart(2, '0')
    private fun passes(id: Int) = cf == null || ((id and (cm ?: 0x7FF)) == (cf!! and (cm ?: 0x7FF)))
    private fun values(): DoubleArray {
        val v = doubleArrayOf(-2.5, -1.4, 1.23, 5.33, -0.52, 1.72, -2.73, -1.23)
        if (!cyl4High) { v[3] = -0.73; for (i in listOf(0, 1, 2, 4, 5, 6, 7)) v[i] += 0.87 }
        return v
    }
    private fun enc(x: Double): List<Int> { val raw = Math.round(x * 64).toInt() + 32768; return listOf((raw shr 8) and 255, raw and 255) }

    private fun reply(cmd: String): List<String> {
        val c = cmd.replace(" ", "").uppercase()
        val out = ArrayList<String>()
        if (echo) out.add(c)
        if (c.startsWith("AT")) {
            when {
                c == "ATD" -> { caf = true; cf = null; cm = null; echo = true }
                c == "ATE0" -> echo = false
                c == "ATCAF0" -> caf = false
                c == "ATCAF1" -> caf = true
                c.startsWith("ATCF") -> cf = c.substring(4).toInt(16)
                c.startsWith("ATCM") -> cm = c.substring(4).toInt(16)
            }
            out.add("OK"); return out
        }
        if (caf) { out.add("NO DATA"); return out }
        val b = c.chunked(2).map { it.toInt(16) }
        val now = System.currentTimeMillis()
        if (now > sessionUntil) dpids.clear()
        when (b[1]) {
            0x10 -> { sessionUntil = now + sessionMs; if (passes(0x7E8)) out.add("7E8 02 50 03 00 00 00 00 00") }
            0x2C -> {
                if (now > sessionUntil || refuse == hx(b[2])) { if (passes(0x7E8)) out.add("7E8 03 7F 2C 31 00 00 00 00") }
                else { dpids[hx(b[2])] = listOf(b[3] * 256 + b[4], b[5] * 256 + b[6]); if (passes(0x7E8)) out.add("7E8 02 6C ${hx(b[2])} 00 00 00 00 00") }
            }
            0xAA -> {
                val v = values()
                b.drop(3).forEachIndexed { k, d ->
                    if (dropNext && k == 2) { dropNext = false; return@forEachIndexed }
                    val key = hx(d); val def = dpids[key]
                    if (!passes(0x5E8)) return@forEachIndexed
                    if (def == null) out.add("5E8 $key")
                    else out.add("5E8 $key " + def.flatMap { enc(v[it - 0x162F]) }.joinToString(" ") { hx(it) })
                }
                if (out.size == (if (echo) 1 else 0)) out.add("NO DATA")
            }
            else -> out.add("?")
        }
        return out
    }

    override suspend fun write(text: String) {
        require(text.length <= 20) { "write longer than one BLE packet: ${text.length}" }
        partial.append(text)
        if (!partial.endsWith("\r")) return
        val cmd = partial.substring(0, partial.length - 1); partial = StringBuilder()
        sent.add(cmd)
        val reply = reply(cmd).joinToString("\r") + "\r\r>"
        // deliver from another thread in random BLE sized pieces, like Android's Bluetooth callbacks
        thread {
            var i = 0
            while (i < reply.length) {
                val n = 1 + Random.nextInt(20)
                onData?.invoke(reply.substring(i, minOf(reply.length, i + n)))
                i += n
                Thread.sleep(Random.nextLong(0, 3))
            }
        }
    }
}

class CoreTest {
    private fun near(a: Double, b: Double) = abs(a - b) <= 1.0 / 64 + 1e-9

    @Test fun decoding() {
        assertEquals("06AA01FEFDFCFB", Lbz.READ_CMD)
        assertTrue(near(Lbz.balance(0x81, 0x5E), 5.47))
        assertTrue(near(Lbz.balance(0x7F, 0xD1), -0.73))
        val real = listOf("5E8 FE 7F 93 7F F7", "5E8 FD 80 82 7F D1", "5E8 FC 80 17 80 A0", "5E8 FB 7F 7F 7F E8")
        val v = assertNotNull(Lbz.parseRead(real))
        val want = doubleArrayOf(-1.70, -0.14, 2.03, -0.73, 0.36, 2.50, -2.02, -0.38)
        for (i in 0 until 8) assertTrue(abs(v[i] - want[i]) < 0.006, "cyl ${i + 1}: ${v[i]}")
        assertNotNull(Lbz.parseRead(real.map { it.replace(" ", "") }), "replies without spaces")
        assertNull(Lbz.parseRead(real.take(3)), "a missing packet is rejected")
        assertNull(Lbz.parseRead(listOf("5E8 FE", "5E8 FD", "5E8 FC", "5E8 FB")), "empty packets are rejected")
        assertTrue((Lbz.SETUP + Lbz.RESET + Lbz.SESSION + Lbz.READ_CMD + Lbz.PACKETS.map { Lbz.defineCmd(it) }).all { (it + "\r").length <= 20 })
    }

    @Test fun fullFlow() = runBlocking {
        val sim = SimAdapter(sessionMs = 250)
        val raw = StringBuilder()
        val reader = BalanceReader(ElmLink(sim) { _, text -> synchronized(raw) { raw.append(text) } })
        reader.setup()
        assertTrue(!sim.caf && sim.cf == 0x5E8 && sim.cm == 0x5FF && !sim.echo, "setup state")
        reader.define()
        assertEquals(setOf("FE", "FD", "FC", "FB"), sim.dpids.keys)
        var v = assertNotNull(reader.sample())
        assertTrue(near(v[3], 5.33) && near(v[0], -2.5))
        delay(400) // session lapses
        val before = sim.sent.size
        v = assertNotNull(reader.sample(), "reads after the session lapsed")
        assertTrue(near(v[3], 5.33))
        assertTrue(sim.sent.drop(before).contains("021003"), "reopened the session")
        sim.dropNext = true
        assertNotNull(reader.sample(), "recovers from a dropped packet")
        assertTrue(reader.restore(), "restore is confirmed")
        assertTrue(sim.caf && sim.cf == null, "restore puts the adapter back to defaults")
        assertTrue(raw.contains(">"), "raw traffic is passed on")
    }

    @Test fun refusedPacketNamesIt() = runBlocking {
        val reader = BalanceReader(ElmLink(SimAdapter(refuse = "FC")))
        reader.setup()
        val e = runCatching { reader.define() }.exceptionOrNull()
        assertTrue(e is ElmException && e.message!!.contains("packet FC"), "got: ${e?.message}")
    }

    @Test fun silentAdapterTimesOut() = runBlocking {
        val dead = object : Transport { override var onData: ((String) -> Unit)? = null; override suspend fun write(text: String) {} }
        val e = runCatching { ElmLink(dead).send("ATI", 200) }.exceptionOrNull()
        assertTrue(e is ElmException && e.message!!.contains("No reply"))
    }

    @Test fun logJumpsCsvAndReload() = runBlocking {
        val sim = SimAdapter()
        val reader = BalanceReader(ElmLink(sim)); reader.setup(); reader.define()
        val f = File.createTempFile("lbz", ".log"); f.delete()
        val zone = TimeZone.getTimeZone("America/Edmonton")
        val log = BalanceLog(f, zone)
        val t = 1_798_600_000_000L
        assertTrue(log.add(t, reader.sample()!!).isEmpty())
        sim.cyl4High = false
        val j = log.add(t + 3000, reader.sample()!!)
        assertEquals(1, j.size, "only cylinder 4 counts as a jump: $j")
        assertEquals(4, j[0].cyl); assertTrue(near(j[0].from, 5.33) && near(j[0].to, -0.73))
        val csv = log.csv().trim().lines()
        assertEquals("time,cyl1,cyl2,cyl3,cyl4,cyl5,cyl6,cyl7,cyl8,sum", csv[0])
        assertEquals(3, csv.size)
        assertTrue(Regex("^\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d,").containsMatchIn(csv[1]))
        val again = BalanceLog(f, zone)
        assertEquals(2, again.rows.size, "log reloads from its file")
        assertEquals(1, again.jumps.size, "jumps are rebuilt on reload")
        again.clear()
        assertTrue(!f.exists() && BalanceLog(f, zone).rows.isEmpty(), "clear empties the file")
    }
}
