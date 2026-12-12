package com.example.wallet.chain

import com.example.wallet.data.EvmTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/**
 * The three call vectors below were built by an independent Python implementation of Ethereum ABI encoding and Keccak-256 (selectors cross-checked:
 * send 0xc7c7f5b3, token() 0xfc0c546a, approvalRequired() 0x9f68b964), not by the code under test. The pool and token addresses are from Stargate's
 * own metadata API as captured on 2026-12-11.
 */
class StargateTest {
    private val user = "0xa3a0fccdf214159ce35d4a0066bb32fe10733d67"
    private val other = "0x8e11a4f1033606401a47b786574288597ae82541"
    private val eid = 30184
    private val amount = BigInteger.valueOf(10_000_000)
    private val min = BigInteger.valueOf(9_950_000)
    private val fee = BigInteger("123456789012345")

    private val sendVector = "0xc7c7f5b3000000000000000000000000000000000000000000000000000000000000008000000000000000000000000000000000000000000000000000007048860ddf790000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d6700000000000000000000000000000000000000000000000000000000000075e8000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d670000000000000000000000000000000000000000000000000000000000989680000000000000000000000000000000000000000000000000000000000097d33000000000000000000000000000000000000000000000000000000000000000e000000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000120000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    private val quoteSendVector = "0x3b6f743b0000000000000000000000000000000000000000000000000000000000000040000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000075e8000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d670000000000000000000000000000000000000000000000000000000000989680000000000000000000000000000000000000000000000000000000000097d33000000000000000000000000000000000000000000000000000000000000000e000000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000120000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    private val quoteOftVector = "0x0d35b415000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000075e8000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d670000000000000000000000000000000000000000000000000000000000989680000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000e000000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000120000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"

    @Test fun calldata_matchesTheIndependentVectors() {
        assertEquals(sendVector, Stargate.encodeSend(eid, user, amount, min, fee, user))
        assertEquals(quoteSendVector, Stargate.encodeQuoteSend(eid, user, amount, min))
        assertEquals(quoteOftVector, Stargate.encodeQuoteOft(eid, user, amount))
        assertEquals("0xfc0c546a", Stargate.TOKEN_CALL)
        assertEquals("0x9f68b964", Stargate.APPROVAL_REQUIRED_CALL)
    }

    @Test fun ourOwnCallIsReadBackExactly() {
        val d = Stargate.decodeSend(sendVector)!!
        assertEquals(eid, d.dstEid); assertEquals(user, d.recipient); assertEquals(user, d.refund)
        assertEquals(amount, d.amountLD); assertEquals(min, d.minAmountLD); assertEquals(fee, d.nativeFee)
        assertNull(Stargate.verifySend(sendVector, eid, user, amount, min))
        assertNull("capitals in the address do not matter", Stargate.verifySend(sendVector, eid, user.replace("a3a0", "A3A0"), amount, min))
    }

    @Test fun verifySend_refusesAnythingThatDiffers() {
        assertTrue(Stargate.verifySend(sendVector, 30101, user, amount, min)!!.contains("different network"))
        assertTrue(Stargate.verifySend(sendVector, eid, other, amount, min)!!.contains("somebody other"))
        assertTrue(Stargate.verifySend(sendVector, eid, user, amount.add(BigInteger.ONE), min)!!.contains("different amount"))
        assertTrue(Stargate.verifySend(sendVector, eid, user, amount, min.subtract(BigInteger.ONE))!!.contains("different minimum"))
        // recipient swapped inside the call
        val swapped = Stargate.encodeSend(eid, other, amount, min, fee, user)
        assertTrue(Stargate.verifySend(swapped, eid, user, amount, min)!!.contains("somebody other"))
        // refund swapped
        val refund = Stargate.encodeSend(eid, user, amount, min, fee, other)
        assertTrue(Stargate.verifySend(refund, eid, user, amount, min)!!.contains("refund"))
    }

    @Test fun malformedCalls_areNotAccepted() {
        assertNull(Stargate.decodeSend(sendVector + "00"))                      // trailing byte
        assertNull(Stargate.decodeSend(sendVector.dropLast(64)))                // truncated
        assertNull(Stargate.decodeSend("0xa9059cbb" + sendVector.drop(10)))     // another function
        // a non-empty extra-options / compose / command field is refused (the call would carry hidden instructions)
        val words = sendVector.drop(2 + 8).chunked(64).toMutableList()
        words[11] = "0".repeat(63) + "1"
        assertNull(Stargate.decodeSend("0xc7c7f5b3" + words.joinToString("")))
        // a LayerZero-token fee
        val lz = sendVector.drop(2 + 8).chunked(64).toMutableList(); lz[2] = "0".repeat(63) + "1"
        assertNull(Stargate.decodeSend("0xc7c7f5b3" + lz.joinToString("")))
        // a moved offset
        val off = sendVector.drop(2 + 8).chunked(64).toMutableList(); off[0] = "0".repeat(62) + "a0"
        assertNull(Stargate.decodeSend("0xc7c7f5b3" + off.joinToString("")))
    }

    @Test fun pins_agreeWithTheRestOfTheWallet() {
        for (c in listOf(Chain.ETH, Chain.BASE, Chain.ARB, Chain.POL)) assertEquals(Cctp.usdc(c), Stargate.pool(c, StargateAsset.USDC)!!.token.lowercase())
        assertEquals(SwapKitAssets.usdc(Chain.BNB)!!.lowercase(), Stargate.pool(Chain.BNB, StargateAsset.USDC)!!.token.lowercase())
        val bnbUsdt = EvmTokens.BNB.first { it.symbol == "USDT" }
        assertEquals(bnbUsdt.address.lowercase(), Stargate.pool(Chain.BNB, StargateAsset.USDT)!!.token.lowercase())
        assertEquals(bnbUsdt.decimals, Stargate.pool(Chain.BNB, StargateAsset.USDT)!!.decimals)
        assertEquals(18, Stargate.pool(Chain.BNB, StargateAsset.USDC)!!.decimals); assertEquals(6, Stargate.pool(Chain.BASE, StargateAsset.USDC)!!.decimals)
        // the two pools that were also found on Etherscan and Arbiscan
        assertEquals("0xc026395860db2d07ee33e05fe50ed7bd583189c7", Stargate.pool(Chain.ETH, StargateAsset.USDC)!!.address.lowercase())
        assertEquals("0xe8cdf27acd73a434d661c84887215f7598e7d0d3", Stargate.pool(Chain.ARB, StargateAsset.USDC)!!.address.lowercase())
        assertEquals(30101, Stargate.eid(Chain.ETH)); assertEquals(30184, Stargate.eid(Chain.BASE)); assertEquals(30110, Stargate.eid(Chain.ARB))
        assertEquals(30109, Stargate.eid(Chain.POL)); assertEquals(30102, Stargate.eid(Chain.BNB)); assertNull(Stargate.eid(Chain.BTC))
        // every pool address is a well-formed address and no two pools share one
        val all = Chain.values().flatMap { c -> StargateAsset.values().mapNotNull { a -> Stargate.pool(c, a)?.address } }
        assertEquals(10, all.size); assertEquals(10, all.map { it.lowercase() }.toSet().size)
        assertTrue(all.all { it.matches(Regex("0x[0-9a-fA-F]{40}")) })
    }

    @Test fun assetsAndDestinations() {
        assertEquals(StargateAsset.ETH, Stargate.assetFor(Chain.BASE, null)); assertEquals(StargateAsset.ETH, Stargate.assetFor(Chain.ETH, null))
        assertNull("Polygon's coin is POL", Stargate.assetFor(Chain.POL, null)); assertNull("BNB Chain's coin is BNB", Stargate.assetFor(Chain.BNB, null))
        assertEquals(StargateAsset.USDC, Stargate.assetFor(Chain.ARB, "0xAF88D065E77C8CC2239327C5EDB3A432268E5831"))
        assertEquals(StargateAsset.USDT, Stargate.assetFor(Chain.ETH, "0xdac17f958d2ee523a2206206994597c13d831ec7"))
        assertNull(Stargate.assetFor(Chain.ARB, "0x0000000000000000000000000000000000000001"))
        assertEquals(setOf(Chain.ETH, Chain.ARB, Chain.POL, Chain.BNB), Stargate.destinations(Chain.BASE, StargateAsset.USDC).toSet())
        assertEquals(listOf(Chain.BNB), Stargate.destinations(Chain.ETH, StargateAsset.USDT))
        assertEquals(setOf(Chain.BASE, Chain.ARB), Stargate.destinations(Chain.ETH, StargateAsset.ETH).toSet())
        assertTrue(Stargate.destinations(Chain.POL, StargateAsset.ETH).isEmpty() && Stargate.destinations(Chain.BTC, StargateAsset.USDC).isEmpty())
        assertEquals(listOf(StargateAsset.USDC, StargateAsset.USDT, StargateAsset.ETH), Stargate.assetsOn(Chain.ETH))
        assertEquals(listOf(StargateAsset.USDC, StargateAsset.ETH), Stargate.assetsOn(Chain.BASE))
    }

    @Test fun amounts() {
        assertEquals(BigInteger.valueOf(10_000_000), Stargate.convert(BigInteger.TEN.pow(19), 18, 6))
        assertEquals(BigInteger.valueOf(9_999_999), Stargate.convert(BigInteger("9999999999999999999"), 18, 6)) // rounds down
        assertEquals(BigInteger.TEN.pow(19), Stargate.convert(BigInteger.valueOf(10_000_000), 6, 18))
        assertEquals(amount, Stargate.convert(amount, 6, 6))
        assertEquals(BigInteger.valueOf(9_950_000), Stargate.minWithSlippage(amount))
    }

    private fun w(n: BigInteger) = n.toString(16).padStart(64, '0')

    @Test fun answers_areDecoded() {
        val one = BigInteger.ONE
        assertEquals(fee, Stargate.decodeNativeFee("0x" + w(fee) + w(BigInteger.ZERO)))
        try { Stargate.decodeNativeFee("0x" + w(fee) + w(one)); fail() } catch (e: IllegalArgumentException) { }
        val oft = "0x" + w(BigInteger.valueOf(1_000_000)) + w(BigInteger("500000000000")) + w(BigInteger.valueOf(0xa0)) + w(amount) + w(BigInteger.valueOf(9_990_000)) + w(BigInteger.ZERO)
        val l = Stargate.decodeQuoteOft(oft)
        assertEquals(BigInteger.valueOf(1_000_000), l.minLD); assertEquals(BigInteger("500000000000"), l.maxLD); assertEquals(amount, l.sentLD); assertEquals(BigInteger.valueOf(9_990_000), l.receivedLD)
        assertEquals("0x8ac76a51cc950d9822d68b83fe1ad97b32cd580d", Stargate.decodeAddress("0x" + "0".repeat(24) + "8ac76a51cc950d9822d68b83fe1ad97b32cd580d"))
        assertTrue(Stargate.decodeBool("0x" + w(one))); assertFalse(Stargate.decodeBool("0x" + w(BigInteger.ZERO)))
        try { Stargate.decodeAddress("0x" + "f".repeat(64)); fail() } catch (e: IllegalArgumentException) { }
        try { Stargate.decodeQuoteOft("0x" + w(one)); fail() } catch (e: IllegalArgumentException) { }
        assertNotNull(Stargate.ZERO_ADDRESS)
    }
}
