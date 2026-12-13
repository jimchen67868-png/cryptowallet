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
 * Checked against a REAL 0x Cross-Chain API response (Base USDC -> Arbitrum USDC, 10 USDC) captured through our proxy. The file keeps the
 * Across quote and the Relay quote (the Mayan quote was left out); the only edit is that the wallet address inside them is replaced by
 * 0x1111...1111. Not covered: the live registry check (needs a node), and any chain pair other than Base to Arbitrum.
 */
class ZeroXBridgeTest {
    private val user = "0x" + "11".repeat(20)
    private val usdcBase = "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913"
    private val usdcArb = "0xaf88d065e77c8cc2239327c5edb3a432268e5831"
    private val amount = BigInteger("10000000")
    private val baseSpoke = AcrossRoutes.MAINNET.first { it.chain == Chain.BASE }.spokePool
    private val bridgeSettler = "0x7d19077317b7574cd01aafa143e5e09f0f4df466"

    private val json = javaClass.getResourceAsStream("/zerox/base_to_arbitrum_usdc_cross_chain.json")!!.bufferedReader().readText()
    private val quotes = ZeroXBridgeGuard.parse(json)
    private val across = quotes.first { it.provider == "across_v4" }
    private val relay = quotes.first { it.provider == "relay" }

    private fun validate(
        q: ZeroXBridgeQuote = across, origin: Long = 8453L, dest: Long = 42161L, spoke: String = baseSpoke, user: String = this.user,
        sell: String = usdcBase, buy: String = usdcArb, amountIn: BigInteger = amount, inDec: Int = 6, outDec: Int = 6
    ) = ZeroXBridgeGuard.validate(q, origin, dest, spoke, user, sell, buy, amountIn, inDec, outDec)

    private fun withData(data: String, q: ZeroXBridgeQuote = across) = ZeroXBridgeQuote(
        q.provider, q.originChainId, q.destChainId, q.sellToken, q.buyToken, q.sellAmount, q.buyAmount, q.minBuyAmount,
        q.etaSeconds, q.hasNativeFee, q.allowanceTarget, q.to, data, q.value
    )

    /** Replaces hex chars of the call data, starting [offset] chars after the (unique) [marker]. */
    private fun patch(marker: String, offset: Int, replacement: String): String {
        val d = across.data
        assertEquals("marker $marker must be unique", d.indexOf(marker), d.lastIndexOf(marker))
        val at = d.indexOf(marker) + offset
        assertTrue(at > 0)
        return d.substring(0, at) + replacement + d.substring(at + replacement.length)
    }

    private fun word(n: BigInteger) = n.toString(16).padStart(64, '0')
    private val depositStart = 8 + 3 * 64 // depositData begins this many chars after the Across action selector

    @Test fun parsesTheRealResponse() {
        assertEquals(2, quotes.size)
        assertEquals(BigInteger("9979403"), across.buyAmount)
        assertEquals(BigInteger("9979403"), across.minBuyAmount)
        assertEquals(amount, across.sellAmount)
        assertEquals(8453L, across.originChainId)
        assertEquals(42161L, across.destChainId)
        assertFalse(across.hasNativeFee)
        assertEquals(BigInteger.ZERO, across.value)
        assertEquals(1L, across.etaSeconds)
        assertTrue(across.data.startsWith("0x2213bc0b"))
    }

    @Test fun theRealAcrossQuotePassesEveryCheck() {
        assertNull(validate())
    }

    @Test fun decodesExactlyWhatWasCaptured() {
        val d = ZeroXBridgeGuard.decode(across.data)!!
        assertEquals(bridgeSettler, d.operator)
        assertEquals(usdcBase, d.execToken)
        assertEquals(amount, d.execAmount)
        assertEquals(bridgeSettler, d.transferRecipient)
        assertEquals(amount, d.transferAmount)
        assertEquals(BigInteger.valueOf(1500), d.feePerMillion)        // 1500 / 1,000,000 = 0.15% of 10 USDC = 15,000
        assertEquals(usdcBase, d.feePool)
        assertEquals(baseSpoke.lowercase(), d.spokePool)
        assertEquals(user, d.depositor)
        assertEquals(user, d.recipient)
        assertEquals(usdcBase, d.inputToken)
        assertEquals(usdcArb, d.outputToken)
        assertEquals(BigInteger("9984999"), d.inputAmount)
        assertEquals(BigInteger("9979403"), d.outputAmount)
        assertEquals(BigInteger.valueOf(42161), d.destChainId)
        assertEquals(bridgeSettler, ZeroXBridgeGuard.settlerOf(across.data))
    }

    @Test fun otherProvidersAreNeverSigned() {
        // Relay hides the destination behind an order id, so even a well-formed Relay quote is refused.
        assertTrue(validate(relay)!!.contains("Only Across routes"))
        assertNull("not decodable as an Across route", ZeroXBridgeGuard.decode(relay.data))
        val renamed = ZeroXBridgeQuote("mayan_swift", 8453, 42161, usdcBase, usdcArb, amount, across.buyAmount, across.minBuyAmount, 7, false, across.allowanceTarget, across.to, across.data, across.value)
        assertTrue(validate(renamed)!!.contains("Only Across routes"))
    }

    @Test fun refusesAnotherRecipientOrDepositor() {
        assertTrue(validate(user = "0x" + "22".repeat(20))!!.contains("different address"))
        val badRecipient = patch("ed850c26", depositStart + 64 + 24, "22".repeat(20))
        assertTrue(validate(withData(badRecipient))!!.contains("different address"))
        val badDepositor = patch("ed850c26", depositStart + 24, "22".repeat(20))
        assertTrue(validate(withData(badDepositor))!!.contains("different address"))
    }

    @Test fun refusesAnotherBridgeContract() {
        assertTrue(validate(spoke = "0x" + "ab".repeat(20))!!.contains("pinned Across SpokePool"))
        val badSpoke = patch("ed850c26", 8 + 24, "ab".repeat(20))
        assertTrue(validate(withData(badSpoke))!!.contains("pinned Across SpokePool"))
    }

    @Test fun refusesAnotherDestinationOrToken() {
        val badChain = patch("ed850c26", depositStart + 6 * 64, word(BigInteger.ONE))
        assertTrue(validate(withData(badChain))!!.contains("different network"))
        val badOut = patch("ed850c26", depositStart + 3 * 64 + 24, "dac17f958d2ee523a2206206994597c13d831ec7")
        assertTrue(validate(withData(badOut))!!.contains("different tokens"))
        val badIn = patch("ed850c26", depositStart + 2 * 64 + 24, "dac17f958d2ee523a2206206994597c13d831ec7")
        assertTrue(validate(withData(badIn))!!.contains("different tokens"))
        assertTrue(validate(dest = 1L)!!.contains("does not match"))
        assertTrue(validate(buy = "0x" + "33".repeat(20))!!.contains("does not match"))
    }

    @Test fun refusesAmountsThatDoNotMatch() {
        assertTrue(validate(amountIn = BigInteger("20000000"))!!.contains("does not match"))
        val smallDeposit = patch("ed850c26", depositStart + 4 * 64, word(BigInteger("9000000")))
        assertTrue(validate(withData(smallDeposit))!!.contains("deposits less"))
        val moreThanSent = patch("ed850c26", depositStart + 4 * 64, word(BigInteger("10000001")))
        assertTrue(validate(withData(moreThanSent))!!.contains("deposits less"))
        val lowOut = patch("ed850c26", depositStart + 5 * 64, word(BigInteger("9000000")))
        assertTrue(validate(withData(lowOut))!!.contains("pay out too little"))
        val execBig = patch("2213bc0b", 8 + 2 * 64, word(BigInteger("20000000")))
        assertNotNull(validate(withData(execBig)))
        val transferBig = patch("c1fb425e", 8 + 2 * 64, word(BigInteger("9000000")))
        assertTrue(validate(withData(transferBig))!!.contains("does not receive exactly"))
    }

    @Test fun refusesAFeeAboveTheCap() {
        val fine = patch("38c9c147", 8 + 64, word(BigInteger.valueOf(5000)))
        assertNull(validate(withData(fine)))
        val tooBig = patch("38c9c147", 8 + 64, word(BigInteger.valueOf(5001)))
        assertTrue(validate(withData(tooBig))!!.contains("fee is larger"))
        val wholeBalance = patch("38c9c147", 8 + 64, word(BigInteger.valueOf(1_000_000)))
        assertTrue(validate(withData(wholeBalance))!!.contains("fee is larger"))
        val otherToken = patch("38c9c147", 8 + 24, "dac17f958d2ee523a2206206994597c13d831ec7")
        assertTrue(validate(withData(otherToken))!!.contains("different token"))
        val otherPool = patch("38c9c147", 8 + 2 * 64 + 24, "dac17f958d2ee523a2206206994597c13d831ec7")
        assertTrue(validate(withData(otherPool))!!.contains("different token"))
    }

    @Test fun refusesAnythingThatIsNotExactlyTheCapturedShape() {
        // a message (code that would run on the destination chain) is never allowed
        val message = patch("ed850c26", depositStart + 12 * 64, word(BigInteger.ONE))
        assertTrue(validate(withData(message))!!.startsWith("Unrecognised 0x bridge call data"))
        val msgOffset = patch("ed850c26", depositStart + 11 * 64, word(BigInteger.valueOf(0x1a0)))
        assertTrue(validate(withData(msgOffset))!!.startsWith("Unrecognised"))
        // a fourth action, wrong order, wrong selectors
        assertTrue(validate(withData(patch("3cdfaf67", 8 + 128, word(BigInteger.valueOf(4)))))!!.startsWith("Unrecognised"))
        assertTrue(validate(withData(patch("3cdfaf67", 8, word(BigInteger.valueOf(0x60)))))!!.startsWith("Unrecognised"))
        assertTrue(validate(withData(patch("ed850c26", 0, "deadbeef")))!!.startsWith("Unrecognised"))
        assertTrue(validate(withData(patch("c1fb425e", 0, "deadbeef")))!!.startsWith("Unrecognised"))
        assertTrue(validate(withData(patch("38c9c147", 0, "deadbeef")))!!.startsWith("Unrecognised"))
        assertTrue(validate(withData(patch("3cdfaf67", 0, "deadbeef")))!!.startsWith("Unrecognised"))
        // the fee step must be transfer(recipient, 0); anything else is not accepted
        assertTrue(validate(withData(patch("a9059cbb", 0, "095ea7b3")))!!.startsWith("Unrecognised"))
        assertTrue(validate(withData(patch("a9059cbb", 8 + 64, word(BigInteger.ONE))))!!.startsWith("Unrecognised"))
        // sizes, extra and missing bytes, dirty padding
        assertNotNull(validate(withData(across.data + "00")))
        assertNotNull(validate(withData(across.data.dropLast(2))))
        assertNotNull(validate(withData(across.data + "00".repeat(32))))
        assertNotNull(validate(withData(across.data.dropLast(2) + "ff")))
        assertNotNull(validate(withData("0x")))
    }

    @Test fun refusesRoutesThatWantNativeCoinOrAnotherContract() {
        val withFee = ZeroXBridgeQuote("across_v4", 8453, 42161, usdcBase, usdcArb, amount, across.buyAmount, across.minBuyAmount, 1, true, across.allowanceTarget, across.to, across.data, across.value)
        assertTrue(validate(withFee)!!.contains("native-coin"))
        val withValue = ZeroXBridgeQuote("across_v4", 8453, 42161, usdcBase, usdcArb, amount, across.buyAmount, across.minBuyAmount, 1, false, across.allowanceTarget, across.to, across.data, BigInteger.ONE)
        assertTrue(validate(withValue)!!.contains("native-coin"))
        val elsewhere = ZeroXBridgeQuote("across_v4", 8453, 42161, usdcBase, usdcArb, amount, across.buyAmount, across.minBuyAmount, 1, false, across.allowanceTarget, "0x" + "ab".repeat(20), across.data, across.value)
        assertTrue(validate(elsewhere)!!.contains("Unexpected 0x contract"))
        val otherTarget = ZeroXBridgeQuote("across_v4", 8453, 42161, usdcBase, usdcArb, amount, across.buyAmount, across.minBuyAmount, 1, false, bridgeSettler, across.to, across.data, across.value)
        assertTrue(validate(otherTarget)!!.contains("allowance target"))
        assertTrue(validate(origin = 10L)!!.contains("not enabled"))
        assertTrue(validate(spoke = "")!!.contains("No Across SpokePool"))
    }

    @Test fun parseRefusesBadResponses() {
        for (body in listOf("not json", """{"liquidityAvailable":false}""", """{"liquidityAvailable":true}""")) {
            try { ZeroXBridgeGuard.parse(body); fail(body) } catch (e: Exception) { /* expected */ }
        }
        assertTrue(ZeroXBridgeGuard.parse("""{"liquidityAvailable":true,"quotes":[{"steps":[]},{"junk":1}]}""").isEmpty())
    }

    @Test fun offersNameTheRoutesTheWalletCannotRead() {
        val twoStep = """{"liquidityAvailable":true,"quotes":[
            {"steps":[{"type":"swap"},{"type":"bridge","provider":"near_intents"}]},
            {"steps":[{"type":"bridge","provider":"mayan_swift"}]},
            {"junk":1}]}"""
        val o = ZeroXBridgeGuard.parseOffers(twoStep)
        assertTrue(o.quotes.isEmpty())
        assertEquals(listOf("swap+near_intents", "mayan_swift", "unknown"), o.skipped)
        assertEquals("the raw reply is kept so the app can offer it for copying", twoStep, o.raw)
        val real = ZeroXBridgeGuard.parseOffers(json)
        assertEquals(listOf("across_v4", "relay"), real.quotes.map { it.provider })
        assertTrue(real.skipped.isEmpty())
    }

    // ---- client ----

    private val token = "proxy-token-0123456789"

    @Test fun clientAsksForRoutesThroughTheProxyAndParsesThem() {
        var seen = ""
        var headers: Map<String, String> = emptyMap()
        val c = ZeroXProxyClient("https://wallet-zerox.example/", token) { url, h -> seen = url; headers = h; 200 to json }
        val r = c.crossChainQuotes(8453L, 42161L, usdcBase, usdcArb, amount, user, 50)
        assertEquals(2, r.size)
        assertEquals(
            "https://wallet-zerox.example/cross-chain/quotes?originChain=8453&destinationChain=42161&sellToken=$usdcBase&buyToken=$usdcArb" +
                "&sellAmount=10000000&originAddress=$user&destinationAddress=$user&sortQuotesBy=price&maxNumQuotes=10&slippageBps=50",
            seen
        )
        assertEquals(token, headers["X-App-Token"])
    }

    @Test fun clientCrossChainErrorsAreReadable() {
        val c = ZeroXProxyClient("https://x.example", token) { _, _ -> 400 to """{"code":"proxy_bad_request","message":"Invalid value for originAddress"}""" }
        try { c.crossChainQuotes(8453L, 42161L, usdcBase, usdcArb, amount, user, 50); fail() } catch (e: IOException) {
            assertTrue(e.message!!.contains("Invalid value for originAddress"))
        }
        val off = ZeroXProxyClient("", "")
        try { off.crossChainQuotes(8453L, 42161L, usdcBase, usdcArb, amount, user, 50); fail() } catch (e: IOException) {
            assertTrue(e.message!!.contains("not set up"))
        }
    }

    // ---- BNB Chain -> Base, a second real capture: 18-decimal USDC in, 6-decimal USDC out, BNB's own SpokePool and bridge Settler ----

    private val bnbJson = javaClass.getResourceAsStream("/zerox/bnb_to_base_usdc_cross_chain.json")!!.bufferedReader().readText()
    private val bnb = ZeroXBridgeGuard.parse(bnbJson).single()
    private val usdcBnb = "0x8ac76a51cc950d9822d68b83fe1ad97b32cd580d"
    private val tenBnb = BigInteger("10000000000000000000")
    private val bnbSpoke = "0x4e8e101924ede233c13e2d8622dc8aed2872d505"

    private fun validateBnb(
        q: ZeroXBridgeQuote = bnb, spoke: String = bnbSpoke, inDec: Int = 18, outDec: Int = 6, amountIn: BigInteger = tenBnb
    ) = ZeroXBridgeGuard.validate(q, 56L, 8453L, spoke, user, usdcBnb, usdcBase, amountIn, inDec, outDec)

    @Test fun theRealBnbQuotePassesEveryCheck() {
        assertNull(validateBnb())
        val d = ZeroXBridgeGuard.decode(bnb.data)!!
        assertEquals("0xb9a4e0a41baae159596fa6bd4e73d0dafe3c15d8", d.operator) // BNB's bridge Settler differs from Base's: only the registry can confirm it
        assertEquals(bnbSpoke, d.spokePool)
        assertEquals(BigInteger("9984999999999999999"), d.inputAmount)
        assertEquals(BigInteger("9981597"), d.outputAmount)
        assertEquals(BigInteger.valueOf(8453), d.destChainId)
        assertEquals(BigInteger.valueOf(1500), d.feePerMillion)
    }

    @Test fun theBnbSpokePoolIsPinnedFromAcrossDocs() {
        assertEquals(bnbSpoke, ZeroXBridgeGuard.spokePool(56L))
        assertEquals(baseSpoke, ZeroXBridgeGuard.spokePool(8453L))
        for (id in listOf(1L, 8453L, 42161L, 137L, 56L)) assertNotNull("chain $id", ZeroXBridgeGuard.spokePool(id))
        assertNull(ZeroXBridgeGuard.spokePool(10L))
    }

    @Test fun decimalsMustBeGivenCorrectly() {
        // with the wrong decimals the payout would look like a 99.99999% loss, so the route is refused
        assertTrue(validateBnb(inDec = 6, outDec = 6)!!.contains("pay out too little"))
        assertTrue(validateBnb(spoke = baseSpoke)!!.contains("pinned Across SpokePool"))
    }

    @Test fun payoutCheckWorksAcrossDecimals() {
        val ten18 = BigInteger("10000000000000000000")
        assertTrue(ZeroXBridgeGuard.payoutIsEnough(ten18, 18, BigInteger("9981597"), 6))
        assertTrue(ZeroXBridgeGuard.payoutIsEnough(ten18, 18, BigInteger("9800000"), 6))   // exactly 98%
        assertFalse(ZeroXBridgeGuard.payoutIsEnough(ten18, 18, BigInteger("9799999"), 6))
        assertFalse(ZeroXBridgeGuard.payoutIsEnough(ten18, 18, BigInteger("9000000"), 6))
        assertTrue(ZeroXBridgeGuard.payoutIsEnough(BigInteger("10000000"), 6, BigInteger("9980000000000000000"), 18)) // 6 -> 18 decimals
        assertFalse(ZeroXBridgeGuard.payoutIsEnough(BigInteger("10000000"), 6, BigInteger("9000000000000000000"), 18))
        assertTrue(ZeroXBridgeGuard.payoutIsEnough(BigInteger("10000000"), 6, BigInteger("10000000"), 6))
    }

    @Test fun bnbTamperingIsCaught() {
        val low = bnb.data.let { d ->
            val i = d.indexOf("ed850c26") + 8 + 3 * 64 + 5 * 64
            d.substring(0, i) + word(BigInteger("9000000")) + d.substring(i + 64)
        }
        val noMin = ZeroXBridgeQuote(bnb.provider, 56, 8453, bnb.sellToken, bnb.buyToken, bnb.sellAmount, bnb.buyAmount, BigInteger.ZERO, 3, false, bnb.allowanceTarget, bnb.to, low, bnb.value)
        assertTrue(validateBnb(noMin)!!.contains("pay out too little")) // even with the quote's own minimum removed, the 98% rule catches it
        val badRecipient = bnb.data.let { d ->
            val i = d.indexOf("ed850c26") + 8 + 3 * 64 + 64 + 24
            d.substring(0, i) + "22".repeat(20) + d.substring(i + 40)
        }
        assertTrue(validateBnb(withData(badRecipient, bnb))!!.contains("different address"))
        assertEquals("0xb9a4e0a41baae159596fa6bd4e73d0dafe3c15d8", ZeroXBridgeGuard.settlerOf(bnb.data))
    }

    @Test fun anUnreadableShapeSaysWhichPartIsUnknown() {
        val ok = ZeroXBridgeGuard.decodeDetailed(across.data)
        assertNotNull(ok.first); assertNull(ok.second)
        // not an AllowanceHolder call at all
        assertTrue(ZeroXBridgeGuard.decodeDetailed("0xa9059cbb" + "0".repeat(128)).second!!.contains("not an AllowanceHolder exec call"))
        // another inner function: the message names the inner call and its size
        val swapped = across.data.replace("3cdfaf67", "11223344")
        val why = ZeroXBridgeGuard.decodeDetailed(swapped).second!!
        assertTrue(why, why.contains("inner call 11223344") || why.contains("not an AllowanceHolder exec call"))
        // a changed action selector is named
        val changed = across.data.replace("ed850c26", "99999999")
        val why2 = ZeroXBridgeGuard.decodeDetailed(changed).second!!
        assertTrue(why2, why2.contains("step 3") || why2.contains("99999999"))
        // a real 0x reply of 2026-12-13 (BNB Chain to Ethereum) offered an "Across" route whose third step is a generic BASIC call to another contract
        // with only a hash inside: the wallet must say so, and refuse
        val generic = across.data.replace("ed850c26", "38c9c147")
        val why3 = ZeroXBridgeGuard.decodeDetailed(generic).second!!
        assertTrue(why3, why3.contains("generic call to another contract") && why3.contains("does not show where your funds go"))
        assertNull(ZeroXBridgeGuard.decodeDetailed(generic).first)
        // the quote-level message carries the reason
        val msg = validate(withData(changed))!!
        assertTrue(msg, msg.startsWith("Unrecognised 0x bridge call data (") && msg.contains("): "))
        // describing a lenient list of actions
        assertEquals("not execute()", ZeroXBridgeGuard.describeActions("deadbeef"))
        assertNotNull(ZeroXBridgeGuard.decodeDetailed(across.data).first)
    }
}
