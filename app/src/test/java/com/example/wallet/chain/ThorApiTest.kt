package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ThorApi's source handling with a fake network: agreement, disagreement (with retries), failures. */
class ThorApiTest {
    private val a = ThorSource("https://a.test", "Source A")
    private val b = ThorSource("https://b.test", "Source B")
    private val addr1 = "ltc1qvaultoneaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val addr2 = "ltc1qvaulttwobbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

    private fun json(addr: String, router: String? = null) =
        """[{"chain":"LTC","address":"$addr","halted":false,"router":${router?.let { "\"$it\"" } ?: "null"},"dust_threshold":"1000"}]"""

    private class Run(val api: ThorApi, val pauses: MutableList<Long>, val calls: MutableList<String>)

    private fun scenario(responses: (String, Int) -> String): Run {
        val pauses = ArrayList<Long>(); val calls = ArrayList<String>()
        val counts = HashMap<String, Int>()
        val api = ThorApi(
            listOf(a, b),
            fetch = { url ->
                calls.add(url)
                val n = (counts[url] ?: 0) + 1; counts[url] = n
                responses(url, n)
            },
            pauseMs = { pauses.add(it) }
        )
        return Run(api, pauses, calls)
    }

    @Test fun agreement_isImmediate() {
        val r = scenario { _, _ -> json(addr1) }
        val (inbound, err) = r.api.inbound("LTC")
        assertEquals(addr1, inbound!!.address); assertNull(err)
        assertTrue("no waiting when they agree", r.pauses.isEmpty())
        assertEquals(2, r.calls.size)
    }

    @Test fun aBriefDisagreement_isRetried_andThenAccepted() {
        // source B lags for the first two rounds, then catches up (a vault rotation)
        val r = scenario { url, n -> if (url.startsWith("https://b.test") && n < 3) json(addr2) else json(addr1) }
        val (inbound, err) = r.api.inbound("LTC")
        assertEquals(addr1, inbound!!.address); assertNull(err)
        assertEquals(listOf(ThorApi.RETRY_PAUSE_MS, ThorApi.RETRY_PAUSE_MS), r.pauses)
    }

    @Test fun aPersistentDisagreement_isRefused_andShowsWhatEachSourceSaid() {
        val r = scenario { url, _ -> if (url.startsWith("https://b.test")) json(addr2) else json(addr1) }
        val (inbound, err) = r.api.inbound("LTC")
        assertNull(inbound)
        assertTrue(err!!, err.contains("disagree about the vault address") && err.contains("Source A: ltc1qvau\u2026") && err.contains("Source B: ltc1qvau\u2026"))
        assertTrue(err, err.contains("wait a few minutes"))
        assertEquals("tried ${ThorApi.ATTEMPTS} times, waited between", ThorApi.ATTEMPTS - 1, r.pauses.size)
        // the two shortened addresses differ, so a person can compare them
        val shown = Regex("""ltc1q\w{3}\u2026\w{6}""").findAll(err).map { it.value }.toList()
        assertEquals(2, shown.size); assertTrue(shown[0] != shown[1])
    }

    @Test fun aRouterDisagreement_showsTheRouters() {
        val r = scenario { url, _ -> if (url.startsWith("https://b.test")) json(addr1, "0x2222222222222222222222222222222222222222") else json(addr1, "0x1111111111111111111111111111111111111111") }
        val (inbound, err) = r.api.inbound("LTC")
        assertNull(inbound)
        assertTrue(err!!, err.contains("disagree about the router contract") && err.contains("0x111111") && err.contains("0x222222"))
    }

    @Test fun aSourceThatFails_isNamed_andNotRetried() {
        val r = scenario { url, _ -> if (url.startsWith("https://b.test")) throw java.io.IOException("HTTP 403 forbidden") else json(addr1) }
        val (inbound, err) = r.api.inbound("LTC")
        assertNull(inbound)
        assertTrue(err!!, err.contains("Source B: HTTP 403 forbidden"))
        assertTrue("only one round: failures are not disagreements", r.pauses.isEmpty())
        assertEquals(2, r.calls.size)
    }

    @Test fun aMissingChainEntry_isNamed() {
        val r = scenario { url, _ -> if (url.startsWith("https://b.test")) "[]" else json(addr1) }
        val (_, err) = r.api.inbound("LTC")
        assertTrue(err!!, err.contains("Source B: no LTC entry"))
    }

    @Test fun quoteFallsBackToTheNextThorNodeSource() {
        val q = """{"inbound_address":"$addr1","expiry":1800000600,"expected_amount_out":"5","fees":{"total":"1"},"recommended_min_amount_in":"1"}"""
        val api = ThorApi(listOf(a, b), fetch = { url -> if (url.startsWith("https://a.test")) throw java.io.IOException("down") else q }, pauseMs = {})
        assertNotNull(api.quote("LTC.LTC", "ETH.ETH", java.math.BigInteger.TEN, "0xabc"))
    }
}
