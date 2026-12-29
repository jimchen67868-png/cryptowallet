package com.example.wallet.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrderTypeTest {
    @Test fun eachTypeTriggersOnItsSide() {
        assertTrue(OrderType.BUY_LIMIT.hit(90.0, 100.0))
        assertFalse(OrderType.BUY_STOP.hit(90.0, 100.0))
        assertTrue(OrderType.SELL_LIMIT.hit(110.0, 100.0))
        assertFalse(OrderType.SELL_STOP.hit(110.0, 100.0))
        assertFalse(OrderType.SELL_STOP.hit(0.0, 100.0))
    }
}
