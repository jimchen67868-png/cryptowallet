package com.example.wallet.chain

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.time.Instant

/**
 * The SwapKit route. The /v3/swap fixture is a REAL reply captured on 2026-12-09 (10 USDC Base -> Arbitrum, NEAR provider), trimmed to
 * the fields the guard reads; values are unchanged. The /v3/quote shapes are also from that capture (NEAR and FLASHNET routes).
 * Not covered: the live service, that it honours a deposit, and any provider other than NEAR (never accepted).
 */
class SwapKitTest {
    private val me = "0xA3A0FcCdF214159cE35d4A0066Bb32fe10733D67"
    private val meLower = "0xa3a0fccdf214159ce35d4a0066bb32fe10733d67"
    private val deposit = "0x8E11A4f1033606401A47B786574288597ae82541"
    private val baseUsdc = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
    private val amount = BigInteger.valueOf(10_000_000)
    private val now = Instant.parse("2026-12-09T01:03:25Z").epochSecond
    private val valid: (String) -> Boolean = { it.startsWith("0x") && it.length == 42 }

    private val swapFixture = """
{"sellAsset":"BASE.USDC-0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913","sellAmount":"10","buyAsset":"ARB.USDC-0xaf88d065e77c8cC2239327C5EDb3A432268e5831",
"expectedBuyAmount":"9.993067","expectedBuyAmountMaxSlippage":"9.893136","routeId":"cf532d6e-f078-4b47-b284-37c9752e1ea1","providers":["NEAR"],
"legs":[{"provider":"NEAR"}],"warnings":[],"txHint":"simpleTransfer",
"sourceAddress":"0xa3a0fccdf214159ce35d4a0066bb32fe10733d67","destinationAddress":"0xa3a0fccdf214159ce35d4a0066bb32fe10733d67",
"targetAddress":"0x8E11A4f1033606401A47B786574288597ae82541","inboundAddress":"0x8E11A4f1033606401A47B786574288597ae82541","txType":"EVM",
"tx":{"to":"0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913","from":"0xA3A0FcCdF214159cE35d4A0066Bb32fe10733D67","gas":"0x186a0","gasPrice":"0x5b8d80","value":"0x0",
"data":"0xa9059cbb0000000000000000000000008e11a4f1033606401a47b786574288597ae825410000000000000000000000000000000000000000000000000000000000989680"},
"meta":{"nearSignedQuote":{"quoteRequest":{"dry":false,"depositMode":"SIMPLE","swapType":"EXACT_INPUT","slippageTolerance":100,
"originAsset":"nep141:base-0x833589fcd6edb6e08f4c7c32d4f71b54bda02913.omft.near","depositType":"ORIGIN_CHAIN",
"destinationAsset":"nep141:arb-0xaf88d065e77c8cc2239327c5edb3a432268e5831.omft.near","amount":"10000000",
"refundTo":"0xa3a0fccdf214159ce35d4a0066bb32fe10733d67","refundType":"ORIGIN_CHAIN","recipient":"0xa3a0fccdf214159ce35d4a0066bb32fe10733d67",
"recipientType":"DESTINATION_CHAIN","deadline":"2026-12-09T01:33:19.000Z",
"appFees":[{"recipient":"notconfig.near","fee":0},{"recipient":"dde5bb6ba7cee1b4343211a31b4ee3809fac0ca13b38a398c8ec401df658ccdc","fee":1}]},
"quote":{"amountIn":"10000000","amountInUsd":"9.997250000000","minAmountIn":"10000000","amountOut":"9993067","minAmountOut":"9893136","timeEstimate":34,
"depositAddress":"0x8E11A4f1033606401A47B786574288597ae82541"}}}}"""

    private fun fx() = JSONObject(swapFixture)
    private fun plan(routeId: String = "cf532d6e-f078-4b47-b284-37c9752e1ea1") =
        SwapKitPlan(Chain.BASE, Chain.ARB, amount, BigInteger.valueOf(9_993_067), BigInteger.valueOf(9_893_136), meLower, me, routeId, now, 34)
    private fun verdict(j: JSONObject, p: SwapKitPlan = plan(), v: (String) -> Boolean = valid) = SwapKitGuard.checkSwap(j, p, me, now, v)
    private fun nsq(j: JSONObject) = j.getJSONObject("meta").getJSONObject("nearSignedQuote")

    @Test fun realCapturedReply_passes() = assertNull(verdict(fx()))

    @Test fun calldataRecipientMustBeTheDepositAddress() {
        val j = fx(); val t = j.getJSONObject("tx")
        t.put("data", t.getString("data").replace("8e11a4f1033606401a47b786574288597ae82541", "a3a0fccdf214159ce35d4a0066bb32fe10733d67"))
        assertNotNull(verdict(j))
    }

    @Test fun calldataAmountMustMatch() {
        val j = fx(); val t = j.getJSONObject("tx")
        t.put("data", t.getString("data").dropLast(6) + "989681")
        assertTrue(verdict(j)!!.contains("different amount"))
    }

    @Test fun onlyTheExactTransferSelectorIsAccepted() {
        val j = fx(); val t = j.getJSONObject("tx")
        t.put("data", "0x095ea7b3" + t.getString("data").drop(10)) // approve(), not transfer()
        assertTrue(verdict(j)!!.contains("plain USDC transfer"))
        t.put("data", t.getString("data") + "00") // trailing bytes
        assertNotNull(verdict(j))
    }

    @Test fun transactionMustGoToTheUsdcContractFromTheUser_withValueZero() {
        val a = fx(); a.getJSONObject("tx").put("to", deposit); assertTrue(verdict(a)!!.contains("USDC contract"))
        val b = fx(); b.getJSONObject("tx").put("from", deposit); assertTrue(verdict(b)!!.contains("different address"))
        val c = fx(); c.getJSONObject("tx").put("value", "0x1"); assertTrue(verdict(c)!!.contains("also send"))
    }

    @Test fun depositAddressChecks() {
        val own = fx(); own.put("targetAddress", me).put("inboundAddress", me); assertNotNull(verdict(own))
        val split = fx(); split.put("inboundAddress", baseUsdc); assertTrue(verdict(split)!!.contains("two different"))
        val tok = fx(); tok.put("targetAddress", baseUsdc).put("inboundAddress", baseUsdc); assertNotNull(verdict(tok))
        assertTrue(verdict(fx(), v = { false })!!.contains("not a valid address"))
        val nq = fx(); nsq(nq).getJSONObject("quote").put("depositAddress", "0x0000000000000000000000000000000000000001"); assertTrue(verdict(nq)!!.contains("different deposit"))
    }

    @Test fun nearQuoteMustNameYourAddresses() {
        val r = fx(); nsq(r).getJSONObject("quoteRequest").put("recipient", deposit); assertTrue(verdict(r)!!.contains("different address than yours"))
        val f = fx(); nsq(f).getJSONObject("quoteRequest").put("refundTo", deposit); assertTrue(verdict(f)!!.contains("refund"))
        val d = fx(); d.put("destinationAddress", deposit); assertTrue(verdict(d)!!.contains("different address than yours"))
        val s = fx(); s.put("sourceAddress", deposit); assertTrue(verdict(s)!!.contains("sender"))
    }

    @Test fun assetsAmountsAndShapeMustMatch() {
        val a = fx(); nsq(a).getJSONObject("quoteRequest").put("destinationAsset", "nep141:eth.omft.near"); assertTrue(verdict(a)!!.contains("different assets"))
        val b = fx(); nsq(b).getJSONObject("quoteRequest").put("amount", "10000001"); assertTrue(verdict(b)!!.contains("different amount"))
        val c = fx(); nsq(c).getJSONObject("quoteRequest").put("dry", true); assertTrue(verdict(c)!!.contains("preview"))
        val d = fx(); d.put("buyAsset", "ARB.USDT-0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9"); assertTrue(verdict(d)!!.contains("different assets"))
        val e = fx(); d.put("txType", "BTC"); assertNotNull(verdict(d)); assertNull(verdict(e))
    }

    @Test fun onlyNearAndSaneNumbers() {
        val p = fx(); p.put("providers", JSONArray().put("FLASHNET")); assertTrue(verdict(p)!!.contains("NEAR-only"))
        val two = fx(); two.put("providers", JSONArray().put("NEAR").put("FLASHNET")); assertNotNull(verdict(two))
        val m = fx(); m.put("expectedBuyAmountMaxSlippage", "5.0"); assertTrue(verdict(m)!!.contains("too far below"))
        val worse = fx(); worse.put("expectedBuyAmount", "9.5").put("expectedBuyAmountMaxSlippage", "9.4"); assertTrue(verdict(worse)!!.contains("price moved"))
        val route = fx(); route.put("routeId", "other"); assertTrue(verdict(route)!!.contains("different route"))
    }

    @Test fun feesCapDeadlineAndUsdLimit() {
        val fee = fx(); nsq(fee).getJSONObject("quoteRequest").put("appFees", JSONArray().put(JSONObject().put("fee", 50))); assertTrue(verdict(fee)!!.contains("fees"))
        val late = fx(); nsq(late).getJSONObject("quoteRequest").put("deadline", "2026-12-09T01:04:00Z"); assertTrue(verdict(late)!!.contains("expire"))
        val big = fx(); nsq(big).getJSONObject("quote").put("amountInUsd", "100.0"); assertTrue(verdict(big)!!.contains("limited"))
    }

    // ---- the quote step and the client ----

    private fun route(provider: String, out: String = "9.993067", min: String = "9.893136", hint: String = "simpleTransfer", id: String = "cf532d6e-f078-4b47-b284-37c9752e1ea1") =
        JSONObject("""{"sellAsset":"BASE.USDC-0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913","sellAmount":"10","buyAsset":"ARB.USDC-0xaf88d065e77c8cC2239327C5EDb3A432268e5831",
"expectedBuyAmount":"$out","expectedBuyAmountMaxSlippage":"$min","routeId":"$id","providers":["$provider"],"legs":[{"provider":"$provider"}],
"warnings":[],"txHint":"$hint","estimatedTime":{"total":34}}""")

    private fun client(replies: Map<String, String>, sent: MutableList<String> = mutableListOf()) =
        SwapKitProxyClient("https://example.test/", "tok") { url, body, headers ->
            sent += body; assertEquals("tok", headers["X-App-Token"])
            val key = replies.keys.first { url.endsWith(it) }; 200 to replies.getValue(key)
        }

    @Test fun plan_picksTheNearRoute_andSendsAMinimalRequest() {
        val sent = mutableListOf<String>()
        val resp = JSONObject().put("routes", JSONArray().put(route("FLASHNET", "9.95", "9.85", id = "3eeeaee5-005f-44ba-bc61-57a09129dbbe")).put(route("NEAR"))).toString()
        val plan = SwapKitRoute(client(mapOf("/v3/quote" to resp), sent)) { now }.plan(Chain.BASE, Chain.ARB, me, meLower, amount)
        assertEquals("cf532d6e-f078-4b47-b284-37c9752e1ea1", plan.routeId)
        assertEquals(BigInteger.valueOf(9_993_067), plan.amountOut)
        val req = JSONObject(sent.single())
        assertEquals("BASE.USDC-$baseUsdc", req.getString("sellAsset")); assertEquals("10", req.getString("sellAmount"))
        assertEquals(setOf("sellAsset", "buyAsset", "sellAmount", "sourceAddress", "destinationAddress", "slippage"), req.keys().asSequence().toSet())
    }

    @Test fun plan_refusesWhenOnlyUnverifiableRoutesAreOffered() {
        val resp = JSONObject().put("routes", JSONArray().put(route("FLASHNET"))).toString()
        try { SwapKitRoute(client(mapOf("/v3/quote" to resp))) { now }.plan(Chain.BASE, Chain.ARB, me, meLower, amount); fail() }
        catch (e: IllegalStateException) { assertTrue(e.message!!, e.message!!.contains("only NEAR routes")) }
    }

    @Test fun parseRoute_rejectsOddRoutes() {
        assertNotNull(SwapKitGuard.parseRoute(route("NEAR"), Chain.BASE, Chain.ARB, amount))
        assertNull(SwapKitGuard.parseRoute(route("NEAR", hint = "evmCall"), Chain.BASE, Chain.ARB, amount))
        assertNull(SwapKitGuard.parseRoute(route("NEAR", min = "9.0"), Chain.BASE, Chain.ARB, amount))
        assertNull(SwapKitGuard.parseRoute(route("NEAR"), Chain.BASE, Chain.ARB, BigInteger.valueOf(11_000_000)))
        assertNull(SwapKitGuard.parseRoute(route("NEAR"), Chain.ARB, Chain.BASE, amount))
    }

    @Test fun prepareDeposit_returnsTheCheckedAddress_andRefusesATamperedReply() {
        val plan = plan()
        val sent = mutableListOf<String>()
        val good = SwapKitRoute(client(mapOf("/v3/swap" to swapFixture), sent)) { now }
        assertEquals(deposit, good.prepareDeposit(plan, valid))
        val req = JSONObject(sent.single())
        assertTrue("the signed quote is only returned when asked for", req.getBoolean("includeAttestation"))
        assertEquals(setOf("routeId", "sourceAddress", "destinationAddress", "disableBalanceCheck", "includeAttestation"), req.keys().asSequence().toSet())
        val bad = fx(); bad.getJSONObject("tx").put("to", deposit)
        try { SwapKitRoute(client(mapOf("/v3/swap" to bad.toString()))) { now }.prepareDeposit(plan, valid); fail() } catch (e: IllegalStateException) { }
        try { SwapKitRoute(client(mapOf("/v3/swap" to swapFixture))) { now + 700 }.prepareDeposit(plan, valid); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("too old")) }
    }

    @Test fun client_needsAnHttpsAddressAndAToken() {
        assertFalse(SwapKitProxyClient("", "") { _, _, _ -> 200 to "{}" }.isConfigured)
        assertFalse(SwapKitProxyClient("http://x.test", "t") { _, _, _ -> 200 to "{}" }.isConfigured)
        assertFalse(SwapKitProxyClient("https://x.test", "") { _, _, _ -> 200 to "{}" }.isConfigured)
        assertTrue(SwapKitProxyClient("https://x.test", "t") { _, _, _ -> 200 to "{}" }.isConfigured)
        assertTrue(SwapKitProxyClient("http://x.test", "t") { _, _, _ -> 200 to "{}" }.problem()!!.contains("https://"))
    }

    @Test fun destinations_areTheFourCapturedUsdcNetworks() {
        val r = SwapKitRoute(SwapKitProxyClient("", "") { _, _, _ -> 200 to "{}" })
        assertEquals(setOf(Chain.ETH, Chain.ARB, Chain.POL, Chain.BNB), r.destinationsFrom(Chain.BASE).toSet())
        assertEquals(setOf(Chain.ETH, Chain.BASE, Chain.ARB, Chain.POL), r.destinationsFrom(Chain.BNB).toSet())
        assertFalse(Chain.BASE in r.destinationsFrom(Chain.BASE))
        assertTrue(r.destinationsFrom(Chain.BTC).isEmpty() && r.destinationsFrom(Chain.SOL).isEmpty() && r.destinationsFrom(Chain.TRX).isEmpty())
        assertEquals("nep141:eth-0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48.omft.near", SwapKitAssets.nepId(Chain.ETH))
        assertEquals("nep141:pol-0x3c499c542cef5e3811e1192ce70d8cc03d5c3359.omdep.near", SwapKitAssets.nepId(Chain.POL))
        assertEquals(baseUsdc, SwapKitAssets.usdc(Chain.BASE))
        assertEquals("0xaf88d065e77c8cC2239327C5EDb3A432268e5831", SwapKitAssets.usdc(Chain.ARB))
        for (c in SwapKitAssets.chains.filter { it != Chain.BNB }) assertTrue("pinned contract matches CCTP's", SwapKitAssets.usdc(c).equals(Cctp.usdc(c), ignoreCase = true))
        // BNB Chain: not a CCTP chain; the pinned address must be the one in the wallet's own token list, with 18 decimals
        assertTrue(com.example.wallet.data.EvmTokens.BNB.any { it.address.equals(SwapKitAssets.usdc(Chain.BNB), ignoreCase = true) && it.decimals == 18 })
        assertEquals(18, SwapKitAssets.decimals(Chain.BNB)); assertEquals(6, SwapKitAssets.decimals(Chain.BASE))
        assertEquals("nep141:bnb-0x8ac76a51cc950d9822d68b83fe1ad97b32cd580d.omdep.near", SwapKitAssets.nepId(Chain.BNB))
        assertEquals("nep141:base-0x833589fcd6edb6e08f4c7c32d4f71b54bda02913.omft.near", SwapKitAssets.nepId(Chain.BASE))
    }

    // ---- BNB Chain USDC (18 decimals). Built from the captured ids, amounts and contract (bsc-base / base-bsc, 2026-12-09) on the shape of
    // the verbatim Base reply above; the rest of the BNB reply was not read in full, so this fixture is NOT a verbatim capture. ----

    private val bscUsdc = "0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d"
    private val tenE18 = BigInteger.TEN.pow(19)
    private val bnbFixture = swapFixture
        .replace("\"sellAsset\":\"BASE.USDC-0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913\"", "\"sellAsset\":\"BSC.USDC-$bscUsdc\"")
        .replace("\"to\":\"0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913\"", "\"to\":\"$bscUsdc\"")
        .replace("0000000000000000000000000000000000000000000000000000000000989680", "0".repeat(48) + "8ac7230489e80000")
        .replace("nep141:base-0x833589fcd6edb6e08f4c7c32d4f71b54bda02913.omft.near", "nep141:bnb-0x8ac76a51cc950d9822d68b83fe1ad97b32cd580d.omdep.near")
        .replace("\"amount\":\"10000000\"", "\"amount\":\"10000000000000000000\"")
        .replace("\"amountIn\":\"10000000\"", "\"amountIn\":\"10000000000000000000\"")
    private fun bnbPlan() = SwapKitPlan(Chain.BNB, Chain.ARB, tenE18, BigInteger.valueOf(9_993_067), BigInteger.valueOf(9_893_136), meLower, me, "cf532d6e-f078-4b47-b284-37c9752e1ea1", now, 34)

    @Test fun bnb_eighteenDecimalAmountsPass_andAreReadPerNetwork() {
        assertNull(verdict(JSONObject(bnbFixture), bnbPlan()))
        // the same reply must NOT pass if the plan thinks the amount is 6-decimal 10 USDC
        assertNotNull(verdict(JSONObject(bnbFixture), SwapKitPlan(Chain.BNB, Chain.ARB, amount, BigInteger.valueOf(9_993_067), BigInteger.valueOf(9_893_136), meLower, me, "cf532d6e-f078-4b47-b284-37c9752e1ea1", now, 34)))
    }

    @Test fun bnb_calldataAmountMustBeTheEighteenDecimalAmount() {
        val j = JSONObject(bnbFixture); val t = j.getJSONObject("tx")
        t.put("data", t.getString("data").dropLast(16) + "8ac7230489e80001")
        assertTrue(verdict(j, bnbPlan())!!.contains("different amount"))
        val six = JSONObject(bnbFixture)
        six.getJSONObject("tx").put("data", "0xa9059cbb" + "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541" + "0".repeat(58) + "989680")
        assertTrue(verdict(six, bnbPlan())!!.contains("different amount"))
    }

    @Test fun bnb_toBase_andBack_parseRoutesWithTheRightDecimals() {
        val toBase = JSONObject("""{"sellAsset":"BSC.USDC-$bscUsdc","sellAmount":"10","buyAsset":"BASE.USDC-$baseUsdc","expectedBuyAmount":"9.99458","expectedBuyAmountMaxSlippage":"9.894634",
"routeId":"r1","providers":["NEAR"],"legs":[{"provider":"NEAR"}],"warnings":[],"txHint":"simpleTransfer","estimatedTime":{"total":34}}""")
        val r = SwapKitGuard.parseRoute(toBase, Chain.BNB, Chain.BASE, tenE18)!!
        assertEquals(BigInteger.valueOf(9_994_580), r.amountOut)
        assertNull("6-decimal amount does not match a BNB sell", SwapKitGuard.parseRoute(toBase, Chain.BNB, Chain.BASE, amount))
        val back = JSONObject("""{"sellAsset":"BASE.USDC-$baseUsdc","sellAmount":"10","buyAsset":"BSC.USDC-$bscUsdc","expectedBuyAmount":"9.99458","expectedBuyAmountMaxSlippage":"9.894634",
"routeId":"r2","providers":["NEAR"],"legs":[{"provider":"NEAR"}],"warnings":[],"txHint":"simpleTransfer","estimatedTime":{"total":34}}""")
        assertEquals(BigInteger("9994580000000000000"), SwapKitGuard.parseRoute(back, Chain.BASE, Chain.BNB, amount)!!.amountOut)
    }

    @Test fun bnb_feeIsShownInTheSentTokensUnits_andTheNoteWarnsAboutTheBridgedToken() {
        val route = SwapKitRoute(SwapKitProxyClient("", "") { _, _, _ -> 200 to "{}" })
        val q = route.toBridgeQuote(bnbPlan(), SwapAsset(bscUsdc, "USDC", 18), java.math.BigDecimal.ZERO)
        assertEquals(18, q.decimals); assertEquals(6, q.outDecimals)
        assertEquals(BigInteger.TEN.pow(19).subtract(BigInteger.valueOf(9_993_067).multiply(BigInteger.TEN.pow(12))), q.feeRaw)
        assertTrue(q.note!!.contains("Binance-bridged"))
        val plain = route.toBridgeQuote(plan(), SwapAsset(baseUsdc, "USDC", 6), java.math.BigDecimal.ZERO)
        assertFalse(plain.note!!.contains("Binance-bridged"))
    }
}
