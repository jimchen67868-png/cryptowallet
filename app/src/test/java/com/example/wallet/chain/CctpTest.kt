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
 * Contract addresses and domains are from Circle's documentation (developers.circle.com, CCTP "Contract addresses" and "Contract interfaces").
 * The function selectors below were computed independently with a Keccak-256 implementation, not with web3j. The fee and attestation JSON
 * shapes are the examples in Circle's API reference. Not covered: the live Circle API and the contracts themselves.
 */
class CctpTest {
    private val me = "0x" + "11".repeat(20)
    private val usdcBase = "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913"

    @Test fun contractsAndDomainsMatchCirclesDocs() {
        assertEquals("0x28b5a0e9c621a5badaa536219b3a228c8168cf5d", Cctp.TOKEN_MESSENGER)
        assertEquals("0x81d40f21f12a8f0e3252bccb954d722d4c464b64", Cctp.MESSAGE_TRANSMITTER)
        assertEquals(0, Cctp.domain(Chain.ETH)); assertEquals(3, Cctp.domain(Chain.ARB)); assertEquals(6, Cctp.domain(Chain.BASE)); assertEquals(7, Cctp.domain(Chain.POL))
        assertNull("BNB Chain is not a CCTP V2 EVM domain", Cctp.domain(Chain.BNB))
        assertNull(Cctp.usdc(Chain.BNB))
        assertEquals(setOf(Chain.ETH, Chain.ARB, Chain.BASE, Chain.POL), Cctp.chains.toSet())
    }

    @Test fun usdcAddressesAgreeWithTheAppsOwnTokenLists() {
        for (chain in Cctp.chains) {
            val route = AcrossRoutes.MAINNET.first { it.chain == chain }
            val listed = route.tokens.first { it.symbol == "USDC" }.address
            assertEquals("USDC on ${chain.label}", listed.lowercase(), Cctp.usdc(chain))
        }
    }

    @Test fun parsesCirclesFeeExamples() {
        val f = Cctp.parseFees("""[{"finalityThreshold":1000,"minimumFee":1,"forwardFee":{"low":90,"medium":110,"high":160}},{"finalityThreshold":2000,"minimumFee":0}]""")
        assertEquals(1.0, f.fastBps!!, 0.0); assertEquals(0.0, f.standardBps!!, 0.0)
        val g = Cctp.parseFees("""[{"finalityThreshold":1000,"minimumFee":1.3},{"finalityThreshold":2000,"minimumFee":0}]""")
        assertEquals(1.3, g.fastBps!!, 0.0)
        val none = Cctp.parseFees("""[{"finalityThreshold":2000,"minimumFee":0},{"finalityThreshold":1500,"minimumFee":5},{"junk":1}]""")
        assertNull(none.fastBps); assertEquals(0.0, none.standardBps!!, 0.0)
        try { Cctp.parseFees("not json"); fail() } catch (e: IOException) { /* expected */ }
    }

    @Test fun feeMaths() {
        val ten = BigInteger("10000000") // 10 USDC
        assertEquals(BigInteger("1000"), Cctp.feeFor(ten, 1.0))     // 1 bp of 10 USDC = 0.001 USDC
        assertEquals(BigInteger("1300"), Cctp.feeFor(ten, 1.3))
        assertEquals(BigInteger.ZERO, Cctp.feeFor(ten, 0.0))
        assertEquals(BigInteger.ONE, Cctp.feeFor(BigInteger.valueOf(100), 1.0)) // rounds up, never under-pays
        assertEquals(BigInteger("1501"), Cctp.maxFeeFor(ten, 1.0))  // fee plus 50% headroom
        assertEquals(BigInteger.ZERO, Cctp.maxFeeFor(ten, 0.0))
    }

    @Test fun termsRefuseWhatTheWalletShouldNotAccept() {
        val ten = BigInteger("10000000")
        val ok = Cctp.terms(ten, true, Cctp.Fees(1.0, 0.0))
        assertEquals(BigInteger("1000"), ok.feeEstimateRaw); assertEquals(BigInteger("1501"), ok.maxFeeRaw)
        assertEquals(BigInteger.ZERO, Cctp.terms(ten, false, Cctp.Fees(1.0, 0.0)).maxFeeRaw)
        assertEquals(BigInteger.ZERO, Cctp.terms(ten, false, Cctp.Fees(null, null)).maxFeeRaw) // no standard fee listed: free
        for ((fast, fees) in listOf(true to Cctp.Fees(null, 0.0), true to Cctp.Fees(10.1, 0.0), false to Cctp.Fees(1.0, 11.0))) {
            try { Cctp.terms(ten, fast, fees); fail("$fast $fees") } catch (e: IllegalStateException) { /* expected */ }
        }
        assertNotNull(Cctp.terms(ten, true, Cctp.Fees(10.0, 0.0))) // exactly at the cap is fine
        try { Cctp.terms(BigInteger.valueOf(2), true, Cctp.Fees(1.0, 0.0)); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("too small")) }
    }

    private fun words(data: String, from: Int) = (0 until (data.length - from) / 64).map { data.substring(from + it * 64, from + (it + 1) * 64) }

    @Test fun depositForBurnCalldata() {
        val data = Cctp.encodeDepositForBurn(BigInteger("10000000"), 6, me, usdcBase, BigInteger("1501"), fast = true)
        assertTrue(data.startsWith("0x8e0250ee")) // depositForBurn(uint256,uint32,bytes32,address,bytes32,uint256,uint32), selector computed independently
        assertEquals(2 + 8 + 7 * 64, data.length)
        val w = words(data, 10)
        assertEquals(BigInteger("10000000"), BigInteger(w[0], 16))                       // amount
        assertEquals(BigInteger.valueOf(6), BigInteger(w[1], 16))                        // destination domain
        assertEquals("0".repeat(24) + "11".repeat(20), w[2])                             // mintRecipient: YOUR address
        assertEquals("0".repeat(24) + usdcBase.removePrefix("0x"), w[3])                 // burnToken
        assertEquals("0".repeat(64), w[4])                                               // destinationCaller zero: anyone may submit the claim
        assertEquals(BigInteger("1501"), BigInteger(w[5], 16))                           // maxFee
        assertEquals(BigInteger.valueOf(1000), BigInteger(w[6], 16))                     // Fast
        val standard = Cctp.encodeDepositForBurn(BigInteger("10000000"), 3, me, usdcBase, BigInteger.ZERO, fast = false)
        val s = words(standard, 10)
        assertEquals(BigInteger.valueOf(3), BigInteger(s[1], 16)); assertEquals(BigInteger.ZERO, BigInteger(s[5], 16)); assertEquals(BigInteger.valueOf(2000), BigInteger(s[6], 16))
    }

    @Test fun receiveMessageCalldata() {
        val message = "0x" + "ab".repeat(40)
        val attestation = "0x" + "cd".repeat(65)
        val data = Cctp.encodeReceiveMessage(message, attestation)
        assertTrue(data.startsWith("0x57ecfd28")) // receiveMessage(bytes,bytes), selector computed independently
        val w = words(data, 10)
        assertEquals(BigInteger.valueOf(0x40), BigInteger(w[0], 16))                     // offset of message
        val attOffset = BigInteger(w[1], 16).toInt()
        assertEquals(0x40 + 32 + 64, attOffset)                                          // message: length word + 40 bytes padded to 64
        assertEquals(BigInteger.valueOf(40), BigInteger(w[2], 16))                       // message length
        assertTrue(w[3].startsWith("ab".repeat(32)))
        assertEquals(BigInteger.valueOf(65), BigInteger(w[(attOffset - 0x40) / 32 + 2], 16)) // attestation length
        assertEquals(2 + 8 + (2 + 1 + 2 + 1 + 3) * 64, data.length)                      // 2 offsets, 1+2 words message, 1+3 words attestation = 9 words... checked below
    }

    @Test fun attestationParsing() {
        val msg = "0x" + "12".repeat(60)
        val att = "0x" + "34".repeat(65)
        val ok = """{"messages":[{"message":"$msg","attestation":"$att","status":"complete","sourceDomain":"6","eventNonce":"1"}]}"""
        val a = Cctp.parseAttestation(200, ok)!!
        assertEquals(msg, a.message); assertEquals(att, a.attestation)
        assertNull("404 until Circle has seen the burn", Cctp.parseAttestation(404, ""))
        assertNull(Cctp.parseAttestation(200, """{"messages":[{"message":"$msg","attestation":"0x","status":"pending_confirmations"}]}"""))
        assertNull(Cctp.parseAttestation(200, """{"messages":[{"message":"$msg","attestation":"PENDING","status":"pending_confirmations"}]}"""))
        assertNull("not complete", Cctp.parseAttestation(200, ok.replace("complete", "pending_confirmations")))
        assertNull(Cctp.parseAttestation(200, """{"messages":[]}"""))
        assertNull(Cctp.parseAttestation(200, "{}"))
        assertNull(Cctp.parseAttestation(200, "garbage"))
        assertNull(Cctp.parseAttestation(200, ok.replace(msg, "0xZZ")))
        for (code in listOf(429, 500, 403)) { try { Cctp.parseAttestation(code, ""); fail("$code") } catch (e: IOException) { /* expected */ } }
    }

    @Test fun fetchAttestationRejectsABadHashBeforeAnyNetworkCall() {
        for (bad in listOf("0x123", "", "../x", "0x" + "zz".repeat(32), "0x" + "ab".repeat(33))) {
            try { Cctp.fetchAttestation(6, bad); fail(bad) } catch (e: IllegalArgumentException) { /* expected */ }
        }
    }

    @Test fun theSignedMessageMustNameTheRecipientAndTheAmount() {
        val amount = BigInteger("10000000")
        val padRecipient = "0".repeat(24) + "11".repeat(20)
        val padAmount = amount.toString(16).padStart(64, '0')
        val message = "0x" + "00".repeat(20) + padRecipient + "00".repeat(7) + padAmount + "ff".repeat(10)
        assertTrue(Cctp.messageMatches(message, me, amount))
        assertTrue(Cctp.messageMatches(message.uppercase().replace("0X", "0x"), me.uppercase().replace("0X", "0x"), amount))
        assertFalse(Cctp.messageMatches(message, "0x" + "22".repeat(20), amount))
        assertFalse(Cctp.messageMatches(message, me, BigInteger("10000001")))
        assertFalse(Cctp.messageMatches("0x", me, amount))
        assertFalse(Cctp.messageMatches(message, "0x123", amount))
    }
}
