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
 * provider is NEAR Intents (1Click) and only for native USDC between Ethereum, Base, Arbitrum and Polygon, because those are the replies that were
 * actually captured (2026-12-09). Everything else SwapKit offers (FLASHNET, Chainflip, Mayan ...) is a deposit address or contract
 * call whose destination and output cannot be read from the transaction, so it is never signed.
 *
 * Trust, stated plainly: this is the same single service as [NearIntentsRoute] (SwapKit's NEAR route is 1Click behind SwapKit, with
 * an extra fee of about 1 bps), plus SwapKit and our proxy in the path. It adds nothing that CCTP or Across do not already do for
 * Base <-> Arbitrum USDC. The wallet builds the USDC transfer itself; SwapKit's transaction is only used to cross-check.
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

/**
 * Native USDC on the four networks whose SwapKit and 1Click asset names were captured (2026-12-09): Base and Arbitrum in the USDC
 * swap reply, Ethereum, Polygon and BNB Chain in later replies with the signed NEAR quote. The contracts are pinned here in the exact
 * (checksummed) spelling used in those requests, because SwapKit's asset names may be case-sensitive; [Cctp.usdc] holds lower case.
 * The 1Click ids are copied as captured, NOT built from a pattern: Polygon's ends in ".omdep.near", the others in ".omft.near".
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
    val chains: List<Chain> get() = prefix.keys.toList()
    fun usdc(chain: Chain): String? = contract[chain]
    /** BNB Chain's USDC has 18 decimals (captured: 10 USDC = "10000000000000000000"); the others have 6. */
    fun decimals(chain: Chain): Int = if (chain == Chain.BNB) 18 else 6
    fun involvesBridgedToken(a: Chain, b: Chain): Boolean = a == Chain.BNB || b == Chain.BNB
    fun asset(chain: Chain): String? = usdc(chain)?.let { "${prefix[chain]}.USDC-$it" }
    fun nepId(chain: Chain): String? = nep[chain]
}

class SwapKitPlan(
    val from: Chain, val dest: Chain, val amountIn: BigInteger, val amountOut: BigInteger, val minOut: BigInteger,
    val recipient: String, val refundTo: String, val routeId: String, val quotedAtSec: Long, val etaSec: Long
)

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

    /** The route if it is a NEAR-only, plain-transfer route for exactly this pair and amount with a sane minimum; otherwise null. */
    fun parseRoute(r: JSONObject, from: Chain, dest: Chain, amountIn: BigInteger): Route? {
        if (!onlyNear(r)) return null
        val legs = r.optJSONArray("legs") ?: return null
        if (legs.length() != 1 || legs.optJSONObject(0)?.optString("provider") != "NEAR") return null
        if (!same(r.str("sellAsset"), SwapKitAssets.asset(from) ?: return null)) return null
        if (!same(r.str("buyAsset"), SwapKitAssets.asset(dest) ?: return null)) return null
        if (amt(r.str("sellAmount"), SwapKitAssets.decimals(from)) != amountIn) return null
        val out = amt(r.str("expectedBuyAmount"), SwapKitAssets.decimals(dest)) ?: return null
        val min = amt(r.str("expectedBuyAmountMaxSlippage"), SwapKitAssets.decimals(dest)) ?: return null
        if (out.signum() <= 0 || min.signum() <= 0 || min > out) return null
        if (min.multiply(BigInteger.valueOf(100)) < out.multiply(BigInteger.valueOf(95))) return null
        if (r.str("txHint") != "simpleTransfer") return null
        if ((r.optJSONArray("warnings")?.length() ?: 0) != 0) return null
        val id = r.str("routeId")
        if (id.isBlank()) return null
        return Route(id, out, min, r.optJSONObject("estimatedTime")?.optDouble("total", 0.0)?.toLong() ?: 0L)
    }

    /** Null if the /v3/swap reply may be used, otherwise the reason it may not. Every comparison below is against a real captured reply. */
    fun checkSwap(j: JSONObject, p: SwapKitPlan, user: String, nowSec: Long, validDeposit: (String) -> Boolean): String? {
        val contract = SwapKitAssets.usdc(p.from) ?: return "This pair is not supported"
        val raw = p.amountIn.toString()
        val df = SwapKitAssets.decimals(p.from)
        val dt = SwapKitAssets.decimals(p.dest)
        if (j.str("routeId") != p.routeId) return "SwapKit answered for a different route"
        if (j.str("txType") != "EVM") return "SwapKit's transaction is not a plain EVM transaction"
        if (!onlyNear(j)) return "SwapKit's route is not a NEAR-only route"
        if (!same(j.str("sellAsset"), SwapKitAssets.asset(p.from)!!) || !same(j.str("buyAsset"), SwapKitAssets.asset(p.dest)!!)) return "SwapKit's reply is for different assets than you asked for"
        if (amt(j.str("sellAmount"), df) != p.amountIn) return "SwapKit's reply is for a different amount than you asked for"
        if (!same(j.str("sourceAddress"), user)) return "SwapKit's reply names a different sender than your address"
        if (!same(j.str("destinationAddress"), p.recipient)) return "SwapKit's reply would pay a different address than yours"
        val out = amt(j.str("expectedBuyAmount"), dt) ?: return "SwapKit's reply has no usable output amount"
        val min = amt(j.str("expectedBuyAmountMaxSlippage"), dt) ?: return "SwapKit's reply has no usable minimum"
        if (out.signum() <= 0 || min.signum() <= 0 || min > out) return "SwapKit's quoted output is inconsistent"
        if (min.multiply(BigInteger.valueOf(100)) < out.multiply(BigInteger.valueOf(95))) return "SwapKit's minimum is too far below its quoted output"
        if (out.multiply(BigInteger.valueOf(1000)) < p.amountOut.multiply(BigInteger.valueOf(985))) return "The price moved against you since the quote. Nothing was sent. Get a new quote."

        val deposit = j.str("targetAddress")
        if (!same(deposit, j.str("inboundAddress"))) return "SwapKit names two different deposit addresses"
        if (!validDeposit(deposit)) return "The deposit address is not a valid address on ${p.from.label}"
        if (same(deposit, user)) return "The deposit address is your own address, which makes no sense for a swap"
        if (same(deposit, contract)) return "The deposit address is the token's own contract, which would lose the funds"
        if (same(deposit, p.recipient)) return "The deposit address is your destination address, which makes no sense for a swap"

        val tx = j.optJSONObject("tx") ?: return "SwapKit returned no transaction to check"
        if (!same(tx.str("to"), contract)) return "SwapKit's transaction does not go to the ${p.from.label} USDC contract"
        if (!same(tx.str("from"), user)) return "SwapKit's transaction is from a different address than yours"
        val value = runCatching { BigInteger(tx.str("value").removePrefix("0x").ifEmpty { "0" }, 16) }.getOrNull() ?: return "SwapKit's transaction value is unreadable"
        if (value.signum() != 0) return "SwapKit's transaction would also send ${p.from.symbol}"
        val data = tx.str("data").lowercase()
        if (data.length != 138 || !data.startsWith(TRANSFER) || !data.drop(2).all { it in '0'..'9' || it in 'a'..'f' }) return "SwapKit's transaction is not a plain USDC transfer"
        if (data.substring(10, 34) != "0".repeat(24)) return "SwapKit's transaction has a malformed recipient"
        if (!same("0x" + data.substring(34, 74), deposit)) return "SwapKit's transaction pays an address other than the deposit address"
        if (BigInteger(data.substring(74, 138), 16) != p.amountIn) return "SwapKit's transaction sends a different amount than you asked for"

        val nsq = j.optJSONObject("meta")?.optJSONObject("nearSignedQuote") ?: return "SwapKit's reply has no NEAR quote to check"
        val rq = nsq.optJSONObject("quoteRequest") ?: return "SwapKit's NEAR quote has no request to check"
        val q = nsq.optJSONObject("quote") ?: return "SwapKit's NEAR quote has no quote to check"
        if (rq.optBoolean("dry", false)) return "SwapKit's NEAR quote is only a preview"
        if (rq.str("swapType") != "EXACT_INPUT" || rq.str("depositType") != "ORIGIN_CHAIN" || rq.str("refundType") != "ORIGIN_CHAIN" || rq.str("recipientType") != "DESTINATION_CHAIN") return "SwapKit's NEAR quote has an unexpected shape"
        if (rq.str("originAsset") != SwapKitAssets.nepId(p.from) || rq.str("destinationAsset") != SwapKitAssets.nepId(p.dest)) return "SwapKit's NEAR quote is for different assets"
        if (rq.str("amount") != raw || q.str("amountIn") != raw) return "SwapKit's NEAR quote is for a different amount"
        if (!same(rq.str("recipient"), p.recipient)) return "SwapKit's NEAR quote would pay a different address than yours"
        if (!same(rq.str("refundTo"), user)) return "SwapKit's NEAR quote would refund to a different address than yours"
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
        return null
    }
}

class SwapKitRoute(
    private val client: SwapKitProxyClient = SwapKitProxyClient(),
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    val isConfigured: Boolean get() = client.isConfigured
    fun problem(): String? = client.problem()

    fun destinationsFrom(chain: Chain): List<Chain> =
        if (SwapKitAssets.usdc(chain) != null) SwapKitAssets.chains.filter { it != chain } else emptyList()

    fun plan(from: Chain, dest: Chain, user: String, destAddress: String, amountIn: BigInteger): SwapKitPlan {
        require(dest in destinationsFrom(from)) { "${from.label} can't be swapped to ${dest.label} through SwapKit" }
        val body = JSONObject()
            .put("sellAsset", SwapKitAssets.asset(from)).put("buyAsset", SwapKitAssets.asset(dest))
            .put("sellAmount", BigDecimal(amountIn).movePointLeft(SwapKitAssets.decimals(from)).stripTrailingZeros().toPlainString())
            .put("sourceAddress", user).put("destinationAddress", destAddress).put("slippage", 1)
        val resp = try { client.post("/v3/quote", body) } catch (e: IOException) { throw IllegalStateException(e.message ?: "SwapKit did not answer") }
        val routes = resp.optJSONArray("routes")
            ?: throw IllegalStateException("SwapKit: " + (if (resp.isNull("message")) "" else resp.optString("message", "")).ifBlank { "no routes returned" }.take(200))
        var best: SwapKitGuard.Route? = null
        for (i in 0 until routes.length()) {
            val r = routes.optJSONObject(i)?.let { SwapKitGuard.parseRoute(it, from, dest, amountIn) } ?: continue
            if (best == null || r.amountOut > best.amountOut) best = r
        }
        val b = best ?: throw IllegalStateException("SwapKit has no route this wallet can verify: only NEAR routes are accepted, and none was offered for this amount. Very small amounts are often not served, so try a larger one.")
        return SwapKitPlan(from, dest, amountIn, b.amountOut, b.minOut, destAddress, user, b.routeId, clockSec(), b.etaSec)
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
            require(from.id != null && SwapKitAssets.usdc(p.chain)?.equals(from.id, ignoreCase = true) == true) { "Only the USDC on this list can be sent through SwapKit" }
            val dec = SwapKitAssets.decimals(p.chain)
            val raw = try { amount.movePointRight(dec).toBigIntegerExact() } catch (e: ArithmeticException) { throw IllegalArgumentException("At most $dec decimal places are allowed") }
            require(raw.signum() > 0) { "Invalid amount" }
            val plan = plan(p.chain, dest, userAddress, destAddress, raw)
            val fee = runCatching { p.estimateTokenFee(userAddress, TokenBalance(from.id, from.symbol, BigDecimal.ZERO, from.decimals), userAddress, amount) }.getOrNull() ?: BigDecimal.ZERO
            toBridgeQuote(plan, SwapAsset(from.id, "USDC", dec), fee)
        }

    fun toBridgeQuote(plan: SwapKitPlan, from: SwapAsset, networkFee: BigDecimal): BridgeQuote {
        val df = SwapKitAssets.decimals(plan.from)
        val dt = SwapKitAssets.decimals(plan.dest)
        // the fee is shown in the sent token's units, so the payout (which may have other decimals) is rescaled for the subtraction
        val outInSentUnits = BigDecimal(plan.amountOut).movePointLeft(dt).movePointRight(df).toBigInteger()
        val bridged = if (SwapKitAssets.involvesBridgedToken(plan.from, plan.dest))
            "BNB Chain's USDC is a Binance-bridged token (Binance-Peg), not Circle's native USDC: this route also relies on Binance's peg. " else ""
        return BridgeQuote(
            chain = plan.from, destChain = plan.dest, from = from, amountInRaw = plan.amountIn, amountOutRaw = plan.amountOut,
            feeRaw = plan.amountIn.subtract(outInSentUnits).max(BigInteger.ZERO), decimals = df, outSymbol = "USDC", etaSeconds = plan.etaSec,
            needsApproval = false, networkFeeRaw = networkFee.movePointRight(18).toBigInteger(), networkFeeSymbol = plan.from.symbol, networkFeeDecimals = 18,
            payload = plan, destAddress = plan.recipient, outDecimals = dt, minOutRaw = plan.minOut,
            note = "Third-party route through SwapKit, which here means NEAR Intents: UNLIKE the other routes this trusts ONE service for the deposit address. " +
                "Your USDC is sent to a one-time deposit address and the service pays out USDC to YOUR address (it refunds to your address if the swap fails). " +
                "The wallet builds the transfer itself and checks that SwapKit's reply names your addresses, the USDC contract and your amount, but it cannot " +
                "verify the deposit address independently. $bridged" +
                "Capped at \$${SwapKitGuard.MAX_USD.toInt()} per swap. USDC between Ethereum, Base, Arbitrum, Polygon and BNB Chain only. This cannot be undone."
        )
    }

    suspend fun execute(p: ChainProvider, seed: ByteArray, quote: BridgeQuote): SwapResult = withContext(Dispatchers.IO) {
        val plan = quote.payload as? SwapKitPlan ?: throw IllegalStateException("Not a SwapKit quote")
        check(plan.from == p.chain && quote.chain == p.chain) { "Quote is for another network" }
        val deposit = prepareDeposit(plan, p::isValidAddress)
        val usdc = SwapKitAssets.usdc(plan.from) ?: throw IllegalStateException("This pair is not supported")
        // the wallet builds transfer(deposit, amount) itself: its calldata is exactly what was checked above
        val dec = SwapKitAssets.decimals(plan.from)
        val txid = p.sendToken(seed, TokenBalance(usdc, "USDC", BigDecimal.ZERO, dec), deposit, BigDecimal(plan.amountIn).movePointLeft(dec))
        SwapResult(emptyList(), txid)
    }

    suspend fun dryRun(p: ChainProvider, userAddress: String, quote: BridgeQuote): String = withContext(Dispatchers.IO) {
        val old = quote.payload as? SwapKitPlan ?: throw IllegalStateException("Not a SwapKit quote")
        check(old.from == p.chain && quote.chain == p.chain) { "Quote is for another network" }
        val plan = plan(p.chain, old.dest, userAddress, old.recipient, old.amountIn)
        val deposit = prepareDeposit(plan, p::isValidAddress)
        val df = SwapKitAssets.decimals(plan.from)
        val dt = SwapKitAssets.decimals(plan.dest)
        fun amtIn(v: BigInteger) = BigDecimal(v).movePointLeft(df).stripTrailingZeros().toPlainString()
        fun amtOut(v: BigInteger) = BigDecimal(v).movePointLeft(dt).stripTrailingZeros().toPlainString()
        "SWAPKIT DRY RUN, nothing was signed or sent. A deposit address was requested from SwapKit (that sends no funds).\n\n" +
            "Checks passed just now:\n" +
            "- the route is NEAR-only and a plain transfer; the minimum is within 5% of the output\n" +
            "- SwapKit's transaction goes to the ${plan.from.label} USDC contract, from your address, value 0\n" +
            "- its calldata is transfer(deposit address, ${amtIn(plan.amountIn)} USDC) and nothing else\n" +
            "- the NEAR quote names your destination address and your refund address\n" +
            "- capped at \$${SwapKitGuard.MAX_USD.toInt()} per swap\n\n" +
            "Send: ${amtIn(plan.amountIn)} USDC (a token transfer the wallet builds itself) to $deposit\n" +
            "Your ${plan.dest.label} address: ${plan.recipient}\n" +
            "Refund address (if it fails): ${plan.refundTo}\n" +
            "Expected output: ${amtOut(plan.amountOut)} USDC, minimum ${amtOut(plan.minOut)} USDC\n" +
            "Estimated time: about ${plan.etaSec} s\n\n" +
            "TRUST: one service holds the deposit address (SwapKit here means NEAR Intents). The wallet cannot verify that address independently."
    }
}
