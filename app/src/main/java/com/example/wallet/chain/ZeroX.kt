package com.example.wallet.chain

import com.example.wallet.BuildConfig
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.net.URLEncoder

/** A 0x Swap API v2 (AllowanceHolder) quote: only the fields the wallet reads. Nothing in it is trusted until [ZeroXGuard] has checked it. */
class ZeroXQuote(
    val buyAmount: BigInteger,
    val minBuyAmount: BigInteger,
    val sellAmount: BigInteger,
    val sellToken: String,
    val buyToken: String,
    val allowanceTarget: String?,
    val to: String,
    val data: String,
    val value: BigInteger
)

/**
 * Talks to the 0x Swap API THROUGH our proxy (proxy/zerox-worker.js). The 0x key lives only in the proxy; the app holds a proxy
 * URL and a revocable app token. One call exists: the AllowanceHolder quote (the proxy refuses anything else).
 */
class ZeroXProxyClient(
    baseUrl: String = BuildConfig.ZEROX_PROXY_URL,
    private val token: String = BuildConfig.ZEROX_PROXY_TOKEN,
    private val transport: (url: String, headers: Map<String, String>) -> Pair<Int, String> = { url, headers ->
        val r = Http.exchange(url, "GET", null, null, headers)
        r.status to r.body
    }
) {
    private val base: String = baseUrl.trim().trimEnd('/')

    /** Only an https proxy with a token counts. Plain http would put the app token on the wire in clear. */
    val isConfigured: Boolean get() = base.startsWith("https://") && base.length > "https://".length && token.isNotBlank()

    /** Why [isConfigured] is false, for the on-screen note. Shows at most the first characters of the address, never the token. Null if configured. */
    fun problem(): String? = when {
        isConfigured -> null
        base.isBlank() && token.isBlank() -> "ZEROX_PROXY_URL and ZEROX_PROXY_TOKEN are both empty in this APK."
        base.isBlank() -> "ZEROX_PROXY_URL is empty in this APK."
        !base.startsWith("https://") -> "ZEROX_PROXY_URL must be just the address starting with https:// (no 'export', no quotes), but this APK has \"${base.take(14)}\u2026\"."
        else -> "ZEROX_PROXY_TOKEN is empty in this APK."
    }

    fun quote(chainId: Long, sellToken: String, buyToken: String, sellAmount: BigInteger, taker: String, slippageBps: Int): ZeroXQuote {
        if (!isConfigured) throw IOException("0x is not set up in this build (ZEROX_PROXY_URL and ZEROX_PROXY_TOKEN).")
        val url = "$base/swap/allowance-holder/quote?chainId=$chainId&sellToken=${enc(sellToken)}&buyToken=${enc(buyToken)}" +
            "&sellAmount=$sellAmount&taker=${enc(taker)}&slippageBps=$slippageBps"
        val (status, body) = try {
            transport(url, mapOf("X-App-Token" to token, "Accept" to "application/json"))
        } catch (e: IOException) {
            throw IOException("Could not reach the 0x service: ${e.message.orEmpty().replace(token, "***").take(120)}")
        }
        if (status !in 200..299) throw IOException(errorMessage(status, body))
        return ZeroXGuard.parse(body)
    }

    /**
     * 0x Cross-Chain API (beta) routes for one origin/destination pair. Up to 10 are requested; the caller keeps only Across routes
     * and checks each one, because the destination, recipient and amounts of other providers cannot be read from their transactions.
     */
    fun crossChainQuotes(
        originChainId: Long, destChainId: Long, sellToken: String, buyToken: String, sellAmount: BigInteger, user: String, slippageBps: Int
    ): List<ZeroXBridgeQuote> = crossChainOffers(originChainId, destChainId, sellToken, buyToken, sellAmount, user, slippageBps).quotes

    fun crossChainOffers(
        originChainId: Long, destChainId: Long, sellToken: String, buyToken: String, sellAmount: BigInteger, user: String, slippageBps: Int
    ): ZeroXBridgeOffers {
        if (!isConfigured) throw IOException("0x is not set up in this build (ZEROX_PROXY_URL and ZEROX_PROXY_TOKEN).")
        val url = "$base/cross-chain/quotes?originChain=$originChainId&destinationChain=$destChainId&sellToken=${enc(sellToken)}" +
            "&buyToken=${enc(buyToken)}&sellAmount=$sellAmount&originAddress=${enc(user)}&destinationAddress=${enc(user)}" +
            "&sortQuotesBy=price&maxNumQuotes=10&slippageBps=$slippageBps"
        val (status, body) = try {
            transport(url, mapOf("X-App-Token" to token, "Accept" to "application/json"))
        } catch (e: IOException) {
            throw IOException("Could not reach the 0x service: ${e.message.orEmpty().replace(token, "***").take(120)}")
        }
        if (status !in 200..299) throw IOException(errorMessage(status, body))
        return ZeroXBridgeGuard.parseOffers(body)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    internal companion object {
        fun errorMessage(status: Int, body: String): String {
            val o = runCatching { JSONObject(body) }.getOrNull()
            val code = o?.optString("code").orEmpty()
            val msg = o?.optString("message").orEmpty().take(150)
            return when {
                code == "proxy_unauthorized" -> "The 0x proxy rejected this app's token (ZEROX_PROXY_TOKEN does not match the Worker's APP_TOKEN)."
                code == "proxy_not_configured" -> "The 0x proxy is missing a secret."
                code == "proxy_upstream_unreachable" || status in 500..599 -> "The 0x service is unavailable right now."
                status == 429 -> "0x is rate limiting this app. Try again in a minute."
                status == 401 || status == 403 -> "0x refused the proxy's key (HTTP $status). Check the key and plan."
                else -> "0x service error (HTTP $status${if (code.isNotBlank()) ", $code" else ""})${if (msg.isNotBlank()) ": $msg" else ""}"
            }
        }
    }
}

/**
 * Checks everything about a 0x AllowanceHolder quote that can be checked here before the wallet signs it, and fails closed.
 *
 * What a 0x swap transaction is (decoded from a real quote, see test/resources/zerox):
 *   to    = AllowanceHolder (pinned per chain below)
 *   data  = exec(operator, token, amount, target, bytes data)          selector 0x2213bc0b
 *             operator == target == the 0x Settler contract            (checked on chain by the provider, see settlerOf)
 *             data   = Settler.execute((recipient, buyToken, minAmountOut), actions[], affiliate)   selector 0x1fff991f
 * AllowanceHolder moves exactly `amount` of `token` from the user to the Settler, and the Settler reverts unless `recipient`
 * receives at least `minAmountOut` of `buyToken`. So this guard pins the contract, the token, the exact amount, the recipient,
 * the buy token and a minimum output that respects the user's slippage. It does NOT decode the individual swap actions; their
 * safety rests on the genuine Settler enforcing the slippage struct. Only ERC-20 to ERC-20 swaps (as captured) are enabled.
 */
internal object ZeroXGuard {
    /**
     * AllowanceHolder per chain id. 0x's Settler README lists 0x0000000000001fF3684f28c67538d4D072C22734 for every chain that supports the
     * Cancun hardfork, including all five below. Base is also confirmed by a real captured quote; the others are pinned from that official
     * list only, and the guard fails closed (a quote whose `to` differs is refused), so a wrong pin could only disable 0x there, never
     * redirect funds. Add a chain only if 0x lists it for this address.
     */
    private const val CANCUN_ALLOWANCE_HOLDER = "0x0000000000001ff3684f28c67538d4d072c22734"
    val ALLOWANCE_HOLDER: Map<Long, String> = mapOf(
        1L to CANCUN_ALLOWANCE_HOLDER,      // Ethereum
        8453L to CANCUN_ALLOWANCE_HOLDER,   // Base (captured)
        42161L to CANCUN_ALLOWANCE_HOLDER,  // Arbitrum
        137L to CANCUN_ALLOWANCE_HOLDER,    // Polygon
        56L to CANCUN_ALLOWANCE_HOLDER      // BNB Chain
    )

    /** 0x's Settler registry (same address on every chain per 0x's docs): ownerOf(2) / prev(2) = the current / previous taker-submitted Settler. */
    const val DEPLOYER = "0x00000000000004533fe15556b1e086bb1a72ceae"

    private const val EXEC = "2213bc0b"
    private const val EXECUTE = "1fff991f"
    private val ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")

    fun parse(json: String): ZeroXQuote {
        val o = runCatching { JSONObject(json) }.getOrElse { throw IOException("0x sent something that is not JSON.") }
        if (!o.optBoolean("liquidityAvailable", false)) throw IllegalStateException("0x has no route for this pair and amount.")
        val tx = o.optJSONObject("transaction") ?: throw IllegalStateException("0x sent no transaction.")
        fun big(s: String?, what: String) = s?.takeIf { it.isNotBlank() && it.all { c -> c in '0'..'9' } }?.let { BigInteger(it) }
            ?: throw IllegalStateException("0x quote has no valid $what.")
        return ZeroXQuote(
            buyAmount = big(o.optString("buyAmount"), "buyAmount"),
            minBuyAmount = big(o.optString("minBuyAmount"), "minBuyAmount"),
            sellAmount = big(o.optString("sellAmount"), "sellAmount"),
            sellToken = o.optString("sellToken"),
            buyToken = o.optString("buyToken"),
            allowanceTarget = if (o.isNull("allowanceTarget")) null else o.optString("allowanceTarget").ifBlank { null },
            to = tx.optString("to"),
            data = tx.optString("data"),
            value = big(tx.optString("value", "0"), "value")
        )
    }

    class Exec(val operator: String, val token: String, val amount: BigInteger, val target: String, val inner: String)
    class Inner(val recipient: String, val buyToken: String, val minAmountOut: BigInteger)

    /** Decodes AllowanceHolder.exec exactly: canonical offset, no missing or extra bytes, clean padding. Null if it is anything else. */
    fun decodeExec(data: String): Exec? {
        val hex = data.removePrefix("0x").lowercase()
        if (!hex.startsWith(EXEC) || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val body = hex.substring(8)
        if (body.length % 64 != 0 || body.length < 6 * 64) return null
        fun word(i: Int) = body.substring(i * 64, (i + 1) * 64)
        val operator = addr(word(0)) ?: return null
        val token = addr(word(1)) ?: return null
        val amount = BigInteger(word(2), 16)
        val target = addr(word(3)) ?: return null
        if (BigInteger(word(4), 16) != BigInteger.valueOf(0xa0)) return null
        val len = BigInteger(word(5), 16)
        if (len.bitLength() > 31) return null
        val l = len.toInt()
        val padded = (l + 31) / 32 * 32
        if (body.length != 6 * 64 + padded * 2) return null
        if (body.substring(6 * 64 + l * 2).any { it != '0' }) return null
        return Exec(operator, token, amount, target, body.substring(6 * 64, 6 * 64 + l * 2))
    }

    /** Decodes the start of Settler.execute: the slippage struct (recipient, buyToken, minAmountOut). Null if it is anything else. */
    fun decodeExecute(inner: String): Inner? {
        if (!inner.startsWith(EXECUTE)) return null
        val body = inner.substring(8)
        if (body.length % 64 != 0 || body.length < 6 * 64) return null
        return Inner(
            recipient = addr(body.substring(0, 64)) ?: return null,
            buyToken = addr(body.substring(64, 128)) ?: return null,
            minAmountOut = BigInteger(body.substring(128, 192), 16)
        )
    }

    /** The Settler the quote calls, for the provider to confirm against 0x's on-chain registry. Null if the data is not a valid exec. */
    fun settlerOf(data: String): String? = decodeExec(data)?.target

    /** Returns an error message, or null if the quote does exactly what the user asked for. */
    fun validate(
        chainId: Long, q: ZeroXQuote, user: String, from: SwapAsset, to: SwapAsset, amountInRaw: BigInteger, slippageBps: Int
    ): String? {
        val holder = ALLOWANCE_HOLDER[chainId] ?: return "0x is not enabled on this network"
        val sell = from.id ?: return "0x swaps need an ERC-20 token to sell"
        val buy = to.id ?: return "0x swaps need an ERC-20 token to receive"
        if (!ADDRESS.matches(user)) return "Invalid wallet address"
        if (!q.sellToken.equals(sell, true) || !q.buyToken.equals(buy, true) || q.sellAmount != amountInRaw) return "The 0x quote does not match what was asked"
        if (!q.to.equals(holder, true)) return "Unexpected 0x contract address"
        if (q.allowanceTarget != null && !q.allowanceTarget.equals(holder, true)) return "Unexpected 0x allowance target"
        if (q.value.signum() != 0) return "The 0x quote tries to send native coin"
        val exec = decodeExec(q.data) ?: return "Unrecognised 0x call data (${SwapGuard.describeCall(q.data)})"
        if (!exec.token.equals(sell, true)) return "The 0x call moves a different token than the one you are selling"
        if (exec.amount != amountInRaw) return "The 0x call moves a different amount than the one you chose"
        if (exec.operator != exec.target) return "The 0x call gives a different contract the funds than the one it runs"
        val inner = decodeExecute(exec.inner) ?: return "Unrecognised 0x settler call (${SwapGuard.describeCall("0x" + exec.inner)})"
        if (!inner.recipient.equals(user, true)) return "The 0x call would send the result to a different address"
        if (!inner.buyToken.equals(buy, true)) return "The 0x call would pay out a different token"
        if (inner.minAmountOut.signum() <= 0 || inner.minAmountOut < SwapGuard.minOut(q.buyAmount, slippageBps)) {
            return "The 0x call accepts less than your slippage limit allows"
        }
        return null
    }

    /** "0x…" lower-case address from a 32-byte word, or null if the 12 padding bytes are not zero. */
    private fun addr(word: String): String? = if (word.take(24).all { it == '0' }) "0x" + word.substring(24) else null
}
