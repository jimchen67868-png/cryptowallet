package com.example.wallet.ui

import com.example.wallet.chain.Chain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenMemoryTest {
    private val now = 1_000_000_000L

    @Test fun safePagesRoundTrip() {
        for (s in listOf(Screen.Home, Screen.NetworkSettings, Screen.Connect, Screen.Receive(Chain.BNB), Screen.Send(Chain.BASE), Screen.History(Chain.ETH),
            Screen.Swap(Chain.ARB), Screen.Bridge(Chain.BNB))) {
            val code = ScreenMemory.encode(s)!!
            assertEquals(s, ScreenMemory.decode(code, now, now + 1000))
        }
    }

    @Test fun aSelectedTokenIsNotPartOfTheCode() {
        val code = ScreenMemory.encode(Screen.Send(Chain.BNB, null))!!
        assertEquals("send|BNB", code)
        assertTrue(!code.contains("0x"))
    }

    @Test fun pagesWithSecretsOrHalfDoneSetupAreNeverRemembered() {
        for (s in listOf(Screen.Welcome, Screen.ShowBackup, Screen.ConfirmBackup, Screen.Import, Screen.Locked, Screen.MainnetWarning)) {
            assertNull(s.toString(), ScreenMemory.encode(s))
        }
    }

    @Test fun staleOrFutureOrBrokenCodesGiveNothing() {
        val code = "bridge|BNB"
        assertEquals(Screen.Bridge(Chain.BNB), ScreenMemory.decode(code, now, now + ScreenMemory.MAX_AGE_MS))
        assertNull(ScreenMemory.decode(code, now, now + ScreenMemory.MAX_AGE_MS + 1))
        assertNull(ScreenMemory.decode(code, now, now - 1)) // clock went backwards
        assertNull(ScreenMemory.decode(null, now, now))
        for (bad in listOf("", "bridge", "bridge|", "bridge|NOPE", "home|BNB", "network|BNB", "connect|BNB", "send|BNB|extra", "unknown|BNB", "locked", "showbackup", "|BNB")) {
            assertNull(bad, ScreenMemory.decode(bad, now, now))
        }
    }

    @Test fun chainOfFindsTheChain() {
        assertEquals(Chain.BNB, ScreenMemory.chainOf(Screen.Swap(Chain.BNB)))
        assertNull(ScreenMemory.chainOf(Screen.Home))
        assertNull(ScreenMemory.chainOf(Screen.NetworkSettings))
    }
}
