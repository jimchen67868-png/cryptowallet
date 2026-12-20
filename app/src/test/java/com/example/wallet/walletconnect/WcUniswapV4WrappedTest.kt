package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * The call below is a REAL request captured from Uniswap's app on Sepolia (0.00001 ETH to USDC: WRAP_ETH, then a swap of the wrapped coin through one v4 pool).
 * The layout was rebuilt byte for byte by an independent Python encoder before the verifier was extended. The tamper tests change one word at a time.
 */
class WcUniswapV4WrappedTest {
    private val user = "0xA3A0FcCdF214159cE35d4A0066Bb32fe10733D67"
    private val router = "0x7E4f6c5e954Da5c61B3423D81E2277431Ac043f3"
    private val weth = "0xfff9976782d46cc05630d1f6ebab18b2324d6b14"
    private val value = BigInteger("10000000000000")
    private val now = 1797785760L
    private val chain = 11155111L

    private val captured = "0x3593564c000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a0000000000000000000000000000000000000000000000000000000006b280f4400000000000000000000000000000000000000000000000000000000000000020b100000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000004000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000400000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000009184e72a0000000000000000000000000000000000000000000000000000000000000000400000000000000000000000000000000000000000000000000000000000000004000000000000000000000000000000000000000000000000000000000000000800000000000000000000000000000000000000000000000000000000000000003070b0e000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000030000000000000000000000000000000000000000000000000000000000000060000000000000000000000000000000000000000000000000000000000000026000000000000000000000000000000000000000000000000000000000000002e000000000000000000000000000000000000000000000000000000000000001e00000000000000000000000000000000000000000000000000000000000000020000000000000000000000000fff9976782d46cc05630d1f6ebab18b2324d6b1400000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000001a0000000000000000000000000000000000000000000000000000009184e72a000000000000000000000000000000000000000000000000000000000000007284a000000000000000000000000000000000000000000000000000000000000000100000000000000000000000000000000000000000000000000000000000000200000000000000000000000001c7d4b196cb0c7b01d743fbc6116a902379c72380000000000000000000000000000000000000000000000000000000000000bb8000000000000000000000000000000000000000000000000000000000000003c000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000060000000000000000000000000fff9976782d46cc05630d1f6ebab18b2324d6b140000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000600000000000000000000000001c7d4b196cb0c7b01d743fbc6116a902379c7238000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d670000000000000000000000000000000000000000000000000000000000000000756e6978000001a2946024a4800094000000000c0100"

    private fun w(n: BigInteger) = n.toString(16).padStart(64, '0')
    private fun w(n: Long) = w(BigInteger.valueOf(n))

    private fun withWord(i: Int, word: String): String {
        val body = captured.substring(10)
        return captured.substring(0, 10) + body.substring(0, 64 * i) + word + body.substring(64 * (i + 1))
    }

    private fun verify(data: String = captured, to: String = router, v: BigInteger = value, u: String = user, chainId: Long = chain, nowSec: Long = now) =
        WcUniswap.verify(chainId, u, to, v, data, nowSec)

    private fun refused(r: WcUniswap.Result): String = (r as? WcUniswap.Result.Refused)?.reason ?: ""
    private fun isRefused(r: WcUniswap.Result) = r is WcUniswap.Result.Refused

    @Test fun theCapturedWrappedV4SwapIsVerifiedAndDecoded() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        assertEquals(4, s.poolVersion)
        assertEquals(value, s.amountInWei)
        assertEquals(listOf(weth, "0x1c7d4b196cb0c7b01d743fbc6116a902379c7238"), s.path)
        assertEquals("0x1c7d4b196cb0c7b01d743fbc6116a902379c7238", s.tokenOut)
        assertEquals(listOf(3000), s.fees)
        assertEquals(BigInteger.valueOf(469066), s.amountOutMin)
        assertEquals(1797787460L, s.deadlineSec)
    }

    @Test fun theCanonicalDataDropsTheTagAndVerifiesAgain() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        assertTrue(captured.startsWith(s.canonicalData))
        assertEquals(44, captured.length - s.canonicalData.length)
        assertTrue(verify(data = s.canonicalData) is WcUniswap.Result.Ok)
    }

    @Test fun hooksAmountsAndMinimumsAreChecked() {
        assertTrue(refused(verify(data = withWord(32, "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541"))).contains("hook"))
        assertTrue(refused(verify(v = value.add(BigInteger.ONE))).contains("amount"))
        assertTrue(refused(verify(data = withWord(25, w(value.add(BigInteger.ONE))))).contains("amount"))
        assertTrue(isRefused(verify(data = withWord(10, w(value.add(BigInteger.ONE))))))                 // wraps more than it swaps
        assertTrue(refused(verify(data = withWord(26, w(0L)))).contains("minimum received is zero"))
    }

    @Test fun recipientMustBeTheUser() {
        val other = "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541"
        assertTrue(refused(verify(data = withWord(42, other))).contains("not yours"))
        assertTrue(isRefused(verify(u = "0x8e11a4f1033606401a47b786574288597ae82541")))
        assertTrue(verify(data = withWord(42, w(1L))) is WcUniswap.Result.Ok)
        assertTrue(isRefused(verify(data = withWord(42, w(2L)))))
    }

    @Test fun theInputCurrencyMustBeTheWrappedCoinAndSettledByTheRouter() {
        assertTrue(isRefused(verify(data = withWord(22, w(0L)))))                                         // the native coin with a wrap step
        assertTrue(isRefused(verify(data = withWord(22, "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541"))))
        assertTrue(isRefused(verify(data = withWord(37, w(0L)))))                                         // settling something else
        assertTrue(isRefused(verify(data = withWord(39, w(1L)))))                                         // paying from the user instead of the router
        assertTrue(isRefused(verify(data = withWord(9, "0".repeat(24) + user.removePrefix("0x").lowercase())))) // wrapping to someone else
        assertTrue(isRefused(verify(data = withWord(38, w(1L)))))
        assertTrue(isRefused(verify(data = withWord(43, w(1L)))))
        assertTrue(isRefused(verify(data = withWord(41, w(1L)))))                                         // taking a different token than the output
    }

    @Test fun onlyUsualPoolsAndStructuresAreAccepted() {
        assertTrue(refused(verify(data = withWord(30, w(100L)))).contains("does not recognise")) // fee 0.01 percent with tick spacing 60
        assertTrue(isRefused(verify(data = withWord(31, w(10L)))))
        assertTrue(isRefused(verify(data = withWord(15, "070b0f" + "0".repeat(58)))))
        assertTrue(isRefused(verify(data = withWord(27, w(2L)))))                                          // two hops
        assertTrue(isRefused(verify(data = withWord(35, w(1L)))))                                          // a per-hop slippage entry
        assertTrue(isRefused(verify(data = withWord(34, w(1L)))))                                          // hook data
    }

    @Test fun routerNetworkAndDeadlineAreChecked() {
        assertTrue(refused(verify(to = "0x66a9893cC07D91D95644AEDD05D03f95e1dBA8Af")).contains("pinned"))
        assertTrue(refused(verify(chainId = 137L)).contains("not enabled"))
        assertTrue(isRefused(verify(chainId = 1L)))                                                        // Sepolia's router is not the mainnet router
        assertTrue(refused(verify(nowSec = 1797787461L)).contains("passed"))
        assertTrue(refused(verify(nowSec = 1797787460L - 90_000L)).contains("more than a day"))
    }

    @Test fun trailingBytesOtherThanTheKnownTagAreRefused() {
        val noTag = (verify() as WcUniswap.Result.Ok).swap.canonicalData
        assertTrue(isRefused(verify(data = noTag + "deadbeef")))
        assertTrue(verify(data = noTag + "756e6978" + "00".repeat(60)) is WcUniswap.Result.Ok)
        assertTrue(isRefused(verify(data = noTag + "756e6978" + "00".repeat(61))))
    }
}
