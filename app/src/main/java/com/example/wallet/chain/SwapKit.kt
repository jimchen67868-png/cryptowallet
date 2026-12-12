package com.example.wallet.chain

import com.example.wallet.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant

/**
 * OPTIONAL SwapKit route, deliberately narrow. SwapKit aggregates several providers; this wallet accepts ONLY a route whose single
 * provider is NEAR Intents (1Click), asked for WITH the signed NEAR quote (includeAttestation), and only for pairs that were captured
 * on 2026-12-09:
 *  - USDC between Ethereum, Base, Arbitrum, Polygon and BNB Chain (the wallet builds the ERC-20 transfer itself), and
 *  - the native coin of Ethereum or BNB Chain to the native coin of Ethereum, BNB Chain or Bitcoin (a plain transfer to the deposit address).
 * Everything else SwapKit offers (FLASHNET, Chainflip, Mayan ...) is a deposit address or contract call whose destination and output
 * cannot be read from the transaction, so it is never signed.
 *
 * Trust, stated plainly: this is the same single service as [NearIntentsRoute] (SwapKit's NEAR route is 1Click behind SwapKit, with
 * an extra fee of about 1 bps), plus SwapKit and our proxy in the path. For native coins the direct [NearIntentsRoute] does the same
 * job without the extra hop; SwapKit here is mainly a second price to compare.
 */
class SwapKitProxyClient(
    baseUrl: String = BuildConfig.SWAPKIT_PROXY_URL,
    private val token: String = BuildConfig.SWAPKIT_PROXY_TOKEN,
    private val transport: (url: String, body: String, headers: Map<String, String>) -> Pair<Int, String> = { url, body, headers ->
        val r = Http.exchange(url, "POST", body, "application/json", headers)
        r.status to r.body
    }
) {
    private val base: String = baseUrl.trim().trimEnd('/')

    /** Only an https proxy with a token counts (plain http would put the app token on the wire in clear). */
    val isConfigured: Boolean get() = base.startsWith("https://") && base.length > "https://".length && token.isNotBlank()

    fun problem(): String? = when {
        isConfigured -> null
        base.isBlank() && token.isBlank() -> "SWAPKIT_PROXY_URL and SWAPKIT_PROXY_TOKEN are both empty in this APK."
        base.isBlank() -> "SWAPKIT_PROXY_URL is empty in this APK."
        !base.startsWith("https://") -> "SWAPKIT_PROXY_URL must be just the address starting with https://, but this APK has \"${base.take(14)}\u2026\"."
        else -> "SWAPKIT_PROXY_TOKEN is empty in this APK."
    }

    fun post(path: String, body: JSONObject): JSONObject {
        if (!isConfigured) throw IOException("SwapKit is not set up in this build: ${problem()}")
        val (status, text) = try {
            transport("$base$path", body.toString(), mapOf("X-App-Token" to token, "Accept" to "application/json"))
        } catch (e: IOException) {
            throw IOException("Could not reach the SwapKit service: ${e.message.orEmpty().replace(token, "***").take(120)}")
        }
        val j = try { JSONObject(text) } catch (e: Exception) { throw IOException("SwapKit answered with something that is not JSON (HTTP $status)") }
        if (status !in 200..299) {
            val m = if (j.isNull("message")) "" else j.optString("message", "")
            throw IOException("SwapKit: " + m.ifBlank { "HTTP $status" }.take(200))
        }
        return j
    }
}

/** What is being sent: the network's own coin, or one of the two stablecoins. */
enum class SwapKitKind(val label: String) { NATIVE("coin"), USDC("USDC"), USDT("USDT") }

/**
 * The assets whose SwapKit and 1Click names were captured (2026-12-09 and 2026-12-12). Contracts are pinned in the exact (checksummed) spelling used
 * in those requests, because SwapKit's asset names may be case-sensitive; [Cctp.usdc] holds lower case. The 1Click ids are copied as captured, NOT
 * built from a pattern: Polygon's and BNB Chain's tokens end in ".omdep.near", the others in ".omft.near", and Bitcoin's native id is in another
 * format ("1cs_v1:btc:native:coin"). USDT: only BNB Chain USDT to Tron USDT was captured (Tron to BNB Chain had no route).
 */
object SwapKitAssets {
    private val prefix = mapOf(Chain.ETH to "ETH", Chain.BASE to "BASE", Chain.ARB to "ARB", Chain.POL to "POL", Chain.BNB to "BSC")
    private val contract = mapOf(
        Chain.ETH to "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48",
        Chain.BASE to "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913",
        Chain.ARB to "0xaf88d065e77c8cC2239327C5EDb3A432268e5831",
        Chain.POL to "0x3c499c542cEF5E3811e1192ce70d8cC03d5c3359",
        // Binance-Peg USD Coin: a Binance-bridged token, NOT Circle's native USDC; 18 decimals. Same address as EvmTokens.BNB.
        Chain.BNB to "0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d"
    )
    private val nep = mapOf(
        Chain.ETH to "nep141:eth-0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48.omft.near",
        Chain.BASE to "nep141:base-0x833589fcd6edb6e08f4c7c32d4f71b54bda02913.omft.near",
        Chain.ARB to "nep141:arb-0xaf88d065e77c8cc2239327c5edb3a432268e5831.omft.near",
        Chain.POL to "nep141:pol-0x3c499c542cef5e3811e1192ce70d8cc03d5c3359.omdep.near",
        Chain.BNB to "nep141:bnb-0x8ac76a51cc950d9822d68b83fe1ad97b32cd580d.omdep.near"
    )
    // USDT (captured: bnb-tron 10 USDT). BNB Chain's is Binance-Peg BSC-USD with 18 decimals; Tron's is the TRC-20 USDT with 6.
    private val usdtPrefix = mapOf(Chain.BNB to "BSC", Chain.TRX to "TRON")
    private val usdtContract = mapOf(Chain.BNB to "0x55d398326f99059fF775485246999027B3197955", Chain.TRX to "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t")
    private val usdtNep = mapOf(
        Chain.BNB to "nep141:bnb-0x55d398326f99059ff775485246999027b3197955.omdep.near",
        Chain.TRX to "nep141:tron-d28a265909efecdcee7c5028585214ea0b96f015.omft.near"
    )
    private val usdtSenders = listOf(Chain.BNB)
    // Native coins. Captured 2026-12-09 and 2026-12-13, each as a signed reply with a plain EVM transfer to the deposit address and empty data:
    // ETH to BTC, LTC, TRX, SOL and Base ETH; BNB to ETH, TRX and LTC; Base ETH to BTC; Arbitrum ETH to BTC; POL to ETH. The 1Click id of every coin was
    // seen in those replies. A coin is sent from an EVM network (the wallet can check that transaction) and received on any of the nine networks.
    // Bitcoin, Litecoin, Tron and Solana are never SENT through SwapKit: its transaction for them cannot be checked here (use the direct NEAR route).
    private val nativeAsset = mapOf(
        Chain.ETH to "ETH.ETH", Chain.BNB to "BSC.BNB", Chain.BASE to "BASE.ETH", Chain.ARB to "ARB.ETH", Chain.POL to "POL.POL",
        Chain.BTC to "BTC.BTC", Chain.LTC to "LTC.LTC", Chain.TRX to "TRON.TRX", Chain.SOL to "SOL.SOL"
    )
    private val nativeNep = mapOf(
        Chain.ETH to "nep141:eth.omft.near", Chain.BNB to "nep141:bnb.omdep.near", Chain.BASE to "nep141:base.omft.near",
        Chain.ARB to "nep141:arb.omft.near", Chain.POL to "nep141:pol.omdep.near",
        Chain.BTC to "1cs_v1:btc:native:coin", Chain.LTC to "nep141:ltc.omft.near", Chain.TRX to "nep141:tron.omft.near", Chain.SOL to "nep141:sol.omft.near"
    )
    private val nativeDecimals = mapOf(
        Chain.ETH to 18, Chain.BNB to 18, Chain.BASE to 18, Chain.ARB to 18, Chain.POL to 18,
        Chain.BTC to 8, Chain.LTC to 8, Chain.TRX to 6, Chain.SOL to 9
    )
    private val nativeSenders = listOf(Chain.ETH, Chain.BNB, Chain.BASE, Chain.ARB, Chain.POL)

    val chains: List<Chain> get() = prefix.keys.toList()
    val nativeReceivers: List<Chain> get() = nativeAsset.keys.toList()
    val usdtReceivers: List<Chain> get() = usdtContract.keys.toList()

    fun usdc(chain: Chain): String? = contract[chain]
    fun usdt(chain: Chain): String? = usdtContract[chain]

    /** The token's contract (or Tron address) for a stablecoin kind; null for the native coin. */
    fun token(chain: Chain, kind: SwapKitKind): String? = when (kind) { SwapKitKind.USDC -> usdc(chain); SwapKitKind.USDT -> usdt(chain); SwapKitKind.NATIVE -> null }

    fun asset(chain: Chain, kind: SwapKitKind): String? = when (kind) {
        SwapKitKind.NATIVE -> nativeAsset[chain]
        SwapKitKind.USDC -> usdc(chain)?.let { "${prefix[chain]}.USDC-$it" }
        SwapKitKind.USDT -> usdt(chain)?.let { "${usdtPrefix[chain]}.USDT-$it" }
    }
    fun asset(chain: Chain, native: Boolean = false): String? = asset(chain, if (native) SwapKitKind.NATIVE else SwapKitKind.USDC)

    fun nepId(chain: Chain, kind: SwapKitKind): String? = when (kind) { SwapKitKind.NATIVE -> nativeNep[chain]; SwapKitKind.USDC -> nep[chain]; SwapKitKind.USDT -> usdtNep[chain] }
    fun nepId(chain: Chain, native: Boolean = false): String? = nepId(chain, if (native) SwapKitKind.NATIVE else SwapKitKind.USDC)

    /** BNB Chain's USDC and USDT have 18 decimals (captured: 10 USDT = "10000000000000000000"); the other stablecoins 6; Bitcoin 8. */
    fun decimals(chain: Chain, kind: SwapKitKind): Int = when (kind) {
        SwapKitKind.NATIVE -> nativeDecimals[chain] ?: 18
        else -> if (chain == Chain.BNB) 18 else 6
    }
    fun decimals(chain: Chain, native: Boolean = false): Int = decimals(chain, if (native) SwapKitKind.NATIVE else SwapKitKind.USDC)

    fun involvesBridgedToken(a: Chain, b: Chain): Boolean = a == Chain.BNB || b == Chain.BNB

    fun canSend(chain: Chain, kind: SwapKitKind): Boolean = when (kind) {
        SwapKitKind.NATIVE -> chain in nativeSenders
        SwapKitKind.USDC -> usdc(chain) != null
        SwapKitKind.USDT -> chain in usdtSenders
    }
    fun canSend(chain: Chain, native: Boolean): Boolean = canSend(chain, if (native) SwapKitKind.NATIVE else SwapKitKind.USDC)

    fun canReceive(chain: Chain, kind: SwapKitKind): Boolean = when (kind) {
        SwapKitKind.NATIVE -> chain in nativeAsset
        SwapKitKind.USDC -> usdc(chain) != null
        SwapKitKind.USDT -> usdt(chain) != null
    }
    fun canReceive(chain: Chain, native: Boolean): Boolean = canReceive(chain, if (native) SwapKitKind.NATIVE else SwapKitKind.USDC)

    /** Addresses on EVM, Bitcoin and Litecoin networks are compared without regard to capitals; Tron and Solana addresses are case-sensitive Base58 and must match exactly. */
    fun sameAddress(chain: Chain, a: String, b: String): Boolean =
        a.isNotEmpty() && if (chain == Chain.TRX || chain == Chain.SOL) a == b else a.equals(b, ignoreCase = true)
}

class SwapKitPlan(
    val from: Chain, val dest: Chain, val amountIn: BigInteger, val amountOut: BigInteger, val minOut: BigInteger,
    val recipient: String, val refundTo: String, val routeId: String, val quotedAtSec: Long, val etaSec: Long,
    /** true: the native coin of [from] is sent to the native coin of [dest]; false: a stablecoin to the same stablecoin. */
    val native: Boolean = false,
    /** with [native] false: true = USDT, false = USDC. */
    val usdt: Boolean = false
) {
    val kind: SwapKitKind get() = if (native) SwapKitKind.NATIVE else if (usdt) SwapKitKind.USDT else SwapKitKind.USDC
}

object SwapKitGuard {
    const val MAX_USD = NearGuard.MAX_USD
    const val TRANSFER = "0xa9059cbb"
    /** SwapKit's own fee was 1 bps in the capture; anything above this is refused. */
    const val MAX_FEE_BPS = 10

    class Route(val routeId: String, val amountOut: BigInteger, val minOut: BigInteger, val etaSec: Long)

    private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")
    private fun amt(s: String, dec: Int): BigInteger? = runCatching { BigDecimal(s).movePointRight(dec).toBigIntegerExact() }.getOrNull()
    private fun same(a: String, b: String) = a.isNotEmpty() && a.equals(b, ignoreCase = true)

    private fun onlyNear(j: JSONObject): Boolean {
        val p = j.optJSONArray("providers") ?: return false
        return p.length() == 1 && p.optString(0) == "NEAR"
    }

    private fun kindOf(native: Boolean, usdt: Boolean) = if (native) SwapKitKind.NATIVE else if (usdt) SwapKitKind.USDT else SwapKitKind.USDC

    /** The route if it is a NEAR-only, plain-transfer route for exactly this pair and amount with a sane minimum; otherwise null. */
    fun parseRoute(r: JSONObject, from: Chain, dest: Chain, amountIn: BigInteger, native: Boolean = false, usdt: Boolean = false): Route? =
        examine(r, from, dest, amountIn, kindOf(native, usdt)).first

    /** Why [parseRoute] refuses this route (short, safe to show), or null if it accepts it. */
    fun rejectReason(r: JSONObject, from: Chain, dest: Chain, amountIn: BigInteger, native: Boolean = false, usdt: Boolean = false): String? =
        examine(r, from, dest, amountIn, kindOf(native, usdt)).second

    fun providerNames(r: JSONObject): String {
        val p = r.optJSONArray("providers") ?: return "unknown"
        return (0 until p.length()).joinToString("+") { p.optString(it) }.ifBlank { "unknown" }.take(40)
    }

    private fun examine(r: JSONObject, from: Chain, dest: Chain, amountIn: BigInteger, kind: SwapKitKind): Pair<Route?, String?> {
        fun no(why: String): Pair<Route?, String?> = null to why
        if (!onlyNear(r)) return no("not a NEAR-only route")
        val legs = r.optJSONArray("legs") ?: return no("no legs")
        if (legs.length() != 1 || legs.optJSONObject(0)?.optString("provider") != "NEAR") return no("more than one leg")
        if (!same(r.str("sellAsset"), SwapKitAssets.asset(from, kind) ?: return no("unsupported sell asset"))) return no("different sell asset")
        if (!same(r.str("buyAsset"), SwapKitAssets.asset(dest, kind) ?: return no("unsupported buy asset"))) return no("different buy asset")
        if (amt(r.str("sellAmount"), SwapKitAssets.decimals(from, kind)) != amountIn) return no("different sell amount")
        val out = amt(r.str("expectedBuyAmount"), SwapKitAssets.decimals(dest, kind)) ?: return no("unreadable output amount")
        val min = amt(r.str("expectedBuyAmountMaxSlippage"), SwapKitAssets.decimals(dest, kind)) ?: return no("unreadable minimum")
        if (out.signum() <= 0 || min.signum() <= 0 || min > out) return no("inconsistent output")
        if (min.multiply(BigInteger.valueOf(100)) < out.multiply(BigInteger.valueOf(95))) return no("minimum too far below output")
        if (r.str("txHint") != "simpleTransfer") return no("not a plain transfer")
        if ((r.optJSONArray("warnings")?.length() ?: 0) != 0) return no("has warnings")
        val id = r.str("routeId")
        if (id.isBlank()) return no("no route id")
        return Route(id, out, min, r.optJSONObject("estimatedTime")?.optDouble("total", 0.0)?.toLong() ?: 0L) to null
    }

    /** The output and minimum the service now stands behind, read from a /v3/swap reply (they can differ from the first quote, e.g. by a Tron withdrawal fee). */
    fun refreshed(j: JSONObject, from: Chain, dest: Chain, kind: SwapKitKind): Pair<BigInteger, BigInteger>? {
        val out = amt(j.str("expectedBuyAmount"), SwapKitAssets.decimals(dest, kind)) ?: return null
        val min = amt(j.str("expectedBuyAmountMaxSlippage"), SwapKitAssets.decimals(dest, kind)) ?: return null
        return if (out.signum() > 0 && min.signum() > 0) out to min else null
    }

    /** Null if the /v3/swap reply may be used, otherwise the reason it may not. Every comparison below is against a real captured reply. */
    fun checkSwap(j: JSONObject, p: SwapKitPlan, user: String, nowSec: Long, validDeposit: (String) -> Boolean): String? {
        val kind = p.kind
        val native = kind == SwapKitKind.NATIVE
        val contract: String? = SwapKitAssets.token(p.from, kind)
        if (!native && contract == null) return "This pair is not supported"
        val label = kind.label
        val raw = p.amountIn.toString()
        val df = SwapKitAssets.decimals(p.from, kind)
        val dt = SwapKitAssets.decimals(p.dest, kind)
        if (j.str("routeId") != p.routeId) return "SwapKit answered for a different route"
        if (j.str("txType") != "EVM") return "SwapKit's transaction is not a plain EVM transaction"
        if (!onlyNear(j)) return "SwapKit's route is not a NEAR-only route"
        if (!same(j.str("sellAsset"), SwapKitAssets.asset(p.from, kind) ?: "") || !same(j.str("buyAsset"), SwapKitAssets.asset(p.dest, kind) ?: "")) return "SwapKit's reply is for different assets than you asked for"
        if (amt(j.str("sellAmount"), df) != p.amountIn) return "SwapKit's reply is for a different amount than you asked for"
        if (!SwapKitAssets.sameAddress(p.from, j.str("sourceAddress"), user)) return "SwapKit's reply names a different sender than your address"
        if (!SwapKitAssets.sameAddress(p.dest, j.str("destinationAddress"), p.recipient)) return "SwapKit's reply would pay a different address than yours"
        val out = amt(j.str("expectedBuyAmount"), dt) ?: return "SwapKit's reply has no usable output amount"
        val min = amt(j.str("expectedBuyAmountMaxSlippage"), dt) ?: return "SwapKit's reply has no usable minimum"
        if (out.signum() <= 0 || min.signum() <= 0 || min > out) return "SwapKit's quoted output is inconsistent"
        if (min.multiply(BigInteger.valueOf(100)) < out.multiply(BigInteger.valueOf(95))) return "SwapKit's minimum is too far below its quoted output"
        if (out.multiply(BigInteger.valueOf(1000)) < p.amountOut.multiply(BigInteger.valueOf(985))) return "The price moved against you since the quote. Nothing was sent. Get a new quote."

        val deposit = j.str("targetAddress")
        if (!same(deposit, j.str("inboundAddress"))) return "SwapKit names two different deposit addresses"
        if (!validDeposit(deposit)) return "The deposit address is not a valid address on ${p.from.label}"
        if (same(deposit, user)) return "The deposit address is your own address, which makes no sense for a swap"
        if (contract != null && same(deposit, contract)) return "The deposit address is the token's own contract, which would lose the funds"
        if (SwapKitAssets.sameAddress(p.dest, deposit, p.recipient)) return "The deposit address is your destination address, which makes no sense for a swap"

        val tx = j.optJSONObject("tx") ?: return "SwapKit returned no transaction to check"
        val value = runCatching { BigInteger(tx.str("value").removePrefix("0x").ifEmpty { "0" }, 16) }.getOrNull() ?: return "SwapKit's transaction value is unreadable"
        if (!same(tx.str("from"), user)) return "SwapKit's transaction is from a different address than yours"
        if (native) {
            // a plain coin transfer: to the deposit address, exactly the amount asked for, no data
            if (!same(tx.str("to"), deposit)) return "SwapKit's transaction does not go to the deposit address"
            if (value != p.amountIn) return "SwapKit's transaction sends a different amount than you asked for"
            val d = tx.str("data")
            if (d != "" && d != "0x") return "SwapKit's transaction carries extra data"
        } else {
            if (!same(tx.str("to"), contract!!)) return "SwapKit's transaction does not go to the ${p.from.label} $label contract"
            if (value.signum() != 0) return "SwapKit's transaction would also send ${p.from.symbol}"
            val data = tx.str("data").lowercase()
            if (data.length != 138 || !data.startsWith(TRANSFER) || !data.drop(2).all { it in '0'..'9' || it in 'a'..'f' }) return "SwapKit's transaction is not a plain $label transfer"
            if (data.substring(10, 34) != "0".repeat(24)) return "SwapKit's transaction has a malformed recipient"
            if (!same("0x" + data.substring(34, 74), deposit)) return "SwapKit's transaction pays an address other than the deposit address"
            if (BigInteger(data.substring(74, 138), 16) != p.amountIn) return "SwapKit's transaction sends a different amount than you asked for"
        }

        val nsq = j.optJSONObject("meta")?.optJSONObject("nearSignedQuote") ?: return "SwapKit's reply has no NEAR quote to check"
        val rq = nsq.optJSONObject("quoteRequest") ?: return "SwapKit's NEAR quote has no request to check"
        val q = nsq.optJSONObject("quote") ?: return "SwapKit's NEAR quote has no quote to check"
        if (rq.optBoolean("dry", false)) return "SwapKit's NEAR quote is only a preview"
        if (rq.str("swapType") != "EXACT_INPUT" || rq.str("depositType") != "ORIGIN_CHAIN" || rq.str("refundType") != "ORIGIN_CHAIN" || rq.str("recipientType") != "DESTINATION_CHAIN") return "SwapKit's NEAR quote has an unexpected shape"
        if (rq.str("originAsset") != SwapKitAssets.nepId(p.from, kind) || rq.str("destinationAsset") != SwapKitAssets.nepId(p.dest, kind)) return "SwapKit's NEAR quote is for different assets"
        if (rq.str("amount") != raw || q.str("amountIn") != raw) return "SwapKit's NEAR quote is for a different amount"
        if (!SwapKitAssets.sameAddress(p.dest, rq.str("recipient"), p.recipient)) return "SwapKit's NEAR quote would pay a different address than yours"
        if (!SwapKitAssets.sameAddress(p.from, rq.str("refundTo"), user)) return "SwapKit's NEAR quote would refund to a different address than yours"
        if (!same(q.str("depositAddress"), deposit)) return "SwapKit's NEAR quote names a different deposit address"
        val nout = q.str("amountOut").toBigIntegerOrNull() ?: return "SwapKit's NEAR quote has no usable output"
        if (nout != out) return "SwapKit's NEAR quote and route disagree on the output"
        val nmin = q.str("minAmountOut").toBigIntegerOrNull() ?: return "SwapKit's NEAR quote has no usable minimum"
        if (nmin.signum() <= 0 || nmin > out || nmin.multiply(BigInteger.valueOf(100)) < out.multiply(BigInteger.valueOf(95))) return "SwapKit's NEAR minimum is inconsistent"
        val fees = rq.optJSONArray("appFees")
        var bps = 0
        if (fees != null) for (i in 0 until fees.length()) bps += fees.optJSONObject(i)?.optInt("fee", 0) ?: 0
        if (bps > MAX_FEE_BPS) return "SwapKit's fees are higher than expected"
        val deadline = runCatching { Instant.parse(rq.str("deadline")).epochSecond }.getOrNull() ?: return "SwapKit's NEAR quote has no deadline"
        if (deadline - nowSec < NearGuard.MIN_DEADLINE_SECONDS) return "The quote is about to expire. Get a new one."
        val usd = q.str("amountInUsd").toDoubleOrNull()
        if (usd != null && usd > MAX_USD * 1.2) return "This route is limited to about \$${MAX_USD.toInt()} per swap"
        // the service's own dollar figures: a much lower payout than the amount sent is refused (the app also checks this at its own prices)
        val outUsd = q.str("amountOutUsd").toDoubleOrNull()
        if (usd != null && outUsd != null && usd > 0 && (1.0 - outUsd / usd) * 100.0 > NearGuard.MAX_LOSS_PERCENT + 1e-6) {
            return "By the service's own figures this route would pay much less than you send. Nothing was sent."
        }
        return null
    }
}

class SwapKitRoute(
    private val client: SwapKitProxyClient = SwapKitProxyClient(),
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    val isConfigured: Boolean get() = client.isConfigured
    fun problem(): String? = client.problem()

    /** USDC-to-USDC destinations. */
    fun destinationsFrom(chain: Chain): List<Chain> =
        if (SwapKitAssets.canSend(chain, false)) SwapKitAssets.chains.filter { it != chain } else emptyList()

    /** Native-coin-to-native-coin destinations (an EVM network's coin can be sent; all nine networks can receive). */
    fun nativeDestinationsFrom(chain: Chain): List<Chain> =
        if (SwapKitAssets.canSend(chain, true)) SwapKitAssets.nativeReceivers.filter { it != chain } else emptyList()

    /** USDT destinations (captured: BNB Chain USDT to Tron USDT only). */
    fun usdtDestinationsFrom(chain: Chain): List<Chain> =
        if (SwapKitAssets.canSend(chain, SwapKitKind.USDT)) SwapKitAssets.usdtReceivers.filter { it != chain } else emptyList()

    fun supports(from: Chain, native: Boolean, dest: Chain, usdt: Boolean = false): Boolean =
        supports(from, if (native) SwapKitKind.NATIVE else if (usdt) SwapKitKind.USDT else SwapKitKind.USDC, dest)

    fun supports(from: Chain, kind: SwapKitKind, dest: Chain): Boolean =
        from != dest && SwapKitAssets.canSend(from, kind) && SwapKitAssets.canReceive(dest, kind)

    fun plan(from: Chain, dest: Chain, user: String, destAddress: String, amountIn: BigInteger, native: Boolean = false, usdt: Boolean = false): SwapKitPlan {
        val kind = if (native) SwapKitKind.NATIVE else if (usdt) SwapKitKind.USDT else SwapKitKind.USDC
        require(supports(from, kind, dest)) { "${from.label} can't be swapped to ${dest.label} through SwapKit" }
        val body = JSONObject()
            .put("sellAsset", SwapKitAssets.asset(from, kind)).put("buyAsset", SwapKitAssets.asset(dest, kind))
            .put("sellAmount", BigDecimal(amountIn).movePointLeft(SwapKitAssets.decimals(from, kind)).stripTrailingZeros().toPlainString())
            .put("sourceAddress", user).put("destinationAddress", destAddress).put("slippage", 1)
        val resp = try { client.post("/v3/quote", body) } catch (e: IOException) { throw IllegalStateException(e.message ?: "SwapKit did not answer") }
        val routes = resp.optJSONArray("routes")
            ?: throw IllegalStateException("SwapKit: " + (if (resp.isNull("message")) "" else resp.optString("message", "")).ifBlank { "no routes returned" }.take(200))
        var best: SwapKitGuard.Route? = null
        val seen = mutableListOf<String>()
        for (i in 0 until routes.length()) {
            val obj = routes.optJSONObject(i) ?: continue
            val r = SwapKitGuard.parseRoute(obj, from, dest, amountIn, native, usdt)
            if (r == null) { seen += SwapKitGuard.providerNames(obj) + ": " + SwapKitGuard.rejectReason(obj, from, dest, amountIn, native, usdt); continue }
            if (best == null || r.amountOut > best.amountOut) best = r
        }
        val b = best ?: throw IllegalStateException(
            "SwapKit has no route this wallet can verify: only NEAR routes are accepted, and none was offered for this amount. " +
                "Very small amounts are often not served, so try a larger one. " +
                (if (seen.isEmpty()) "SwapKit returned no routes." else "SwapKit returned: " + seen.joinToString("; ").take(300))
        )
        return SwapKitPlan(from, dest, amountIn, b.amountOut, b.minOut, destAddress, user, b.routeId, clockSec(), b.etaSec, native, usdt)
    }

    /**
     * Asks the service for the live route now and returns the plan with the figures it stands behind, plus the checked deposit address. They can
     * differ from the first quote (captured: a Tron withdrawal fee turned 9.27 into 8.80 USDT), and the person should see the real ones. Every
     * check of [SwapKitGuard.checkSwap] applies to that reply. Builds and sends nothing.
     */
    fun refine(plan: SwapKitPlan, isValid: (String) -> Boolean): Pair<SwapKitPlan, String> {
        val body = JSONObject().put("routeId", plan.routeId).put("sourceAddress", plan.refundTo).put("destinationAddress", plan.recipient)
            .put("disableBalanceCheck", true).put("includeAttestation", true)
        val resp = try { client.post("/v3/swap", body) } catch (e: IOException) { throw IllegalStateException(e.message ?: "SwapKit did not answer") }
        val (out, min) = SwapKitGuard.refreshed(resp, plan.from, plan.dest, plan.kind) ?: throw IllegalStateException("SwapKit's reply has no usable output amount")
        val refined = SwapKitPlan(plan.from, plan.dest, plan.amountIn, out, min, plan.recipient, plan.refundTo, plan.routeId, clockSec(), plan.etaSec, plan.native, plan.usdt)
        SwapKitGuard.checkSwap(resp, refined, plan.refundTo, clockSec(), isValid)?.let { throw IllegalStateException(it) }
        return refined to resp.optString("targetAddress")
    }

    /** Asks for the live route and returns the checked deposit address. Builds and sends nothing. */
    fun prepareDeposit(plan: SwapKitPlan, isValid: (String) -> Boolean): String {
        check(clockSec() - plan.quotedAtSec < 600) { "The quote is too old. Get a new one." }
        // includeAttestation is what makes the reply carry NEAR's signed quote (captured 2026-12-09); without it the guard has nothing to check and refuses
        val body = JSONObject().put("routeId", plan.routeId).put("sourceAddress", plan.refundTo).put("destinationAddress", plan.recipient)
            .put("disableBalanceCheck", true).put("includeAttestation", true)
        val resp = try { client.post("/v3/swap", body) } catch (e: IOException) { throw IllegalStateException(e.message ?: "SwapKit did not answer") }
        SwapKitGuard.checkSwap(resp, plan, plan.refundTo, clockSec(), isValid)?.let { throw IllegalStateException(it) }
        return resp.optString("targetAddress")
    }

    suspend fun quote(p: ChainProvider, userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        withContext(Dispatchers.IO) {
            val kind = when {
                from.id == null -> SwapKitKind.NATIVE
                SwapKitAssets.usdc(p.chain)?.equals(from.id, ignoreCase = true) == true -> SwapKitKind.USDC
                SwapKitAssets.usdt(p.chain)?.equals(from.id, ignoreCase = true) == true -> SwapKitKind.USDT
                else -> throw IllegalArgumentException("Only the USDC or USDT on this list, or the native coin, can be sent through SwapKit")
            }
            require(supports(p.chain, kind, dest)) { "${p.chain.label} can't be swapped to ${dest.label} through SwapKit" }
            val dec = SwapKitAssets.decimals(p.chain, kind)
            val raw = try { amount.movePointRight(dec).toBigIntegerExact() } catch (e: ArithmeticException) { throw IllegalArgumentException("At most $dec decimal places are allowed") }
            require(raw.signum() > 0) { "Invalid amount" }
            val first = plan(p.chain, dest, userAddress, destAddress, raw, kind == SwapKitKind.NATIVE, kind == SwapKitKind.USDT)
            // the figures shown are the ones the service stands behind now, not the first estimate
            val plan = refine(first, p::isValidAddress).first
            val fee = runCatching {
                if (kind == SwapKitKind.NATIVE) p.estimateFee(userAddress, userAddress, amount)
                else p.estimateTokenFee(userAddress, TokenBalance(from.id!!, from.symbol, BigDecimal.ZERO, from.decimals), userAddress, amount)
            }.getOrNull() ?: BigDecimal.ZERO
            toBridgeQuote(plan, if (kind == SwapKitKind.NATIVE) SwapAsset(null, p.chain.symbol, dec) else SwapAsset(from.id, kind.label, dec), fee)
        }

    fun toBridgeQuote(plan: SwapKitPlan, from: SwapAsset, networkFee: BigDecimal): BridgeQuote {
        val kind = plan.kind
        val native = kind == SwapKitKind.NATIVE
        val df = SwapKitAssets.decimals(plan.from, kind)
        val dt = SwapKitAssets.decimals(plan.dest, kind)
        // Stablecoin to the same stablecoin: the fee is the difference, shown in the sent token's units (the payout may have other decimals).
        // Coin to coin the two sides are different assets, so no fee figure is invented; the rate is the service's.
        val feeRaw = if (native) BigInteger.ZERO
        else plan.amountIn.subtract(BigDecimal(plan.amountOut).movePointLeft(dt).movePointRight(df).toBigInteger()).max(BigInteger.ZERO)
        val bridged = when {
            native -> ""
            kind == SwapKitKind.USDC && SwapKitAssets.involvesBridgedToken(plan.from, plan.dest) ->
                "BNB Chain's USDC is a Binance-bridged token (Binance-Peg), not Circle's native USDC: this route also relies on Binance's peg. "
            kind == SwapKitKind.USDT && plan.from == Chain.BNB ->
                "BNB Chain's USDT is a Binance-bridged token (Binance-Peg), not Tether's own: this route also relies on Binance's peg. "
            else -> ""
        }
        val what = if (native) plan.from.symbol else kind.label
        return BridgeQuote(
            chain = plan.from, destChain = plan.dest, from = from, amountInRaw = plan.amountIn, amountOutRaw = plan.amountOut,
            feeRaw = feeRaw, decimals = df, outSymbol = if (native) plan.dest.symbol else kind.label, etaSeconds = plan.etaSec,
            needsApproval = false, networkFeeRaw = networkFee.movePointRight(18).toBigInteger(), networkFeeSymbol = plan.from.symbol, networkFeeDecimals = 18,
            payload = plan, destAddress = plan.recipient, outDecimals = dt, minOutRaw = plan.minOut,
            note = "Third-party route through SwapKit, which here means NEAR Intents: UNLIKE the other routes this trusts ONE service for the deposit address. " +
                "Your $what is sent to a one-time deposit address and the service pays out to YOUR address (it refunds to your address if the swap fails). " +
                "The wallet ${if (native) "sends a plain coin transfer and" else "builds the transfer itself and"} checks that SwapKit's reply names your addresses, the amount" +
                "${if (native) "" else " and the ${kind.label} contract"}, but it cannot verify the deposit address independently. $bridged" +
                "Capped at \$${SwapKitGuard.MAX_USD.toInt()} per swap. This cannot be undone."
        )
    }

    suspend fun execute(p: ChainProvider, seed: ByteArray, quote: BridgeQuote): SwapResult = withContext(Dispatchers.IO) {
        val plan = quote.payload as? SwapKitPlan ?: throw IllegalStateException("Not a SwapKit quote")
        check(plan.from == p.chain && quote.chain == p.chain) { "Quote is for another network" }
        val deposit = prepareDeposit(plan, p::isValidAddress)
        val dec = SwapKitAssets.decimals(plan.from, plan.kind)
        val amount = BigDecimal(plan.amountIn).movePointLeft(dec)
        // the wallet builds the transfer itself: its calldata (or plain value) is exactly what was checked above
        val txid = if (plan.native) p.send(seed, deposit, amount) else {
            val token = SwapKitAssets.token(plan.from, plan.kind) ?: throw IllegalStateException("This pair is not supported")
            p.sendToken(seed, TokenBalance(token, plan.kind.label, BigDecimal.ZERO, dec), deposit, amount)
        }
        SwapResult(emptyList(), txid)
    }

    suspend fun dryRun(p: ChainProvider, userAddress: String, quote: BridgeQuote): String = withContext(Dispatchers.IO) {
        val old = quote.payload as? SwapKitPlan ?: throw IllegalStateException("Not a SwapKit quote")
        check(old.from == p.chain && quote.chain == p.chain) { "Quote is for another network" }
        val first = plan(p.chain, old.dest, userAddress, old.recipient, old.amountIn, old.native, old.usdt)
        val (plan, deposit) = refine(first, p::isValidAddress)
        val kind = plan.kind
        val n = kind == SwapKitKind.NATIVE
        val df = SwapKitAssets.decimals(plan.from, kind)
        val dt = SwapKitAssets.decimals(plan.dest, kind)
        val inSym = if (n) plan.from.symbol else kind.label
        val outSym = if (n) plan.dest.symbol else kind.label
        fun amtIn(v: BigInteger) = BigDecimal(v).movePointLeft(df).stripTrailingZeros().toPlainString()
        fun amtOut(v: BigInteger) = BigDecimal(v).movePointLeft(dt).stripTrailingZeros().toPlainString()
        "SWAPKIT DRY RUN, nothing was signed or sent. A deposit address was requested from SwapKit (that sends no funds).\n\n" +
            "Checks passed just now:\n" +
            "- the route is NEAR-only and a plain transfer; the minimum is within 5% of the output\n" +
            (if (n) "- SwapKit's transaction goes to the deposit address, from your address, with exactly ${amtIn(plan.amountIn)} $inSym and no data\n"
            else "- SwapKit's transaction goes to the ${plan.from.label} ${kind.label} contract, from your address, value 0\n" +
                "- its calldata is transfer(deposit address, ${amtIn(plan.amountIn)} ${kind.label}) and nothing else\n") +
            "- the NEAR quote names your destination address and your refund address\n" +
            "- capped at \$${SwapKitGuard.MAX_USD.toInt()} per swap\n\n" +
            "Send: ${amtIn(plan.amountIn)} $inSym (${if (n) "a plain coin transfer" else "a token transfer the wallet builds itself"}) to $deposit\n" +
            "Your ${plan.dest.label} address: ${plan.recipient}\n" +
            "Refund address (if it fails): ${plan.refundTo}\n" +
            "Expected output: ${amtOut(plan.amountOut)} $outSym, minimum ${amtOut(plan.minOut)} $outSym (the service's live figures, which can be lower than its first estimate)\n" +
            "Estimated time: about ${plan.etaSec} s\n\n" +
            "TRUST: one service holds the deposit address (SwapKit here means NEAR Intents). The wallet cannot verify that address independently."
    }
}
