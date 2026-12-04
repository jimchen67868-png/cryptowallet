package com.example.wallet.chain

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger

/** Thrown when BNB Chain history needs a NodeReal key (none saved, or NodeReal rejected it). The UI offers the key dialog. */
class HistoryKeyException(message: String) : Exception(message)

/**
 * BNB Chain history through NodeReal's "Enhanced API" (nr_getTransactionByAddress). Blockchair has no BNB Chain and
 * BscScan needs a key, so this is the one keyed option. The key is typed in by the user and kept encrypted on the device
 * (see ExplorerKeyStore); it is never part of the repo or the APK. NodeReal wants it inside the URL path, so it is
 * validated hard (letters and digits only) and scrubbed from every error message.
 *
 * UNTESTED against the live service: the request and response shapes follow NodeReal's public docs, and the unit tests
 * use a response written from those docs, not a captured one.
 */
internal object NodeRealHistory {
    const val KEY_NAME = "nodereal"
    private val KEY_RE = Regex("^[A-Za-z0-9]{16,64}$")
    private const val PAGE = 100

    /** The key if it looks like a NodeReal key, else null. Anything that could change the URL is refused. */
    fun cleanKey(raw: String?): String? = raw?.trim()?.takeIf { KEY_RE.matches(it) }

    fun endpoint(key: String) = "https://bsc-mainnet.nodereal.io/v1/$key"

    fun requestBody(address: String, categories: List<String>): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "nr_getTransactionByAddress")
            .put(
                "params",
                JSONArray().put(
                    JSONObject()
                        .put("category", JSONArray(categories))
                        .put("address", address)
                        .put("order", "desc")
                        .put("excludeZeroValue", false)
                        .put("maxCount", "0x" + PAGE.toString(16))
                )
            )
            .toString()

    private class RpcError(val msg: String) : Exception(msg)

    /** Newest transfers first (one page). Retries without "internal" transfers if the service refuses that category. */
    fun fetch(key: String, address: String, post: (url: String, body: String) -> HttpResult): List<TxRecord> {
        val url = endpoint(key)
        fun call(categories: List<String>): List<TxRecord> {
            val r = try {
                post(url, requestBody(address, categories))
            } catch (e: IOException) {
                throw IOException(scrub("Could not reach NodeReal: ${e.message.orEmpty()}", key))
            }
            return parse(r.status, r.body, address, key)
        }
        return try {
            call(listOf("external", "internal", "20"))
        } catch (e: RpcError) {
            try {
                call(listOf("external", "20"))
            } catch (e2: RpcError) {
                throw IOException(scrub("NodeReal said: ${e2.msg}", key))
            }
        }
    }

    internal fun parse(status: Int, body: String, address: String, key: String): List<TxRecord> {
        when {
            status == 401 || status == 403 ->
                throw HistoryKeyException("NodeReal rejected the key (HTTP $status). Check it in the NodeReal dashboard and enter it again.")
            status == 429 -> throw IOException("NodeReal is rate limiting this key. Try again in a minute.")
            status !in 200..299 -> throw IOException("NodeReal returned HTTP $status.")
        }
        val root = runCatching { JSONObject(body) }.getOrElse { throw IOException("NodeReal sent something that is not JSON.") }
        root.optJSONObject("error")?.let { err ->
            val msg = scrub(err.optString("message", "unknown error"), key)
            val low = msg.lowercase()
            if ("api key" in low || "apikey" in low || "unauthorized" in low || "invalid key" in low) {
                throw HistoryKeyException("NodeReal rejected the key: $msg")
            }
            throw RpcError(msg)
        }
        val transfers = root.optJSONObject("result")?.optJSONArray("transfers") ?: return emptyList()
        val me = address.lowercase()
        val out = ArrayList<TxRecord>()
        for (i in 0 until transfers.length()) {
            val o = transfers.optJSONObject(i) ?: continue
            record(o, me)?.let(out::add)
        }
        return out
    }

    private fun record(o: JSONObject, me: String): TxRecord? {
        val category = o.optString("category", "")
        val hash = o.optString("hash", "")
        if (hash.isBlank()) return null
        val raw = hexToBig(o.optString("value", "")) ?: return null
        val decimals: Int
        val symbol: String
        when (category) {
            "external", "internal" -> {
                if (raw.signum() == 0) return null // contract calls: token moves are listed separately
                decimals = 18
                symbol = o.optString("asset", "").ifBlank { "BNB" }
            }
            "20" -> {
                // Without decimals the amount cannot be shown correctly, so the line is left out rather than guessed.
                decimals = hexToBig(o.optString("decimal", ""))?.toInt() ?: return null
                symbol = o.optString("asset", "").ifBlank { "ERC20" }
            }
            else -> return null
        }
        val from = o.optString("from", "").lowercase()
        val to = o.optString("to", "").lowercase()
        val direction = when {
            from == me && to == me -> TxDirection.SELF
            from == me -> TxDirection.OUT
            else -> TxDirection.IN
        }
        val counterparty = if (direction == TxDirection.IN) from else to
        val ts = o.optLong("blockTimeStamp", 0L).takeIf { it > 0 }
        return TxRecord(
            id = hash,
            timeSec = ts,
            direction = direction,
            amount = BigDecimal(raw).movePointLeft(decimals),
            symbol = symbol,
            counterparty = counterparty.ifBlank { null },
            status = if (o.has("receiptsStatus") && o.optInt("receiptsStatus", 1) == 0) TxStatus.FAILED else TxStatus.CONFIRMED
        )
    }

    private fun hexToBig(s: String): BigInteger? {
        val h = s.trim().removePrefix("0x").removePrefix("0X")
        if (h.isEmpty()) return null
        return runCatching { BigInteger(h, 16) }.getOrNull()
    }

    private fun scrub(text: String, key: String) = text.replace(key, "***").take(300)
}
