package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * The call below is a REAL request captured from Uniswap's app on Sepolia (0.00001 ETH to USDC through TWO v4 pools: ETH to an intermediate token, then to USDC).
 * One general encoder rebuilt this call and the two one-pool v4 captures byte for byte (independent Python) before the verifier was written. The tamper tests
 * change one word at a time.
 */
class WcUniswapV4TwoHopTest {
    private val user = "0xA3A0FcCdF214159cE35d4A0066Bb32fe10733D67"
    private val router = "0x7E4f6c5e954Da5c61B3423D81E2277431Ac043f3"
    private val value = BigInteger("10000000000000")
    private val now = 1797786677L
    private val chain = 11155111L

    private val captured = "0x3593564c000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a0000000000000000000000000000000000000000000000000000000006b2812d9000000000000000000000000000000000000000000000000000000000000000110000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000004e0000000000000000000000000000000000000000000000000000000000000004000000000000000000000000000000000000000000000000000000000000000800000000000000000000000000000000000000000000000000000000000000003070b0e000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000030000000000000000000000000000000000000000000000000000000000000060000000000000000000000000000000000000000000000000000000000000034000000000000000000000000000000000000000000000000000000000000003c000000000000000000000000000000000000000000000000000000000000002c00000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a00000000000000000000000000000000000000000000000000000000000000280000000000000000000000000000000000000000000000000000009184e72a00000000000000000000000000000000000000000000000000000000000000729b4000000000000000000000000000000000000000000000000000000000000000200000000000000000000000000000000000000000000000000000000000000400000000000000000000000000000000000000000000000000000000000000100000000000000000000000000eb5a5d39de4ea42c2aa6a57eca2894376683bb8e000000000000000000000000000000000000000000000000000000000000271000000000000000000000000000000000000000000000000000000000000000c8000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001c7d4b196cb0c7b01d743fbc6116a902379c723800000000000000000000000000000000000000000000000000000000000000640000000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000100000000000000000000000000000000000000000000000000000000000000600000000000000000000000001c7d4b196cb0c7b01d743fbc6116a902379c7238000000000000000000000000a3a0fccdf214159ce35d4a0066bb32fe10733d670000000000000000000000000000000000000000000000000000000000000000756e6978000001a2946e1e5e8000b4900000000c0100"

    private fun w(n: BigInteger) = n.toString(16).padStart(64, '0')
    private fun w(n: Long) = w(BigInteger.valueOf(n))

    private fun withWord(i: Int, word: String): String {
        val body = captured.substring(10)
        return captured.substring(0, 10) + body.substring(0, 64 * i) + word + body.substring(64 * (i + 1))
    }

    private fun verify(data: String = captured, v: BigInteger = value, u: String = user, nowSec: Long = now) =
        WcUniswap.verify(chain, u, router, v, data, nowSec)

    private fun refused(r: WcUniswap.Result): String = (r as? WcUniswap.Result.Refused)?.reason ?: ""
    private fun isRefused(r: WcUniswap.Result) = r is WcUniswap.Result.Refused

    @Test fun theCapturedTwoPoolSwapIsVerifiedAndDecoded() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        assertEquals(4, s.poolVersion)
        assertEquals(value, s.amountInWei)
        assertEquals(
            listOf("0x" + "0".repeat(40), "0xeb5a5d39de4ea42c2aa6a57eca2894376683bb8e", "0x1c7d4b196cb0c7b01d743fbc6116a902379c7238"),
            s.path
        )
        assertEquals("0x1c7d4b196cb0c7b01d743fbc6116a902379c7238", s.tokenOut)
        assertEquals(listOf(10000, 100), s.fees)
        assertEquals(BigInteger.valueOf(469428), s.amountOutMin)
        assertEquals(1797788377L, s.deadlineSec)
    }

    @Test fun theCanonicalDataDropsTheTagAndVerifiesAgain() {
        val s = (verify() as WcUniswap.Result.Ok).swap
        assertTrue(captured.startsWith(s.canonicalData))
        assertEquals(44, captured.length - s.canonicalData.length)
        assertTrue(verify(data = s.canonicalData) is WcUniswap.Result.Ok)
    }

    @Test fun hooksOnAnyPoolOfTheRouteAreRefused() {
        val hook = "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541"
        assertTrue(refused(verify(data = withWord(29, hook))).contains("hook"))   // first pool
        assertTrue(refused(verify(data = withWord(35, hook))).contains("hook"))   // second pool
    }

    @Test fun everyPoolMustBeAUsualOne() {
        assertTrue(refused(verify(data = withWord(27, w(3000L)))).contains("does not recognise")) // fee 0.3 percent with tick spacing 200
        assertTrue(refused(verify(data = withWord(33, w(500L)))).contains("does not recognise"))  // fee 0.05 percent with tick spacing 1
        assertTrue(isRefused(verify(data = withWord(28, w(60L)))))
        assertTrue(refused(verify(data = withWord(26, w(0L)))).contains("cannot identify"))
    }

    @Test fun amountsRecipientAndSettlementAreChecked() {
        val other = "0".repeat(24) + "8e11a4f1033606401a47b786574288597ae82541"
        assertTrue(refused(verify(v = value.add(BigInteger.ONE))).contains("amount"))
        assertTrue(refused(verify(data = withWord(21, w(value.add(BigInteger.ONE))))).contains("amount"))
        assertTrue(refused(verify(data = withWord(22, w(0L)))).contains("minimum received is zero"))
        assertTrue(refused(verify(data = withWord(45, other))).contains("not yours"))
        assertTrue(verify(data = withWord(45, w(1L))) is WcUniswap.Result.Ok)
        assertTrue(isRefused(verify(data = withWord(44, w(1L)))))   // TAKE a different token than the route ends in
        assertTrue(isRefused(verify(data = withWord(42, w(0L)))))   // SETTLE: payer is not the user
        assertTrue(isRefused(verify(data = withWord(41, w(1L)))))   // SETTLE a fixed amount
        assertTrue(isRefused(verify(data = withWord(46, w(1L)))))   // TAKE a fixed amount
        assertTrue(isRefused(verify(data = withWord(38, w(1L)))))   // a per-hop slippage entry
        assertTrue(isRefused(verify(data = withWord(40, w(1L)))))   // settling something other than the native coin
    }

    @Test fun theNumberOfPoolsIsBounded() {
        assertTrue(refused(verify(data = withWord(23, w(4L)))).contains("one to 3"))
        assertTrue(refused(verify(data = withWord(23, w(0L)))).contains("one to 3"))
        assertTrue(isRefused(verify(data = withWord(23, w(3L)))))   // announces three pools but carries two
        assertTrue(isRefused(verify(data = withWord(23, w(1L)))))   // announces one pool but carries two
    }

    @Test fun otherLayoutsAreNeverReadAsOddFields() {
        // the frame of the call (offsets and lengths) is checked first, so a different layout says so instead of blaming a field
        assertTrue(refused(verify(data = withWord(8, w(0x60L)))).contains("not in the form"))
        assertTrue(refused(verify(data = withWord(10, w(5L)))).contains("not in the form"))
        assertTrue(refused(verify(data = withWord(19, w(0xc0L)))).contains("not in the form"))
    }

    @Test fun deadlineAndTrailingBytesAreChecked() {
        assertTrue(refused(verify(nowSec = 1797788378L)).contains("passed"))
        assertTrue(refused(verify(nowSec = 1797788377L - 90_000L)).contains("more than a day"))
        val noTag = (verify() as WcUniswap.Result.Ok).swap.canonicalData
        assertTrue(isRefused(verify(data = noTag + "deadbeef")))
        assertTrue(verify(data = noTag + "756e6978" + "00".repeat(60)) is WcUniswap.Result.Ok)
    }
}
