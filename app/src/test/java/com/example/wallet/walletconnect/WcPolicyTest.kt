package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WcPolicyTest {
    @Test fun caipFormats() {
        assertEquals("eip155:1", WcPolicy.chain(1))
        assertEquals("eip155:8453", WcPolicy.chain(8453))
        assertEquals("eip155:137:0xabc", WcPolicy.account(137, "0xabc"))
    }

    @Test fun noRawSigningMethodsAreAnnounced() {
        // eth_sign signs arbitrary hashes and eth_signTransaction hands out signed transactions: never announced
        assertFalse("eth_sign" in WcPolicy.METHODS)
        assertFalse("eth_signTransaction" in WcPolicy.METHODS)
        assertFalse("eth_sendRawTransaction" in WcPolicy.METHODS)
        // typed data (Permit, Permit2, orders) cannot be verified from the request, so it is not announced either
        assertFalse(WcPolicy.METHODS.any { it.startsWith("eth_signTypedData") })
        assertEquals(listOf("personal_sign", "eth_sendTransaction"), WcPolicy.METHODS)
    }

    @Test fun refusalIsEip1193UserRejected() {
        assertEquals(4001, WcPolicy.REJECT_CODE)
        assertTrue(WcPolicy.REJECT_MESSAGE.contains("plain coin and token transfers"))
    }

    @Test fun noticeNamesTheMethodAndApp() {
        val n = WcPolicy.refusedNotice("eth_sendTransaction", "Some dApp")
        assertTrue(n.contains("eth_sendTransaction") && n.contains("Some dApp"))
        assertTrue(WcPolicy.refusedNotice("personal_sign", null).contains("an app"))
        assertTrue(WcPolicy.refusedNotice("personal_sign", "  ").contains("an app"))
    }

    @Test fun verificationWordsAndWarning() {
        assertTrue(WcPolicy.verificationText("VALID").startsWith("Verified"))
        assertTrue(WcPolicy.verificationText("INVALID").startsWith("WARNING"))
        assertTrue(WcPolicy.verificationText("UNKNOWN").startsWith("Not verified"))
        assertTrue(WcPolicy.isWarning("invalid"))
        assertFalse(WcPolicy.isWarning("VALID"))
        assertFalse(WcPolicy.isWarning("UNKNOWN"))
    }

    @Test fun pairingLinks() {
        assertTrue(WcPolicy.looksLikePairingLink("wc:abc@2?relay-protocol=irn&symKey=x"))
        assertTrue(WcPolicy.looksLikePairingLink("  wc:abc@2  "))
        assertFalse(WcPolicy.looksLikePairingLink("https://example.com"))
        assertFalse(WcPolicy.looksLikePairingLink(""))
    }

    @Test fun whatAConnectionSharesIsSummarised() {
        assertEquals("nothing", WcPolicy.sharedSummary(emptyList()))
        assertEquals("1 EVM network", WcPolicy.sharedSummary(listOf("eip155:1:0xabc")))
        assertEquals("3 EVM networks and Solana", WcPolicy.sharedSummary(listOf("eip155:1:0x1", "eip155:56:0x1", "eip155:8453:0x1", "solana:5eykt4UsFv8P8NJdTREpY1vzqKqZKvdp:abc")))
        assertEquals("Solana", WcPolicy.sharedSummary(listOf("solana:EtWTRABZaYq6iMfeYKouRu166VU2xqa1:abc")))
    }

    @Test fun solanaRequestsAreRecognised() {
        assertTrue(WcPolicy.asksForSolana(listOf("eip155:56", "solana:5eykt4UsFv8P8NJdTREpY1vzqKqZKvdp")))
        assertFalse(WcPolicy.asksForSolana(listOf("eip155:56")))
        assertFalse(WcPolicy.asksForSolana(emptyList()))
    }

    @Test fun aLinkIsFoundInsideSharedText() {
        val link = "wc:7f6e504bfad60b485450578e05678ed3e8e8c4751d3c6160be17160d63ec90f9@2?relay-protocol=irn&symKey=587d54"
        assertEquals(link, WcPolicy.extractPairingLink(link))
        assertEquals(link, WcPolicy.extractPairingLink("Connect with this: $link  (expires soon)"))
        assertEquals(link, WcPolicy.extractPairingLink("line one\n$link\nline three"))
        assertEquals(null, WcPolicy.extractPairingLink("no link here, just wc: alone"))
        assertEquals(null, WcPolicy.extractPairingLink("https://example.com/wc:abc"))
        assertEquals(null, WcPolicy.extractPairingLink(""))
    }
}
