package com.example.wallet.chain

import org.json.JSONObject
import java.math.BigDecimal

/** Keyless history in Etherscan's format, used when Blockscout refuses. */
object Routescan {
    fun url(chainId: Long, testnet: Boolean, action: String, address: String) =
        "https://api.routescan.io/v2/network/${if (testnet) "testnet" else "mainnet"}/evm/$chainId/etherscan/api" +
            "?module=account&action=$action&address=$address&page=1&offset=30&sort=desc"

    class Row(val hash: String, val timeSec: Long, val from: String, val to: String, val amount: BigDecimal, val symbol: String, val failed: Boolean)

    /** [action] txlist (coin transfers; fields from a captured response) or tokentx (Etherscan's token fields). */
    fun parse(json: String, coin: String): List<Row> {
        val root = JSONObject(json)
        val result = root.optJSONArray("result")
            ?: throw IllegalStateException("History service: ${root.optString("message", "unexpected answer")}")
        return (0 until result.length()).map { result.getJSONObject(it) }.mapNotNull { o ->
            val value = o.optString("value").toBigIntegerOrNull()?.takeIf { it.signum() > 0 } ?: return@mapNotNull null
            val token = o.has("tokenDecimal")
            val decimals = if (token) o.optString("tokenDecimal").toIntOrNull()?.takeIf { it in 0..36 } ?: return@mapNotNull null else 18
            Row(
                o.getString("hash"), o.optString("timeStamp").toLongOrNull() ?: 0, o.optString("from").lowercase(), o.optString("to").lowercase(),
                BigDecimal(value, decimals).stripTrailingZeros(), if (token) o.optString("tokenSymbol", "?").take(12) else coin,
                o.optString("isError") == "1"
            )
        }
    }
}
