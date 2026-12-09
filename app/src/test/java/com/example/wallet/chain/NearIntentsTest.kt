package com.example.wallet.chain

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

/**
 * The optional NEAR Intents route. The preview quote fixture is a REAL response captured from the 1Click API on 2026-11-29
 * (0.03 LTC -> ETH, dry run). The live (deposit address) response shape follows the public docs and was NOT captured.
 * Not covered: the live API, and that the service honours a deposit.
 */
class NearIntentsTest {
    private val ltcAsset = "nep141:ltc.omft.near"
    private val ethAsset = "nep141:eth.omft.near"
    private val userLtc = "ltc1qjmxnz78nmc8nq77wuxh25n2es7rzm5c2rkk4wh"
    private val ethDest = "0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf"
    private val deposit = "ltc1qw508d6qejxtdg4y5r3zarvary0c5xw7kgmn4n9"
    private val now = 1_800_000_000L
    private val amount = BigInteger.valueOf(3_000_000)

    private fun fixture(): JSONObject =
        JSONObject(javaClass.getResourceAsStream("/near/dry_ltc_eth.json")!!.bufferedReader().readText())

    private fun expect(amount: BigInteger = this.amount) = NearExpect(ltcAsset, ethAsset, amount, ethDest, userLtc)
    private val anyValid: (String) -> Boolean = { it.startsWith("ltc1q") && it.length > 30 }

    private fun wet(mutate: JSONObject.() -> Unit = {}): NearQuote {
        val j = fixture()
        j.getJSONObject("quoteRequest").put("dry", false)
        j.getJSONObject("quote").put("depositAddress", deposit)
        j.mutate()
        return NearParse.quote(j)
    }

    private fun dry(mutate: JSONObject.() -> Unit = {}): NearQuote = NearParse.quote(fixture().also(mutate))

    private fun verdictDry(q: NearQuote, e: NearExpect = expect()) = NearGuard.validate(q, e, false, anyValid, userLtc, now)
    private fun verdictWet(q: NearQuote, e: NearExpect = expect(), valid: (String) -> Boolean = anyValid) = NearGuard.validate(q, e, true, valid, userLtc, now)

    // ---- the real response ----

    @Test fun parsesTheRealPreviewQuote() {
        val q = dry()
        assertEquals(amount, q.amountIn)
        assertEquals(BigInteger("760067768911015"), q.amountOut)
        assertEquals(BigInteger("752467091221904"), q.minAmountOut)
        assertEquals(amount, q.minAmountIn)
        assertEquals(1.2966, q.amountInUsd!!, 1e-9)
        assertEquals(1.232890726595, q.amountOutUsd!!, 1e-9)
        assertEquals(134L, q.timeEstimateSec)
        assertNull(q.depositAddress)
        assertEquals(ltcAsset, q.reqOriginAsset); assertEquals(ethAsset, q.reqDestAsset)
        assertEquals(ethDest, q.reqRecipient); assertEquals(userLtc, q.reqRefundTo)
        assertTrue(q.reqDry)
    }

    @Test fun theRealPreviewQuote_passesTheGuard() {
        assertNull(verdictDry(dry()))
    }

    // ---- the guard refuses anything that does not match the request ----

    @Test fun refusesDifferentAssetsAmountsAndAddresses() {
        assertNotNull(verdictDry(dry { getJSONObject("quoteRequest").put("originAsset", "nep141:btc.omft.near") }))
        assertNotNull(verdictDry(dry { getJSONObject("quoteRequest").put("destinationAsset", "nep141:sol.omft.near") }))
        assertNotNull(verdictDry(dry { getJSONObject("quoteRequest").put("amount", "3000001") }))
        assertNotNull(verdictDry(dry { getJSONObject("quote").put("amountIn", "2999999") }))
        assertNotNull("someone else's receiving address", verdictDry(dry { getJSONObject("quoteRequest").put("recipient", "0x1111111111111111111111111111111111111111") }))
        assertNotNull("someone else's refund address", verdictDry(dry { getJSONObject("quoteRequest").put("refundTo", "ltc1qattackerattackerattackerattackerattac") }))
        assertNotNull(verdictDry(dry { getJSONObject("quoteRequest").put("swapType", "EXACT_OUTPUT") }))
    }

    @Test fun evmRecipientsCompareIgnoringCase() {
        assertNull(verdictDry(dry { getJSONObject("quoteRequest").put("recipient", ethDest.lowercase()) }))
    }

    @Test fun refusesInconsistentOutputsAndMinimums() {
        assertNotNull(verdictDry(dry { getJSONObject("quote").put("amountOut", "0") }))
        assertNotNull(verdictDry(dry { getJSONObject("quote").put("minAmountOut", "0") }))
        assertNotNull("min above output", verdictDry(dry { getJSONObject("quote").put("minAmountOut", "900000000000000") }))
        assertNotNull("min far below output", verdictDry(dry { getJSONObject("quote").put("minAmountOut", "100000000000000") }))
        assertNotNull("below the route's minimum", verdictDry(dry { getJSONObject("quote").put("minAmountIn", "4000000") }))
    }

    @Test fun refusesAboveTheDollarCap() {
        val reason = verdictDry(dry { getJSONObject("quote").put("amountInUsd", "80.00") })
        assertNotNull(reason); assertTrue(reason!!, reason.contains("\$25"))
        assertNull("a little over \$25 is tolerated for price drift", verdictDry(dry { getJSONObject("quote").put("amountInUsd", "29.9") }))
        assertNotNull(verdictDry(dry { getJSONObject("quote").put("amountInUsd", "30.1") }))
    }

    @Test fun aPreviewIsNotALiveQuote_andViceVersa() {
        assertNotNull(verdictWet(dry()))
        assertNotNull(verdictDry(wet()))
    }

    // ---- the live quote's deposit address ----

    @Test fun liveQuote_goodDepositAddress() {
        assertNull(verdictWet(wet()))
    }

    @Test fun liveQuote_refusesBadDepositAddresses() {
        assertNotNull("missing", verdictWet(wet { getJSONObject("quote").remove("depositAddress") }))
        assertNotNull("not a valid address here", verdictWet(wet { getJSONObject("quote").put("depositAddress", "0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf") }))
        assertNotNull("your own address", verdictWet(wet { getJSONObject("quote").put("depositAddress", userLtc) }))
        assertNotNull("a memo this wallet does not send", verdictWet(wet { getJSONObject("quote").put("depositMemo", "12345") }))
    }

    @Test fun liveQuote_deadline() {
        val soon = java.time.Instant.ofEpochSecond(now + 30).toString()
        assertNotNull(verdictWet(wet { getJSONObject("quote").put("deadline", soon) }))
        val later = java.time.Instant.ofEpochSecond(now + 900).toString()
        assertNull(verdictWet(wet { getJSONObject("quote").put("deadline", later) }))
    }

    @Test fun apiErrorsBecomeMessages() {
        try { NearParse.quote(JSONObject("""{"message":"Amount is too low for bridge, try at least 1000000"}""")); fail() }
        catch (e: IllegalStateException) { assertTrue(e.message!!, e.message!!.contains("NEAR Intents: Amount is too low")) }
        assertEquals("NEAR Intents did not answer", NearGuard.friendly(null))
    }

    // ---- asset lookup ----

    private val tokens = JSONArray(
        """[
        {"assetId":"nep141:btc.omft.near","decimals":8,"blockchain":"btc","symbol":"BTC"},
        {"assetId":"nep141:ltc.omft.near","decimals":8,"blockchain":"ltc","symbol":"LTC"},
        {"assetId":"nep141:eth.omft.near","decimals":18,"blockchain":"eth","symbol":"ETH"},
        {"assetId":"nep141:base.omft.near","decimals":18,"blockchain":"base","symbol":"ETH"},
        {"assetId":"nep141:arb.omft.near","decimals":18,"blockchain":"arb","symbol":"ETH"},
        {"assetId":"nep245:bsc.bnb","decimals":18,"blockchain":"bsc","symbol":"BNB"},
        {"assetId":"nep141:tron.omft.near","decimals":6,"blockchain":"tron","symbol":"TRX"},
        {"assetId":"nep141:sol.omft.near","decimals":9,"blockchain":"sol","symbol":"SOL"},
        {"assetId":"nep141:eth-0xa0b8.omft.near","decimals":6,"blockchain":"eth","symbol":"USDC"},
        {"decimals":18,"blockchain":"pol","symbol":"POL"}
    ]"""
    )

    @Test fun findsTheNativeCoinOfEachNetwork() {
        assertEquals(ltcAsset, NearAssets.find(tokens, Chain.LTC)!!.assetId)
        assertEquals(8, NearAssets.find(tokens, Chain.BTC)!!.decimals)
        assertEquals(ethAsset, NearAssets.find(tokens, Chain.ETH)!!.assetId)
        assertEquals("nep141:base.omft.near", NearAssets.find(tokens, Chain.BASE)!!.assetId)
        assertEquals("nep141:arb.omft.near", NearAssets.find(tokens, Chain.ARB)!!.assetId)
        assertEquals(18, NearAssets.find(tokens, Chain.BNB)!!.decimals)
        assertEquals(6, NearAssets.find(tokens, Chain.TRX)!!.decimals)
        assertEquals(9, NearAssets.find(tokens, Chain.SOL)!!.decimals)
    }

    @Test fun doesNotPickTokensOrEntriesWithoutAnId() {
        assertNull("the POL entry has no assetId", NearAssets.find(tokens, Chain.POL))
        // a USDC entry on the Ethereum blockchain must never be taken for ETH
        assertEquals(ethAsset, NearAssets.find(tokens, Chain.ETH)!!.assetId)
        assertNull(NearAssets.find(JSONArray("[]"), Chain.LTC))
    }

    // ---- the route, with a fake server ----

    /** Builds the response a real server would: it echoes the request, with the numbers of the captured quote. */
    private fun fakeServer(
        outDelta: Double = 1.0, depositAddress: String? = deposit, memo: String? = null,
        onPost: (String, JSONObject) -> Unit = { _, _ -> }
    ): Pair<(String) -> String, (String, String) -> String> {
        val get = { url: String -> if (url.endsWith("/v0/tokens")) tokens.toString() else throw AssertionError("unexpected GET $url") }
        val post = { url: String, body: String ->
            val req = JSONObject(body)
            onPost(url, req)
            if (url.endsWith("/v0/deposit/submit")) "{}" else {
                val isDry = req.getBoolean("dry")
                val out = BigDecimal("760067768911015").multiply(BigDecimal(outDelta)).toBigInteger()
                val q = JSONObject()
                    .put("amountIn", req.getString("amount")).put("minAmountIn", "3000000").put("amountOut", out.toString())
                    .put("minAmountOut", out.multiply(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100)).toString())
                    .put("amountInUsd", "1.2966").put("amountOutUsd", "1.2329").put("timeEstimate", 134)
                if (!isDry) { depositAddress?.let { q.put("depositAddress", it) }; memo?.let { q.put("depositMemo", it) } }
                JSONObject().put("quote", q).put("quoteRequest", req).toString()
            }
        }
        return get to post
    }

    private fun route(clock: () -> Long = { now }, server: Pair<(String) -> String, (String, String) -> String> = fakeServer()) =
        NearIntentsRoute("https://example.test", server.first, server.second, clock)

    @Test fun plan_buildsFromAPreview() {
        val plan = route().plan(Chain.LTC, Chain.ETH, userLtc, ethDest, amount, anyValid)
        assertEquals(ltcAsset, plan.originAsset); assertEquals(ethAsset, plan.destAsset)
        assertEquals("ETH", plan.destSymbol); assertEquals(18, plan.destDecimals)
        assertEquals(ethDest, plan.recipient); assertEquals(userLtc, plan.refundTo)
        assertEquals(BigInteger("760067768911015"), plan.amountOut)
    }

    @Test fun plan_requestHasTheRightShape_andNothingElse() {
        var sent: JSONObject? = null
        route(server = fakeServer(onPost = { _, req -> sent = req })).plan(Chain.LTC, Chain.ETH, userLtc, ethDest, amount, anyValid)
        val r = sent!!
        assertTrue(r.getBoolean("dry"))
        assertEquals("EXACT_INPUT", r.getString("swapType")); assertEquals(100, r.getInt("slippageTolerance"))
        assertEquals("3000000", r.getString("amount"))
        assertEquals(ethDest, r.getString("recipient")); assertEquals(userLtc, r.getString("refundTo"))
        assertEquals("ORIGIN_CHAIN", r.getString("depositType")); assertEquals("ORIGIN_CHAIN", r.getString("refundType"))
        assertEquals("DESTINATION_CHAIN", r.getString("recipientType"))
        assertTrue(r.getString("deadline").endsWith("Z"))
        assertEquals("no keys or extra fields", setOf("dry", "swapType", "slippageTolerance", "originAsset", "depositType", "destinationAsset", "amount", "refundTo", "refundType", "recipient", "recipientType", "deadline"), r.keys().asSequence().toSet())
    }

    @Test fun plan_refusesUnlistedAssets_andSameNetwork() {
        val empty = NearIntentsRoute("https://example.test", { "[]" }, { _, _ -> "{}" }) { now }
        try { empty.plan(Chain.LTC, Chain.ETH, userLtc, ethDest, amount, anyValid); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!, e.message!!.contains("does not list")) }
        try { route().plan(Chain.LTC, Chain.LTC, userLtc, userLtc, amount, anyValid); fail() } catch (e: IllegalArgumentException) { }
    }

    @Test fun plan_turnsAServiceErrorIntoAMessage() {
        val bad = NearIntentsRoute("https://example.test", { tokens.toString() }, { _, _ -> """{"message":"Amount is too low for bridge, try at least 5000000"}""" }) { now }
        try { bad.plan(Chain.LTC, Chain.ETH, userLtc, ethDest, amount, anyValid); fail() }
        catch (e: IllegalStateException) { assertTrue(e.message!!, e.message!!.contains("Amount is too low")) }
    }

    @Test fun prepareDeposit_returnsTheCheckedAddress() {
        val r = route()
        val plan = r.plan(Chain.LTC, Chain.ETH, userLtc, ethDest, amount, anyValid)
        assertEquals(deposit, r.prepareDeposit(plan, anyValid))
    }

    @Test fun prepareDeposit_refusesAWorsePayout_anOldPlan_andBadAddresses() {
        val plan = route().plan(Chain.LTC, Chain.ETH, userLtc, ethDest, amount, anyValid)
        try { route(server = fakeServer(outDelta = 0.97)).prepareDeposit(plan, anyValid); fail() }
        catch (e: IllegalStateException) { assertTrue(e.message!!, e.message!!.contains("price moved")) }
        assertEquals("1.5% worse is tolerated", deposit, route(server = fakeServer(outDelta = 0.99)).prepareDeposit(plan, anyValid))
        try { route(clock = { now + 700 }).prepareDeposit(plan, anyValid); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!, e.message!!.contains("too old")) }
        try { route(server = fakeServer(depositAddress = "0x7E5F4552091A69125d5DfCb7b8C2659029395Bdf")).prepareDeposit(plan, anyValid); fail() } catch (e: IllegalStateException) { }
        try { route(server = fakeServer(depositAddress = userLtc)).prepareDeposit(plan, anyValid); fail() } catch (e: IllegalStateException) { }
        try { route(server = fakeServer(memo = "42")).prepareDeposit(plan, anyValid); fail() } catch (e: IllegalStateException) { }
    }

    @Test fun submitDeposit_failureIsHarmless() {
        NearIntentsRoute("https://example.test", { tokens.toString() }, { _, _ -> throw java.io.IOException("offline") }) { now }.submitDeposit(deposit, "abc")
    }

    // ---- the quote shown to the user ----

    @Test fun bridgeQuote_carriesThePlan_andTheCostFromTheServicesFigures() {
        val r = route()
        val plan = r.plan(Chain.LTC, Chain.ETH, userLtc, ethDest, amount, anyValid)
        val bq = r.toBridgeQuote(plan, SwapAsset(null, "LTC", 8), 8, BigDecimal("0.00000141"))
        assertSame(plan, bq.payload)
        assertEquals(ethDest, bq.destAddress)
        assertEquals(8, bq.decimals); assertEquals(18, bq.outDecimals)
        assertEquals(0, BigDecimal("0.03").compareTo(bq.amountIn))
        assertEquals(BigInteger("752467091221904"), bq.minOutRaw)
        assertEquals(4.9, bq.feePercent, 0.15)   // (1.2966 - 1.2329) / 1.2966
        assertEquals(0, BigDecimal("0.00000141").compareTo(bq.networkFee))
        assertTrue(bq.note!!.contains("trusts ONE service") && bq.note!!.contains("\$25"))
    }

    private fun assertSame(a: Any?, b: Any?) = org.junit.Assert.assertSame(a, b)

    // ---- running it end to end with a stub provider ----

    private class Stub(override val chain: Chain, private val validAddr: (String) -> Boolean) : ChainProvider {
        var sentTo: String? = null
        var sentAmount: BigDecimal? = null
        override val supportsSend = true
        override val isTestnet = false
        override val networkName = "Mainnet"
        override val nativeDecimals = 8
        override fun deriveAddress(seed: ByteArray) = "x"
        override suspend fun getBalance(address: String) = BigDecimal.ONE
        override fun isValidAddress(address: String) = validAddr(address)
        override fun explorerUrl(txId: String) = "https://explorer.test/$txId"
        override suspend fun estimateFee(address: String, to: String, amount: BigDecimal): BigDecimal? = BigDecimal("0.00000141")
        override suspend fun send(seed: ByteArray, to: String, amount: BigDecimal): String { sentTo = to; sentAmount = amount; return "txid123" }
    }

    @Test fun quoteAndExecute_sendsExactlyTheQuotedAmountToTheCheckedDepositAddress() = runBlocking {
        val posts = ArrayList<String>()
        val r = route(server = fakeServer(onPost = { url, _ -> posts.add(url.substringAfter("example.test")) }))
        val stub = Stub(Chain.LTC, anyValid)
        val quote = r.quote(stub, userLtc, SwapAsset(null, "LTC", 8), Chain.ETH, ethDest, BigDecimal("0.03"))
        assertEquals(0, BigDecimal("0.00000141").compareTo(quote.networkFee))
        val result = r.execute(stub, ByteArray(64), quote)
        assertEquals("txid123", result.swapTxId)
        assertEquals(deposit, stub.sentTo)
        assertEquals(0, BigDecimal("0.03").compareTo(stub.sentAmount!!))
        assertEquals(listOf("/v0/quote", "/v0/quote", "/v0/deposit/submit"), posts) // preview, live quote, deposit notification
    }

    @Test fun execute_neverSends_whenTheDepositAddressIsRefused() = runBlocking {
        val good = route()
        val stub = Stub(Chain.LTC, anyValid)
        val quote = good.quote(stub, userLtc, SwapAsset(null, "LTC", 8), Chain.ETH, ethDest, BigDecimal("0.03"))
        val evil = route(server = fakeServer(depositAddress = userLtc))
        try { evil.execute(stub, ByteArray(64), quote); fail() } catch (e: IllegalStateException) { }
        assertNull("nothing was sent", stub.sentTo)
    }

    @Test fun quote_refusesTokensAndTooManyDecimals() = runBlocking {
        val r = route()
        val stub = Stub(Chain.LTC, anyValid)
        try { r.quote(stub, userLtc, SwapAsset("0xtoken", "USDC", 6), Chain.ETH, ethDest, BigDecimal("1")); fail() } catch (e: IllegalArgumentException) { }
        try { r.quote(stub, userLtc, SwapAsset(null, "LTC", 8), Chain.ETH, ethDest, BigDecimal("0.000000001")); fail() } catch (e: IllegalArgumentException) { }
    }

    @Test fun dryRun_reportsAndNeverAsksForADepositAddress() = runBlocking {
        val posts = ArrayList<JSONObject>()
        val r = route(server = fakeServer(onPost = { _, req -> posts.add(req) }))
        val stub = Stub(Chain.LTC, anyValid)
        val quote = r.quote(stub, userLtc, SwapAsset(null, "LTC", 8), Chain.ETH, ethDest, BigDecimal("0.03"))
        posts.clear()
        val text = r.dryRun(stub, userLtc, quote)
        assertTrue(text, text.contains("nothing was signed or sent") && text.contains(ethDest) && text.contains(userLtc) && text.contains("TRUST"))
        assertTrue("only preview (dry) quotes were requested", posts.isNotEmpty() && posts.all { it.getBoolean("dry") })
        assertNull(stub.sentTo)
    }

    // ---- wiring ----

    @Test fun destinations() {
        assertEquals(
            listOf(Chain.BTC, Chain.ETH, Chain.BASE, Chain.ARB, Chain.BNB, Chain.POL, Chain.TRX, Chain.SOL),
            NearIntentsRoute().destinationsFrom(Chain.LTC)
        )
        assertFalse(Chain.TRX in NearIntentsRoute().destinationsFrom(Chain.TRX))
    }

    @Test fun onlyMainnetProvidersOfferIt() {
        assertTrue(BitcoinProvider.litecoin().nearDestinations().contains(Chain.ARB))
        assertTrue(BitcoinProvider.litecoin(testnet = true).nearDestinations().isEmpty())
        assertTrue(BitcoinProvider().nearDestinations().isEmpty())
        assertTrue(TronProvider.mainnet().nearDestinations().contains(Chain.LTC))
        assertTrue(TronProvider().nearDestinations().isEmpty())
        assertTrue(BitcoinProvider.litecoin().supportsBridge)
    }

    @Test fun lossCheck_acceptsAReasonablePayout() {
        // the real quote: 0.03 LTC ($1.30) -> $1.23, about 5% less
        assertNull(NearGuard.lossCheck(BigDecimal("0.03"), "LTC", 1.2966, 1.2329))
        assertNull("a 20% loss is allowed (the confirmation warns)", NearGuard.lossCheck(BigDecimal("0.007"), "LTC", 0.315, 0.252))
        assertNull("exactly at the ceiling", NearGuard.lossCheck(BigDecimal("1"), "LTC", 100.0, 70.0))
        assertNotNull("just beyond it", NearGuard.lossCheck(BigDecimal("1"), "LTC", 100.0, 69.0))
    }

    @Test fun lossCheck_refusesAndSuggestsAnAmount() {
        // 0.005 LTC ($0.225) -> $0.125: 44% lost, $0.10 of fixed costs; about 10% would need $1.00 = 0.0222 LTC
        val m = NearGuard.lossCheck(BigDecimal("0.005"), "LTC", 0.225, 0.125)!!
        assertTrue(m, m.contains("about 44% less") && m.contains("\$0.10") && m.contains("Nothing was sent"))
        assertTrue(m, m.contains("Try about 0.023 LTC")) // 0.005 * (1.0 / 0.225) = 0.02222 -> rounded up to 2 digits
        assertTrue(m, m.contains("roughly \$1.00"))
    }

    @Test fun lossCheck_whenTheSuggestionWouldExceedTheCap() {
        val m = NearGuard.lossCheck(BigDecimal("1"), "ETH", 3000.0, 1500.0)!!   // $1500 of costs on $3000: nothing within $25 helps
        assertTrue(m, m.contains("more than the \$25 limit"))
        assertFalse(m, m.contains("Try about"))
    }

    @Test fun guardConstants() {
        assertEquals(25.0, NearGuard.MAX_USD, 0.0)
        assertTrue(NearGuard.MAX_LOSS_PERCENT in 5.0..30.0)
    }

    // ---- native USDC as a token (captured SwapKit/1Click quote of 2026-12-09: 10 USDC Base -> Arbitrum) ----

    private val baseUsdc = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
    private val arbUsdc = "0xaf88d065e77c8cC2239327C5EDb3A432268e5831"
    private val baseUsdcId = "nep141:base-0x833589fcd6edb6e08f4c7c32d4f71b54bda02913.omft.near"
    private val arbUsdcId = "nep141:arb-0xaf88d065e77c8cc2239327c5edb3a432268e5831.omft.near"
    private val usdcList = JSONArray()
        .put(JSONObject().put("assetId", baseUsdcId).put("decimals", 6).put("symbol", "USDC").put("blockchain", "base"))
        .put(JSONObject().put("assetId", arbUsdcId).put("decimals", 6).put("symbol", "USDC").put("blockchain", "arb"))
    private val me = "0xA3A0FcCdF214159cE35d4A0066Bb32fe10733D67"
    private val evmDeposit = "0x8E11A4f1033606401A47B786574288597ae82541"
    private val evmValid: (String) -> Boolean = { it.startsWith("0x") && it.length == 42 }
    private val tenUsdc = BigInteger.valueOf(10_000_000)
    private val usdcAsset = SwapAsset(baseUsdc, "USDC", 6)

    private fun usdcServer(onPost: (JSONObject) -> Unit = {}): Pair<(String) -> String, (String, String) -> String> {
        val get = { url: String -> if (url.endsWith("/v0/tokens")) usdcList.toString() else throw AssertionError("unexpected GET $url") }
        val post = { _: String, body: String ->
            val req = JSONObject(body)
            onPost(req)
            val q = JSONObject()
                .put("amountIn", req.getString("amount")).put("minAmountIn", "1000000").put("amountOut", "9993067").put("minAmountOut", "9893136")
                .put("amountInUsd", "9.99725").put("amountOutUsd", "9.990318").put("timeEstimate", 34)
            if (!req.getBoolean("dry")) q.put("depositAddress", evmDeposit)
            JSONObject().put("quote", q).put("quoteRequest", req).toString()
        }
        return get to post
    }

    @Test fun token_idIsBuiltFromThePinnedContract_andMustBeInTheList() {
        assertEquals(baseUsdcId, NearTokens.find(usdcList, Chain.BASE, baseUsdc, 6)!!.assetId)
        assertEquals(arbUsdcId, NearTokens.find(usdcList, Chain.ARB, arbUsdc, 6)!!.assetId)
        assertNull("wrong decimals", NearTokens.find(usdcList, Chain.BASE, baseUsdc, 18))
        assertNull("another contract", NearTokens.find(usdcList, Chain.BASE, "0x0000000000000000000000000000000000000001", 6))
        assertNull("not in the list", NearTokens.find(JSONArray("[]"), Chain.BASE, baseUsdc, 6))
        assertNull("no prefix for this network", NearTokens.find(usdcList, Chain.BNB, baseUsdc, 6))
    }

    @Test fun token_planAsksForUsdcBothSides() {
        var sent: JSONObject? = null
        val s = usdcServer { sent = it }
        val plan = NearIntentsRoute("https://example.test", s.first, s.second) { now }
            .plan(Chain.BASE, Chain.ARB, me, me, tenUsdc, evmValid, usdcAsset)
        assertEquals(baseUsdcId, sent!!.getString("originAsset")); assertEquals(arbUsdcId, sent!!.getString("destinationAsset"))
        assertEquals("10000000", sent!!.getString("amount"))
        assertEquals(me, sent!!.getString("recipient")); assertEquals(me, sent!!.getString("refundTo"))
        assertEquals(baseUsdc, plan.srcToken); assertEquals(6, plan.srcDecimals); assertEquals("USDC", plan.destSymbol)
    }

    @Test fun token_otherTokensAndDestinationsAreRefused() {
        val s = usdcServer()
        val r = NearIntentsRoute("https://example.test", s.first, s.second) { now }
        try { r.plan(Chain.BASE, Chain.ARB, me, me, tenUsdc, evmValid, SwapAsset("0x0000000000000000000000000000000000000001", "XYZ", 6)); fail() }
        catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("native USDC")) }
        try { r.plan(Chain.BASE, Chain.BNB, me, me, tenUsdc, evmValid, usdcAsset); fail() }
        catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("no native USDC")) }
    }

    @Test fun token_liveQuoteReturnsTheDepositAddress_andRefusesTheTokenContract() {
        val s = usdcServer()
        val r = NearIntentsRoute("https://example.test", s.first, s.second) { now }
        val plan = r.plan(Chain.BASE, Chain.ARB, me, me, tenUsdc, evmValid, usdcAsset)
        assertEquals(evmDeposit, r.prepareDeposit(plan, evmValid))
        val bad = NearIntentsRoute("https://example.test", s.first, { _, b ->
            val j = JSONObject(s.second("", b)); if (!j.getJSONObject("quoteRequest").getBoolean("dry")) j.getJSONObject("quote").put("depositAddress", baseUsdc); j.toString()
        }) { now }
        try { bad.prepareDeposit(plan, evmValid); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!, e.message!!.contains("contract")) }
    }

    @Test fun solana_mainnetCanSendToBtcAndLtc_devnetCannot() {
        val main = SolanaProvider(explorerSuffix = "", near = NearIntentsRoute())
        assertTrue(main.supportsBridge)
        assertTrue(Chain.BTC in main.nearDestinations() && Chain.LTC in main.nearDestinations())
        assertFalse(Chain.SOL in main.nearDestinations())
        assertFalse(SolanaProvider(near = NearIntentsRoute()).supportsBridge)
        assertFalse(SolanaProvider(explorerSuffix = "").supportsBridge)
    }

    @Test fun btcAndLtcReachEveryOtherNetwork_andEveryNetworkReachesThem() {
        for (c in listOf(Chain.BTC, Chain.LTC)) {
            val out = NearIntentsRoute().destinationsFrom(c)
            for (d in listOf(Chain.ETH, Chain.BASE, Chain.ARB, Chain.POL, Chain.BNB, Chain.TRX, Chain.SOL)) assertTrue("$c -> $d", d in out)
        }
        for (c in listOf(Chain.ETH, Chain.BASE, Chain.ARB, Chain.POL, Chain.BNB, Chain.TRX, Chain.SOL)) {
            val out = NearIntentsRoute().destinationsFrom(c)
            assertTrue("$c -> BTC", Chain.BTC in out); assertTrue("$c -> LTC", Chain.LTC in out)
        }
    }
}
