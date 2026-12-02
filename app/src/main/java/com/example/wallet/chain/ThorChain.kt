package com.example.wallet.chain

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Native cross-chain swaps through THORChain, used for Litecoin and Tron (neither is covered by LI.FI or ParaSwap).
 *
 * How it works: the wallet sends the source coin to THORChain's current inbound vault, with a memo in the same
 * transaction (OP_RETURN on Litecoin, the `data` field on Tron) that names the output asset and OUR OWN address on the
 * destination chain. THORChain then pays out natively; there are no wrapped coins.
 *
 * Trust model, and why it is built this way: the vault address and the memo decide where the funds go, and both come
 * from a web API. So:
 *  - the memo is built here, never taken from the API (the API's memo is only compared against ours);
 *  - the vault address must be identical on at least two THORChain data sources run by different parties ([ThorQuorum]): Liquify's
 *    public gateway and the cosmos.directory proxy (EcoStake), which forwards to public THORNode endpoints listed in the Cosmos chain
 *    registry. Honest limits: Nine Realms retired its endpoints (April 2026) and most other public ones answered 403/404 or did not
 *    resolve when probed, so there are only these two; the proxy picks among several upstream providers, and if one of them is
 *    Liquify the sources are not fully independent. A lying source causes a disagreement and a refusal, never a send. More sources
 *    can be added in [ThorApi.DEFAULT_SOURCES] and the rule applies unchanged;
 *  - paused/halted chains, expired quotes, amounts below the quote's minimum and unusually high fees are refused;
 *  - the output has a minimum ([ThorGuard.SLIPPAGE_BPS]); if the price moves further THORChain refunds the input.
 * Mainnet only: THORChain has no public testnet that matches Litecoin/Tron testnets.
 */
object ThorAssets {
    private val assets = mapOf(
        Chain.BTC to "BTC.BTC", Chain.LTC to "LTC.LTC", Chain.ETH to "ETH.ETH", Chain.BASE to "BASE.ETH", Chain.TRX to "TRON.TRX",
        Chain.BNB to "BSC.BNB", Chain.SOL to "SOL.SOL"
    )
    private val vaultChains = mapOf(
        Chain.BTC to "BTC", Chain.LTC to "LTC", Chain.ETH to "ETH", Chain.BASE to "BASE", Chain.TRX to "TRON", Chain.BNB to "BSC", Chain.SOL to "SOL"
    )

    /** What each source can deliver to. Native coins only; EVM outputs go to the wallet's own EVM address. */
    val DESTINATIONS: Map<Chain, List<Chain>> = mapOf(
        // Solana is a destination only (its chain code SOL is listed by THORChain's inbound_addresses; sending FROM Solana is not built).
        Chain.BTC to listOf(Chain.LTC, Chain.ETH, Chain.BASE, Chain.BNB, Chain.TRX, Chain.SOL),
        Chain.LTC to listOf(Chain.BTC, Chain.ETH, Chain.BASE, Chain.BNB, Chain.TRX, Chain.SOL),
        Chain.TRX to listOf(Chain.LTC, Chain.BTC, Chain.ETH, Chain.BASE, Chain.BNB, Chain.SOL),
        // EVM sources pay THORChain's router contract (native coin only for now): ETH, Base and BNB Chain
        Chain.ETH to listOf(Chain.BTC, Chain.LTC, Chain.TRX, Chain.SOL),
        Chain.BASE to listOf(Chain.BTC, Chain.LTC, Chain.TRX, Chain.SOL),
        Chain.BNB to listOf(Chain.BTC, Chain.LTC, Chain.TRX, Chain.SOL)
    )

    /**
     * THORChain's name for an ERC-20 on an EVM chain: `ETH.USDC-0XA0B8...` (symbol, dash, upper-cased contract). Null if the
     * chain isn't one THORChain serves or the inputs are malformed. A pool for it may still not exist: the quote then fails.
     */
    fun evmTokenAsset(chain: Chain, symbol: String, contract: String): String? {
        val vault = vaultChains[chain] ?: return null
        if (!chain.isEvm || !Regex("[A-Za-z0-9]{2,10}").matches(symbol) || !Regex("0x[0-9a-fA-F]{40}").matches(contract)) return null
        return "$vault.${symbol.uppercase()}-${contract.uppercase()}"
    }

    fun asset(chain: Chain): String? = assets[chain]
    fun vaultChain(chain: Chain): String? = vaultChains[chain]
}

/** Conversions between a token's own raw units and THORChain's 1e8 units. Exact in both directions, or refused. */
object ThorTokens {
    private val E8 = BigInteger.TEN.pow(8)

    fun toUnits(raw: BigInteger, decimals: Int): BigInteger {
        require(raw.signum() > 0) { "Invalid amount" }
        require(decimals in 0..36) { "Bad token decimals" }
        val scale = BigInteger.TEN.pow(decimals)
        val num = raw.multiply(E8)
        require(num.mod(scale).signum() == 0) { "At most 8 decimal places are allowed for this swap" }
        return num.divide(scale)
    }

    fun fromUnits(units: BigInteger, decimals: Int): BigInteger {
        require(units.signum() > 0 && decimals in 0..36) { "Bad amount" }
        val num = units.multiply(BigInteger.TEN.pow(decimals))
        require(num.mod(E8).signum() == 0) { "Amount can't be expressed exactly in this token" }
        return num.divide(E8)
    }
}

/** THORChain swap memo: `=:ASSET:DESTINATION:MIN_OUT` (all amounts in THORChain's 1e8 units). */
object ThorMemo {
    /** Bitcoin-family OP_RETURN limit. Longer memos are not relayed or are read wrongly: always refused. */
    const val MAX_BYTES = 80
    private val ASSET = Regex("[A-Z]{2,10}\\.[A-Z]{2,10}")

    fun swap(asset: String, destination: String, minOut: BigInteger): String {
        require(ASSET.matches(asset)) { "Bad asset name" }
        require(destination.isNotEmpty() && destination.none { it == ':' || it.isWhitespace() }) { "Bad destination address" }
        require(minOut.signum() > 0) { "Minimum output must be positive" }
        val memo = "=:$asset:$destination:$minOut"
        require(memo.toByteArray(Charsets.US_ASCII).size <= MAX_BYTES && memo.all { it.code in 0x20..0x7e }) { "Swap memo is too long" }
        return memo
    }

    /** The destination field of a swap memo, or null. */
    fun destination(memo: String): String? = memo.split(":").getOrNull(2)?.takeIf { it.isNotEmpty() }
}

class ThorInbound(
    val chain: String,
    val address: String,
    val halted: Boolean,
    val tradingPaused: Boolean,
    /** EVM chains only: the router contract that deposits must go through (empty elsewhere). */
    val router: String = "",
    /** THORChain ignores/refuses deposits below this amount (1e8 units). 0 where THORChain sets none. */
    val dustThreshold: BigInteger = BigInteger.ZERO
)

/** The parts of `/thorchain/quote/swap` that this wallet uses. Amounts are THORChain 1e8 units. */
class ThorQuoteData(
    val inboundAddress: String,
    val memo: String?,
    val expiry: Long,
    val expectedOut: BigInteger,
    val feesTotal: BigInteger,
    val minIn: BigInteger,
    val etaSeconds: Long,
    val router: String = ""
)

object ThorParse {
    /** A missing or JSON-null field is "". (Android's org.json would otherwise turn a JSON null into the text "null".) */
    private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "")

    /** Throws with the node's own message if the response is an error. */
    fun quote(j: JSONObject): ThorQuoteData {
        if (j.has("error") || (j.has("message") && !j.has("expected_amount_out"))) {
            throw IllegalStateException(j.optString("message").ifBlank { j.optString("error", "THORChain declined the quote") })
        }
        fun big(name: String): BigInteger = j.optString(name, "").toBigIntegerOrNull() ?: BigInteger.ZERO
        val fees = j.optJSONObject("fees")
        return ThorQuoteData(
            inboundAddress = j.str("inbound_address"),
            memo = j.str("memo").ifEmpty { null },
            expiry = j.optLong("expiry", 0L),
            expectedOut = big("expected_amount_out"),
            feesTotal = fees?.optString("total", "")?.toBigIntegerOrNull() ?: BigInteger.ZERO,
            minIn = big("recommended_min_amount_in"),
            etaSeconds = j.optLong("total_swap_seconds", 0L),
            router = j.str("router")
        )
    }

    fun inbound(arr: JSONArray, chainCode: String): ThorInbound? {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("chain") != chainCode) continue
            return ThorInbound(
                chain = chainCode,
                address = o.str("address"),
                halted = o.optBoolean("halted", false),
                tradingPaused = o.optBoolean("chain_trading_paused", false) || o.optBoolean("global_trading_paused", false),
                router = o.str("router"),
                dustThreshold = o.str("dust_threshold").toBigIntegerOrNull() ?: BigInteger.ZERO
            )
        }
        return null
    }
}

/** The inbound vault must be the same on every node that answers, and at least two must answer. */
object ThorQuorum {
    const val MIN_NODES = 2

    /** The agreed inbound, or an error message. `null` entries are nodes that did not answer. */
    fun agree(responses: List<ThorInbound?>): Pair<ThorInbound?, String?> {
        val got = responses.filterNotNull()
        if (got.size < MIN_NODES) return null to "Could not confirm the THORChain vault with $MIN_NODES data sources. Nothing was sent."
        if (got.any { it.address.isEmpty() }) return null to "THORChain has no inbound address for this network right now."
        if (got.map { it.address.lowercase() }.toSet().size != 1) return null to "THORChain data sources disagree about the vault address. Nothing was sent."
        if (got.map { it.router.lowercase() }.toSet().size != 1) return null to "THORChain data sources disagree about the router contract. Nothing was sent."
        if (got.any { it.halted || it.tradingPaused }) return null to "THORChain has paused this network right now."
        val first = got.first()
        val dust = got.maxOf { it.dustThreshold } // the strictest source wins
        return ThorInbound(first.chain, first.address, first.halted, first.tradingPaused, first.router, dust) to null
    }
}

/** THORNode answers invalid requests with terse text; say what it means for the user. The original text is kept in brackets. */
object ThorErrors {
    private val MIN_IN = Regex("""recommended_min_amount_in:\s*(\d+)""")

    /** [symbol] is the coin being sold, used to show the minimum THORChain reports (1e8 units) as an amount. */
    fun friendly(raw: String?, symbol: String = ""): String {
        val m = raw.orEmpty()
        val l = m.lowercase()
        val detail = if (m.isBlank()) "" else " [${m.take(200)}]"
        MIN_IN.find(m)?.groupValues?.get(1)?.toBigIntegerOrNull()?.let { min ->
            val amount = BigDecimal(min).movePointLeft(8).stripTrailingZeros().toPlainString()
            return "The minimum for this route right now is about $amount${if (symbol.isEmpty()) "" else " $symbol"}. " +
                "Enter at least that, a little more is safer because fees and prices move.$detail"
        }
        return when {
            "dust threshold" in l -> "That amount is below THORChain's minimum for this network (its dust threshold). Try a larger amount.$detail"
            "not enough" in l && "fee" in l -> "That amount is too small to cover THORChain's fees. Try a larger amount.$detail"
            "less than" in l && "min" in l -> "That amount is below THORChain's minimum for this route. Try a larger amount.$detail"
            "halted" in l || "paused" in l ->
                "THORChain has paused part of this route right now (a network or a pool). Nothing was sent. Try another destination or try again later.$detail"
            "no pool" in l || "pool does not exist" in l || "not available" in l -> "THORChain has no pool for one of these assets right now.$detail"
            else -> if (m.isBlank()) "THORChain did not answer" else m
        }
    }
}

object ThorGuard {
    const val SLIPPAGE_BPS = 100L          // refund instead of accepting an output more than 1% below the quote
    /** Above this the confirmation shows a warning; the swap is still allowed (the user decides). */
    const val WARN_FEE_PERCENT = 5L
    /** Hard ceiling: THORChain charges a roughly fixed payout fee, so small swaps legitimately pay a lot; beyond this a quote is refused as suspect. */
    const val MAX_FEE_PERCENT = 30L
    const val MIN_SECONDS_LEFT = 90L

    /** Null if the quote may be used, otherwise the reason it may not. */
    /** EVM addresses compare case-insensitively (checksum casing varies); Base58/bech32 addresses compare exactly. */
    fun sameAddress(a: String, b: String): Boolean = if (a.startsWith("0x") || b.startsWith("0x")) a.equals(b, ignoreCase = true) else a == b

    fun validate(q: ThorQuoteData, vault: String, destAddress: String, amountIn: BigInteger, nowSec: Long, router: String = ""): String? {
        if (!sameAddress(q.inboundAddress, vault)) return "THORChain's quote names a different vault than the nodes agreed on"
        if (router.isNotEmpty() && !sameAddress(q.router, router)) return "THORChain's quote names a different router contract than the nodes agreed on"
        val memoDest = q.memo?.let { ThorMemo.destination(it) }
        if (q.memo != null && memoDest != destAddress) return "THORChain's quote has a different destination address than yours"
        if (q.expiry - nowSec < MIN_SECONDS_LEFT) return "The quote is about to expire. Get a new one."
        if (q.expectedOut.signum() <= 0) return "This amount is too small to swap after THORChain's fees"
        if (amountIn < q.minIn) return "Below THORChain's minimum for this route (${BigDecimal(q.minIn).movePointLeft(8).stripTrailingZeros().toPlainString()}). Try a larger amount."
        val gross = q.expectedOut + q.feesTotal
        if (q.feesTotal.multiply(BigInteger.valueOf(100)) > gross.multiply(BigInteger.valueOf(MAX_FEE_PERCENT))) {
            return "THORChain's fees are over $MAX_FEE_PERCENT% of this swap, which is too much to accept. Try a larger amount."
        }
        return null
    }

    fun minOut(expectedOut: BigInteger): BigInteger =
        expectedOut.multiply(BigInteger.valueOf(10_000 - SLIPPAGE_BPS)).divide(BigInteger.valueOf(10_000))
}

class ThorPlan(
    val from: Chain,
    val dest: Chain,
    val vault: String,
    val memo: String,
    val amountIn: BigInteger,      // 1e8 units
    val expectedOut: BigInteger,   // 1e8 units
    val minOut: BigInteger,        // 1e8 units
    val feesTotal: BigInteger,     // 1e8 units, in the output asset
    val expirySec: Long,
    val etaSeconds: Long,
    val destAddress: String,
    /** EVM sources: the router contract to call (verified on several nodes); empty for Bitcoin-family and Tron. */
    val router: String = "",
    /** EVM token sources: the ERC-20 being sold and its decimals (null = the chain's native coin). */
    val tokenAddress: String? = null,
    val tokenDecimals: Int = 18
)

/** One public THORChain data source. THORNode serves `/thorchain/...`; Midgard serves the same inbound data under `/v2/thorchain/...`. */
class ThorSource(val baseUrl: String, val label: String, val midgard: Boolean = false) {
    val inboundUrl: String get() = baseUrl + (if (midgard) "/v2/thorchain/inbound_addresses" else "/thorchain/inbound_addresses")
}

/**
 * THORChain public API (keyless, but the public gateways ask clients to identify themselves with an `x-client-id` header).
 * The vault must be confirmed by [ThorQuorum.MIN_NODES] sources; quotes come from the first THORNode (non-Midgard) source that answers.
 */
open class ThorApi(
    private val sources: List<ThorSource> = DEFAULT_SOURCES,
    private val fetch: (String) -> String = { Http.get(it, HEADERS) },
    private val pauseMs: (Long) -> Unit = { Thread.sleep(it) }
) {
    private fun short(a: String) = if (a.length > 16) a.take(8) + "\u2026" + a.takeLast(6) else a

    /**
     * The vault, confirmed by the sources. When they merely disagree (typical for a few minutes around a THORChain vault rotation, or a
     * lagging proxy) it waits and asks again a couple of times. It never picks one side: persistent disagreement is a refusal, and the
     * message shows what each source said.
     */
    open fun inbound(vaultChain: String): Pair<ThorInbound?, String?> {
        var last: Pair<ThorInbound?, String?> = null to "THORChain is not available"
        for (attempt in 1..ATTEMPTS) {
            val failures = ArrayList<String>()
            val answers = sources.map { s ->
                try {
                    ThorParse.inbound(JSONArray(fetch(s.inboundUrl)), vaultChain)
                        ?: run { failures.add("${s.label}: no $vaultChain entry"); null }
                } catch (e: Exception) {
                    failures.add("${s.label}: ${(e.message ?: e.javaClass.simpleName).take(90)}")
                    null
                }
            }
            val (inbound, err) = ThorQuorum.agree(answers)
            if (inbound != null) return inbound to null
            val disagree = err != null && "disagree" in err
            val message = when {
                disagree -> {
                    val routers = err!!.contains("router")
                    val what = sources.indices.mapNotNull { i ->
                        answers[i]?.let { "${sources[i].label}: ${short(if (routers) it.router else it.address)}" }
                    }.joinToString("; ")
                    "$err ($what). This can happen briefly when THORChain rotates its vaults: wait a few minutes and try again."
                }
                err != null && failures.isNotEmpty() -> "$err (${failures.joinToString("; ")})"
                else -> err
            }
            last = null to message
            if (!disagree || attempt == ATTEMPTS) break
            pauseMs(RETRY_PAUSE_MS)
        }
        return last
    }

    open fun quote(from: String, to: String, amount: BigInteger, destination: String): ThorQuoteData {
        var last: Exception? = null
        for (s in sources.filter { !it.midgard }) {
            try {
                val url = "${s.baseUrl}/thorchain/quote/swap?from_asset=$from&to_asset=$to&amount=$amount&destination=$destination"
                return ThorParse.quote(JSONObject(fetch(url)))
            } catch (e: Exception) {
                last = e
            }
        }
        throw IllegalStateException(last?.message ?: "THORChain did not answer")
    }

    companion object {
        private val HEADERS = mapOf("x-client-id" to "cryptowallet-android", "Accept" to "application/json")
        const val ATTEMPTS = 3
        const val RETRY_PAUSE_MS = 3000L

        /**
         * Both serve the THORNode REST API. Liquify's gateway is the one THORChain's docs and other wallets switched to. The cosmos.directory
         * proxy (EcoStake) answered HTTP 200 from a phone on 2026-11-25; Liquify's Midgard has no inbound-address path (404) and the
         * THORSwap hosts returned 403, so they are not used.
         */
        val DEFAULT_SOURCES = listOf(
            ThorSource("https://gateway.liquify.com/chain/thorchain_api", "Liquify THORNode"),
            ThorSource("https://rest.cosmos.directory/thorchain", "cosmos.directory THORNode")
        )
    }
}

class ThorSwaps(
    private val api: ThorApi = ThorApi(),
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    fun destinationsFrom(chain: Chain): List<Chain> = ThorAssets.DESTINATIONS[chain].orEmpty()

    /** Blocking (network). Throws with a user-facing message when the swap can't be made safely. */
    fun plan(
        from: Chain, dest: Chain, destAddress: String, amountIn: BigInteger,
        tokenAsset: String? = null, tokenAddress: String? = null, tokenDecimals: Int = 18
    ): ThorPlan {
        require(dest in destinationsFrom(from)) { "${from.label} can't be swapped to ${dest.label} here" }
        val fromAsset = tokenAsset ?: ThorAssets.asset(from) ?: throw IllegalArgumentException("Unsupported network")
        val toAsset = ThorAssets.asset(dest) ?: throw IllegalArgumentException("Unsupported network")
        val vaultChain = ThorAssets.vaultChain(from) ?: throw IllegalArgumentException("Unsupported network")
        val (inbound, err) = api.inbound(vaultChain)
        if (inbound == null) throw IllegalStateException(err ?: "THORChain is not available")
        if (amountIn < inbound.dustThreshold) {
            val dust = BigDecimal(inbound.dustThreshold).movePointLeft(8).stripTrailingZeros().toPlainString()
            throw IllegalStateException(
                "Too small: THORChain ignores ${from.symbol} deposits below $dust ${from.symbol}. " +
                    "The swap fees mean you will usually need clearly more than that; the quote shows the exact minimum."
            )
        }
        // A swap needs both ends to be trading: name the paused one instead of waiting for THORChain's terse "trading is halted".
        val destVault = ThorAssets.vaultChain(dest)
        if (destVault != null) {
            val (_, destErr) = api.inbound(destVault)
            if (destErr != null && ("paused" in destErr || "halted" in destErr)) {
                throw IllegalStateException("THORChain has paused ${dest.label} right now, so it can't be the destination. Try another destination or try again later.")
            }
        }
        val q = try {
            api.quote(fromAsset, toAsset, amountIn, destAddress)
        } catch (e: IllegalStateException) {
            throw IllegalStateException(ThorErrors.friendly(e.message, from.symbol))
        }
        ThorGuard.validate(q, inbound.address, destAddress, amountIn, clockSec(), inbound.router)?.let { throw IllegalStateException(it) }
        val minOut = ThorGuard.minOut(q.expectedOut)
        val memo = ThorMemo.swap(toAsset, destAddress, minOut) // built here; the API's memo was only compared
        return ThorPlan(from, dest, inbound.address, memo, amountIn, q.expectedOut, minOut, q.feesTotal, q.expiry, q.etaSeconds, destAddress, inbound.router, tokenAddress, tokenDecimals)
    }

    /** Re-checks, right before signing, that the vault is still the agreed one and the plan has not expired. */
    fun recheck(plan: ThorPlan) {
        if (plan.expirySec - clockSec() < 30) throw IllegalStateException("The quote expired. Get a new one.")
        val vaultChain = ThorAssets.vaultChain(plan.from) ?: throw IllegalStateException("Unsupported network")
        val (inbound, err) = api.inbound(vaultChain)
        if (inbound == null) throw IllegalStateException(err ?: "THORChain is not available")
        if (!ThorGuard.sameAddress(inbound.address, plan.vault) || !ThorGuard.sameAddress(inbound.router, plan.router)) {
            throw IllegalStateException("THORChain's vault or router changed since the quote. Get a new quote.")
        }
    }

    private fun feePercent(plan: ThorPlan): Double {
        val gross = plan.expectedOut + plan.feesTotal
        return if (gross.signum() == 0) 0.0 else plan.feesTotal.multiply(BigInteger.valueOf(1000)).divide(gross).toDouble() / 10.0
    }

    private fun feePercentText(plan: ThorPlan) = "${feePercent(plan)}%"

    /** The part of a dry run that is the same for every source chain. Re-runs the vault check; throws if it fails. */
    fun dryRunReport(plan: ThorPlan): String {
        recheck(plan)
        fun amt(v: BigInteger) = BigDecimal(v).movePointLeft(8).stripTrailingZeros().toPlainString()
        val left = plan.expirySec - clockSec()
        return "THORChain DRY RUN, nothing was signed or sent.\n\n" +
            "Checks passed just now:\n" +
            "- vault address agreed by at least ${ThorQuorum.MIN_NODES} THORChain data sources\n" +
            "- chain not paused, quote not expired (${left / 60} min ${left % 60} s left)\n" +
            "- amount above the quote's minimum, fees under the ${ThorGuard.MAX_FEE_PERCENT}% safety ceiling\n\n" +
            "Fees: ${feePercentText(plan)} of the swap" + (if (feePercent(plan) > ThorGuard.WARN_FEE_PERCENT) " (HIGH: mostly a fixed payout cost; a larger amount costs less in percent)" else "") + "\n\n" +
            "Vault: ${plan.vault}\n" +
            (if (plan.router.isNotEmpty()) "Router contract: ${plan.router}\n" else "") +
            "Memo (${plan.memo.length} bytes): ${plan.memo}\n" +
            "Your destination (${plan.dest.label}): ${plan.destAddress}\n" +
            "Send: ${amt(plan.amountIn)} ${if (plan.tokenAddress != null) "of token ${plan.tokenAddress}" else plan.from.symbol}\n" +
            "Expected output: ${amt(plan.expectedOut)} ${plan.dest.symbol}\n" +
            "Minimum output (refund below this): ${amt(plan.minOut)} ${plan.dest.symbol}\n" +
            "THORChain fees (in ${plan.dest.symbol}): ${amt(plan.feesTotal)}\n"
    }

    fun toBridgeQuote(plan: ThorPlan, from: SwapAsset, minerFeeRaw: BigInteger, nativeDecimals: Int, needsApproval: Boolean = false): BridgeQuote {
        // THORChain reports fees in the OUTPUT asset: express them as a share of the input for display.
        val gross = plan.expectedOut + plan.feesTotal
        val feeIn = if (gross.signum() == 0) BigInteger.ZERO else plan.amountIn.multiply(plan.feesTotal).divide(gross)
        return BridgeQuote(
            chain = plan.from, destChain = plan.dest, from = from,
            amountInRaw = plan.amountIn, amountOutRaw = plan.expectedOut, feeRaw = feeIn, decimals = 8,
            outSymbol = plan.dest.symbol, etaSeconds = plan.etaSeconds, needsApproval = needsApproval,
            networkFeeRaw = minerFeeRaw, networkFeeSymbol = plan.from.symbol, networkFeeDecimals = nativeDecimals,
            payload = plan, destAddress = plan.destAddress, minOutRaw = plan.minOut,
            note = "Swapped by THORChain, a decentralised exchange network. The wallet sends your ${plan.from.symbol} to THORChain's " +
                "current vault with a memo naming YOUR ${plan.dest.label} address; the vault address was confirmed by " +
                "${ThorQuorum.MIN_NODES} THORChain data sources. Usually takes 5 to 60 minutes. If the price moves more than " +
                "${ThorGuard.SLIPPAGE_BPS / 100}% before it is processed, or the swap fails, THORChain refunds the ${plan.from.symbol} " +
                "to you minus fees. This cannot be undone."
        )
    }

    companion object {
        const val PROVIDER_NOTE = "Swaps between Litecoin, Tron, Bitcoin, Ethereum and Base go through THORChain (a decentralised " +
            "exchange network, third party). Output arrives as the native coin on the destination network, at your own address. " +
            "The wallet builds the memo itself and checks the vault address against several THORChain nodes. Fees (including " +
            "THORChain's outbound fee, which can be large for small amounts) come out of the output. Start with a small amount."
    }
}

/** THORChain's EVM router: native coin goes in through `depositWithExpiry(vault, asset, amount, memo, expiry)`. */
object ThorRouter {
    const val NATIVE_ASSET = "0x0000000000000000000000000000000000000000"
    const val EXPIRY_SECONDS = 900L

    /** Hex calldata (with 0x). For the native coin the same amount must also be sent as the transaction value. */
    fun depositWithExpiry(vault: String, amountWei: BigInteger, memo: String, expirySec: Long, asset: String = NATIVE_ASSET): String {
        require(Regex("0x[0-9a-fA-F]{40}").matches(vault)) { "Bad vault address" }
        require(Regex("0x[0-9a-fA-F]{40}").matches(asset)) { "Bad asset address" }
        require(amountWei.signum() > 0) { "Bad amount" }
        require(memo.isNotEmpty() && memo.all { it.code in 0x20..0x7e }) { "Bad memo" }
        val fn = org.web3j.abi.datatypes.Function(
            "depositWithExpiry",
            listOf(
                org.web3j.abi.datatypes.Address(vault),
                org.web3j.abi.datatypes.Address(asset),
                org.web3j.abi.datatypes.generated.Uint256(amountWei),
                org.web3j.abi.datatypes.Utf8String(memo),
                org.web3j.abi.datatypes.generated.Uint256(BigInteger.valueOf(expirySec))
            ),
            emptyList()
        )
        return org.web3j.abi.FunctionEncoder.encode(fn)
    }

    /** THORChain amounts use 1e8 units; the native EVM coin has 18 decimals, so wei = units * 1e10. */
    fun unitsToWei(units: BigInteger): BigInteger = units.multiply(BigInteger.TEN.pow(10))
}
