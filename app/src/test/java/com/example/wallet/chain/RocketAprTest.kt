package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Test

class RocketAprTest {
    // shortened from a captured response
    @Test fun readsThePercentageString() =
        assertEquals(2.0776, LidoApr.parseRocket("""{"yearlyAPR":"2.07755643971603219"}""")!!, 0.001)
}
