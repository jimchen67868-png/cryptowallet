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

    @Test fun valueAfterGas_isReceivedMinusGas_andNetAgainstWhatYouPay() {
        // pay 10 @ $1 = $10; receive 9.5 @ $1 = $9.50; gas 0.002 @ $1500 = $3.00  ->  $6.50 left, net -$3.50 = -35.0%
        val t = text(PricingDetails.rows(BigDecimal("10"), "USDC", 1.0, BigDecimal("9.5"), "USDC", 1.0, networkFee = BigDecimal("0.002"), networkFeeSymbol = "ETH", networkFeeUsd = 1500.0))
        assertTrue(t, t.contains("Value after gas fee: \$6.50 (receive \$9.50 minus gas fee \$3.00)"))
        assertTrue(t, t.contains("Net result after gas fee: \u2212\$3.50 (\u221235.0% of what you pay)"))
    }

    @Test fun valueAfterGas_positiveAndNoFeeEstimated() {
        val up = text(PricingDetails.rows(BigDecimal("10"), "A", 1.0, BigDecimal("10.2"), "B", 1.0, networkFee = BigDecimal("0.0001"), networkFeeSymbol = "ETH", networkFeeUsd = 1000.0))
        assertTrue(up, up.contains("Net result after gas fee: +\$0.10 (+1.0% of what you pay)"))
        val none = text(PricingDetails.rows(BigDecimal("10"), "A", 1.0, BigDecimal("9.9"), "B", 1.0))
        assertTrue(none, none.contains("no gas fee was estimated, so none is deducted"))
        assertTrue(none, none.contains("Net result after gas fee: \u2212\$0.10"))
    }

    @Test fun valueAfterGas_leftOutWhenItCannotBeComputed() {
        assertFalse(text(PricingDetails.rows(BigDecimal.ONE, "A", null, BigDecimal.ONE, "B", 1.0)).contains("after gas fee"))
        assertFalse("a fee given only as text can't be deducted",
            text(PricingDetails.rows(BigDecimal.ONE, "A", 1.0, BigDecimal.ONE, "B", 1.0, networkFeeText = "about \$0.05")).contains("after gas fee"))
        assertFalse("a fee whose coin has no price can't be deducted",
            text(PricingDetails.rows(BigDecimal.ONE, "A", 1.0, BigDecimal.ONE, "B", 1.0, networkFee = BigDecimal("0.001"), networkFeeSymbol = "X", networkFeeUsd = null)).contains("after gas fee"))
    }

    @Test fun signedUsd_formatting() {
        assertEquals("\u2212\$3.50", PricingDetails.signedUsd(-3.5))
        assertEquals("+\$0.10", PricingDetails.signedUsd(0.1))
        assertEquals("\$0.00", PricingDetails.signedUsd(0.001))
    }
}
