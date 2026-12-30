package com.example.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairPriceTest {
    private val alert = PriceAlert(1, "ETH", "ETH", "ethereum", OrderType.SELL_LIMIT, 1.0, quoteSymbol = "LINK", quoteCoinId = "chainlink")

    @Test fun pairIsTheRatioOfTheTwoPrices() {
        assertEquals(200.0, alert.pairPrice(mapOf("ethereum" to 3000.0, "chainlink" to 15.0))!!, 1e-9)
        assertNull(alert.pairPrice(mapOf("ethereum" to 3000.0)))
    }
}
