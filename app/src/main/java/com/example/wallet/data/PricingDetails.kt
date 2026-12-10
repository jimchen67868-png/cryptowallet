package com.example.wallet.data

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs

/**
 * The "pricing details" shown before a swap is confirmed: what you pay and get in coins and dollars, the rate, the total cost against
 * the market price, the minimum you receive, the provider fee, the network fee and the slippage. Pure formatting, no network.
 * Dollar figures need a price for each coin; without one that part is simply left out.
 */
object PricingDetails {
    class Row(val label: String, val value: String)

    /** At most 6 significant digits, never scientific notation. */
    fun num(v: BigDecimal): String =
        if (v.signum() == 0) "0" else v.round(MathContext(6, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString()

    fun usd(v: Double?): String? {
        if (v == null || v.isNaN() || v.isInfinite()) return null
        val a = abs(v)
        return when {
            a == 0.0 -> "\$0.00"
            a >= 0.01 -> "\$" + String.format(Locale.US, "%.2f", v)
            else -> "\$" + BigDecimal(v).round(MathContext(3, RoundingMode.HALF_UP)).toPlainString()
        }
    }

    /** "−5.2%" / "+0.3%" with a real minus sign. */
    fun percent(p: Double): String {
        val s = String.format(Locale.US, "%.1f", abs(p))
        return if (p < 0 && s != "0.0") "\u2212$s%" else if (p > 0 && s != "0.0") "+$s%" else "$s%"
    }

    private fun worth(amount: BigDecimal, price: Double?): Double? = price?.let { amount.toDouble() * it }

    /** "\u2212$0.45" / "+$0.12" / "$0.00". */
    fun signedUsd(v: Double): String {
        if (abs(v) <= 0.005) return "\$0.00"
        val body = usd(abs(v)) ?: return "?"
        return if (v < 0) "\u2212$body" else "+$body"
    }

    fun rows(
        amountIn: BigDecimal, fromSymbol: String, fromUsd: Double?,
        amountOut: BigDecimal, toSymbol: String, toUsd: Double?,
        minOut: BigDecimal? = null, slippagePercent: Double? = null,
        providerFee: BigDecimal? = null, providerFeePercent: Double? = null,
        networkFee: BigDecimal? = null, networkFeeSymbol: String? = null, networkFeeUsd: Double? = null,
        networkFeeText: String? = null
    ): List<Row> {
        val rows = ArrayList<Row>()
        val inUsd = worth(amountIn, fromUsd)
        val outUsd = worth(amountOut, toUsd)
        rows += Row("You pay", "${num(amountIn)} $fromSymbol" + (usd(inUsd)?.let { " ($it)" } ?: ""))

        val vsMarket = if (inUsd != null && outUsd != null && inUsd > 0) (outUsd / inUsd - 1.0) * 100.0 else null
        val recvExtras = listOfNotNull(usd(outUsd), vsMarket?.let { percent(it) })
        rows += Row("You receive (about)", "${num(amountOut)} $toSymbol" + (if (recvExtras.isEmpty()) "" else " (${recvExtras.joinToString(", ")})"))

        if (amountIn.signum() > 0 && amountOut.signum() > 0) {
            val rate = amountOut.divide(amountIn, MathContext(10, RoundingMode.HALF_UP))
            rows += Row("Rate", "1 $fromSymbol = ${num(rate)} $toSymbol" + (usd(worth(rate, toUsd))?.let { " ($it)" } ?: ""))
        }
        if (vsMarket != null) {
            rows += Row("Total cost vs market price", percent(vsMarket) + " (fees and price impact together)")
        }
        if (minOut != null) {
            rows += Row("Minimum received", "${num(minOut)} $toSymbol" + (usd(worth(minOut, toUsd))?.let { " ($it)" } ?: ""))
        }
        if (providerFee != null || providerFeePercent != null) {
            val parts = listOfNotNull(
                providerFeePercent?.let { String.format(Locale.US, "%.1f%%", it) },
                providerFee?.let { "${num(it)} $fromSymbol" + (usd(worth(it, fromUsd))?.let { u -> ", $u" } ?: "") }
            )
            rows += Row("Provider fee", parts.joinToString(" = ").let { if (providerFee != null && providerFeePercent != null) "${parts[0]} (${parts[1]})" else it })
        }
        when {
            networkFeeText != null -> rows += Row("Network fee", networkFeeText)
            networkFee != null && networkFee.signum() > 0 ->
                rows += Row("Network fee", "${num(networkFee)} ${networkFeeSymbol.orEmpty()}".trim() + (usd(worth(networkFee, networkFeeUsd))?.let { " ($it)" } ?: ""))
        }
        // What is left in dollars once the network (gas) fee is taken off what you receive, and the net result against what you pay.
        // Only when both sides have a price. A fee shown only as text, or one whose coin has no price, cannot be deducted.
        if (inUsd != null && outUsd != null && inUsd > 0 && networkFeeText == null) {
            val hasFee = networkFee != null && networkFee.signum() > 0
            val gasUsd = if (hasFee) worth(networkFee!!, networkFeeUsd) else 0.0
            if (gasUsd != null) {
                val after = outUsd - gasUsd
                val net = after - inUsd
                rows += Row(
                    "Value after gas fee",
                    (usd(after) ?: "?") + if (hasFee) " (receive ${usd(outUsd)} minus gas fee ${usd(gasUsd)})" else " (receive ${usd(outUsd)}; no gas fee was estimated, so none is deducted)"
                )
                rows += Row("Net result after gas fee", signedUsd(net) + " (" + percent(net / inUsd * 100.0) + " of what you pay)")
            }
        }
        if (slippagePercent != null) rows += Row("Max slippage", String.format(Locale.US, "%.1f%%", slippagePercent))
        rows += Row("Wallet fee", "none (this wallet adds no fee on top)")
        return rows
    }

    fun asText(rows: List<Row>): String = rows.joinToString("\n") { "${it.label}: ${it.value}" }
}
