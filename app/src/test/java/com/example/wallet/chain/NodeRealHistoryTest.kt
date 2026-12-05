package com.example.wallet.chain

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.math.BigDecimal

/**
 * The responses below are SYNTHETIC: written from NodeReal's public documentation of nr_getTransactionByAddress, not
 * captured from the live service. They prove the parser and the safety handling, not that the live API matches the docs.
 */
class NodeRealHistoryTest {
    private val me = "0xAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAa"
    private val other = "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private val key = "0123456789abcdef0123456789abcdef"

    private fun ok(vararg transfers: String) =
        """{"jsonrpc":"2.0","id":1,"result":{"pageKey":"x","transfers":[${transfers.joinToString(",")}]}}"""

    private fun ext(from: String, to: String, value: String, status: Int = 1) =
        """{"category":"external","blockNum":"0x6c92dd","from":"${from.lowercase()}","to":"${to.lowercase()}","value":"$value","asset":"BNB","hash":"0xaa$value$status","blockTimeStamp":1620089457,"gasPrice":5000000000,"gasUsed":35813,"receiptsStatus":$status}"""

    @Test fun keyValidation() {
        assertEquals(key, NodeRealHistory.cleanKey("  $key \n"))
        assertNull(NodeRealHistory.cleanKey(null))
        assertNull(NodeRealHistory.cleanKey("short"))
        assertNull("a key must not be able to change the URL", NodeRealHistory.cleanKey("$key/../x"))
        assertNull(NodeRealHistory.cleanKey("$key?x=1"))
        assertNull(NodeRealHistory.cleanKey("$key#frag"))
        assertNull(NodeRealHistory.cleanKey("$key with space"))
    }

    @Test fun requestShape() {
        val o = JSONObject(NodeRealHistory.requestBody(me, listOf("external", "20")))
        assertEquals("nr_getTransactionByAddress", o.getString("method"))
        val p = o.getJSONArray("params").getJSONObject(0)
        assertEquals(me, p.getString("address"))
        assertEquals("desc", p.getString("order"))
        assertEquals("0x64", p.getString("maxCount"))
        assertEquals(listOf("external", "20"), (0 until p.getJSONArray("category").length()).map { p.getJSONArray("category").getString(it) })
        assertFalse("no block range is sent, so the service default applies", p.has("fromBlock"))
        assertFalse(NodeRealHistory.requestBody(me, listOf("external")).contains(key))
    }

    @Test fun endpointCarriesTheKeyInThePath() {
        assertEquals("https://bsc-mainnet.nodereal.io/v1/$key", NodeRealHistory.endpoint(key))
    }

    @Test fun parsesNativeAndTokenTransfers() {
        val token = """{"category":"20","blockNum":"0x1","from":"$other","to":"${me.lowercase()}","value":"0x1bc16d674ec80000","asset":"USDT","hash":"0xtok","contractAddress":"0xcc","decimal":"0x12","blockTimeStamp":1620089999}"""
        val body = ok(
            ext(me, other, "0xde0b6b3a7640000"),            // 1 BNB out
            ext(other, me, "0x16345785d8a0000"),             // 0.1 BNB in
            ext(me, me, "0x1"),                              // to myself
            ext(other, me, "0x0"),                           // contract call, no value: skipped
            token                                            // 2 tokens in
        )
        val r = NodeRealHistory.parse(200, body, me, key)
        assertEquals(4, r.size)
        assertEquals(TxDirection.OUT, r[0].direction)
        assertEquals(0, BigDecimal("1").compareTo(r[0].amount))
        assertEquals("BNB", r[0].symbol)
        assertEquals(other, r[0].counterparty)
        assertEquals(1620089457L, r[0].timeSec)
        assertEquals(TxDirection.IN, r[1].direction)
        assertEquals(0, BigDecimal("0.1").compareTo(r[1].amount))
        assertEquals(TxDirection.SELF, r[2].direction)
        assertEquals("USDT", r[3].symbol)
        assertEquals(TxDirection.IN, r[3].direction)
        assertEquals(0, BigDecimal("2").compareTo(r[3].amount))
    }

    @Test fun failedAndUnknownDecimals() {
        val noDecimals = """{"category":"20","from":"$other","to":"${me.lowercase()}","value":"0x5","asset":"X","hash":"0xnd"}"""
        val nft = """{"category":"721","from":"$other","to":"${me.lowercase()}","value":"0x1","hash":"0xnft"}"""
        val r = NodeRealHistory.parse(200, ok(ext(me, other, "0x5", status = 0), noDecimals, nft), me, key)
        assertEquals("token lines without decimals and NFT lines are left out, not guessed", 1, r.size)
        assertEquals(TxStatus.FAILED, r[0].status)
    }

    @Test fun emptyResult() {
        assertTrue(NodeRealHistory.parse(200, """{"jsonrpc":"2.0","id":1,"result":{"transfers":[]}}""", me, key).isEmpty())
        assertTrue(NodeRealHistory.parse(200, """{"jsonrpc":"2.0","id":1,"result":null}""", me, key).isEmpty())
    }

    @Test fun rejectedKeyAsksForANewOne() {
        for (code in listOf(401, 403)) {
            try { NodeRealHistory.parse(code, "", me, key); fail() } catch (e: HistoryKeyException) { /* expected */ }
        }
        val body = """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"invalid api key $key"}}"""
        try { NodeRealHistory.parse(200, body, me, key); fail() } catch (e: HistoryKeyException) {
            assertFalse("the key must never appear in a message", e.message!!.contains(key))
        }
    }

    @Test fun otherFailuresAreNotKeyProblems() {
        try { NodeRealHistory.parse(429, "", me, key); fail() } catch (e: IOException) { assertTrue(e.message!!.contains("rate")) }
        try { NodeRealHistory.parse(500, "oops", me, key); fail() } catch (e: IOException) { /* expected */ }
        try { NodeRealHistory.parse(200, "<html>", me, key); fail() } catch (e: IOException) { /* expected */ }
    }

    @Test fun retriesWithoutInternalCategoryWhenRefused() {
        val calls = ArrayList<List<String>>()
        val post = { url: String, body: String ->
            assertEquals(NodeRealHistory.endpoint(key), url)
            val cats = JSONObject(body).getJSONArray("params").getJSONObject(0).getJSONArray("category")
            val list = (0 until cats.length()).map { cats.getString(it) }
            calls.add(list)
            if ("internal" in list) HttpResult(200, """{"error":{"code":-32602,"message":"invalid category"}}""")
            else HttpResult(200, ok(ext(other, me, "0x1")))
        }
        val r = NodeRealHistory.fetch(NodeRealHistory.direct(key), me, post)
        assertEquals(1, r.size)
        assertEquals(listOf(listOf("external", "internal", "20"), listOf("external", "20")), calls)
    }

    @Test fun errorMessagesNeverContainTheKey() {
        val boom = { _: String, _: String -> throw IOException("failed to connect to /bsc-mainnet.nodereal.io/v1/$key") }
        try { NodeRealHistory.fetch(NodeRealHistory.direct(key), me, boom); fail() } catch (e: IOException) {
            assertFalse(e.message!!.contains(key))
        }
        val rpc = { _: String, _: String -> HttpResult(200, """{"error":{"code":1,"message":"bad thing at /v1/$key"}}""") }
        try { NodeRealHistory.fetch(NodeRealHistory.direct(key), me, rpc); fail() } catch (e: IOException) {
            assertFalse(e.message!!.contains(key))
        }
    }

    // ---- token discovery: the response below is SYNTHETIC, written from NodeReal's documentation of nr_getTokenHoldings ----

    private val holdings = """{"jsonrpc":"2.0","id":1,"result":{"totalCount":"0x3","details":[
        {"tokenAddress":"0xfcb5DF42e06A39E233dc707bb3a80311eFD11576","tokenName":"www.METH.co.in","tokenSymbol":"METH","tokenDecimails":"0x12","tokenBalance":"0xf"},
        {"tokenAddress":"0x55d398326f99059fF775485246999027B3197955","tokenName":"Tether USD","tokenSymbol":"USDT","tokenDecimals":"0x12","tokenBalance":"0x1"},
        {"tokenAddress":"not-an-address","tokenName":"Bad","tokenSymbol":"BAD"}]}}"""

    @Test fun holdingsRequestShape() {
        val o = JSONObject(NodeRealHistory.holdingsBody(me))
        assertEquals("nr_getTokenHoldings", o.getString("method"))
        val p = o.getJSONArray("params")
        assertEquals(me, p.getString(0)); assertEquals("0x1", p.getString(1)); assertEquals("0x32", p.getString(2))
    }

    @Test fun holdingsAreParsedAndMalformedEntriesDropped() {
        val h = NodeRealHistory.parseHoldings(200, holdings, key)
        assertEquals(2, h.size)
        assertEquals("METH", h[0].symbol)
        assertEquals("0x55d398326f99059fF775485246999027B3197955", h[1].address)
    }

    @Test fun holdingsErrorsFollowTheSameRules() {
        try { NodeRealHistory.parseHoldings(401, "", key); fail() } catch (e: HistoryKeyException) { /* expected */ }
        assertTrue(NodeRealHistory.parseHoldings(200, """{"result":null}""", key).isEmpty())
        assertTrue(NodeRealHistory.parseHoldings(200, """{"result":{"details":[]}}""", key).isEmpty())
    }

    @Test fun spamFilter() {
        assertTrue(NodeRealHistory.looksLikeSpam("METH", "www.METH.co.in"))
        assertTrue(NodeRealHistory.looksLikeSpam("CLAIM", "Free Airdrop"))
        assertTrue(NodeRealHistory.looksLikeSpam("", "No symbol"))
        assertTrue(NodeRealHistory.looksLikeSpam("XYZ", "Visit our site"))
        assertFalse(NodeRealHistory.looksLikeSpam("USDT", "Tether USD"))
        assertFalse(NodeRealHistory.looksLikeSpam("CAKE", "PancakeSwap Token"))
        assertFalse(NodeRealHistory.looksLikeSpam("THC", "THC Token"))
    }

    @Test fun cleanSymbolIsShortAndPrintable() {
        assertEquals("USDT", NodeRealHistory.cleanSymbol("USDT"))
        assertEquals("ABCDEFGHIJKL", NodeRealHistory.cleanSymbol("ABCDEFGHIJKLMNOP"))
        assertEquals("TOKEN", NodeRealHistory.cleanSymbol("\u202e \n"))
        assertEquals("AB", NodeRealHistory.cleanSymbol("A B\u200b"))
    }

    @Test fun holdingsFetchNeverLeaksTheKey() {
        val boom = { _: String, _: String -> throw IOException("failed /v1/$key") }
        try { NodeRealHistory.fetchHoldings(NodeRealHistory.direct(key), me, boom); fail() } catch (e: IOException) { assertFalse(e.message!!.contains(key)) }
        val ok = { _: String, _: String -> HttpResult(200, holdings) }
        assertEquals(2, NodeRealHistory.fetchHoldings(NodeRealHistory.direct(key), me, ok).size)
    }

    // ---- proxy mode ----
    private val proxyToken = "proxy-token-0123456789"
    private val proxy = NodeRealHistory.viaProxy("https://wallet-nodereal.example.workers.dev/", proxyToken)

    @Test fun proxyEndpointShape() {
        assertEquals("https://wallet-nodereal.example.workers.dev/bsc", proxy.url)
        assertEquals(mapOf("X-App-Token" to proxyToken), proxy.headers)
        assertTrue(proxy.viaProxy)
        assertFalse(NodeRealHistory.direct(key).viaProxy)
        assertTrue(NodeRealHistory.direct(key).headers.isEmpty())
    }

    @Test fun proxyEndpointNeedsHttpsAndAToken() {
        assertEquals(null, NodeRealHistory.proxyEndpoint("", ""))
        assertEquals(null, NodeRealHistory.proxyEndpoint("http://x.example", "t"))
        assertEquals(null, NodeRealHistory.proxyEndpoint("https://x.example", " "))
        assertEquals("https://x.example/bsc", NodeRealHistory.proxyEndpoint("https://x.example", "t")!!.url)
    }

    @Test fun proxyRejectionIsNotAKeyProblem() {
        for (code in listOf(401, 403)) {
            try { NodeRealHistory.parse(code, "", me, proxyToken, true); fail() } catch (e: Exception) {
                assertFalse("must not offer the key dialog", e is HistoryKeyException)
                assertTrue(e is IOException)
                assertTrue(e.message!!.contains("proxy"))
            }
        }
        val rpcKeyText = """{"error":{"code":-32000,"message":"invalid api key"}}"""
        try { NodeRealHistory.parse(200, rpcKeyText, me, proxyToken, true); fail() } catch (e: Exception) {
            assertFalse(e is HistoryKeyException)
        }
    }

    @Test fun proxyFetchUsesTheProxyUrlAndNeverLeaksTheToken() {
        var seen: String? = null
        val okPost = { url: String, _: String -> seen = url; HttpResult(200, ok(ext(other, me, "0x1"))) }
        assertEquals(1, NodeRealHistory.fetch(proxy, me, okPost).size)
        assertEquals(proxy.url, seen)
        val boom = { _: String, _: String -> throw IOException("failed, token $proxyToken") }
        try { NodeRealHistory.fetch(proxy, me, boom); fail() } catch (e: IOException) { assertFalse(e.message!!.contains(proxyToken)) }
        val holdingsOk = { _: String, _: String -> HttpResult(200, holdings) }
        assertEquals(2, NodeRealHistory.fetchHoldings(proxy, me, holdingsOk).size)
    }
}
