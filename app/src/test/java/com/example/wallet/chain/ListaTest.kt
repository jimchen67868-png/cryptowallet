package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/** Selectors and encodings from an independent Keccak-256 / ABI layout (sanity-checked on transfer a9059cbb, approve 095ea7b3, balanceOf 70a08231). */
class ListaTest {
    private val one = BigInteger("1000000000000000000")
    private val user = "0xa3a0fccdf214159ce35d4a0066bb32fe10733d67"

    @Test fun pinnedAddressesAreTheDocumentedOnes() {
        assertEquals("0x1adB950d8bB3dA4bE104211D5AB038628e477fE6", Lista.MANAGER)
        assertEquals("0xB0b84D294e0C75A6abe60171b70edEb2EFd14A1B", Lista.SLIS_BNB)
    }

    @Test fun callsMatchTheVectors() {
        assertEquals("0xd0e30db0", Lista.DEPOSIT_CALL)
        assertEquals("0x745400c9" + "0".repeat(48) + "0de0b6b3a7640000", Lista.encodeRequestWithdraw(one))
        assertEquals("0xb13acedd" + "0".repeat(63) + "3", Lista.encodeClaim(BigInteger.valueOf(3)))
        assertEquals("0x6c930228" + "0".repeat(24) + user.removePrefix("0x"), Lista.encodeGetRequests(user))
        assertEquals("0x026e3e7b" + "0".repeat(24) + user.removePrefix("0x") + "0".repeat(63) + "2", Lista.encodeStatus(user, BigInteger.TWO))
        assertEquals("0x29d8a2eb" + "0".repeat(48) + "0de0b6b3a7640000", Lista.encodeBnbToSlis(one))
        assertEquals("0xce6298e1" + "0".repeat(48) + "0de0b6b3a7640000", Lista.encodeSlisToBnb(one))
        // the approval to the stake manager is built by the shared Lido encoder; its vector was computed independently as well
        assertEquals("0x095ea7b3" + "0".repeat(24) + Lista.MANAGER.removePrefix("0x").lowercase() + "0".repeat(48) + "0de0b6b3a7640000", Lido.encodeApprove(Lista.MANAGER, one))
    }

    @Test fun verifyDepositAcceptsOnlyThePlainDeposit() {
        assertNull(Lista.verifyDeposit(Lista.MANAGER, one, "0xd0e30db0", one))
        assertNull(Lista.verifyDeposit(Lista.MANAGER.lowercase(), one, "0xD0E30DB0", one))
        val other = "0x8e11a4f1033606401a47b786574288597ae82541"
        assertNotNull(Lista.verifyDeposit(other, one, "0xd0e30db0", one))
        assertNotNull(Lista.verifyDeposit(Lista.MANAGER, one.add(BigInteger.ONE), "0xd0e30db0", one))
        assertNotNull(Lista.verifyDeposit(Lista.MANAGER, BigInteger.ZERO, "0xd0e30db0", BigInteger.ZERO))
        assertNotNull(Lista.verifyDeposit(Lista.MANAGER, one, "0xd0e30db0" + "00", one))
        assertNotNull(Lista.verifyDeposit(Lista.MANAGER, one, "0x745400c9" + "0".repeat(64), one))
        assertNotNull(Lista.verifyDeposit(Lista.MANAGER, one, "0x", one))
    }

    @Test fun verifyRequestAndClaimAreExact() {
        val req = Lista.encodeRequestWithdraw(one)
        assertNull(Lista.verifyRequest(Lista.MANAGER, BigInteger.ZERO, req, one))
        assertNotNull(Lista.verifyRequest(Lista.SLIS_BNB, BigInteger.ZERO, req, one))                                  // another contract
        assertNotNull(Lista.verifyRequest(Lista.MANAGER, one, req, one))                                                 // carries BNB
        assertNotNull(Lista.verifyRequest(Lista.MANAGER, BigInteger.ZERO, Lista.encodeRequestWithdraw(BigInteger.TWO), one)) // amount differs
        assertNotNull(Lista.verifyRequest(Lista.MANAGER, BigInteger.ZERO, req + "00", one))
        assertNotNull(Lista.verifyRequest(Lista.MANAGER, BigInteger.ZERO, Lista.encodeClaim(one), one))                  // a claim, not a request
        val claim = Lista.encodeClaim(BigInteger.valueOf(3))
        assertNull(Lista.verifyClaim(Lista.MANAGER, BigInteger.ZERO, claim, BigInteger.valueOf(3)))
        assertNotNull(Lista.verifyClaim(Lista.MANAGER, BigInteger.ZERO, claim, BigInteger.valueOf(4)))                   // another index
        assertNotNull(Lista.verifyClaim(Lista.MANAGER, one, claim, BigInteger.valueOf(3)))
        assertNotNull(Lista.verifyClaim(Lista.SLIS_BNB, BigInteger.ZERO, claim, BigInteger.valueOf(3)))
    }

    @Test fun decodesStatusAndCount() {
        val w = { n: BigInteger -> n.toString(16).padStart(64, '0') }
        val status = "0x" + w(BigInteger.ONE) + w(BigInteger("500000000000000000"))
        assertEquals(Pair(true, BigInteger("500000000000000000")), Lista.decodeStatus(status))
        assertEquals(Pair(false, BigInteger.TEN), Lista.decodeStatus("0x" + w(BigInteger.ZERO) + w(BigInteger.TEN)))
        // an array of two three-word structs: offset, length, six words
        val arr = "0x" + w(BigInteger.valueOf(32)) + w(BigInteger.TWO) + (0..5).joinToString("") { w(BigInteger.valueOf(it.toLong())) }
        assertEquals(BigInteger.TWO, Lista.decodeCount(arr))
        assertEquals(BigInteger.ZERO, Lista.decodeCount("0x" + w(BigInteger.valueOf(32)) + w(BigInteger.ZERO)))
    }

    @Test fun refusesMalformedAnswers() {
        val w = { n: Long -> BigInteger.valueOf(n).toString(16).padStart(64, '0') }
        for (bad in listOf("0x" + w(2) + w(5), "0x" + w(1), "0x" + w(1) + w(5) + w(7), "0x", "0x" + w(1) + "00")) {
            try { Lista.decodeStatus(bad); fail("accepted $bad") } catch (e: IllegalArgumentException) { }
        }
        for (bad in listOf("0x" + w(64) + w(1) + w(0), "0x" + w(32) + w(3) + w(0), "0x" + w(32), "0x")) {
            try { Lista.decodeCount(bad); fail("accepted $bad") } catch (e: IllegalArgumentException) { }
        }
        assertFalse(false)
    }
}
