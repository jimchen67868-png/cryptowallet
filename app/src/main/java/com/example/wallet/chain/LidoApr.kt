package com.example.wallet.chain

import org.json.JSONObject

/** Lido's 7-day average stETH APR (docs.lido.fi/integrations/api). wstETH earns at the same rate. */
object LidoApr {
    const val URL = "https://eth-api.lido.fi/v1/protocol/steth/apr/sma"

    fun parse(json: String): Double? =
        JSONObject(json).optJSONObject("data")?.optDouble("smaApr")?.takeIf { it > 0 && it < 100 }
}
