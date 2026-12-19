package com.example.wallet.data

/**
 * The USD side of the mainnet safety limit. A swap or bridge is valued by whichever side has a price: what you send, or what you receive. That lets a
 * token that has no price (a new or custom token) be swapped for a priced asset such as BNB, ETH, USDT or USDC, while the limit still applies to the
 * real value. If neither side has a price the limit cannot be applied and the transaction is refused.
 */
object UsdLimit {
    /** Dollar stablecoins, counted at $1 only when valuing what you RECEIVE. */
    private val STABLE = setOf("USDC", "USDT", "DAI", "USDC.E", "BSC-USD", "FDUSD")

    fun stablePrice(symbol: String): Double? = if (symbol.uppercase() in STABLE) 1.0 else null

    /** Null if allowed. The larger of the two known values is the one held to the limit. */
    fun error(inUsd: Double?, outUsd: Double?, limit: Double): String? {
        if (limit.isInfinite()) return null // no cap configured, so nothing to check and no price needed
        val usd = listOfNotNull(inUsd, outUsd).maxOrNull()
            ?: return "Neither the asset you send nor the one you receive has a USD price right now, so the mainnet safety limit can't be applied. " +
                "Swap it for a priced asset (BNB, ETH, USDT or USDC) instead, or try again shortly."
        if (usd > limit) {
            return String.format(java.util.Locale.US, "Over the mainnet safety limit of $%.0f per transaction (this one is about $%.2f).", limit, usd)
        }
        return null
    }
}
