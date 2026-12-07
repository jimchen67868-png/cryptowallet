package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.math.BigInteger

/**
 * Checked against a REAL quote captured from the 0x Swap API through our proxy (Base, 0.001 WETH -> USDC, AllowanceHolder).
 * The only edit to the capture: the wallet address that was in it (the recipient) is replaced by 0x1111...1111.
 * Not covered: the live on-chain Settler registry check (needs a node) and any chain other than Base.
 */
class ZeroXTest {
    private val base = 8453L
    private val user = "0x" + "11".repeat(20)
    private val weth = SwapAsset("0x4200000000000000000000000000000000000006", "WETH", 18)
    private val usdc = SwapAsset("0x833589fcd6edb6e08f4c7c32d4f71b54bda02913", "USDC", 6)
    private val amount = BigInteger("1000000000000000")
    private val holder = "0x0000000000001ff3684f28c67538d4d072c22734"
    private val settler = "0x103502909141f7025a94b7b99a276dcd128e21a8"

    private val json = javaClass.getResourceAsStream("/zerox/base_weth_usdc_quote.json")!!.bufferedReader().readText()
    private val q = ZeroXGuard.parse(json)

    private fun validate(
        quote: ZeroXQuote = q, chainId: Long = base, user: String = this.user, from: SwapAsset = weth, to: SwapAsset = usdc,
        amountIn: BigInteger = amount, slippageBps: Int = 100
    ) = ZeroXGuard.validate(chainId, quote, user, from, to, amountIn, slippageBps)

    private fun withData(data: String) = ZeroXQuote(q.buyAmount, q.minBuyAmount, q.sellAmount, q.sellToken, q.buyToken, q.allowanceTarget, q.to, data, q.value)

    /** Replaces [hexLen] hex chars of the call data, starting [offset] chars after the first occurrence of [marker]. */
    private fun patch(marker: String, offset: Int, replacement: String): String {
        val i = q.data.indexOf(marker)
        assertTrue("marker $marker not found", i >= 0)
        val at = i + offset
        return q.data.substring(0, at) + replacement + q.data.substring(at + replacement.length)
    }

    @Test fun parsesTheRealQuote() {
        assertEquals(BigInteger("1394865"), q.buyAmount)
        assertEquals(BigInteger("1380916"), q.minBuyAmount)
        assertEquals(amount, q.sellAmount)
        assertEquals(holder, q.to)
        assertEquals(holder, q.allowanceTarget)
        assertEquals(BigInteger.ZERO, q.value)
        assertTrue(q.data.startsWith("0x2213bc0b"))
    }

    // The capture was made without a slippage parameter, so 0x used its default 1%. The app asks for 0.5%, which 0x then honours with
    // a tighter minimum; against this 1% capture the guard correctly refuses a 0.5% limit (see refusesAMinimumBelowWhatTheUserAskedFor).
    @Test fun theRealQuotePassesAtItsOwnOnePercentSlippage() {
        assertNull(validate(slippageBps = 100))
        assertNull(validate(slippageBps = 150))
    }

    @Test fun decodesExactlyWhatWasCaptured() {
        val e = ZeroXGuard.decodeExec(q.data)!!
        assertEquals(settler, e.operator)
        assertEquals(settler, e.target)
        assertEquals(weth.id, e.token)
        assertEquals(amount, e.amount)
        assertEquals(settler, ZeroXGuard.settlerOf(q.data))
        val i = ZeroXGuard.decodeExecute(e.inner)!!
        assertEquals(user, i.recipient)
        assertEquals(usdc.id, i.buyToken)
        assertEquals(q.minBuyAmount, i.minAmountOut) // 0x's own minimum equals what the call enforces
    }

    @Test fun minimumOutputMatchesOurSlippageMath() {
        assertEquals(q.minBuyAmount, SwapGuard.minOut(q.buyAmount, 100)) // the quote was made at 0x's default 1%
    }

    @Test fun refusesAnotherRecipient() {
        assertTrue(validate(user = "0x" + "22".repeat(20))!!.contains("different address"))
    }

    @Test fun refusesAnotherBuyToken() {
        val bad = patch("1fff991f", 8 + 64 + 24, "dac17f958d2ee523a2206206994597c13d831ec7")
        assertTrue(validate(withData(bad))!!.contains("different token"))
    }

    @Test fun refusesAMinimumBelowTheSlippageLimit() {
        // minAmountOut word of the slippage struct: set it to 1 (a swap that would accept almost nothing)
        val bad = patch("1fff991f", 8 + 128, "0".repeat(63) + "1")
        assertTrue(validate(withData(bad))!!.contains("slippage limit"))
        val zero = patch("1fff991f", 8 + 128, "0".repeat(64))
        assertTrue(validate(withData(zero))!!.contains("slippage limit"))
    }

    @Test fun refusesAMinimumBelowWhatTheUserAskedFor() {
        // the real call has a 1% minimum; stricter limits (0.5%, 0.1%) must not accept it
        assertTrue(validate(slippageBps = 50)!!.contains("slippage limit"))
        assertTrue(validate(slippageBps = 10)!!.contains("slippage limit"))
    }

    @Test fun refusesADifferentAmountOrToken() {
        val moreAmount = patch("2213bc0b", 8 + 64 * 2, "0".repeat(48) + "00038d7ea4c68001")
        assertTrue(validate(withData(moreAmount))!!.contains("different amount"))
        val otherToken = patch("2213bc0b", 8 + 64 + 24, "dac17f958d2ee523a2206206994597c13d831ec7")
        assertTrue(validate(withData(otherToken))!!.contains("different token"))
    }

    @Test fun refusesWhenFundsGoToADifferentContractThanTheOneThatRuns() {
        val bad = patch("2213bc0b", 8 + 64 * 3 + 24, "deadbeef".repeat(5))
        assertTrue(validate(withData(bad))!!.contains("different contract"))
    }

    @Test fun refusesAWrongContractOrValueOrSelectors() {
        val wrongTo = ZeroXQuote(q.buyAmount, q.minBuyAmount, q.sellAmount, q.sellToken, q.buyToken, q.allowanceTarget, settler, q.data, q.value)
        assertTrue(validate(wrongTo)!!.contains("Unexpected 0x contract"))
        val wrongTarget = ZeroXQuote(q.buyAmount, q.minBuyAmount, q.sellAmount, q.sellToken, q.buyToken, settler, q.to, q.data, q.value)
        assertTrue(validate(wrongTarget)!!.contains("allowance target"))
        val withValue = ZeroXQuote(q.buyAmount, q.minBuyAmount, q.sellAmount, q.sellToken, q.buyToken, q.allowanceTarget, q.to, q.data, BigInteger.ONE)
        assertTrue(validate(withValue)!!.contains("native coin"))
        assertTrue(validate(withData("0xa9059cbb" + q.data.substring(10)))!!.startsWith("Unrecognised 0x call data (function 0xa9059cbb"))
        val innerBad = patch("1fff991f", 0, "deadbeef")
        assertTrue(validate(withData(innerBad))!!.startsWith("Unrecognised 0x settler call (function 0xdeadbeef"))
    }

    @Test fun refusesMalformedCallData() {
        assertNotNull(validate(withData(q.data + "00")))                          // extra byte
        assertNotNull(validate(withData(q.data.dropLast(2))))                     // missing byte
        assertNotNull(validate(withData(q.data + "00".repeat(32))))               // extra word
        assertNotNull(validate(withData(patch("2213bc0b", 8 + 64 * 4, "0".repeat(62) + "c0")))) // non-canonical offset
        assertNotNull(validate(withData(patch("2213bc0b", 8 + 64 * 5, "f".repeat(64)))))        // absurd length
        assertNotNull(validate(withData(patch("2213bc0b", 8, "1".repeat(24)))))               // dirty address padding
        assertNotNull(validate(withData("0x2213bc0b")))
        assertNotNull(validate(withData("0x")))
        assertNotNull(validate(withData("0x2213bc0bzz" + "0".repeat(6 * 64 - 2))))
        assertNull(ZeroXGuard.settlerOf("0x1234"))
    }

    // The only capture is from Base, so this shows the pins work per chain, not that quotes from the other chains were seen.
    @Test fun theSameChecksApplyOnEveryPinnedChain() {
        for (id in ZeroXGuard.ALLOWANCE_HOLDER.keys) assertNull("chain $id", validate(chainId = id))
        val elsewhere = ZeroXQuote(q.buyAmount, q.minBuyAmount, q.sellAmount, q.sellToken, q.buyToken, q.allowanceTarget, "0x" + "ab".repeat(20), q.data, q.value)
        for (id in ZeroXGuard.ALLOWANCE_HOLDER.keys) assertTrue("chain $id", validate(elsewhere, chainId = id)!!.contains("Unexpected 0x contract"))
    }

    @Test fun refusesAnythingThatDoesNotMatchTheRequest() {
        assertTrue(validate(amountIn = BigInteger("2000000000000000"))!!.contains("does not match"))
        assertTrue(validate(from = usdc, to = weth)!!.contains("does not match"))
        assertTrue(validate(chainId = 10L)!!.contains("not enabled")) // Optimism: not pinned
        assertTrue(validate(chainId = 43114L)!!.contains("not enabled"))
        assertTrue(validate(from = SwapAsset(null, "ETH", 18))!!.contains("ERC-20"))
        assertTrue(validate(to = SwapAsset(null, "ETH", 18))!!.contains("ERC-20"))
        assertTrue(validate(user = "0x123")!!.contains("Invalid wallet"))
    }

    @Test fun theFiveMainnetsArePinnedToTheCancunAllowanceHolder() {
        assertEquals(setOf(1L, 8453L, 42161L, 137L, 56L), ZeroXGuard.ALLOWANCE_HOLDER.keys)
        for ((_, h) in ZeroXGuard.ALLOWANCE_HOLDER) assertEquals(holder, h)
        assertEquals(holder, ZeroXGuard.ALLOWANCE_HOLDER[base])
        assertEquals("0x00000000000004533fe15556b1e086bb1a72ceae", ZeroXGuard.DEPLOYER)
    }

    // ---- parsing ----

    @Test fun parseRefusesBadResponses() {
        for (body in listOf("not json", """{"liquidityAvailable":false}""", """{"liquidityAvailable":true}""",
            """{"liquidityAvailable":true,"transaction":{"to":"0x1","data":"0x","value":"0"},"buyAmount":"abc","minBuyAmount":"1","sellAmount":"1"}""",
            """{"liquidityAvailable":true,"transaction":{"to":"0x1","data":"0x","value":"-1"},"buyAmount":"1","minBuyAmount":"1","sellAmount":"1"}""")) {
            try { ZeroXGuard.parse(body); fail(body) } catch (e: Exception) { /* expected */ }
        }
    }

    @Test fun parseToleratesANullAllowanceTarget() {
        val noTarget = json.replace("\"allowanceTarget\": \"$holder\"", "\"allowanceTarget\": null")
        assertNull(ZeroXGuard.parse(noTarget).allowanceTarget)
    }

    // ---- the proxy client ----

    private val token = "proxy-token-0123456789"

    @Test fun clientNeedsHttpsAndAToken() {
        assertFalse(ZeroXProxyClient("", token).isConfigured)
        assertFalse(ZeroXProxyClient("http://x.example", token).isConfigured)
        assertFalse(ZeroXProxyClient("https://x.example", " ").isConfigured)
        assertTrue(ZeroXProxyClient("https://x.example/", token).isConfigured)
    }

    @Test fun problemExplainsWhyItIsNotConfiguredWithoutShowingTheToken() {
        assertNull(ZeroXProxyClient("https://x.example", token).problem())
        assertTrue(ZeroXProxyClient("", "").problem()!!.contains("both empty"))
        assertTrue(ZeroXProxyClient("", token).problem()!!.contains("ZEROX_PROXY_URL is empty"))
        assertTrue(ZeroXProxyClient("https://x.example", "").problem()!!.contains("ZEROX_PROXY_TOKEN is empty"))
        // "https://" alone becomes "https:" once the trailing slash is trimmed, so it gets the same "just the address" message
        assertTrue(ZeroXProxyClient("https://", token).problem()!!.contains("must be just the address"))
        val pasted = ZeroXProxyClient("export ZPROXY=https://wallet.example.workers.dev", token).problem()!!
        assertTrue(pasted.contains("must be just the address") && pasted.contains("export ZPROXY="))
        assertFalse(pasted.contains("wallet.example")) // only the first 14 characters are echoed
        assertFalse(ZeroXProxyClient("http://x.example", token).problem()!!.contains(token))
    }

    @Test fun clientBuildsTheProxyRequestAndParsesTheReply() {
        var seenUrl = ""
        var seenHeaders: Map<String, String> = emptyMap()
        val c = ZeroXProxyClient("https://wallet-zerox.example/", token) { url, headers -> seenUrl = url; seenHeaders = headers; 200 to json }
        val r = c.quote(base, weth.id!!, usdc.id!!, amount, user, 50)
        assertEquals(
            "https://wallet-zerox.example/swap/allowance-holder/quote?chainId=8453&sellToken=${weth.id}&buyToken=${usdc.id}&sellAmount=1000000000000000&taker=$user&slippageBps=50",
            seenUrl
        )
        assertEquals(token, seenHeaders["X-App-Token"])
        assertEquals(q.buyAmount, r.buyAmount)
    }

    @Test fun clientErrorsAreReadableAndNeverContainTheToken() {
        fun fails(status: Int, body: String): String {
            val c = ZeroXProxyClient("https://x.example", token) { _, _ -> status to body }
            try { c.quote(base, weth.id!!, usdc.id!!, amount, user, 50); fail() } catch (e: IOException) { return e.message!! }
            return ""
        }
        assertTrue(fails(401, """{"code":"proxy_unauthorized","message":"x"}""").contains("rejected this app's token"))
        assertTrue(fails(502, """{"code":"proxy_upstream_rejected_key"}""").contains("unavailable"))
        assertTrue(fails(429, "{}").contains("rate limiting"))
        assertTrue(fails(400, """{"code":"proxy_bad_request","message":"Invalid value for taker"}""").contains("Invalid value for taker"))
        assertTrue(fails(404, "<html>").contains("HTTP 404"))
        val boom = ZeroXProxyClient("https://x.example", token) { _, _ -> throw IOException("failed for $token") }
        try { boom.quote(base, weth.id!!, usdc.id!!, amount, user, 50); fail() } catch (e: IOException) { assertFalse(e.message!!.contains(token)) }
        val off = ZeroXProxyClient("", "")
        try { off.quote(base, weth.id!!, usdc.id!!, amount, user, 50); fail() } catch (e: IOException) { assertTrue(e.message!!.contains("not set up")) }
    }
}
