package ca.silljer.lbzbalance.core

import kotlinx.coroutines.delay

/**
 * Runs [run], and runs it again when the adapter drops out, so one Bluetooth hiccup does not end a long log.
 *
 * [run] is given the number of tries since the last good reading (0 the first time) and a function to call after
 * each good reading. Only a run that has been reading is worth going back for: a first connection that fails, an ECM
 * that stops answering (key off) and a Stop all end it, by throwing.
 */
suspend fun keepGoing(
    status: (String, Boolean) -> Unit,
    maxTries: Int = 10,
    pauseMs: (Int) -> Long = { minOf(5_000L * it, 30_000L) },
    run: suspend (tries: Int, gotReading: () -> Unit) -> Unit,
) {
    var hasRead = false
    var tries = 0
    while (true) {
        try {
            run(tries) {
                hasRead = true
                tries = 0
            }
            return
        } catch (e: LinkException) {
            if (!hasRead || tries >= maxTries) throw e
            tries++
            status("${e.message?.trimEnd('.')}. Reconnecting, try $tries of $maxTries...", true)
            delay(pauseMs(tries))
        }
    }
}
