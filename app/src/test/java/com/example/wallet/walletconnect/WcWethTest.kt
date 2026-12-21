package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** The deposit call is a REAL request captured from Uniswap's app on Sepolia (wrapping 0.0001 ETH); the withdraw cases use the standard WETH9 encoding. */
class WcWethTest {
    private val weth = "0xfFf9976782d46CC05630D1f6eBAb18b2324d6B14"
    private val chain = 11155111L
    private val value = BigInteger("100000000000000") // 0x5af3107a4000
    private val captured = "0xd0e30db0756e697800000000000c"

    private fun word(n: BigInteger) = n.toString(16).padStart(64, '0')

    @Test fun theCapturedWrapIsVerified() {
        val d = WcWeth.decode(chain, weth, value, captured) as WcWeth.Decoded.Wrap
        assertEquals(value, d.amountWei)
        assertEquals("0xd0e30db0", d.data) // the app's trailing tag is dropped
        assertEquals(weth, d.wrappedNative)
    }

    @Test fun lowercaseAddressAndNoTagAreFine() {
        assertTrue(WcWeth.decode(chain, weth.lowercase(), value, "d0e30db0") is WcWeth.Decoded.Wrap)
        assertTrue(WcWeth.decode(chain, weth, value, "0xd0e30db0") is WcWeth.Decoded.Wrap)
    }

    @Test fun otherContractsOrNetworksAreNotHandled() {
        assertNull(WcWeth.decode(chain, "0x8e11a4f1033606401a47b786574288597ae82541", value, captured))  // not the wrapped-coin contract
        assertNull(WcWeth.decode(137L, weth, value, captured))                                          // no pinned wrapped coin on this network
        assertNull(WcWeth.decode(1L, weth, value, captured))                                            // Sepolia's WETH is not mainnet's
        assertNull(WcWeth.decode(chain, weth, BigInteger.ZERO, "0xa9059cbb" + "0".repeat(128)))         // other calls to WETH use the normal rules
        assertNull(WcWeth.decode(chain, weth, BigInteger.ZERO, "0x095ea7b3" + "0".repeat(128)))         // an approval of WETH is not handled here
    }

    @Test fun wrapMustSendEthAndHaveNoOtherBytes() {
        assertTrue(WcWeth.decode(chain, weth, BigInteger.ZERO, captured) is WcWeth.Decoded.Refused)
        assertTrue(WcWeth.decode(chain, weth, value, "0xd0e30db0deadbeef") is WcWeth.Decoded.Refused)
        assertTrue(WcWeth.decode(chain, weth, value, "0xd0e30db0756e6978" + "00".repeat(61)) is WcWeth.Decoded.Refused)
        assertTrue(WcWeth.decode(chain, weth, value, "0xd0e30db0756e6978" + "00".repeat(60)) is WcWeth.Decoded.Wrap)
    }

    @Test fun unwrapIsDecodedFromTheAmount() {
        val amount = BigInteger("250000000000000000")
        val data = "0x2e1a7d4d" + word(amount)
        val d = WcWeth.decode(chain, weth, BigInteger.ZERO, data + "756e6978000001a2") as WcWeth.Decoded.Unwrap
        assertEquals(amount, d.amountWei)
        assertEquals(data, d.data)
        assertTrue(WcWeth.decode(chain, weth, BigInteger.ZERO, data) is WcWeth.Decoded.Unwrap)
    }

    @Test fun malformedUnwrapsAreRefused() {
        val data = "0x2e1a7d4d" + word(BigInteger.TEN)
        assertTrue(WcWeth.decode(chain, weth, BigInteger.ONE, data) is WcWeth.Decoded.Refused)                   // carries ETH
        assertTrue(WcWeth.decode(chain, weth, BigInteger.ZERO, "0x2e1a7d4d" + word(BigInteger.ZERO)) is WcWeth.Decoded.Refused) // zero
        assertTrue(WcWeth.decode(chain, weth, BigInteger.ZERO, "0x2e1a7d4d") is WcWeth.Decoded.Refused)           // no amount
        assertTrue(WcWeth.decode(chain, weth, BigInteger.ZERO, data + "00") is WcWeth.Decoded.Refused)            // stray bytes
        assertTrue(WcWeth.decode(chain, weth, BigInteger.ZERO, data + "deadbeef") is WcWeth.Decoded.Refused)
    }
}
