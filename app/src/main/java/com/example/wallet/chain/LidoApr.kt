package com.example.wallet.chain

import org.json.JSONObject

/** Lido's 7-day average stETH APR (docs.lido.fi/integrations/api). wstETH earns at the same rate. */
object LidoApr {
    const val URL = "https://eth-api.lido.fi/v1/protocol/steth/apr/sma"

    /** Field from a captured response; the value is a percentage sent as a string. */
    const val ROCKET_URL = "https://api.rocketpool.net/api/apr"

    fun parseRocket(json: String): Double? =
        JSONObject(json).optString("yearlyAPR").toDoubleOrNull()?.takeIf { it > 0 && it < 100 }

    fun parse(json: String): Double? =
        JSONObject(json).optJSONObject("data")?.optDouble("smaApr")?.takeIf { it > 0 && it < 100 }
}
