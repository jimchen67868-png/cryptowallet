package com.example.wallet.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class OrderType(val label: String, val buy: Boolean, val below: Boolean) {
    BUY_LIMIT("Buy limit", true, true), BUY_STOP("Buy stop", true, false),
    SELL_LIMIT("Sell limit", false, false), SELL_STOP("Sell stop", false, true);

    fun hit(price: Double, target: Double): Boolean = price > 0 && if (below) price <= target else price >= target
}

/** A price alert. Nothing is ever signed or sent by it. */
data class PriceAlert(val id: Long, val chain: String, val symbol: String, val coinId: String, val type: OrderType, val target: Double, val triggered: Boolean = false, val maxFeeUsd: Double = 0.0,
    val quoteSymbol: String = "USDC", val quoteCoinId: String = "",
    val quoteChain: String = "") {
    /** The other coin is on another chain: the Bridge screen is opened instead of Swap. */
    val crossChain get() = quoteChain.isNotEmpty() && quoteChain != chain
    /** One [symbol] in [quoteSymbol]; in USD for alerts saved before pairs existed. Null if a price is missing. */
    fun pairPrice(usd: Map<String, Double>): Double? {
        val base = usd[coinId] ?: return null
        if (quoteCoinId.isEmpty()) return base
        val quote = usd[quoteCoinId]?.takeIf { it > 0 } ?: return null
        return base / quote
    }
}

object PriceAlerts {
    private fun prefs(c: Context) = c.getSharedPreferences("price_alerts", Context.MODE_PRIVATE)

    /** The alert whose swap screen should open next time the wallet is on its home screen. */
    fun requestOpen(c: Context, id: Long) {
        prefs(c).edit().putLong("openId", id).putLong("openAt", System.currentTimeMillis()).apply()
    }

    /** Null after ten minutes: by then the price has moved on. */
    fun pendingOpen(c: Context): PriceAlert? {
        if (System.currentTimeMillis() - prefs(c).getLong("openAt", 0) > 600_000) return null
        val id = prefs(c).getLong("openId", 0)
        return load(c).firstOrNull { it.id == id && it.triggered }
    }

    fun clearOpen(c: Context) = prefs(c).edit().remove("openId").remove("openAt").apply()

    @Synchronized
    fun load(c: Context): List<PriceAlert> = runCatching {
        val a = JSONArray(prefs(c).getString("list", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            PriceAlert(it.getLong("id"), it.getString("chain"), it.getString("symbol"), it.getString("coinId"),
                OrderType.valueOf(it.getString("type")), it.getDouble("target"), it.getBoolean("triggered"), it.optDouble("maxFeeUsd", 0.0), it.optString("quoteSymbol", "USDC"), it.optString("quoteCoinId", ""), it.optString("quoteChain", ""))
        }
    }.getOrDefault(emptyList())

    @Synchronized
    fun save(c: Context, list: List<PriceAlert>) {
        val a = JSONArray()
        list.forEach {
            a.put(JSONObject().put("id", it.id).put("chain", it.chain).put("symbol", it.symbol).put("coinId", it.coinId)
                .put("type", it.type.name).put("target", it.target).put("triggered", it.triggered).put("maxFeeUsd", it.maxFeeUsd).put("quoteSymbol", it.quoteSymbol).put("quoteCoinId", it.quoteCoinId).put("quoteChain", it.quoteChain))
        }
        prefs(c).edit().putString("list", a.toString()).apply()
    }
}
