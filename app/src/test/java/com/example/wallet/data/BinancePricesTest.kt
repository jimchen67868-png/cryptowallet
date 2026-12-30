package com.example.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BinancePricesTest {
    private val captured = """{"symbol":"BNBUSDT","price":"456.30000000"}"""

    @Test fun readsTheCapturedResponse() {
        assertEquals(456.3, BinancePrices.parse(captured, "BNBUSDT")!!, 0.0001)
        assertNull(BinancePrices.parse(captured, "ETHUSDT"))
    }
}
