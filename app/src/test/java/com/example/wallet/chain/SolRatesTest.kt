package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Test

class SolRatesTest {
    // trimmed from captured responses
    @Test fun marinadeValueIsAFraction() =
        assertEquals(5.1486, SolRates.parseMarinade("""{"value":0.05148560548538961,"end_time":"2026-12-28T15:25:00Z"}""")!!, 0.001)

    @Test fun jitoUsesTheNewestEntry() =
        assertEquals(5.0526, SolRates.parseJito("""{"apy":[{"data":0.048791553149377886,"date":"2026-12-21T23:21:12Z"},{"data":0.0505258450641235,"date":"2026-12-28T13:45:16Z"}]}""")!!, 0.001)
}
