import ca.silljer.lbzbalance.core.ElmException
import ca.silljer.lbzbalance.core.LinkException
import ca.silljer.lbzbalance.core.keepGoing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeepGoingTest {
    private val said = ArrayList<String>()

    /** Plays [script], one step per run. A step says how many readings it gets and how it ends. */
    private fun play(vararg script: Pair<Int, Exception?>, maxTries: Int = 3): Pair<List<Int>, Throwable?> = runBlocking {
        val tries = ArrayList<Int>()
        val end = runCatching {
            keepGoing({ m, _ -> said.add(m) }, maxTries, { 1L }) { n, gotReading ->
                val (readings, ending) = script[tries.size]
                tries.add(n)
                repeat(readings) { gotReading() }
                if (ending != null) throw ending
            }
        }.exceptionOrNull()
        tries to end
    }

    private val drop = LinkException("Bluetooth link dropped.")

    @Test fun reconnectsAfterADropAndStartsCountingAgain() {
        val (tries, end) = play(5 to drop, 0 to drop, 0 to drop, 2 to drop, 1 to null)
        assertEquals(listOf(0, 1, 2, 3, 1), tries)
        assertEquals(null, end)
        assertEquals("Bluetooth link dropped. Reconnecting, try 1 of 3...", said[0])
    }

    @Test fun doesNotRetryAFirstConnectionThatFails() {
        val (tries, end) = play(0 to drop)
        assertEquals(1, tries.size)
        assertTrue(end === drop)
    }

    @Test fun givesUpInTheEnd() {
        val (tries, end) = play(1 to drop, 0 to drop, 0 to drop, 0 to drop)
        assertEquals(4, tries.size)
        assertTrue(end === drop)
    }

    @Test fun stopsWhenTheEcmStopsAnsweringOrStopIsPressed() {
        for (why in listOf(ElmException("key off"), CancellationException("stop"))) {
            val (tries, end) = play(5 to why)
            assertEquals(1, tries.size)
            assertTrue(end is ElmException || end is CancellationException)
        }
    }
}
