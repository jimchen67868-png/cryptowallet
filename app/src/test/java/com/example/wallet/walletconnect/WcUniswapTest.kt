package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * The call below is a REAL request captured from Uniswap's app on Sepolia (0.0002 ETH to USDC), and the same layout was rebuilt byte for byte by an independent
 * Python encoder before this verifier was written. The tamper tests change one field of it at a time.
 */
class WcUniswapTest {
    private val user = "0xA3A0FcCdF214159cE35d4A0066Bb32fe10733D67"
    private val router = "0x7E4f6c5e954Da5c61B3423D81E2277431Ac043f3"
    private val value = BigInteger("200000000000000") // 0xb5e620f48000
    private val now = 1797736693L
    private val chain = 11155111L

    private val captured = "0x3593564c000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a0000000000000000000000000000000000000000000000000000000006b274f9f00000000000000000000000000000000000000000000000000000000000000020b000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000004000000000000000000000000000000000000000000000000000000000000000a0000000000000000000000000000000000000000000000000000000000000004000000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000b5e620f480000000000000000000000000000000000000000000000000000000000000000140000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d670000000000000000000000000000000000000000000000000000b5e620f4800000000000000000000000000000000000000000000000000000000000008fd6f500000000000000000000000000000000000000000000000000000000000000c000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000120000000000000000000000000000000000000000000000000000000000000002bfff9976782d46cc05630d1f6ebab18b2324d6b140000641c7d4b196cb0c7b01d743fbc6116a902379c72380000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000756e6978000001a29173771680009cf80000000c0100"

    private fun verify(data: String = captured, to: String = router, v: BigInteger = value, u: String = user, chainId: Long = chain, nowSec: Long = now) =
        WcUniswap.verify(chainId, u, to, v, data, nowSec)

    private fun refused(r: WcUniswap.Result): String = (r as? WcUniswap.Result.Refused)?.reason ?: ""
    private fun isRefused(r: WcUniswap.Result) = r is WcUniswap.Result.Refused

    @Test fun theCapturedSwapIsVerifiedAndDecoded() {
        val r = verify() as WcUniswap.Result.Ok
        val s = r.swap
        assertEquals(value, s.amountInWei)
        assertEquals("0x1c7d4b196cb0c7b01d743fbc6116a902379c7238", s.tokenOut)
        assertEquals(listOf("0xfff9976782d46cc05630d1f6ebab18b2324d6b14", "0x1c7d4b196cb0c7b01d743fbc6116a902379c7238"), s.path)
        assertEquals(listOf(100), s.fees)
        assertEquals(BigInteger.valueOf(9426677), s.amountOutMin)
        assertEquals(1797738399L, s.deadlineSec)
    }

    @Test fun theCanonicalDataDropsTheAppsTrailingTag() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        assertTrue(captured.startsWith(s.canonicalData))
        assertEquals(captured.length - s.canonicalData.length, 44) // 22 bytes of tag
        assertFalse(s.canonicalData.contains("756e6978000001a2"))
    }

    @Test fun lowercaseAddressesAndNoPrefixAreAccepted() {
        assertTrue(verify(u = user.lowercase(), to = router.lowercase(), data = captured.removePrefix("0x")) is WcUniswap.Result.Ok)
    }

    @Test fun wrongRouterOrNetworkIsRefused() {
        assertTrue(refused(verify(to = "0x66a9893cC07D91D95644AEDD05D03f95e1dBA8Af")).contains("pinned"))
        assertTrue(refused(verify(chainId = 137L)).contains("not enabled"))
        assertTrue(isRefused(verify(chainId = 1L))) // Sepolia's router is not the mainnet router
    }

    @Test fun otherPeoplesRecipientIsRefused() {
        val other = "8e11a4f1033606401a47b786574288597ae82541"
        val tampered = captured.replace("a3a0fccdf214159ce35d4a0066bb32fe10733d67", other)
        assertTrue(refused(verify(data = tampered)).contains("not yours"))
        assertTrue(isRefused(verify(u = "0x8e11a4f1033606401a47b786574288597ae82541"))) // a different user than the call names
    }

    @Test fun msgSenderSentinelRecipientIsAccepted() {
        val tampered = captured.replace("000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d67", "0".repeat(63) + "1")
        assertTrue(verify(data = tampered) is WcUniswap.Result.Ok)
    }

    @Test fun amountsMustMatchTheEthSent() {
        assertTrue(refused(verify(v = value.add(BigInteger.ONE))).contains("amounts"))
        val moreIn = captured.replace("0000000000000000000000000000000000000000000000000000b5e620f48000" + "00000000000000000000000000000000000000000000000000000000008fd6f5",
            "0000000000000000000000000000000000000000000000000000b5e620f48001" + "00000000000000000000000000000000000000000000000000000000008fd6f5")
        assertTrue(isRefused(verify(data = moreIn)))
    }

    @Test fun zeroMinimumOutputIsRefused() {
        val zero = captured.replace("00000000000000000000000000000000000000000000000000000000008fd6f5", "0".repeat(64))
        assertTrue(refused(verify(data = zero)).contains("minimum received is zero"))
    }

    @Test fun deadlineMustBeFutureAndWithinADay() {
        assertTrue(refused(verify(nowSec = 1797738400L)).contains("passed"))
        assertTrue(refused(verify(nowSec = 1797738399L - 90_000L)).contains("more than a day"))
    }

    @Test fun otherCommandsOrStructureAreRefused() {
        // commands 0x0b00 -> 0x0b01 (a different second command), 0x0c00 (unwrap first), 0x8b00 (the allow-revert flag on WRAP_ETH)
        for (c in listOf("0b01", "0c00", "8b00", "0b80")) {
            val t = captured.replace("0b00" + "0".repeat(60), c + "0".repeat(60))
            assertTrue("accepted $c", isRefused(verify(data = t)))
        }
        // payerIsUser = true
        val payer = captured.replace("00000000000000000000000000000000000000000000000000000000000000c0" + "0".repeat(64) + "0000000000000000000000000000000000000000000000000000000000000120",
            "00000000000000000000000000000000000000000000000000000000000000c0" + "0".repeat(63) + "1" + "0000000000000000000000000000000000000000000000000000000000000120")
        assertTrue(isRefused(verify(data = payer)))
        // a non-empty minHopPriceX36 array: length word 0 -> 1 at the end of the swap input
        val hop = captured.replace("0".repeat(64) + "756e6978", "0".repeat(63) + "1" + "756e6978")
        assertTrue(isRefused(verify(data = hop)))
    }

    @Test fun otherRoutesAreNamedInTheRefusal() {
        val unwrapFirst = captured.replace("0b00" + "0".repeat(60), "0b0c" + "0".repeat(60))
        val why = refused(verify(data = unwrapFirst))
        assertTrue(why, why.contains("WRAP_ETH, UNWRAP_WETH"))
        val v2 = captured.replace("0b00" + "0".repeat(60), "0b08" + "0".repeat(60))
        assertTrue(refused(verify(data = v2)).contains("V2_SWAP_EXACT_IN"))
        val three = captured.replace("0000000000000000000000000000000000000000000000000000000000000002" + "0b00" + "0".repeat(60),
            "0000000000000000000000000000000000000000000000000000000000000003" + "0b0010" + "0".repeat(58))
        assertTrue(isRefused(verify(data = three)))
    }

    @Test fun pathMustStartAtTheWrappedCoinAndUseKnownFees() {
        val badStart = captured.replace("fff9976782d46cc05630d1f6ebab18b2324d6b14", "ffffffffffffffffffffffffffffffffffffffff")
        assertTrue(refused(verify(data = badStart)).contains("wrapped coin"))
        val badFee = captured.replace("fff9976782d46cc05630d1f6ebab18b2324d6b140000641c7d", "fff9976782d46cc05630d1f6ebab18b2324d6b140001f41c7d").let {
            it.replace("0001f4", "000bb9") // 3001: not a Uniswap tier
        }
        assertTrue(isRefused(verify(data = badFee)))
    }

    @Test fun trailingBytesOtherThanTheKnownTagAreRefused() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        val noTag = s.canonicalData
        assertTrue(verify(data = noTag) is WcUniswap.Result.Ok)                                 // no tag at all is fine
        assertTrue(isRefused(verify(data = noTag + "deadbeef")))                                 // unknown trailing bytes
        assertTrue(isRefused(verify(data = noTag + "756e6978" + "00".repeat(61))))               // a "unix" tag that is too long
        assertTrue(verify(data = noTag + "756e6978" + "00".repeat(60)) is WcUniswap.Result.Ok)   // 64 bytes: the limit
    }

    @Test fun otherSelectorsAndTruncatedDataAreRefused() {
        assertTrue(isRefused(verify(data = "0x24856bc3" + captured.substring(10))))
        assertTrue(isRefused(verify(data = captured.substring(0, 600))))
        assertTrue(isRefused(verify(data = "0x3593564c")))
        assertTrue(isRefused(verify(v = BigInteger.ZERO)))
    }
}
