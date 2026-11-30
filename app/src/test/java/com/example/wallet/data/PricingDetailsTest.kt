package com.example.wallet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class PricingDetailsTest {
    private fun text(rows: List<PricingDetails.Row>) = PricingDetails.asText(rows)

    /** The numbers of a real Trust Wallet screen (0.03 LTC -> ETH), used to check the layout reads the same way. */
    @Test fun trustWalletStyleExample() {
        val t = text(
            PricingDetails.rows(
                amountIn = BigDecimal("0.03"), fromSymbol = "LTC", fromUsd = 45.0,
                amountOut = BigDecimal("0.0007666"), toSymbol = "ETH", toUsd = 1669.9,
                minOut = BigDecimal("0.0007513"), slippagePercent = 2.0,
                networkFee = BigDecimal("0.00000143"), networkFeeSymbol = "LTC", networkFeeUsd = 45.0
            )
        )
        assertTrue(t, t.contains("You pay: 0.03 LTC (\$1.35)"))
        assertTrue(t, t.contains("You receive (about): 0.0007666 ETH (\$1.28, \u22125.2%)"))
        assertTrue(t, t.contains("Rate: 1 LTC = 0.0255533 ETH (\$42.67)"))
        assertTrue(t, t.contains("Total cost vs market price: \u22125.2%"))
        assertTrue(t, t.contains("Minimum received: 0.0007513 ETH (\$1.25)"))
        assertTrue(t, t.contains("Network fee: 0.00000143 LTC (\$0.0000"))
        assertTrue(t, t.contains("Max slippage: 2.0%"))
        assertTrue(t, t.contains("Wallet fee: none"))
    }

    @Test fun withoutPrices_theDollarPartsAreLeftOut() {
        val t = text(PricingDetails.rows(BigDecimal("0.03"), "LTC", null, BigDecimal("0.0007666"), "ETH", null, minOut = BigDecimal("0.0007513")))
        assertTrue(t, t.contains("You pay: 0.03 LTC\n"))
        assertFalse(t, t.contains("$"))
        assertFalse(t, t.contains("Total cost"))
        assertTrue(t.contains("Minimum received: 0.0007513 ETH"))
    }

    @Test fun providerFee_percentAndAmount() {
        val t = text(PricingDetails.rows(BigDecimal("0.03"), "LTC", 45.0, BigDecimal("0.0007"), "ETH", 1669.9, providerFee = BigDecimal("0.0015"), providerFeePercent = 5.0))
        assertTrue(t, t.contains("Provider fee: 5.0% (0.0015 LTC, \$0.07)"))
        val onlyPercent = text(PricingDetails.rows(BigDecimal("1"), "LTC", null, BigDecimal("2"), "ETH", null, providerFeePercent = 0.4))
        assertTrue(onlyPercent, onlyPercent.contains("Provider fee: 0.4%"))
    }

    @Test fun networkFee_textOrAmount_orNothing() {
        assertTrue(text(PricingDetails.rows(BigDecimal.ONE, "A", null, BigDecimal.ONE, "B", null, networkFeeText = "about \$0.05")).contains("Network fee: about \$0.05"))
        assertFalse(text(PricingDetails.rows(BigDecimal.ONE, "A", null, BigDecimal.ONE, "B", null, networkFee = BigDecimal.ZERO)).contains("Network fee"))
    }

    @Test fun zeroOutput_hasNoRate() {
        val t = text(PricingDetails.rows(BigDecimal.ONE, "A", null, BigDecimal.ZERO, "B", null))
        assertFalse(t.contains("Rate:"))
    }

    @Test fun formatting() {
        assertEquals("\$0.50", PricingDetails.usd(0.5))
        assertEquals("\$1234.50", PricingDetails.usd(1234.5))
        assertEquals("\$0.00", PricingDetails.usd(0.0))
        assertEquals("\$0.00123", PricingDetails.usd(0.00123))
        assertNull(PricingDetails.usd(null)); assertNull(PricingDetails.usd(Double.NaN))
        assertEquals("\u22125.2%", PricingDetails.percent(-5.22))
        assertEquals("+3.0%", PricingDetails.percent(3.0))
        assertEquals("0.0%", PricingDetails.percent(0.04))
        assertEquals("1234.57", PricingDetails.num(BigDecimal("1234.56789")))
        assertEquals("0.000123457", PricingDetails.num(BigDecimal("0.000123456789")))
        assertEquals("0", PricingDetails.num(BigDecimal.ZERO))
        assertEquals("2", PricingDetails.num(BigDecimal("2.000000")))
    }
}
