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
        val r = NodeRealHistory.fetch(key, me, post)
        assertEquals(1, r.size)
        assertEquals(listOf(listOf("external", "internal", "20"), listOf("external", "20")), calls)
    }

    @Test fun errorMessagesNeverContainTheKey() {
        val boom = { _: String, _: String -> throw IOException("failed to connect to /bsc-mainnet.nodereal.io/v1/$key") }
        try { NodeRealHistory.fetch(key, me, boom); fail() } catch (e: IOException) {
            assertFalse(e.message!!.contains(key))
        }
        val rpc = { _: String, _: String -> HttpResult(200, """{"error":{"code":1,"message":"bad thing at /v1/$key"}}""") }
        try { NodeRealHistory.fetch(key, me, rpc); fail() } catch (e: IOException) {
            assertFalse(e.message!!.contains(key))
        }
    }
}
