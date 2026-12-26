package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Selectors, storage keys and encodings come from an independent Keccak-256 and ABI layout (sanity-checked on transfer a9059cbb, approve 095ea7b3, balanceOf 70a08231),
 * not from the code under test. The two storage keys are the ones Rocket Pool's documentation describes: keccak256("contract.address" + name).
 */
class RocketPoolTest {
    private val one = BigInteger("1000000000000000000")
    private val user = "0xa3a0fccdf214159ce35d4a0066bb32fe10733d67"
    private val pool = "0xCE15294273CFb9D9b628F4D61636623decDF4fdC"
    private val reth = RocketPool.MAINNET.reth

    @Test fun pinnedAddressesAreWellFormed() {
        val address = Regex("^0x[0-9a-fA-F]{40}$")
        for (n in listOf(RocketPool.MAINNET, RocketPool.HOODI)) {
            assertTrue(n.storage, address.matches(n.storage))
            assertTrue(n.reth, address.matches(n.reth))
        }
        assertEquals("0x1d8f8f00cfa6758d7bE78336684788Fb0ee0Fa46", RocketPool.MAINNET.storage)
        assertEquals("0xae78736Cd615f374D3085123A210448E74Fc6393", RocketPool.MAINNET.reth)
        assertEquals("0x594Fb75D3dc2DFa0150Ad03F99F97817747dd4E1", RocketPool.HOODI.storage)
        assertEquals("0x7322c24752f79c05FFD1E2a6FCB97020C1C264F1", RocketPool.HOODI.reth)
    }

    @Test fun storageKeysMatchTheIndependentCalculation() {
        assertEquals("65dd923ddfc8d8ae6088f80077201d2403cbd565f0ba25e09841e2799ec90bb2", RocketPool.storageKey("rocketDepositPool"))
        assertEquals("e3744443225bff7cc22028be036b80de58057d65a3fdca0a3df329f525e31ccc", RocketPool.storageKey("rocketTokenRETH"))
    }

    @Test fun callsMatchTheVectors() {
        assertEquals("0x21f8a72165dd923ddfc8d8ae6088f80077201d2403cbd565f0ba25e09841e2799ec90bb2", RocketPool.encodeGetAddress("rocketDepositPool"))
        assertEquals("0xd0e30db0", RocketPool.DEPOSIT_CALL)
        assertEquals("0x1eddb626", RocketPool.MAX_DEPOSIT_CALL)
        assertEquals("0xd6eb5910", RocketPool.TOTAL_COLLATERAL_CALL)
        assertEquals("0x42966c68" + "0".repeat(48) + "0de0b6b3a7640000", RocketPool.encodeBurn(one))
        assertEquals("0x4346f03e" + "0".repeat(48) + "0de0b6b3a7640000", RocketPool.encodeRethValue(one))
        assertEquals("0x8b32fa23" + "0".repeat(48) + "0de0b6b3a7640000", RocketPool.encodeEthValue(one))
        assertEquals("0x70a08231" + "0".repeat(24) + user.removePrefix("0x"), RocketPool.encodeBalanceOf(user))
    }

    @Test fun decodesAnAddressAnswer() {
        assertEquals(pool.lowercase(), RocketPool.decodeAddress("0x" + "0".repeat(24) + pool.removePrefix("0x")))
        assertEquals(RocketPool.ZERO_ADDRESS, RocketPool.decodeAddress("0x" + "0".repeat(64)))
        assertNull(RocketPool.decodeAddress("0x" + "1".repeat(24) + pool.removePrefix("0x")))        // dirty upper bytes
        assertNull(RocketPool.decodeAddress("0x" + "0".repeat(24) + "abcd"))                          // too short
        assertNull(RocketPool.decodeAddress("0x" + "0".repeat(23) + "z" + pool.removePrefix("0x")))   // not hex
        assertNull(RocketPool.decodeAddress(""))
    }

    @Test fun verifyDepositAcceptsOnlyThePlainDepositToTheResolvedPool() {
        assertNull(RocketPool.verifyDeposit(pool, one, "0xd0e30db0", one, pool))
        assertNull(RocketPool.verifyDeposit(pool.lowercase(), one, "0xD0E30DB0", one, pool))
        val other = "0x8e11a4f1033606401a47b786574288597ae82541"
        assertNotNull(RocketPool.verifyDeposit(other, one, "0xd0e30db0", one, pool))                       // another contract
        assertNotNull(RocketPool.verifyDeposit(pool, one.add(BigInteger.ONE), "0xd0e30db0", one, pool))    // value differs
        assertNotNull(RocketPool.verifyDeposit(pool, BigInteger.ZERO, "0xd0e30db0", BigInteger.ZERO, pool)) // nothing
        assertNotNull(RocketPool.verifyDeposit(pool, one, "0xd0e30db0" + "00", one, pool))                  // trailing bytes
        assertNotNull(RocketPool.verifyDeposit(pool, one, "0x2e1a7d4d" + "0".repeat(64), one, pool))        // another function
        assertNotNull(RocketPool.verifyDeposit(pool, one, "0x", one, pool))                                  // a plain transfer
        assertNotNull(RocketPool.verifyDeposit(RocketPool.ZERO_ADDRESS, one, "0xd0e30db0", one, RocketPool.ZERO_ADDRESS)) // no pool resolved
        assertNotNull(RocketPool.verifyDeposit(pool, one, "0xd0e30db0", one, ""))
    }

    @Test fun verifyBurnAcceptsOnlyTheExactBurnOnThePinnedToken() {
        val data = RocketPool.encodeBurn(one)
        assertNull(RocketPool.verifyBurn(reth, BigInteger.ZERO, data, one, reth))
        assertNull(RocketPool.verifyBurn(reth.lowercase(), BigInteger.ZERO, data.uppercase().replace("0X", "0x"), one, reth))
        assertNotNull(RocketPool.verifyBurn(pool, BigInteger.ZERO, data, one, reth))                                         // another contract
        assertNotNull(RocketPool.verifyBurn(reth, one, data, one, reth))                                                      // carries ETH
        assertNotNull(RocketPool.verifyBurn(reth, BigInteger.ZERO, RocketPool.encodeBurn(one.add(BigInteger.ONE)), one, reth)) // amount differs
        assertNotNull(RocketPool.verifyBurn(reth, BigInteger.ZERO, data + "00", one, reth))                                   // trailing bytes
        assertNotNull(RocketPool.verifyBurn(reth, BigInteger.ZERO, "0xa9059cbb" + "0".repeat(128), one, reth))               // a transfer, not a burn
        assertNotNull(RocketPool.verifyBurn(reth, BigInteger.ZERO, RocketPool.encodeBurn(BigInteger.ZERO), BigInteger.ZERO, reth)) // zero
        assertNotNull(RocketPool.verifyBurn(reth, BigInteger.ZERO, data, one, ""))
    }
}
