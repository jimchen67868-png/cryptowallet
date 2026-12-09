package com.example.wallet.chain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * OPTIONAL, cheaper cross-chain route through NEAR Intents' public 1Click API (keyless; it adds a 0.2% platform fee, this wallet adds none).
 *
 * How it works: the wallet asks for a quote naming YOUR receiving address and YOUR refund address, the service answers with a one-time
 * deposit address, the wallet sends the native coin there as a plain transfer (no memo), and the service pays out on the destination network.
 *
 * Trust model, stated plainly: unlike the THORChain route (vault checked against two sources) there is ONE operator here and nothing to
 * cross-check its deposit address against, and its docs describe a trusted swapping agent that holds funds for the minutes a swap takes.
 * What the wallet does check: the quote must echo exactly the amount, assets, recipient and refund address that were asked for; the deposit
 * address must be a valid address on the right network, not yours, with no memo; the minimum output must be close to the quoted output;
 * the payout must stay within a loss limit against market prices; and every swap is capped at [NearGuard.MAX_USD].
 * Only the native coin of the source network is sent (a plain transfer).
 */
object NearAssets {
    private class Spec(val symbols: List<String>, val blockchains: List<String>)

    /** The native coin of each network and the blockchain ids NEAR Intents' token list uses for it (first match wins). */
    private val specs: Map<Chain, Spec> = linkedMapOf(
        Chain.BTC to Spec(listOf("BTC"), listOf("btc")),
        Chain.LTC to Spec(listOf("LTC"), listOf("ltc")),
        Chain.ETH to Spec(listOf("ETH"), listOf("eth")),
        Chain.BASE to Spec(listOf("ETH"), listOf("base")),
        Chain.ARB to Spec(listOf("ETH"), listOf("arb")),
        Chain.BNB to Spec(listOf("BNB"), listOf("bsc", "bnb")),
        Chain.POL to Spec(listOf("POL", "MATIC"), listOf("pol", "polygon", "matic")),
        Chain.TRX to Spec(listOf("TRX"), listOf("tron", "trx")),
        Chain.SOL to Spec(listOf("SOL"), listOf("sol"))
    )

    val chains: List<Chain> get() = specs.keys.toList()

    class Token(val assetId: String, val decimals: Int, val symbol: String, val blockchain: String)

    /** The native coin of [chain] in NEAR Intents' token list, or null if it isn't listed. */
    fun find(tokens: JSONArray, chain: Chain): Token? {
        val s = specs[chain] ?: return null
        for (i in 0 until tokens.length()) {
            val o = tokens.optJSONObject(i) ?: continue
            val symbol = o.optString("symbol", "")
            val chainId = o.optString("blockchain", "").lowercase()
            val id = o.optString("assetId", "")
            if (id.isEmpty() || !o.has("decimals")) continue
            if (s.symbols.any { it.equals(symbol, ignoreCase = true) } && chainId in s.blockchains) {
                return Token(id, o.optInt("decimals"), symbol, chainId)
            }
        }
        return null
    }
}

/**
 * Native USDC on the networks where the wallet knows its contract (see [Cctp.usdc]). 1Click names such a token
 * "nep141:<chain>-<contract, lower case>.omft.near" (captured 2026-12-09 for Base and Arbitrum USDC). The id is built from the pinned contract
 * and must then appear in 1Click's own token list with the same decimals, otherwise the route is refused. The Ethereum and Polygon
 * prefixes follow the same pattern but were NOT captured: if wrong, the lookup fails and nothing is sent.
 */
object NearTokens {
    private val prefix = mapOf(Chain.ETH to "eth", Chain.BASE to "base", Chain.ARB to "arb", Chain.POL to "pol")

    fun find(tokens: JSONArray, chain: Chain, contract: String, decimals: Int): NearAssets.Token? {
        val p = prefix[chain] ?: return null
        val id = "nep141:$p-${contract.lowercase()}.omft.near"
        for (i in 0 until tokens.length()) {
            val o = tokens.optJSONObject(i) ?: continue
            if (o.optString("assetId", "") != id || !o.has("decimals") || o.optInt("decimals", -1) != decimals) continue
            return NearAssets.Token(id, decimals, o.optString("symbol", "USDC"), o.optString("blockchain", ""))
        }
        return null
    }
}

/** What the wallet asked for, to be compared with what the service echoes back. */
class NearExpect(val originAsset: String, val destAsset: String, val amount: BigInteger, val recipient: String, val refundTo: String)

class NearQuote(
    val amountIn: BigInteger, val amountOut: BigInteger, val minAmountOut: BigInteger, val minAmountIn: BigInteger,
    val amountInUsd: Double?, val amountOutUsd: Double?, val timeEstimateSec: Long,
    val depositAddress: String?, val depositMemo: String?, val deadline: String?,
    val reqOriginAsset: String, val reqDestAsset: String, val reqAmount: BigInteger,
    val reqRecipient: String, val reqRefundTo: String, val reqSwapType: String, val reqDry: Boolean
)

object NearParse {
    /** A missing or JSON-null field is "". (Android's org.json would otherwise turn a JSON null into the text "null".) */
    private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "")
    private fun JSONObject.big(key: String): BigInteger = str(key).toBigIntegerOrNull() ?: BigInteger.ZERO

    fun quote(j: JSONObject): NearQuote {
        val q = j.optJSONObject("quote")
        val r = j.optJSONObject("quoteRequest")
        if (q == null || r == null) {
            throw IllegalStateException("NEAR Intents: " + j.str("message").ifBlank { "no quote returned" }.take(200))
        }
        return NearQuote(
            amountIn = q.big("amountIn"), amountOut = q.big("amountOut"), minAmountOut = q.big("minAmountOut"), minAmountIn = q.big("minAmountIn"),
            amountInUsd = q.str("amountInUsd").toDoubleOrNull(), amountOutUsd = q.str("amountOutUsd").toDoubleOrNull(),
            timeEstimateSec = q.optLong("timeEstimate", 0L),
            depositAddress = q.str("depositAddress").ifEmpty { null }, depositMemo = q.str("depositMemo").ifEmpty { null },
            deadline = q.str("deadline").ifEmpty { null },
            reqOriginAsset = r.str("originAsset"), reqDestAsset = r.str("destinationAsset"), reqAmount = r.big("amount"),
            reqRecipient = r.str("recipient"), reqRefundTo = r.str("refundTo"), reqSwapType = r.str("swapType"), reqDry = r.optBoolean("dry", false)
        )
    }
}

object NearGuard {
    /** Hard cap per swap on this route: a single operator is trusted with the deposit. */
    const val MAX_USD = 25.0
    /**
     * The payout may be at most this far below the market value of what is sent (fees and spread together). The route's costs are
     * mostly fixed (about $0.06 for a payout on Ethereum on 2026-11-29), so a swap of a few tenths of a dollar legitimately loses
     * 20% or more: the confirmation shows a warning above 5% and the user decides; above this ceiling a quote is refused as unreasonable.
     */
    const val MAX_LOSS_PERCENT = 30.0
    const val MIN_DEADLINE_SECONDS = 120L

    /**
     * Null if the quote may be used, otherwise the reason it may not. [wet] = the quote that carries the deposit address (dry = false).
     */
    fun validate(q: NearQuote, e: NearExpect, wet: Boolean, validDeposit: (String) -> Boolean, userAddress: String, nowSec: Long): String? {
        if (q.reqSwapType != "EXACT_INPUT") return "The quote is not for the amount you asked to send"
        if (q.reqOriginAsset != e.originAsset || q.reqDestAsset != e.destAsset) return "The quote is for different assets than you asked for"
        if (q.reqAmount != e.amount || q.amountIn != e.amount) return "The quote is for a different amount than you asked for"
        if (!ThorGuard.sameAddress(q.reqRecipient, e.recipient)) return "The quote would pay a different address than yours"
        if (!ThorGuard.sameAddress(q.reqRefundTo, e.refundTo)) return "The quote would refund to a different address than yours"
        if (q.reqDry == wet) return if (wet) "Expected a live quote with a deposit address" else "Expected a preview quote"
        if (q.amountIn < q.minAmountIn) return "Below the minimum for this route (${BigDecimal(q.minAmountIn)} base units). Try a larger amount."
        if (q.amountOut.signum() <= 0 || q.minAmountOut.signum() <= 0 || q.minAmountOut > q.amountOut) return "The quoted output is inconsistent"
        // the guaranteed minimum must be close to the quoted output (we asked for 1% slippage)
        if (q.minAmountOut.multiply(BigInteger.valueOf(100)) < q.amountOut.multiply(BigInteger.valueOf(95))) return "The quoted minimum is too far below the quoted output"
        val inUsd = q.amountInUsd
        if (inUsd != null && inUsd > MAX_USD * 1.2) return "This route is limited to about \$${MAX_USD.toInt()} per swap"
        if (wet) {
            val dep = q.depositAddress ?: return "The service returned no deposit address"
            if (!validDeposit(dep)) return "The deposit address is not a valid address on this network"
            if (ThorGuard.sameAddress(dep, userAddress)) return "The deposit address is your own address, which makes no sense for a swap"
            if (!q.depositMemo.isNullOrEmpty()) return "The service asks for a memo, which this wallet does not send on this route"
            q.deadline?.let { d ->
                val t = runCatching { Instant.parse(d).epochSecond }.getOrNull()
                if (t != null && t - nowSec < MIN_DEADLINE_SECONDS) return "The quote is about to expire. Get a new one."
            }
        }
        return null
    }

    fun friendly(raw: String?): String {
        val m = raw.orEmpty()
        return if (m.isBlank()) "NEAR Intents did not answer" else "NEAR Intents: ${m.take(220)}"
    }

    /**
     * Null if the payout is within [MAX_LOSS_PERCENT] of the sent value at the app's own prices; otherwise a message that also
     * suggests an amount. The loss is treated as mostly fixed costs (payout fee, refund reserve), so the suggestion is the amount
     * at which they would be about 10%.
     */
    fun lossCheck(amountIn: BigDecimal, symbol: String, inUsd: Double, outUsd: Double): String? {
        if (inUsd <= 0.0) return null
        val loss = (1.0 - outUsd / inUsd) * 100.0
        if (loss <= MAX_LOSS_PERCENT + 1e-6) return null // tolerance: 1 - 70/100 is 0.30000000000000004 in floating point
        val lossUsd = inUsd - outUsd
        val targetUsd = lossUsd / 0.10
        val head = "This route would pay about ${"%.0f".format(loss)}% less than you send at current prices, mostly fixed costs of about " +
            "${com.example.wallet.data.PricingDetails.usd(lossUsd)}. "
        if (targetUsd > MAX_USD) return head + "Making that worthwhile would take more than the \$${MAX_USD.toInt()} limit of this route. Nothing was sent."
        val suggested = amountIn.multiply(BigDecimal(targetUsd / inUsd)).round(java.math.MathContext(2, java.math.RoundingMode.UP))
        return head + "Try about ${suggested.stripTrailingZeros().toPlainString()} $symbol " +
            "(roughly ${com.example.wallet.data.PricingDetails.usd(targetUsd)}) or more. Nothing was sent."
    }
}

class NearPlan(
    val from: Chain, val dest: Chain,
    val originAsset: String, val destAsset: String, val destSymbol: String,
    val amountIn: BigInteger, val amountOut: BigInteger, val minAmountOut: BigInteger, val destDecimals: Int,
    val recipient: String, val refundTo: String, val quotedAtSec: Long, val etaSeconds: Long,
    val amountInUsd: Double?, val amountOutUsd: Double?,
    /** Set when an ERC-20 (native USDC) is sent instead of the native coin: contract, symbol, decimals. */
    val srcToken: String? = null, val srcSymbol: String? = null, val srcDecimals: Int? = null
)

class NearIntentsRoute(
    private val baseUrl: String = "https://1click.chaindefuser.com",
    private val get: (String) -> String = { Http.get(it) },
    private val post: (String, String) -> String = { url, body -> Http.postJson(url, body) },
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    fun destinationsFrom(chain: Chain): List<Chain> = if (chain in NearAssets.chains) NearAssets.chains.filter { it != chain } else emptyList()

    private var tokens: JSONArray? = null
    private fun tokenList(): JSONArray = tokens ?: JSONArray(get("$baseUrl/v0/tokens")).also { tokens = it }

    private fun request(dry: Boolean, e: NearExpect): String {
        val deadline = Instant.ofEpochSecond(clockSec() + 1800).truncatedTo(ChronoUnit.SECONDS).toString()
        return JSONObject()
            .put("dry", dry).put("swapType", "EXACT_INPUT").put("slippageTolerance", 100)
            .put("originAsset", e.originAsset).put("depositType", "ORIGIN_CHAIN")
            .put("destinationAsset", e.destAsset).put("amount", e.amount.toString())
            .put("refundTo", e.refundTo).put("refundType", "ORIGIN_CHAIN")
            .put("recipient", e.recipient).put("recipientType", "DESTINATION_CHAIN")
            .put("deadline", deadline)
            .toString()
    }

    private fun call(dry: Boolean, e: NearExpect): NearQuote = try {
        NearParse.quote(JSONObject(post("$baseUrl/v0/quote", request(dry, e))))
    } catch (ex: IllegalStateException) {
        throw ex
    } catch (ex: Exception) {
        throw IllegalStateException(NearGuard.friendly(ex.message))
    }

    /** Preview quote (no deposit address yet) checked against everything that can be checked. Blocking: network. */
    fun plan(
        from: Chain, dest: Chain, userAddress: String, destAddress: String, amountRaw: BigInteger, isValid: (String) -> Boolean,
        fromToken: SwapAsset? = null
    ): NearPlan {
        require(dest in destinationsFrom(from)) { "${from.label} can't be swapped to ${dest.label} through NEAR Intents" }
        val list = tokenList()
        val o: NearAssets.Token
        val d: NearAssets.Token
        if (fromToken == null) {
            o = NearAssets.find(list, from) ?: throw IllegalStateException("NEAR Intents does not list ${from.symbol} on ${from.label}")
            d = NearAssets.find(list, dest) ?: throw IllegalStateException("NEAR Intents does not list ${dest.symbol} on ${dest.label}")
        } else {
            val sc = Cctp.usdc(from)
            val dc = Cctp.usdc(dest)
            require(sc != null && fromToken.id.equals(sc, ignoreCase = true)) { "Only native USDC can be sent as a token through NEAR Intents" }
            require(dc != null) { "${dest.label} has no native USDC to receive through NEAR Intents" }
            o = NearTokens.find(list, from, sc, fromToken.decimals) ?: throw IllegalStateException("NEAR Intents does not list USDC on ${from.label}")
            d = NearTokens.find(list, dest, dc, 6) ?: throw IllegalStateException("NEAR Intents does not list USDC on ${dest.label}")
        }
        val e = NearExpect(o.assetId, d.assetId, amountRaw, destAddress, userAddress)
        val q = call(true, e)
        NearGuard.validate(q, e, wet = false, validDeposit = isValid, userAddress = userAddress, nowSec = clockSec())?.let { throw IllegalStateException(it) }
        return NearPlan(from, dest, o.assetId, d.assetId, d.symbol, amountRaw, q.amountOut, q.minAmountOut, d.decimals, destAddress, userAddress, clockSec(), q.timeEstimateSec, q.amountInUsd, q.amountOutUsd,
            fromToken?.id, fromToken?.symbol, fromToken?.decimals)
    }

    /** The live quote: returns the validated deposit address. Throws if anything about it is off or the payout got clearly worse. */
    fun prepareDeposit(plan: NearPlan, isValid: (String) -> Boolean): String {
        check(clockSec() - plan.quotedAtSec < 600) { "The quote is too old. Get a new one." }
        val e = NearExpect(plan.originAsset, plan.destAsset, plan.amountIn, plan.recipient, plan.refundTo)
        val q = call(false, e)
        NearGuard.validate(q, e, wet = true, validDeposit = isValid, userAddress = plan.refundTo, nowSec = clockSec())?.let { throw IllegalStateException(it) }
        // the payout must not be clearly worse than what the user was shown
        if (q.amountOut.multiply(BigInteger.valueOf(1000)) < plan.amountOut.multiply(BigInteger.valueOf(985))) {
            throw IllegalStateException("The price moved against you since the quote. Nothing was sent. Get a new quote.")
        }
        if (plan.srcToken != null && ThorGuard.sameAddress(q.depositAddress!!, plan.srcToken)) {
            throw IllegalStateException("The deposit address is the token's own contract, which would lose the funds")
        }
        return q.depositAddress!!
    }

    /** Tells the service which transaction paid the deposit (speeds up processing). Failure is harmless: it watches the address too. */
    fun submitDeposit(depositAddress: String, txHash: String) {
        runCatching {
            post("$baseUrl/v0/deposit/submit", JSONObject().put("txHash", txHash).put("depositAddress", depositAddress).toString())
        }
    }

    // ---- everything below uses only the provider's public API, so every source chain shares it ----

    suspend fun quote(p: ChainProvider, userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        withContext(Dispatchers.IO) {
            val isToken = from.id != null
            require(!isToken || Cctp.usdc(p.chain)?.equals(from.id, ignoreCase = true) == true) {
                "Only ${p.chain.symbol} itself, or native USDC, can be sent through NEAR Intents (not other tokens)"
            }
            val dec = if (isToken) from.decimals else p.nativeDecimals
            val raw = try {
                amount.movePointRight(dec).toBigIntegerExact()
            } catch (e: ArithmeticException) {
                throw IllegalArgumentException("At most $dec decimal places are allowed")
            }
            require(raw.signum() > 0) { "Invalid amount" }
            val plan = plan(p.chain, dest, userAddress, destAddress, raw, p::isValidAddress, if (isToken) from else null)
            // fee estimate: a plain transfer of the same size to an address of the same kind (the deposit address isn't known yet)
            val networkFee = runCatching {
                if (isToken) p.estimateTokenFee(userAddress, TokenBalance(from.id!!, from.symbol, BigDecimal.ZERO, from.decimals), userAddress, amount)
                else p.estimateFee(userAddress, userAddress, amount)
            }.getOrNull() ?: BigDecimal.ZERO
            toBridgeQuote(plan, if (isToken) from else SwapAsset(null, p.chain.symbol, p.nativeDecimals), dec, networkFee, p.nativeDecimals)
        }

    fun toBridgeQuote(plan: NearPlan, from: SwapAsset, srcDecimals: Int, networkFee: BigDecimal, nativeDecimals: Int = srcDecimals): BridgeQuote {
        // the service's own dollar figures give the cost in units of the coin being sent
        val inUsd = plan.amountInUsd
        val outUsd = plan.amountOutUsd
        val feeRaw = if (inUsd != null && outUsd != null && inUsd > 0 && outUsd < inUsd) {
            BigDecimal(plan.amountIn).multiply(BigDecimal((inUsd - outUsd) / inUsd)).toBigInteger()
        } else BigInteger.ZERO
        return BridgeQuote(
            chain = plan.from, destChain = plan.dest, from = from,
            amountInRaw = plan.amountIn, amountOutRaw = plan.amountOut, feeRaw = feeRaw, decimals = srcDecimals,
            outSymbol = plan.destSymbol, etaSeconds = plan.etaSeconds, needsApproval = false,
            networkFeeRaw = networkFee.movePointRight(nativeDecimals).toBigInteger(), networkFeeSymbol = plan.from.symbol, networkFeeDecimals = nativeDecimals,
            payload = plan, destAddress = plan.recipient, outDecimals = plan.destDecimals, minOutRaw = plan.minAmountOut,
            note = "Cheaper route through NEAR Intents, a third-party service. UNLIKE the THORChain route this trusts ONE service: it gives " +
                "you a one-time deposit address, your ${plan.srcSymbol ?: plan.from.symbol} is sent there as a plain transfer, and it pays out ${plan.dest.symbol} " +
                "to YOUR address (it refunds to your address if the swap fails). The wallet checks that the quote names your addresses and amount, " +
                "but cannot verify the deposit address independently. Capped at \$${NearGuard.MAX_USD.toInt()} per swap. The service's 0.2% fee is included in the price; " +
                "this wallet adds none. Usually a few minutes. This cannot be undone."
        )
    }

    suspend fun execute(p: ChainProvider, seed: ByteArray, quote: BridgeQuote): SwapResult = withContext(Dispatchers.IO) {
        val plan = quote.payload as? NearPlan ?: throw IllegalStateException("Not a NEAR Intents quote")
        check(plan.from == p.chain && quote.chain == p.chain) { "Quote is for another network" }
        val deposit = prepareDeposit(plan, p::isValidAddress)
        val txid = if (plan.srcToken != null) {
            val dec = plan.srcDecimals ?: 6
            // the wallet builds the transfer(deposit, amount) call itself; its calldata is therefore exactly what was checked
            p.sendToken(seed, TokenBalance(plan.srcToken, plan.srcSymbol ?: "USDC", BigDecimal.ZERO, dec), deposit, BigDecimal(plan.amountIn).movePointLeft(dec))
        } else p.send(seed, deposit, BigDecimal(plan.amountIn).movePointLeft(p.nativeDecimals))
        submitDeposit(deposit, txid)
        SwapResult(emptyList(), txid)
    }

    suspend fun dryRun(p: ChainProvider, userAddress: String, quote: BridgeQuote): String = withContext(Dispatchers.IO) {
        val old = quote.payload as? NearPlan ?: throw IllegalStateException("Not a NEAR Intents quote")
        check(old.from == p.chain && quote.chain == p.chain) { "Quote is for another network" }
        // a fresh preview, checked again: nothing is signed, no deposit address is requested
        val tokenFrom = old.srcToken?.let { SwapAsset(it, old.srcSymbol ?: "USDC", old.srcDecimals ?: 6) }
        val plan = plan(p.chain, old.dest, userAddress, old.recipient, old.amountIn, p::isValidAddress, tokenFrom)
        val srcDec = plan.srcDecimals ?: p.nativeDecimals
        val srcSym = plan.srcSymbol ?: p.chain.symbol
        fun amt(v: BigInteger, dec: Int) = BigDecimal(v).movePointLeft(dec).stripTrailingZeros().toPlainString()
        "NEAR INTENTS DRY RUN, nothing was signed or sent and no deposit address was requested.\n\n" +
            "Checks passed just now:\n" +
            "- the quote echoes exactly your amount, assets, receiving address and refund address\n" +
            "- the minimum output is within 5% of the quoted output; the amount is above the route's minimum\n" +
            "- capped at \$${NearGuard.MAX_USD.toInt()} per swap\n\n" +
            "Send: ${amt(plan.amountIn, srcDec)} $srcSym as a plain ${if (plan.srcToken != null) "token transfer (the wallet builds the call itself)" else "transfer"} to a one-time deposit address\n" +
            "Your ${plan.dest.label} address: ${plan.recipient}\n" +
            "Refund address (if it fails): ${plan.refundTo}\n" +
            "Expected output: ${amt(plan.amountOut, plan.destDecimals)} ${plan.destSymbol}\n" +
            "Minimum output: ${amt(plan.minAmountOut, plan.destDecimals)} ${plan.destSymbol}\n" +
            "Estimated time: about ${plan.etaSeconds / 60} min ${plan.etaSeconds % 60} s\n\n" +
            "When you confirm, the wallet asks for the live quote and only proceeds if the deposit address is a valid " +
            "${p.chain.label} address, is not yours, needs no memo, and the payout has not clearly worsened.\n" +
            "TRUST: this route relies on one service for the deposit address. The THORChain route checks its vault with two sources."
    }
}
