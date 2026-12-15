package com.example.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsdLimitTest {
    @Test fun pricedSide_decides() {
        assertNull(UsdLimit.error(50.0, null, 100.0))
        assertNull("an unpriced token swapped for 40 dollars of something priced", UsdLimit.error(null, 40.0, 100.0))
        assertTrue(UsdLimit.error(null, 250.0, 100.0)!!.contains("Over the mainnet safety limit of \$100"))
        assertTrue(UsdLimit.error(250.0, null, 100.0)!!.contains("about \$250.00"))
    }

    @Test fun theLargerKnownValueIsHeldToTheLimit() {
        assertTrue(UsdLimit.error(10.0, 500.0, 100.0)!!.contains("Over the mainnet safety limit"))
        assertTrue(UsdLimit.error(500.0, 10.0, 100.0)!!.contains("Over the mainnet safety limit"))
        assertNull(UsdLimit.error(99.99, 100.0, 100.0))
    }

    @Test fun neitherSidePriced_isRefused() {
        val m = UsdLimit.error(null, null, 100.0)!!
        assertTrue(m, m.contains("Neither the asset you send nor the one you receive has a USD price"))
        assertTrue(m.contains("priced asset"))
    }

    @Test fun stablecoinsCountAtOneDollar_otherTokensDoNot() {
        assertEquals(1.0, UsdLimit.stablePrice("USDC")!!, 0.0); assertEquals(1.0, UsdLimit.stablePrice("usdt")!!, 0.0); assertEquals(1.0, UsdLimit.stablePrice("USDC.e")!!, 0.0)
        assertNull(UsdLimit.stablePrice("THC")); assertNull(UsdLimit.stablePrice("ETH")); assertNull(UsdLimit.stablePrice(""))
    }
}
