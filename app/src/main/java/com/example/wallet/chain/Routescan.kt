package com.example.wallet.chain

import org.json.JSONObject
import java.math.BigDecimal

/** Keyless history in Etherscan's format, used when Blockscout refuses. */
object Routescan {
    fun url(chainId: Long, testnet: Boolean, action: String, address: String) =
        "https://api.routescan.io/v2/network/${if (testnet) "testnet" else "mainnet"}/evm/$chainId/etherscan/api" +
            "?module=account&action=$action&address=$address&page=1&offset=30&sort=desc"

    class Row(val hash: String, val timeSec: Long, val from: String, val to: String, val amount: BigDecimal, val symbol: String, val failed: Boolean, val coinCopy: Boolean = false)

    /** tokentx also lists plain coin movements under this pseudo-contract, with tokenDecimal 0 and no symbol (captured on Sepolia). */
    private const val COIN_PSEUDO_TOKEN = "0xfffffffffffffffffffffffffffffffffffffffe"

    /** Token-list rows plus coin rows, leaving out the token list's second copy of a coin transfer. */
    fun merge(coinRows: List<Row>, tokenRows: List<Row>): List<Row> {
        val listed = coinRows.map { listOf(it.hash, it.from, it.to, it.amount) }.toSet()
        return (coinRows + tokenRows.filterNot { it.coinCopy && listOf(it.hash, it.from, it.to, it.amount) in listed })
            .sortedByDescending { it.timeSec }
    }

    /** [action] txlist, txlistinternal (coin transfers; fields from captured responses) or tokentx (Etherscan's token fields). */
    fun parse(json: String, coin: String): List<Row> {
        val root = JSONObject(json)
        val result = root.optJSONArray("result")
            ?: throw IllegalStateException("History service: ${root.optString("message", "unexpected answer")}")
        return (0 until result.length()).map { result.getJSONObject(it) }.mapNotNull { o ->
            val value = o.optString("value").toBigIntegerOrNull()?.takeIf { it.signum() > 0 } ?: return@mapNotNull null
            val coinCopy = o.optString("contractAddress").lowercase() == COIN_PSEUDO_TOKEN
            val token = o.has("tokenDecimal") && !coinCopy
            val decimals = if (token) o.optString("tokenDecimal").toIntOrNull()?.takeIf { it in 0..36 } ?: return@mapNotNull null else 18
            Row(
                o.getString("hash"), o.optString("timeStamp").toLongOrNull() ?: 0, o.optString("from").lowercase(), o.optString("to").lowercase(),
                BigDecimal(value, decimals).stripTrailingZeros(), if (token) o.optString("tokenSymbol", "?").take(12) else coin,
                o.optString("isError") == "1", coinCopy
            )
        }
    }
}
