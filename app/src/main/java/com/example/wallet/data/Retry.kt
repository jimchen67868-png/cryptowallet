package com.example.wallet.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Retries a read-only call a couple of times with growing pauses: public servers answer 429 or time out when many requests arrive together. */
object Retry {
    suspend fun <T> times(
        attempts: Int = 3,
        pauseMs: (attempt: Int) -> Long = { 700L * (it + 1) },
        sleep: suspend (Long) -> Unit = { delay(it) },
        block: suspend () -> T
    ): T {
        require(attempts >= 1)
        var last: Throwable? = null
        for (i in 0 until attempts) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e // never swallow a cancelled coroutine
            } catch (e: Throwable) {
                last = e
                if (i < attempts - 1) sleep(pauseMs(i))
            }
        }
        throw last!!
    }
}
