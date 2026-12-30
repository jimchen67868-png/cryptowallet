package com.example.wallet.data

import com.example.wallet.chain.Http
import org.json.JSONObject

/** One-second prices from Binance, against USDT. Response shape from a captured request. */
object BinancePrices {
    // by price id, not by token symbol, so a look-alike token cannot borrow a real coin's price
    private val symbols = mapOf(
        "bitcoin" to "BTCUSDT", "binance-bitcoin" to "BTCUSDT", "ethereum" to "ETHUSDT", "weth" to "ETHUSDT",
        "binancecoin" to "BNBUSDT", "wbnb" to "BNBUSDT", "solana" to "SOLUSDT", "tron" to "TRXUSDT",
        "litecoin" to "LTCUSDT", "chainlink" to "LINKUSDT", "uniswap" to "UNIUSDT", "aave" to "AAVEUSDT", "arbitrum" to "ARBUSDT", "polygon-ecosystem-token" to "POLUSDT"
    )

    fun parse(json: String, symbol: String): Double? {
        val o = JSONObject(json)
        return if (o.optString("symbol") == symbol) o.optString("price").toDoubleOrNull()?.takeIf { it > 0 } else null
    }

    /** Prices for the ids Binance lists here; others are left out. Throws on a rate limit so the caller can pause. */
    fun fetch(coinIds: Set<String>): Map<String, Double> {
        val out = HashMap<String, Double>()
        // prices here are in USDT; USDC is taken as equal to it
        listOf("tether", "usd-coin").filter { it in coinIds }.forEach { out[it] = 1.0 }
        coinIds.mapNotNull { id -> symbols[id]?.let { id to it } }.groupBy({ it.second }, { it.first }).forEach { (symbol, ids) ->
            val price = try {
                parse(Http.get("https://api.binance.com/api/v3/ticker/price?symbol=$symbol"), symbol)
            } catch (e: Exception) {
                if (e.message?.contains("HTTP 429") == true || e.message?.contains("HTTP 418") == true) throw e
                null
            }
            if (price != null) ids.forEach { out[it] = price }
        }
        return out
    }
}
