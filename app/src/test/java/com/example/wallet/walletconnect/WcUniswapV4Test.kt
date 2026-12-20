package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * The call below is a REAL request captured from Uniswap's app on Sepolia (0.00001 ETH to USDC through one v4 pool). The same layout was rebuilt byte for byte
 * by an independent Python encoder before the verifier was written. The tamper tests change one word of it at a time.
 */
class WcUniswapV4Test {
    private val user = "0xA3A0FcCdF214159cE35d4A0066Bb32fe10733D67"
    private val router = "0x7E4f6c5e954Da5c61B3423D81E2277431Ac043f3"
    private val value = BigInteger("10000000000000") // 0x9184e72a000
    private val now = 1797771865L
    private val chain = 11155111L

    private val captured = "0x3593564c000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a0000000000000000000000000000000000000000000000000000000006b27d8fd00000000000000000000000000000000000000000000000000000000000000011000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000100000000000000000000000000000000000000000000000000000000000000200000000000000000000000000000000000000000000000000000000000000400000000000000000000000000000000000000000000000000000000000000004000000000000000000000000000000000000000000000000000000000000000800000000000000000000000000000000000000000000000000000000000000003070b0e000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000030000000000000000000000000000000000000000000000000000000000000060000000000000000000000000000000000000000000000000000000000000026000000000000000000000000000000000000000000000000000000000000002e000000000000000000000000000000000000000000000000000000000000001e00000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000001a0000000000000000000000000000000000000000000000000000009184e72a0000000000000000000000000000000000000000000000000000000000000072a13000000000000000000000000000000000000000000000000000000000000000100000000000000000000000000000000000000000000000000000000000000200000000000000000000000001c7d4b196cb0c7b01d743fbc6116a902379c723800000000000000000000000000000000000000000000000000000000000000640000000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000100000000000000000000000000000000000000000000000000000000000000600000000000000000000000001c7d4b196cb0c7b01d743fbc6116a902379c7238000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d670000000000000000000000000000000000000000000000000000000000000000756e6978000001a2938c1cad80009fc40000000c0100"

    private fun w(n: BigInteger) = n.toString(16).padStart(64, '0')
    private fun w(n: Long) = w(BigInteger.valueOf(n))

    /** The captured call with word [i] (counted after the 4-byte selector) replaced. */
    private fun withWord(i: Int, word: String): String {
        val body = captured.substring(10)
        return captured.substring(0, 10) + body.substring(0, 64 * i) + word + body.substring(64 * (i + 1))
    }

    private fun verify(data: String = captured, to: String = router, v: BigInteger = value, u: String = user, chainId: Long = chain, nowSec: Long = now) =
        WcUniswap.verify(chainId, u, to, v, data, nowSec)

    private fun refused(r: WcUniswap.Result): String = (r as? WcUniswap.Result.Refused)?.reason ?: ""
    private fun isRefused(r: WcUniswap.Result) = r is WcUniswap.Result.Refused

    @Test fun theCapturedV4SwapIsVerifiedAndDecoded() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        assertEquals(4, s.poolVersion)
        assertEquals(value, s.amountInWei)
        assertEquals("0x1c7d4b196cb0c7b01d743fbc6116a902379c7238", s.tokenOut)
        assertEquals(listOf(100), s.fees)
        assertEquals(BigInteger.valueOf(469523), s.amountOutMin)
        assertEquals(1797773565L, s.deadlineSec)
        assertEquals(router, s.router)
    }

    @Test fun theCanonicalDataDropsTheTagAndVerifiesAgain() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        assertTrue(captured.startsWith(s.canonicalData))
        assertEquals(44, captured.length - s.canonicalData.length)
        assertTrue(verify(data = s.canonicalData) is WcUniswap.Result.Ok)
    }

    @Test fun poolsWithAHookAreRefused() {
        val hook = "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541"
        assertTrue(refused(verify(data = withWord(28, hook))).contains("hook"))
    }

    @Test fun amountsAndMinimumsAreChecked() {
        assertTrue(refused(verify(v = value.add(BigInteger.ONE))).contains("amount"))
        assertTrue(refused(verify(data = withWord(21, w(value.add(BigInteger.ONE))))).contains("amount"))
        assertTrue(refused(verify(data = withWord(22, w(0L)))).contains("minimum received is zero"))
        assertTrue(isRefused(verify(v = BigInteger.ZERO)))
    }

    @Test fun recipientMustBeTheUser() {
        val other = "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541"
        assertTrue(refused(verify(data = withWord(38, other))).contains("not yours"))
        assertTrue(isRefused(verify(u = "0x8e11a4f1033606401a47b786574288597ae82541")))
        assertTrue(verify(data = withWord(38, w(1L))) is WcUniswap.Result.Ok) // the router's stand-in for the sender
        assertTrue(isRefused(verify(data = withWord(38, w(2L)))))             // the router itself
    }

    @Test fun onlyUsualPoolsAreAccepted() {
        assertTrue(refused(verify(data = withWord(26, w(3000L)))).contains("does not recognise"))  // fee 0.3 percent with tick spacing 1
        assertTrue(isRefused(verify(data = withWord(27, w(10L)))))                                 // tick spacing 10 with fee 0.01 percent
        assertTrue(isRefused(verify(data = withWord(26, w(0xfffffffL)))))
    }

    @Test fun anyStructuralChangeIsRefused() {
        assertTrue(isRefused(verify(data = withWord(11, "070b0f" + "0".repeat(58)))))  // TAKE_ALL instead of TAKE
        assertTrue(isRefused(verify(data = withWord(11, "060b0e" + "0".repeat(58)))))  // single-hop swap action instead
        assertTrue(isRefused(verify(data = withWord(35, w(0L)))))                       // SETTLE: payer is not the user
        assertTrue(isRefused(verify(data = withWord(39, w(1L)))))                       // TAKE a fixed amount
        assertTrue(isRefused(verify(data = withWord(34, w(1L)))))                       // SETTLE a fixed amount
        assertTrue(isRefused(verify(data = withWord(31, w(1L)))))                       // a per-hop slippage entry
        assertTrue(isRefused(verify(data = withWord(23, w(2L)))))                       // two hops
        assertTrue(isRefused(verify(data = withWord(18, w(1L)))))                       // paying with something other than the native coin
        assertTrue(isRefused(verify(data = withWord(37, w(1L)))))                       // TAKE a different token than the swap output
        assertTrue(isRefused(verify(data = withWord(30, w(1L)))))                       // hook data
    }

    @Test fun routerNetworkAndDeadlineAreChecked() {
        assertTrue(refused(verify(to = "0x66a9893cC07D91D95644AEDD05D03f95e1dBA8Af")).contains("pinned"))
        assertTrue(refused(verify(chainId = 137L)).contains("not enabled"))
        assertTrue(refused(verify(nowSec = 1797773566L)).contains("passed"))
        assertTrue(refused(verify(nowSec = 1797773565L - 90_000L)).contains("more than a day"))
    }

    @Test fun trailingBytesOtherThanTheKnownTagAreRefused() {
        val noTag = (verify() as WcUniswap.Result.Ok).swap.canonicalData
        assertTrue(isRefused(verify(data = noTag + "deadbeef")))
        assertTrue(isRefused(verify(data = noTag + "756e6978" + "00".repeat(61))))
        assertTrue(verify(data = noTag + "756e6978" + "00".repeat(60)) is WcUniswap.Result.Ok)
    }

    @Test fun twoCommandsAreNotTheVerifiedV4Form() {
        // WRAP_ETH then V4_SWAP: not the verified single-command v4 form
        val twoCommands = captured.replace("0000000000000000000000000000000000000000000000000000000000000001" + "10" + "0".repeat(62),
            "0000000000000000000000000000000000000000000000000000000000000002" + "0b10" + "0".repeat(60))
        assertTrue(isRefused(verify(data = twoCommands)))
        assertFalse(verify(data = twoCommands) is WcUniswap.Result.Ok)
    }
}
