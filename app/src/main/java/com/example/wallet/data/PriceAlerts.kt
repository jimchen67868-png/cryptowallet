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
data class PriceAlert(val id: Long, val chain: String, val symbol: String, val coinId: String, val type: OrderType, val target: Double, val triggered: Boolean = false, val maxFeeUsd: Double = 0.0)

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
                OrderType.valueOf(it.getString("type")), it.getDouble("target"), it.getBoolean("triggered"), it.optDouble("maxFeeUsd", 0.0))
        }
    }.getOrDefault(emptyList())

    @Synchronized
    fun save(c: Context, list: List<PriceAlert>) {
        val a = JSONArray()
        list.forEach {
            a.put(JSONObject().put("id", it.id).put("chain", it.chain).put("symbol", it.symbol).put("coinId", it.coinId)
                .put("type", it.type.name).put("target", it.target).put("triggered", it.triggered).put("maxFeeUsd", it.maxFeeUsd))
        }
        prefs(c).edit().putString("list", a.toString()).apply()
    }
}
