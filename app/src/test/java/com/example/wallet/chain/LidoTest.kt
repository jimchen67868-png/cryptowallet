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
}
