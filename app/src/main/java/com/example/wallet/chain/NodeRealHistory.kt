package com.example.wallet.chain

import com.example.wallet.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger

/** Thrown when BNB Chain history needs a NodeReal key (none saved, or NodeReal rejected it). The UI offers the key dialog. */
class HistoryKeyException(message: String) : Exception(message)

/**
 * Where NodeReal requests go: either NodeReal directly with the user's own key in the URL, or our proxy (proxy/nodereal-worker.js),
 * which holds the key server-side so nothing has to be typed in. [secret] is whatever must never appear in an error message.
 */
class NodeRealEndpoint(val url: String, val headers: Map<String, String>, val secret: String, val viaProxy: Boolean)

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

    fun direct(key: String) = NodeRealEndpoint(endpoint(key), emptyMap(), key, viaProxy = false)

    fun viaProxy(baseUrl: String, token: String) =
        NodeRealEndpoint(baseUrl.trimEnd('/') + "/bsc", mapOf("X-App-Token" to token), token, viaProxy = true)

    /** The proxy built into this APK, or null if it was built without one (https only). */
    fun proxyEndpoint(url: String = BuildConfig.NODEREAL_PROXY_URL, token: String = BuildConfig.NODEREAL_PROXY_TOKEN): NodeRealEndpoint? =
        if (url.startsWith("https://") && token.isNotBlank()) viaProxy(url, token) else null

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
    fun fetch(ep: NodeRealEndpoint, address: String, post: (url: String, body: String) -> HttpResult): List<TxRecord> {
        fun call(categories: List<String>): List<TxRecord> {
            val r = try {
                post(ep.url, requestBody(address, categories))
            } catch (e: IOException) {
                throw IOException(scrub("Could not reach NodeReal: ${e.message.orEmpty()}", ep.secret))
            }
            return parse(r.status, r.body, address, ep.secret, ep.viaProxy)
        }
        return try {
            call(listOf("external", "internal", "20"))
        } catch (e: RpcError) {
            try {
                call(listOf("external", "20"))
            } catch (e2: RpcError) {
                throw IOException(scrub("NodeReal said: ${e2.msg}", ep.secret))
            }
        }
    }

    /** Status and JSON-RPC error handling shared by every call; returns the "result" object, or null if there is none. */
    private fun resultObject(status: Int, body: String, key: String, viaProxy: Boolean = false): JSONObject? {
        when {
            status == 401 || status == 403 ->
                if (viaProxy) throw IOException("The history proxy rejected this app's token (HTTP $status). The build's NODEREAL_PROXY_TOKEN does not match the Worker's APP_TOKEN.")
                else throw HistoryKeyException("NodeReal rejected the key (HTTP $status). Check it in the NodeReal dashboard and enter it again.")
            status == 429 -> throw IOException("NodeReal is rate limiting this key. Try again in a minute.")
            status !in 200..299 -> throw IOException("NodeReal returned HTTP $status.")
        }
        val root = runCatching { JSONObject(body) }.getOrElse { throw IOException("NodeReal sent something that is not JSON.") }
        root.optJSONObject("error")?.let { err ->
            val msg = scrub(err.optString("message", "unknown error"), key)
            val low = msg.lowercase()
            if (!viaProxy && ("api key" in low || "apikey" in low || "unauthorized" in low || "invalid key" in low)) {
                throw HistoryKeyException("NodeReal rejected the key: $msg")
            }
            throw RpcError(msg)
        }
        return root.optJSONObject("result")
    }

    internal fun parse(status: Int, body: String, address: String, key: String, viaProxy: Boolean = false): List<TxRecord> {
        val transfers = resultObject(status, body, key, viaProxy)?.optJSONArray("transfers") ?: return emptyList()
        val me = address.lowercase()
        val out = ArrayList<TxRecord>()
        for (i in 0 until transfers.length()) {
            val o = transfers.optJSONObject(i) ?: continue
            record(o, me)?.let(out::add)
        }
        return out
    }

    // ---- token discovery (nr_getTokenHoldings) ----

    /** One token NodeReal says [address] holds. Everything here is a claim to verify on chain; the balance is deliberately not read. */
    class Holding(val address: String, val symbol: String, val name: String)

    private val ADDRESS_RE = Regex("^0x[0-9a-fA-F]{40}$")

    fun holdingsBody(address: String): String =
        JSONObject()
            .put("jsonrpc", "2.0").put("id", 1).put("method", "nr_getTokenHoldings")
            .put("params", JSONArray().put(address).put("0x1").put("0x32"))
            .toString()

    /** First page (up to 50 tokens). */
    fun fetchHoldings(ep: NodeRealEndpoint, address: String, post: (url: String, body: String) -> HttpResult): List<Holding> {
        val r = try {
            post(ep.url, holdingsBody(address))
        } catch (e: IOException) {
            throw IOException(scrub("Could not reach NodeReal: ${e.message.orEmpty()}", ep.secret))
        }
        return try {
            parseHoldings(r.status, r.body, ep.secret, ep.viaProxy)
        } catch (e: RpcError) {
            throw IOException(scrub("NodeReal said: ${e.msg}", ep.secret))
        }
    }

    internal fun parseHoldings(status: Int, body: String, key: String, viaProxy: Boolean = false): List<Holding> {
        val details = resultObject(status, body, key, viaProxy)?.optJSONArray("details") ?: return emptyList()
        val out = ArrayList<Holding>()
        for (i in 0 until details.length()) {
            val o = details.optJSONObject(i) ?: continue
            val addr = o.optString("tokenAddress", "")
            if (!ADDRESS_RE.matches(addr)) continue
            out.add(Holding(addr, o.optString("tokenSymbol", ""), o.optString("tokenName", "")))
        }
        return out
    }

    private val SPAM_MARKERS = listOf(
        "http", "www.", ".com", ".io", ".org", ".net", ".xyz", ".co", ".in", ".app", "t.me", "claim", "airdrop", "visit", "reward", "voucher", "bonus"
    )

    /**
     * Rough filter for the unsolicited "airdrop" tokens that advertise a website or a claim. A heuristic only: it can hide a real
     * token (add that one by hand) and cannot catch every scam, which is why found tokens are shown as unverified.
     */
    fun looksLikeSpam(symbol: String, name: String): Boolean {
        val s = "$symbol $name".lowercase()
        return SPAM_MARKERS.any { it in s } || symbol.isBlank()
    }

    /** A short, printable symbol for display. */
    fun cleanSymbol(raw: String): String =
        raw.filter { it.isLetterOrDigit() || it in "-_+$" }.take(12).ifBlank { "TOKEN" }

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
