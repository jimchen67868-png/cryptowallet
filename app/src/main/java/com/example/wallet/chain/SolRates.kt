package com.example.wallet.chain

import org.json.JSONObject

/** JitoSOL and mSOL yearly yield in percent. Field names from captured responses; both report fractions. */
object SolRates {
    const val MARINADE_URL = "https://api.marinade.finance/msol/apy/30d"
    const val JITO_URL = "https://kobe.mainnet.jito.network/api/v1/stake_pool_stats"

    private fun percent(fraction: Double?): Double? = fraction?.takeIf { it > 0 && it < 1 }?.let { it * 100 }

    fun parseMarinade(json: String): Double? = percent(JSONObject(json).optDouble("value"))

    /** The newest entry of the "apy" series (oldest first). */
    fun parseJito(json: String): Double? =
        percent(JSONObject(json).optJSONArray("apy")?.let { if (it.length() == 0) null else it.getJSONObject(it.length() - 1).optDouble("data") })
}
