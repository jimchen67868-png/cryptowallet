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

    /** Wrapped coin by chain id: Ethereum, Sepolia, Base, Base Sepolia, Arbitrum (same pins as WcUniswap) and Polygon (WPOL). */
    private val WRAPPED = mapOf(
        1L to "0xc02aaa39b223fe8d0a0e5c4f27ead9083c756cc2", 11155111L to "0xfff9976782d46cc05630d1f6ebab18b2324d6b14",
        8453L to "0x4200000000000000000000000000000000000006", 84532L to "0x4200000000000000000000000000000000000006",
        42161L to "0x82af49447d8a07e3bd95bd0d56f35241523fbab1", 137L to "0x0d500b1d8e8ef31e21c99d1db9a6444d3adf1270"
    )

    /** Adds the wrapped-coin side of a wrap (coin sent to the contract) or unwrap (coin received from it). [me] is lowercase. */
    fun withWrapped(rows: List<Row>, chainId: Long, me: String): List<Row> {
        val contract = WRAPPED[chainId] ?: return rows
        val coin = if (chainId == 137L) "POL" else "ETH"
        val symbol = "W$coin"
        // Some wrapped contracts log a token transfer themselves: do not add a second row for it
        val listed = rows.filter { it.symbol == symbol }.map { it.hash to it.amount }.toSet()
        return rows.flatMap { r ->
            val wrap = r.from == me && r.to == contract
            val unwrap = r.from == contract && r.to == me
            if ((wrap || unwrap) && !r.failed && r.symbol == coin && (r.hash to r.amount) !in listed)
                listOf(r, Row(r.hash, r.timeSec, r.to, r.from, r.amount, symbol, false))
            else listOf(r)
        }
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
