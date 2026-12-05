package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class FailoverRpcTest {
    private val call = """{"jsonrpc":"2.0","method":"eth_getTransactionCount","params":["0xabcdefabcdefabcdefabcdefabcdefabcdefabcd","pending"],"id":91}"""
    private val archive = "Invalid response received: 403; {\"error\":{\"message\":\"Archive requests require a personal token.\"}}"

    private fun body(s: String) = ByteArrayInputStream(s.toByteArray())

    @Test fun firstNodeAnswersAndTheRestAreNotAsked() {
        val asked = ArrayList<String>()
        val svc = FailoverHttpService(listOf("https://a.example", "https://b.example")) { url, _ -> asked.add(url); body("A") }
        assertEquals("A", String(svc.performIO(call).readBytes()))
        assertEquals(listOf("https://a.example"), asked)
    }

    @Test fun aRefusingNodeIsSkipped() {
        val asked = ArrayList<String>()
        val svc = FailoverHttpService(listOf("https://a.example", "https://b.example", "https://c.example")) { url, _ ->
            asked.add(url)
            if (url.contains("//a.")) throw RuntimeException(archive) else body("B")
        }
        assertEquals("B", String(svc.performIO(call).readBytes()))
        assertEquals(listOf("https://a.example", "https://b.example"), asked)
    }

    @Test fun anIoFailureIsSkippedToo() {
        val svc = FailoverHttpService(listOf("https://a.example", "https://b.example")) { url, _ ->
            if (url.contains("//a.")) throw IOException("timeout") else body("B")
        }
        assertEquals("B", String(svc.performIO(call).readBytes()))
    }

    @Test fun whenEveryNodeFailsTheErrorNamesTheCallAndEachReasonButNoAddress() {
        val svc = FailoverHttpService(listOf("https://a.example", "https://b.example")) { url, _ ->
            throw RuntimeException(if (url.contains("//a.")) archive else "HTTP 429")
        }
        try { svc.performIO(call); fail() } catch (e: IOException) {
            val m = e.message!!
            assertTrue(m, m.startsWith("eth_getTransactionCount(pending) failed on every RPC node."))
            assertTrue(m.contains("a.example: ") && m.contains("Archive requests"))
            assertTrue(m.contains("b.example: HTTP 429"))
            assertFalse("no address in the message", m.contains("0xabcdef"))
        }
    }

    @Test fun describeKeepsOnlyShortTags() {
        assertEquals("eth_call(latest)", FailoverHttpService.describe("""{"method":"eth_call","params":[{"to":"0x1"},"latest"]}"""))
        assertEquals("eth_getBalance", FailoverHttpService.describe("""{"method":"eth_getBalance","params":["0xabcdefabcdefabcdefabcdefabcdefabcdefabcd","0x123456789012345678901"]}"""))
        assertEquals("eth_sendRawTransaction", FailoverHttpService.describe("""{"method":"eth_sendRawTransaction","params":["0x${"ab".repeat(100)}"]}"""))
        assertEquals("eth_blockNumber", FailoverHttpService.describe("""{"method":"eth_blockNumber","params":[]}"""))
        assertEquals("RPC call", FailoverHttpService.describe("not json"))
    }
}
