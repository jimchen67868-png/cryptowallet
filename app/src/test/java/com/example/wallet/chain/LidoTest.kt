package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/**
 * The vectors and selectors below come from an independent pure-Python Keccak-256 and ABI layout (sanity-checked on transfer a9059cbb,
 * approve 095ea7b3, balanceOf 70a08231), not from the code under test. The contract address is the "Lido and stETH token" proxy in Lido's
 * documentation; Ledger's clear-signing file names submit(address _referral) on it as "Stake ETH".
 */
class LidoTest {
    private val user = "0xa3a0fccdf214159ce35d4a0066bb32fe10733d67"
    private val one = BigInteger("1000000000000000000")
    private val submit = "0xa1903eab" + "0".repeat(64)

    @Test fun pinnedAddressIsTheDocumentedOne() {
        assertEquals("0xae7ab96520DE3A18E5e111B5EaAb095312D7fE84", Lido.STETH)
    }

    @Test fun selectorsMatchTheIndependentCalculation() {
        assertEquals("0x95d89b41", Lido.SYMBOL_CALL)
        assertEquals("0x1ea7ca89", Lido.IS_STAKING_PAUSED_CALL)
        assertEquals("0x609c4c6c", Lido.STAKE_LIMIT_CALL)
    }

    @Test fun calldataMatchesTheVectors() {
        assertEquals(submit, Lido.encodeSubmit())
        assertEquals("0x70a08231" + "0".repeat(24) + user.removePrefix("0x"), Lido.encodeBalanceOf(user))
    }

    @Test fun verifyAcceptsOnlyThePlainStake() {
        assertNull(Lido.verifyStake(Lido.STETH, one, submit, one))
        assertNull(Lido.verifyStake(Lido.STETH.lowercase(), one, submit.uppercase().replace("0X", "0x"), one))
    }

    @Test fun verifyRefusesAnythingElse() {
        val other = "0x8e11a4f1033606401a47b786574288597ae82541"
        assertNotNull(Lido.verifyStake(other, one, submit, one))                                    // other contract
        assertNotNull(Lido.verifyStake(Lido.STETH, one.add(BigInteger.ONE), submit, one))           // value differs
        assertNotNull(Lido.verifyStake(Lido.STETH, BigInteger.ZERO, submit, BigInteger.ZERO))       // zero amount
        assertNotNull(Lido.verifyStake(Lido.STETH, one, "0xa1903eab" + "0".repeat(24) + user.removePrefix("0x"), one)) // a referral
        assertNotNull(Lido.verifyStake(Lido.STETH, one, submit + "00", one))                         // trailing bytes
        assertNotNull(Lido.verifyStake(Lido.STETH, one, "0xa9059cbb" + "0".repeat(64), one))         // another function
        assertNotNull(Lido.verifyStake(Lido.STETH, one, "0x", one))                                  // plain transfer
    }

    @Test fun decodesAnAbiString() {
        val enc = "0x" + "0".repeat(62) + "20" + "0".repeat(63) + "5" + "7374455448".padEnd(64, '0')
        assertEquals("stETH", Lido.decodeString(enc))
    }

    @Test fun refusesAMalformedString() {
        val bad = listOf(
            "0x",
            "0x" + "0".repeat(62) + "40" + "0".repeat(63) + "5" + "7374455448".padEnd(64, '0'), // wrong offset
            "0x" + "0".repeat(62) + "20" + "0".repeat(62) + "28" + "7374455448".padEnd(64, '0'), // length longer than the data
            "0x" + "f".repeat(64) + "0".repeat(64)                                                // absurd offset
        )
        for (b in bad) try { Lido.decodeString(b); fail("accepted $b") } catch (e: IllegalArgumentException) { }
    }

    @Test fun decodesNumbersAndBooleans() {
        assertEquals(BigInteger.valueOf(255), Lido.decodeUint("0x" + "0".repeat(62) + "ff"))
        assertFalse(Lido.decodeBool("0x" + "0".repeat(64)))
        assertTrue(Lido.decodeBool("0x" + "0".repeat(63) + "1"))
        try { Lido.decodeBool("0x" + "0".repeat(63) + "2"); fail("accepted 2 as a boolean") } catch (e: IllegalArgumentException) { }
    }

    @Test fun hoodiTestnetIsPinnedFromLidoDocs() {
        assertEquals("0x3508A952176b3c15387C97BE809eaffB1982176a", Lido.HOODI_STETH)
        assertEquals(560048L, Lido.HOODI.chainId)
        assertTrue(Lido.HOODI.testnet)
        assertFalse(Lido.MAINNET.testnet)
        assertEquals(1L, Lido.MAINNET.chainId)
        assertEquals(Lido.STETH, Lido.MAINNET.steth)
        assertTrue(Lido.HOODI.explorerTx.startsWith("https://hoodi.etherscan.io/"))
    }

    @Test fun verifyUsesThePinnedContractOfTheNetwork() {
        assertNull(Lido.verifyStake(Lido.HOODI_STETH, one, submit, one, Lido.HOODI_STETH))
        // the mainnet contract is refused on the testnet and the Hoodi contract is refused on mainnet
        assertNotNull(Lido.verifyStake(Lido.STETH, one, submit, one, Lido.HOODI_STETH))
        assertNotNull(Lido.verifyStake(Lido.HOODI_STETH, one, submit, one))
    }

    // ---- withdrawals: vectors from the independent Keccak-256 / ABI layout ----

    private val queue = "0x889edC2eDab5f40e902b864aD4d7AdE8E412F9B1"

    @Test fun queueAddressesArePinnedFromLidoDocs() {
        assertEquals("0x889edC2eDab5f40e902b864aD4d7AdE8E412F9B1", Lido.QUEUE)
        assertEquals("0xfe56573178f1bcdf53F01A6E9977670dcBBD9186", Lido.HOODI_QUEUE)
        assertEquals(Lido.QUEUE, Lido.MAINNET.queue)
        assertEquals(Lido.HOODI_QUEUE, Lido.HOODI.queue)
    }

    @Test fun withdrawalCalldataMatchesTheVectors() {
        assertEquals(
            "0xd6681042" + "0".repeat(62) + "40" + "0".repeat(24) + user.removePrefix("0x") + "0".repeat(63) + "1" + "0".repeat(48) + "0de0b6b3a7640000",
            Lido.encodeRequest(one, user)
        )
        assertEquals("0xf8444436" + "0".repeat(60) + "3039", Lido.encodeClaim(BigInteger.valueOf(12345)))
        assertEquals("0x7d031b65" + "0".repeat(24) + user.removePrefix("0x"), Lido.encodeGetRequests(user))
        assertEquals(
            "0xb8c4b85a" + "0".repeat(62) + "20" + "0".repeat(63) + "2" + "0".repeat(63) + "7" + "0".repeat(63) + "9",
            Lido.encodeGetStatus(listOf(BigInteger.valueOf(7), BigInteger.valueOf(9)))
        )
        assertEquals("0x095ea7b3" + "0".repeat(24) + queue.removePrefix("0x").lowercase() + "0".repeat(48) + "0de0b6b3a7640000", Lido.encodeApprove(queue, one))
        assertEquals("0xdd62ed3e" + "0".repeat(24) + user.removePrefix("0x") + "0".repeat(24) + queue.removePrefix("0x").lowercase(), Lido.encodeAllowance(user, queue))
        assertEquals("0x19c2b4c3", Lido.LAST_REQUEST_ID_CALL)
    }

    @Test fun verifyRequestAcceptsOnlyTheOwnRequestToThePinnedQueue() {
        val req = Lido.encodeRequest(one, user)
        assertNull(Lido.verifyRequest(Lido.QUEUE, BigInteger.ZERO, req, one, user, Lido.QUEUE))
        val other = "0x8e11a4f1033606401a47b786574288597ae82541"
        assertNotNull(Lido.verifyRequest(other, BigInteger.ZERO, req, one, user, Lido.QUEUE))                              // other contract
        assertNotNull(Lido.verifyRequest(Lido.QUEUE, one, req, one, user, Lido.QUEUE))                                      // carries ETH
        assertNotNull(Lido.verifyRequest(Lido.QUEUE, BigInteger.ZERO, Lido.encodeRequest(one, other), one, user, Lido.QUEUE)) // someone else owns the NFT
        assertNotNull(Lido.verifyRequest(Lido.QUEUE, BigInteger.ZERO, req, one.add(BigInteger.ONE), user, Lido.QUEUE))      // amount differs
        assertNotNull(Lido.verifyRequest(Lido.QUEUE, BigInteger.ZERO, req + "00", one, user, Lido.QUEUE))                   // trailing bytes
        assertNotNull(Lido.verifyRequest(Lido.QUEUE, BigInteger.ZERO, Lido.encodeRequest(BigInteger.valueOf(99), user), BigInteger.valueOf(99), user, Lido.QUEUE)) // below 100 wei
        assertNotNull(Lido.verifyRequest(Lido.QUEUE, BigInteger.ZERO, req, one, user, ""))                                    // no pinned queue
    }

    @Test fun verifyApproveIsExactAmountToThePinnedQueueOnly() {
        assertNull(Lido.verifyApprove(Lido.STETH, BigInteger.ZERO, Lido.encodeApprove(Lido.QUEUE, one), one, Lido.STETH, Lido.QUEUE))
        assertNotNull(Lido.verifyApprove(Lido.STETH, BigInteger.ZERO, Lido.encodeApprove(Lido.QUEUE, one.add(BigInteger.ONE)), one, Lido.STETH, Lido.QUEUE)) // more than asked
        assertNotNull(Lido.verifyApprove(Lido.STETH, BigInteger.ZERO, Lido.encodeApprove(user, one), one, Lido.STETH, Lido.QUEUE))                         // other spender
        assertNotNull(Lido.verifyApprove(queue, BigInteger.ZERO, Lido.encodeApprove(Lido.QUEUE, one), one, Lido.STETH, Lido.QUEUE))                         // other token contract
        assertNotNull(Lido.verifyApprove(Lido.STETH, one, Lido.encodeApprove(Lido.QUEUE, one), one, Lido.STETH, Lido.QUEUE))                                // carries ETH
    }

    @Test fun verifyClaimIsThePlainClaimOfThatRequest() {
        val id = BigInteger.valueOf(12345)
        assertNull(Lido.verifyClaim(Lido.QUEUE, BigInteger.ZERO, Lido.encodeClaim(id), id, Lido.QUEUE))
        assertNotNull(Lido.verifyClaim(Lido.QUEUE, BigInteger.ZERO, Lido.encodeClaim(BigInteger.valueOf(12346)), id, Lido.QUEUE)) // another request
        assertNotNull(Lido.verifyClaim(Lido.STETH, BigInteger.ZERO, Lido.encodeClaim(id), id, Lido.QUEUE))                        // wrong contract
        assertNotNull(Lido.verifyClaim(Lido.QUEUE, one, Lido.encodeClaim(id), id, Lido.QUEUE))                                    // carries ETH
    }

    @Test fun decodesIdArraysAndStatuses() {
        val arr = "0x" + "0".repeat(62) + "20" + "0".repeat(63) + "2" + "0".repeat(63) + "7" + "0".repeat(63) + "9"
        assertEquals(listOf(BigInteger.valueOf(7), BigInteger.valueOf(9)), Lido.decodeUintArray(arr))
        val w = { n: String -> n.padStart(64, '0') }
        val addr = "0".repeat(24) + user.removePrefix("0x")
        val status = "0x" + w("20") + w("2") +
            w("de0b6b3a7640000") + w("c7d713b49da0000") + addr + w("6553f100") + w("1") + w("0") +
            w("6f05b59d3b20000") + w("58d15e176280000") + addr + w("6553f2f4") + w("0") + w("0")
        val st = Lido.decodeStatuses(status)
        assertEquals(2, st.size)
        assertEquals(one, st[0].amountOfStETH)
        assertEquals(user, st[0].owner)
        assertEquals(1700000000L, st[0].timestampSec)
        assertTrue(st[0].finalized); assertFalse(st[0].claimed)
        assertFalse(st[1].finalized)
        assertEquals(BigInteger("500000000000000000"), st[1].amountOfStETH)
    }

    @Test fun refusesMalformedQueueAnswers() {
        val w = { n: String -> n.padStart(64, '0') }
        val bad = listOf(
            "0x" + w("20") + w("2") + w("7"),                               // fewer ids than announced
            "0x" + w("40") + w("1") + w("7")                                // wrong offset
        )
        for (b in bad) try { Lido.decodeUintArray(b); fail("accepted $b") } catch (e: IllegalArgumentException) { }
        val addr = "0".repeat(24) + user.removePrefix("0x")
        val boolTwo = "0x" + w("20") + w("1") + w("1") + w("1") + addr + w("1") + w("2") + w("0")
        try { Lido.decodeStatuses(boolTwo); fail("accepted 2 as a boolean") } catch (e: IllegalArgumentException) { }
        val short = "0x" + w("20") + w("1") + w("1") + w("1")
        try { Lido.decodeStatuses(short); fail("accepted a short status") } catch (e: IllegalArgumentException) { }
    }
}
