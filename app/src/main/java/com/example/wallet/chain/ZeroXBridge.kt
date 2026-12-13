package com.example.wallet.chain

import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger

/** One 0x Cross-Chain API (beta) route with a single bridge step. Nothing in it is trusted until [ZeroXBridgeGuard] has checked it. */
class ZeroXBridgeQuote(
    val provider: String,
    val originChainId: Long,
    val destChainId: Long,
    val sellToken: String,
    val buyToken: String,
    val sellAmount: BigInteger,
    val buyAmount: BigInteger,
    val minBuyAmount: BigInteger,
    val etaSeconds: Long,
    /** True if 0x says the bridge wants a separate native-coin fee. Not supported: such a quote is refused. */
    val hasNativeFee: Boolean,
    val allowanceTarget: String?,
    val to: String,
    val data: String,
    val value: BigInteger
)

/** Everything 0x offered for one pair: the single-bridge routes the wallet can read, and the names of the rest (never signed), for explaining a refusal. */
class ZeroXBridgeOffers(val quotes: List<ZeroXBridgeQuote>, val skipped: List<String>, val raw: String = "")

/** No Across route was available. Carries 0x's raw reply (public data) so the app can offer it for copying when a new provider is to be examined. */
class ZeroXNoAcrossRoute(message: String, val raw: String) : IllegalStateException(message)

/** Marks a [BridgeQuote] that must be executed through the 0x cross-chain route. Carries nothing: everything is re-fetched and re-checked at send time. */
class ZeroXBridgePlan

/**
 * Checks a 0x cross-chain transaction for the ACROSS route, decoded from a real captured quote (test/resources/zerox). Only Across is
 * supported because it is the only provider whose destination, recipient, tokens and amounts are spelled out in the transaction itself.
 * Other providers (Relay hides the destination behind an order id; Mayan was not decoded) are never signed.
 *
 *   to    = AllowanceHolder (pinned)
 *   data  = exec(operator, token, amount, target, data)              operator == target == 0x's BRIDGE Settler (registry feature 5)
 *   data  = BridgeSettler.execute(bytes[] actions, bytes32 id)        selector 0x3cdfaf67, exactly three actions in this order:
 *     1. TRANSFER_FROM (0xc1fb425e): your sell token and the exact amount go to the bridge Settler
 *     2. BASIC (0x38c9c147): 0x's fee, a token transfer of a capped share of the balance (scale 1,000,000) to a 0x address
 *     3. BRIDGE_ERC20_TO_ACROSS (0xed850c26): the pinned Across SpokePool, and the deposit: depositor and recipient are YOU, your sell
 *        token, the output token, amounts, the destination chain id, and an EMPTY message (a message would run code on arrival)
 * Every size, offset and padding byte is checked, so nothing can hide in the encoding. What is NOT known: how the Settler treats
 * the amounts at run time; the checks cap what 0x can take ([MAX_FEE_BPS]) and what the user can lose ([MAX_LOSS_BPS]).
 */
internal object ZeroXBridgeGuard {
    const val ACROSS = "across_v4"
    /** The most 0x may keep, in bps of the amount (it keeps 0.15% in the captured quote). */
    const val MAX_FEE_BPS = 50
    /** The most the whole route may cost (0x fee plus Across's relay fee), in bps of the amount. */
    const val MAX_LOSS_BPS = 200
    /** The same cap on the fee action's own scale (1,000,000 = 100%): the captured quote has 1500 = 0.15%. */
    private const val MAX_FEE_PER_MILLION = 5000

    /**
     * The Across SpokePool of each supported origin chain. Ethereum, Base, Arbitrum and Polygon come from the app's own pinned list
     * ([AcrossRoutes], EIP-55 checked in its tests). BNB Chain's is from Across's documentation ("Integrate BNB Smart Chain"), which
     * names 0x4e8E101924eDE233C13e2D8622DC8aED2872d505, and it is the contract the captured 0x quote deposits into. [AcrossRoutes] keeps
     * its BNB entry empty because LI.FI, not the wallet, calls the SpokePool there; this map is only for checking 0x's deposit.
     */
    fun spokePool(chainId: Long): String? =
        if (chainId == 56L) "0x4e8e101924ede233c13e2d8622dc8aed2872d505"
        else AcrossRoutes.MAINNET.firstOrNull { it.chainId == chainId }?.spokePool?.takeIf { it.isNotBlank() }

    /** Bridge Settler = registry feature 5 (the taker Settler used for plain swaps is feature 2). */
    const val BRIDGE_FEATURE = 5

    private const val INNER = "3cdfaf67"
    private const val TRANSFER_FROM = "c1fb425e"
    private const val BASIC = "38c9c147"
    private const val ACROSS_ACTION = "ed850c26"
    private const val ERC20_TRANSFER = "a9059cbb"
    private const val ACROSS_TAG = "1dc0de"

    fun parse(json: String): List<ZeroXBridgeQuote> = parseOffers(json).quotes

    fun parseOffers(json: String): ZeroXBridgeOffers {
        val o = runCatching { JSONObject(json) }.getOrElse { throw IOException("0x sent something that is not JSON.") }
        if (!o.optBoolean("liquidityAvailable", false)) throw IllegalStateException("0x has no cross-chain route for this pair and amount.")
        val quotes = o.optJSONArray("quotes") ?: throw IllegalStateException("0x sent no quotes.")
        val allowance = if (o.isNull("allowanceTarget")) null else o.optString("allowanceTarget").ifBlank { null }
        val out = ArrayList<ZeroXBridgeQuote>()
        val skipped = ArrayList<String>()
        for (i in 0 until quotes.length()) {
            val q = quotes.optJSONObject(i) ?: continue
            val parsed = runCatching { parseOne(q, allowance) }.getOrNull()
            if (parsed != null) out.add(parsed) else skipped.add(labelOf(q))
        }
        return ZeroXBridgeOffers(out, skipped.distinct(), json)
    }

    /** "swap+relay" style label for a route the wallet cannot read (several steps, or not an EVM transaction). Only names, no data. */
    private fun labelOf(q: JSONObject): String = runCatching {
        val steps = q.getJSONArray("steps")
        (0 until steps.length()).joinToString("+") { i ->
            val s = steps.getJSONObject(i)
            if (s.optString("type") == "bridge") s.optString("provider", "bridge") else s.optString("type", "step")
        }.ifBlank { "unknown" }
    }.getOrDefault("unknown").take(60)

    private fun parseOne(q: JSONObject, allowanceTarget: String?): ZeroXBridgeQuote {
        fun big(s: String?): BigInteger = s?.takeIf { it.isNotBlank() && it.all { c -> c in '0'..'9' } }?.let { BigInteger(it) }
            ?: throw IllegalStateException("bad number")
        val steps = q.getJSONArray("steps")
        check(steps.length() == 1)
        val s = steps.getJSONObject(0)
        check(s.getString("type") == "bridge")
        val tx = q.getJSONObject("transaction")
        check(tx.getString("chainType") == "evm")
        val d = tx.getJSONObject("details")
        val fees = q.optJSONObject("fees")
        return ZeroXBridgeQuote(
            provider = s.getString("provider"),
            originChainId = s.getLong("originChainId"),
            destChainId = s.getLong("destinationChainId"),
            sellToken = s.getString("sellToken"),
            buyToken = s.getString("buyToken"),
            sellAmount = big(q.optString("sellAmount")),
            buyAmount = big(q.optString("buyAmount")),
            minBuyAmount = big(q.optString("minBuyAmount")),
            etaSeconds = q.optLong("estimatedTimeSeconds", 0L),
            hasNativeFee = fees != null && !fees.isNull("bridgeNativeFee"),
            allowanceTarget = allowanceTarget,
            to = d.getString("to"),
            data = d.getString("data"),
            value = big(d.optString("value", "0"))
        )
    }

    /** Everything a valid Across route says, decoded. Null from [decode] means the data is not exactly that shape. */
    class Decoded(
        val operator: String, val execToken: String, val execAmount: BigInteger,
        val transferRecipient: String, val transferToken: String, val transferAmount: BigInteger,
        val feeToken: String, val feePerMillion: BigInteger, val feePool: String, val feeRecipient: String,
        val spokePool: String, val depositor: String, val recipient: String,
        val inputToken: String, val outputToken: String,
        val inputAmount: BigInteger, val outputAmount: BigInteger, val destChainId: BigInteger
    )

    fun decode(data: String): Decoded? = decodeDetailed(data).first

    /** Like [decode], and when the data is not the captured shape, which part was not recognised (public data only, safe to show). */
    fun decodeDetailed(data: String): Pair<Decoded?, String?> {
        fun no(why: String): Pair<Decoded?, String?> = null to why
        val exec = ZeroXGuard.decodeExec(data) ?: return no("not an AllowanceHolder exec call")
        val actions = actionsOf(exec.inner) ?: return no("the Bridge Settler call is not the captured three actions; inner call ${exec.inner.take(8)}, ${exec.inner.length / 2} bytes, actions: ${describeActions(exec.inner)}")
        if (exec.operator != exec.target) return no("operator and target are different contracts")

        // 1. TRANSFER_FROM(recipient, permit(token, amount, nonce, deadline), signature): no signature, nonce 0
        val t = actions[0]
        if (t.length != 228 * 2 || !t.startsWith(TRANSFER_FROM)) return no("step 1 (token transfer into the Settler) has another shape: ${t.take(8)}, ${t.length / 2} bytes")
        fun tw(i: Int) = t.substring(8 + i * 64, 8 + (i + 1) * 64)
        if (BigInteger(tw(3), 16).signum() != 0 || BigInteger(tw(5), 16) != BigInteger.valueOf(0xc0) || BigInteger(tw(6), 16).signum() != 0) return no("step 1 carries a permit or signature")

        // 2. BASIC(sellToken, bps, pool, offset, data) with data = transfer(feeRecipient, 0) (the amount is filled in from bps at run time)
        val f = actions[1]
        if (f.length != 292 * 2 || !f.startsWith(BASIC)) return no("step 2 (0x fee) has another shape: ${f.take(8)}, ${f.length / 2} bytes")
        fun fw(i: Int) = f.substring(8 + i * 64, 8 + (i + 1) * 64)
        if (BigInteger(fw(3), 16) != BigInteger.valueOf(0x24) || BigInteger(fw(4), 16) != BigInteger.valueOf(0xa0) ||
            BigInteger(fw(5), 16) != BigInteger.valueOf(0x44)) return no("step 2 (0x fee) has other offsets")
        val call = f.substring(8 + 6 * 64, 8 + 6 * 64 + 68 * 2)
        if (!call.startsWith(ERC20_TRANSFER) || BigInteger(call.substring(72, 136), 16).signum() != 0) return no("step 2 (0x fee) is not a plain token transfer")
        if (f.substring(8 + 6 * 64 + 68 * 2).any { it != '0' }) return no("step 2 (0x fee) has extra data")

        // 3. BRIDGE_ERC20_TO_ACROSS(spokePool, depositData)
        val a = actions[2]
        if (!a.startsWith(ACROSS_ACTION) || a.length < 8 + 3 * 64) return no(
            if (a.startsWith(BASIC)) "step 3 is a generic call to another contract (${a.take(8)}, ${a.length / 2} bytes) instead of the Across deposit, so the transaction does not show where your funds go"
            else "step 3 is not the Across deposit: ${a.take(8)}, ${a.length / 2} bytes"
        )
        fun aw(i: Int) = a.substring(8 + i * 64, 8 + (i + 1) * 64)
        if (BigInteger(aw(1), 16) != BigInteger.valueOf(0x40)) return no("step 3 (Across deposit) has other offsets")
        val len = BigInteger(aw(2), 16)
        if (len < BigInteger.valueOf(416L) || len > BigInteger.valueOf(424L)) return no("step 3 (Across deposit) is $len bytes, not 416 to 424") // 13 words plus at most an 8-byte integrator tag
        val l = len.toInt()
        val padded = (l + 31) / 32 * 32
        if (a.length != 8 + 3 * 64 + padded * 2) return no("step 3 (Across deposit) has the wrong length")
        if (a.substring(8 + 3 * 64 + l * 2).any { it != '0' }) return no("step 3 (Across deposit) has extra data")
        val dep = a.substring(8 + 3 * 64, 8 + 3 * 64 + l * 2)
        fun dw(i: Int) = dep.substring(i * 64, (i + 1) * 64)
        // depositV3 head: depositor, recipient, inputToken, outputToken, inputAmount, outputAmount, destinationChainId, exclusiveRelayer,
        // quoteTimestamp, fillDeadline, exclusivityParameter, message offset, then the message itself (empty) and Across's integrator tag.
        if (BigInteger(dw(11), 16) != BigInteger.valueOf(0x180) || BigInteger(dw(12), 16).signum() != 0) return no("the Across deposit carries a message, which would run code on arrival")
        val suffix = dep.substring(13 * 64)
        if (suffix.isNotEmpty() && !suffix.startsWith(ACROSS_TAG)) return no("the Across deposit ends with an unknown tag")

        val decoded = Decoded(
            operator = exec.operator, execToken = exec.token, execAmount = exec.amount,
            transferRecipient = addr(tw(0)) ?: return no("an address in the call is malformed"), transferToken = addr(tw(1)) ?: return no("an address in the call is malformed"), transferAmount = BigInteger(tw(2), 16),
            feeToken = addr(fw(0)) ?: return no("an address in the call is malformed"), feePerMillion = BigInteger(fw(1), 16), feePool = addr(fw(2)) ?: return no("an address in the call is malformed"),
            feeRecipient = addr(call.substring(8, 72)) ?: return no("an address in the call is malformed"),
            spokePool = addr(aw(0)) ?: return no("an address in the call is malformed"), depositor = addr(dw(0)) ?: return no("an address in the call is malformed"), recipient = addr(dw(1)) ?: return no("an address in the call is malformed"),
            inputToken = addr(dw(2)) ?: return no("an address in the call is malformed"), outputToken = addr(dw(3)) ?: return no("an address in the call is malformed"),
            inputAmount = BigInteger(dw(4), 16), outputAmount = BigInteger(dw(5), 16), destChainId = BigInteger(dw(6), 16)
        )
        return decoded to null
    }

    /** The first four bytes of each action of a Bridge Settler call, read leniently, to show what was there when the shape is not the captured one. */
    fun describeActions(inner: String): String = runCatching {
        if (!inner.startsWith(INNER)) return@runCatching "not execute()"
        val body = inner.substring(8)
        val count = BigInteger(body.substring(128, 192), 16).toInt()
        if (count < 0 || count > 12) return@runCatching "$count actions"
        (0 until count).joinToString(",") { i ->
            val off = BigInteger(body.substring(192 + i * 64, 192 + (i + 1) * 64), 16).toInt()
            val st = 192 + off * 2
            body.substring(st + 64, st + 64 + 8)
        } + " (${count} actions)"
    }.getOrDefault("unreadable")

    /** The three actions of BridgeSettler.execute, with every offset canonical and every padding byte zero. Null otherwise. */
    private fun actionsOf(inner: String): List<String>? {
        if (!inner.startsWith(INNER)) return null
        val body = inner.substring(8)
        if (body.length % 64 != 0 || body.length < 192) return null
        if (BigInteger(body.substring(0, 64), 16) != BigInteger.valueOf(0x40)) return null
        if (BigInteger(body.substring(128, 192), 16) != BigInteger.valueOf(3)) return null
        var expected = 3 * 32
        if (body.length < 192 + expected * 2) return null
        val out = ArrayList<String>()
        for (i in 0 until 3) {
            if (BigInteger(body.substring(192 + i * 64, 192 + (i + 1) * 64), 16) != BigInteger.valueOf(expected.toLong())) return null
            val st = 192 + expected * 2
            if (body.length < st + 64) return null
            val len = BigInteger(body.substring(st, st + 64), 16)
            if (len.bitLength() > 20) return null
            val l = len.toInt()
            val padded = (l + 31) / 32 * 32
            if (body.length < st + 64 + padded * 2) return null
            if (body.substring(st + 64 + l * 2, st + 64 + padded * 2).any { it != '0' }) return null
            out.add(body.substring(st + 64, st + 64 + l * 2))
            expected += 32 + padded
        }
        return if (body.length == 192 + expected * 2) out else null
    }

    /**
     * True if [outAmount] (in [outDecimals] units) is at least (100 - [MAX_LOSS_BPS]/100)% of [amountIn] (in [inDecimals] units). The two
     * sides can have different decimals (BNB Chain's USDC has 18, Base's has 6), so both are compared on a common scale.
     */
    fun payoutIsEnough(amountIn: BigInteger, inDecimals: Int, outAmount: BigInteger, outDecimals: Int): Boolean {
        val left = outAmount.multiply(BigInteger.TEN.pow(inDecimals)).multiply(BigInteger.valueOf(10_000L))
        val right = amountIn.multiply(BigInteger.TEN.pow(outDecimals)).multiply(BigInteger.valueOf((10_000 - MAX_LOSS_BPS).toLong()))
        return left >= right
    }

    /** Returns an error message, or null if the quote does exactly what the user asked for. */
    fun validate(
        q: ZeroXBridgeQuote, originChainId: Long, destChainId: Long, spokePool: String, user: String,
        sellToken: String, buyToken: String, amountIn: BigInteger, inDecimals: Int, outDecimals: Int
    ): String? {
        val holder = ZeroXGuard.ALLOWANCE_HOLDER[originChainId] ?: return "0x is not enabled on this network"
        if (q.provider != ACROSS) return "Only Across routes can be checked, so ${q.provider} is not used"
        if (spokePool.isBlank()) return "No Across SpokePool is known for this network"
        if (q.originChainId != originChainId || q.destChainId != destChainId ||
            !q.sellToken.equals(sellToken, true) || !q.buyToken.equals(buyToken, true) || q.sellAmount != amountIn) {
            return "The 0x quote does not match what was asked"
        }
        if (!q.to.equals(holder, true)) return "Unexpected 0x contract address"
        if (q.allowanceTarget != null && !q.allowanceTarget.equals(holder, true)) return "Unexpected 0x allowance target"
        if (q.value.signum() != 0 || q.hasNativeFee) return "The 0x route wants a native-coin payment, which is not supported"
        val (decoded, why) = decodeDetailed(q.data)
        val d = decoded ?: return "Unrecognised 0x bridge call data (${SwapGuard.describeCall(q.data)}): $why"
        if (!d.execToken.equals(sellToken, true) || d.execAmount != amountIn) return "The 0x call moves a different token or amount than you chose"
        if (!d.transferToken.equals(sellToken, true) || d.transferAmount != amountIn || d.transferRecipient != d.operator) {
            return "The 0x bridge does not receive exactly what you chose"
        }
        if (!d.feeToken.equals(sellToken, true) || !d.feePool.equals(sellToken, true)) return "The 0x fee step touches a different token"
        if (d.feePerMillion > BigInteger.valueOf(MAX_FEE_PER_MILLION.toLong())) return "The 0x fee is larger than the allowed ${MAX_FEE_BPS / 100.0}%"
        if (!d.spokePool.equals(spokePool, true)) return "The bridge contract is not the pinned Across SpokePool"
        if (!d.depositor.equals(user, true) || !d.recipient.equals(user, true)) return "The 0x route would send the funds to a different address"
        if (!d.inputToken.equals(sellToken, true) || !d.outputToken.equals(buyToken, true)) return "The 0x route uses different tokens than you chose"
        if (d.destChainId != BigInteger.valueOf(destChainId)) return "The 0x route goes to a different network"
        if (d.inputAmount > amountIn || d.inputAmount.multiply(BigInteger.valueOf(10_000)) < amountIn.multiply(BigInteger.valueOf((10_000 - MAX_FEE_BPS).toLong()))) {
            return "The 0x route deposits less than the allowed share of your amount"
        }
        if (d.outputAmount < q.minBuyAmount || !payoutIsEnough(amountIn, inDecimals, d.outputAmount, outDecimals)) {
            return "The 0x route would pay out too little (more than ${MAX_LOSS_BPS / 100.0}% cost)"
        }
        return null
    }

    /** The bridge Settler the quote calls, for the provider to confirm against 0x's on-chain registry (feature 5). */
    fun settlerOf(data: String): String? = ZeroXGuard.settlerOf(data)

    /** "0x…" lower-case address from a 32-byte word, or null if the 12 padding bytes are not zero. */
    private fun addr(word: String): String? = if (word.take(24).all { it == '0' }) "0x" + word.substring(24) else null
}
