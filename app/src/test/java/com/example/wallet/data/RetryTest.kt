package com.example.wallet.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import com.example.wallet.chain.Chain
import com.example.wallet.ui.Account
import java.io.IOException
import java.math.BigDecimal

class RetryTest {
    @Test fun succeedsAfterTemporaryFailures() = runBlocking {
        var calls = 0; val pauses = ArrayList<Long>()
        val v = Retry.times(attempts = 3, sleep = { pauses.add(it) }) { if (++calls < 3) throw IOException("HTTP 429") else "ok" }
        assertEquals("ok", v); assertEquals(3, calls); assertEquals(listOf(700L, 1400L), pauses)
    }

    @Test fun givesUpWithTheLastError_afterTheAttempts() = runBlocking {
        var calls = 0
        try { Retry.times(attempts = 3, sleep = {}) { calls++; throw IOException("boom $calls") }; fail() }
        catch (e: IOException) { assertEquals("boom 3", e.message) }
        assertEquals(3, calls)
    }

    @Test fun anImmediateSuccess_doesNotWait() = runBlocking {
        val pauses = ArrayList<Long>()
        assertEquals(5, Retry.times(sleep = { pauses.add(it) }) { 5 })
        assertTrue(pauses.isEmpty())
    }

    @Test fun cancellationIsNeverRetried() = runBlocking {
        var calls = 0
        try { Retry.times(attempts = 3, sleep = {}) { calls++; throw CancellationException("cancelled") }; fail() }
        catch (e: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun accountKeepsItsLastBalance_whenARefreshFails() {
        val a = Account(Chain.LTC, "ltc1qx", BigDecimal("0.189"))
        val failed = a.afterRefresh(null, IOException("HTTP 429: Too Many Requests"))
        assertEquals(BigDecimal("0.189"), failed.balance)
        assertTrue(failed.error); assertEquals("HTTP 429: Too Many Requests", failed.errorDetail)
        val ok = failed.afterRefresh(BigDecimal("0.2"), null)
        assertEquals(BigDecimal("0.2"), ok.balance); assertEquals(false, ok.error); assertEquals(null, ok.errorDetail)
    }

    @Test fun anAccountThatNeverLoaded_staysUnavailable_withAReason() {
        val failed = Account(Chain.TRX, "T1").afterRefresh(null, null)
        assertEquals(null, failed.balance); assertTrue(failed.error); assertEquals("no answer", failed.errorDetail)
        val long = Account(Chain.TRX, "T1").afterRefresh(null, IOException("x".repeat(500)))
        assertEquals(120, long.errorDetail!!.length)
    }
}
