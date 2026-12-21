package com.example.wallet.walletconnect

import java.math.BigInteger

/**
 * Verifies ONE form of Uniswap swap that an app can send through WalletConnect: the Universal Router 2.1 call `execute(commands, inputs, deadline)` with exactly
 * two commands, WRAP_ETH then V3_SWAP_EXACT_IN, that turn the ETH sent with the call into a token that arrives at the user's own address.
 *
 * The check is a rebuild: the values (recipient, amounts, path, deadline) are read from the call, the whole call is encoded again from those values in the
 * one canonical layout, and the call is accepted only if the app's data starts with exactly those bytes. Any other command, flag, extra input, offset or
 * padding makes the bytes differ and the call is refused. The only thing allowed after the canonical bytes is the short tag Uniswap's app appends
 * ("unix" + a few bytes), which the router never reads; it is dropped, and the wallet sends the canonical bytes only.
 *
 * What it guarantees: the call goes to the router address pinned for the network; all the ETH sent is wrapped and swapped; the output goes to the user's
 * address (or to msg.sender, which is the user); the path starts at the network's wrapped-native token and passes only the usual fee tiers; the minimum
 * output is above zero; the deadline is not past and not more than a day away. What it does not guarantee: the price. The minimum output is the app's own
 * slippage choice, so the caller shows it and, where it has market prices, compares it with the value sent.
 *
 * Two more forms are verified the same way, both a Uniswap v4 swap through one to three pools (command V4_SWAP with the actions SWAP_EXACT_IN, SETTLE, TAKE), none with
 * a hook contract, paid out to the user's address: one swaps the native coin directly, the other first wraps it (WRAP_ETH, then V4_SWAP of the
 * wrapped coin). Hook contracts can change what a swap does, so any pool with a hook is refused.
 *
 * Source of the layouts: three real requests captured from Uniswap's app on Sepolia (2026-12-20 and 2026-12-21), one for each form. Router addresses: the Universal Router 2.1.2 release notes
 * (github.com/Uniswap/universal-router, the 2.1 line has no ABI changes between 2.1.1 and 2.1.2). Only Sepolia has been captured; the other networks use the
 * same router version, and a different form from the app is simply refused.
 */
object WcUniswap {
    class Router(val address: String, val wrappedNative: String)

    /** Universal Router 2.1.2 and the wrapped-native token per network. The wrapped-native tokens are from Uniswap's deployment pages; Sepolia's also equals the captured path. */
    val ROUTERS: Map<Long, Router> = mapOf(
        1L to Router("0x23617e59A5925b2A4Bf75d73ff6711cD0b29De85", "0xC02aaA39b223FE8D0A0e5C4F27eAD9083C756Cc2"),
        42161L to Router("0x2d01411773c8C24805306E89A41F7855C3c4Fe65", "0x82aF49447D8a07e3bd95BD0d56f35241523fBab1"),
        8453L to Router("0xd6145b2D3F379919E8CdEda7B97e37c4b2Ca9c40", "0x4200000000000000000000000000000000000006"),
        11155111L to Router("0x7E4f6c5e954Da5c61B3423D81E2277431Ac043f3", "0xfFf9976782d46CC05630D1f6eBAb18b2324d6B14"),
        84532L to Router("0x8702463e73f74d0b6765aBceb314Ef07aCb92650", "0x4200000000000000000000000000000000000006")
    )

    class Swap(
        val router: String,
        val amountInWei: BigInteger,
        val tokenOut: String,
        /** Every token on the path in order, first the wrapped-native token, last [tokenOut]; lowercase. */
        val path: List<String>,
        /** Pool fee tier of each hop in hundredths of a basis point (500 = 0.05%). */
        val fees: List<Int>,
        val amountOutMin: BigInteger,
        val deadlineSec: Long,
        /** 0x + selector + the canonical encoding: exactly what is sent, without the app's trailing tag. */
        val canonicalData: String,
        /** 3 for the wrap-and-swap form through v3 pools, 4 for the single v4 pool form. */
        val poolVersion: Int = 3
    )

    sealed class Result {
        class Ok(val swap: Swap) : Result()
        class Refused(val reason: String) : Result()
    }

    const val SELECTOR = "3593564c"
    private const val SUFFIX_MARKER = "756e6978" // "unix"
    private const val MAX_SUFFIX_BYTES = 64
    private val FEE_TIERS = setOf(100, 500, 3000, 10000)
    private const val MAX_HOPS = 3
    private const val MAX_V4_HOPS = 3
    private const val V4_COMMAND = "10"
    private const val V4_WRAPPED_COMMANDS = "0b10" // WRAP_ETH, then V4_SWAP of the wrapped coin
    /** Pool fee (hundredths of a basis point) to tick spacing for the usual Uniswap v4 pools. Other combinations are refused. */
    private val V4_POOLS = mapOf(100 to 1, 500 to 10, 3000 to 60, 10000 to 200)
    private const val ONE_DAY_SEC = 24 * 60 * 60L
    private val ADDRESS_THIS = BigInteger.valueOf(2) // the router itself
    private val MSG_SENDER = BigInteger.ONE // the router's stand-in for whoever sent the transaction

    private fun refuse(reason: String): Result = Result.Refused(reason)

    /** Names of the Universal Router commands, for refusals only (so the user sees what the app asked for). Unknown ones show as hex. */
    private val COMMAND_NAMES = mapOf(
        0x00 to "V3_SWAP_EXACT_IN", 0x01 to "V3_SWAP_EXACT_OUT", 0x02 to "PERMIT2_TRANSFER_FROM", 0x03 to "PERMIT2_PERMIT_BATCH", 0x04 to "SWEEP",
        0x05 to "TRANSFER", 0x06 to "PAY_PORTION", 0x08 to "V2_SWAP_EXACT_IN", 0x09 to "V2_SWAP_EXACT_OUT", 0x0a to "PERMIT2_PERMIT",
        0x0b to "WRAP_ETH", 0x0c to "UNWRAP_WETH", 0x10 to "V4_SWAP"
    )

    /** The one thing allowed after the canonical bytes: the short tag Uniswap's app adds ("unix" + a few bytes), which the router never reads. */
    private fun suffixOk(suffix: String): Boolean =
        suffix.isEmpty() || (suffix.length % 2 == 0 && suffix.length / 2 <= MAX_SUFFIX_BYTES && suffix.startsWith(SUFFIX_MARKER))

    private class Hop(val token: BigInteger, val fee: Int, val tickSpacing: Int)

    /**
     * The v4 swap: V4_SWAP with the actions SWAP_EXACT_IN (one to three path hops), SETTLE, TAKE (the last token, to the recipient). With [wrappedNative] null
     * the swap pays in the native coin directly (one command); otherwise the router first wraps the ETH (WRAP_ETH, a second input) and the swap pays in the
     * wrapped coin from the router's own balance (payerIsUser = false). Each hop is a PathKey of six words: the token it ends in, fee, tick spacing, no hook,
     * empty hook data. All lengths and offsets are computed here and the result is compared with the app's bytes, so a layout mistake can only refuse, never accept.
     */
    private fun encodeV4(
        deadline: BigInteger, amountIn: BigInteger, amountOutMin: BigInteger, hops: List<Hop>, recipient: BigInteger, wrappedNative: BigInteger?
    ): String {
        val n = hops.size
        val wrapped = wrappedNative != null
        val currencyIn = wrappedNative ?: BigInteger.ZERO
        val tokenOut = hops.last().token
        val heads = (0 until n).joinToString("") { w(32L * n + 192L * it) }
        val elements = hops.joinToString("") { w(it.token) + w(it.fee.toLong()) + w(it.tickSpacing.toLong()) + w(0L) + w(0xa0L) + w(0L) }
        val p0 = w(0x20L) + w(currencyIn) + w(0xa0L) + w(0xa0L + 32 + 224L * n) + w(amountIn) + w(amountOutMin) +   // ExactInputParams: currencyIn, offsets, amounts
            w(n.toLong()) + heads + elements +                                                                       // the path
            w(0L)                                                                                                    // maxHopSlippage = []
        val p0Len = (p0.length / 2).toLong()
        val p1 = w(currencyIn) + w(0L) + w(if (wrapped) 0L else 1L)                                                  // SETTLE(currency in, open delta, payer: user or router)
        val p2 = w(tokenOut) + w(recipient) + w(0L)                                                                  // TAKE(token out, recipient, open delta)
        val p1Offset = 0x60L + 32 + p0Len
        val p2Offset = p1Offset + 32 + 96
        val input0 = w(0x40L) + w(0x80L) + w(3L) + "070b0e" + "0".repeat(58) +
            w(3L) + w(0x60L) + w(p1Offset) + w(p2Offset) +
            w(p0Len) + p0 + w(0x60L) + p1 + w(0x60L) + p2
        val inputLen = (input0.length / 2).toLong()
        if (!wrapped) return w(0x60L) + w(0xa0L) + w(deadline) + w(1L) + V4_COMMAND + "0".repeat(62) + w(1L) + w(0x20L) + w(inputLen) + input0
        return w(0x60L) + w(0xa0L) + w(deadline) + w(2L) + V4_WRAPPED_COMMANDS + "0".repeat(60) +
            w(2L) + w(0x40L) + w(0xa0L) +
            w(0x40L) + w(ADDRESS_THIS) + w(amountIn) +                                                              // WRAP_ETH(recipient = router, amount)
            w(inputLen) + input0
    }

    private fun verifyV4(router: Router, user: String, valueWei: BigInteger, b: String, nowSec: Long, wrapped: Boolean): Result {
        fun word(i: Int): BigInteger? = if (i >= 0 && b.length >= 64 * (i + 1)) BigInteger(b.substring(64 * i, 64 * i + 64), 16) else null
        val unreadable = refuse("The v4 swap call is not in the form this wallet can verify.")
        val inputBase = if (wrapped) 12 else 8   // the V4_SWAP input starts after the WRAP_ETH input when there is one
        val p0 = inputBase + 9                   // the swap parameters
        fun isWord(i: Int, v: Long) = word(i) == BigInteger.valueOf(v)

        // the fixed frame of the call must be there before any field is read, so a different layout is never mistaken for one with odd fields
        if (!isWord(inputBase, 0x40) || !isWord(inputBase + 1, 0x80) || !isWord(inputBase + 2, 3) || !isWord(inputBase + 4, 3) || !isWord(p0, 0x20) || !isWord(p0 + 2, 0xa0)) {
            return unreadable
        }
        val nWord = word(p0 + 6) ?: return unreadable
        if (nWord.signum() == 0 || nWord.bitLength() > 8 || nWord.toInt() > MAX_V4_HOPS) {
            return refuse("This v4 swap goes through ${if (nWord.bitLength() > 8) "too many" else nWord.toString()} pools; this wallet verifies one to $MAX_V4_HOPS.")
        }
        val n = nWord.toInt()
        val deadline = word(2) ?: return unreadable
        val amountIn = word(p0 + 4) ?: return unreadable
        val amountOutMin = word(p0 + 5) ?: return unreadable
        val recipient = word(inputBase + 30 + 7 * (n - 1)) ?: return unreadable
        val hops = ArrayList<Hop>()
        for (i in 0 until n) {
            val e = p0 + 7 + n + 6 * i
            val token = word(e) ?: return unreadable
            val feeWord = word(e + 1) ?: return unreadable
            val tickWord = word(e + 2) ?: return unreadable
            val hooks = word(e + 3) ?: return unreadable
            if (hooks.signum() != 0) return refuse("A pool on the route uses a hook contract, which can change what a swap does. This wallet does not accept pools with hooks.")
            if (token.signum() == 0 || token.bitLength() > 160) return refuse("The route passes through a token this wallet cannot identify.")
            if (feeWord.bitLength() > 24 || tickWord.bitLength() > 24) return unreadable
            if (V4_POOLS[feeWord.toInt()] != tickWord.toInt()) return refuse("The route uses a pool (fee and tick spacing) that this wallet does not recognise.")
            hops.add(Hop(token, feeWord.toInt(), tickWord.toInt()))
        }

        val userValue = try { BigInteger(user.removePrefix("0x"), 16) } catch (e: NumberFormatException) { return refuse("Your address is not readable.") }
        if (amountIn != valueWei) return refuse("The amount in the swap does not match the ETH sent with it.")
        if (amountOutMin.signum() <= 0) return refuse("The swap accepts any output (minimum received is zero).")
        if (recipient != userValue && recipient != MSG_SENDER) return refuse("The swap would send the tokens to an address that is not yours.")
        if (deadline.bitLength() > 62) return unreadable
        val deadlineSec = deadline.toLong()
        if (deadlineSec < nowSec) return refuse("The swap's deadline has already passed.")
        if (deadlineSec > nowSec + ONE_DAY_SEC) return refuse("The swap's deadline is more than a day away.")

        val wrappedValue = if (wrapped) BigInteger(router.wrappedNative.removePrefix("0x"), 16) else null
        val tokenOut = hops.last().token
        if (tokenOut == (wrappedValue ?: BigInteger.ZERO)) return refuse("The swap ends in the coin it starts from.")
        val expected = encodeV4(deadline, valueWei, amountOutMin, hops, recipient, wrappedValue)
        if (!b.startsWith(expected)) return refuse("The call is not the plain v4 swap form this wallet verifies (other actions, inputs or settings are present).")
        if (!suffixOk(b.substring(expected.length))) return refuse("The call has extra bytes after the swap that this wallet does not recognise.")
        fun addr(v: BigInteger) = "0x" + v.toString(16).padStart(40, '0')
        val start = if (wrapped) router.wrappedNative.lowercase() else "0x" + "0".repeat(40)
        return Result.Ok(
            Swap(
                router = router.address, amountInWei = valueWei, tokenOut = addr(tokenOut), path = listOf(start) + hops.map { addr(it.token) }, fees = hops.map { it.fee },
                amountOutMin = amountOutMin, deadlineSec = deadlineSec, canonicalData = "0x$SELECTOR$expected", poolVersion = 4
            )
        )
    }

    private fun describeCommands(hex: String): String =
        hex.chunked(2).joinToString(", ") { byte ->
            val v = byte.toInt(16)
            (COMMAND_NAMES[v and 0x1f] ?: "0x" + (v and 0x1f).toString(16).padStart(2, '0')) + if (v and 0x80 != 0) " (allowed to fail)" else ""
        }

    private fun w(n: BigInteger): String = n.toString(16).padStart(64, '0')
    private fun w(n: Long): String = w(BigInteger.valueOf(n))

    private fun encode(deadline: BigInteger, wrapAmount: BigInteger, recipient: BigInteger, amountIn: BigInteger, amountOutMin: BigInteger, pathHex: String): String {
        val padded = pathHex + "0".repeat((64 - pathHex.length % 64) % 64)
        val paddedBytes = padded.length / 2
        val len1 = 6 * 32 + 32 + paddedBytes + 32
        return w(0x60L) + w(0xa0L) + w(deadline) +
            w(2L) + "0b00" + "0".repeat(60) +                                  // commands: WRAP_ETH, V3_SWAP_EXACT_IN
            w(2L) + w(0x40L) + w(0xa0L) +                                       // two inputs
            w(0x40L) + w(ADDRESS_THIS) + w(wrapAmount) +                        // WRAP_ETH(recipient = router, amount)
            w(len1.toLong()) + w(recipient) + w(amountIn) + w(amountOutMin) +   // V3_SWAP_EXACT_IN(recipient, amountIn, amountOutMin,
            w(0xc0L) + w(0L) + w(0xc0L + 32 + paddedBytes) +                    //   path, payerIsUser = false, minHopPriceX36 = [])
            w(pathHex.length / 2L) + padded + w(0L)
    }

    fun verify(chainId: Long, user: String, to: String, valueWei: BigInteger, dataHex: String, nowSec: Long): Result {
        val router = ROUTERS[chainId] ?: return refuse("Uniswap swaps through an app are not enabled on this network in this wallet.")
        if (!to.equals(router.address, ignoreCase = true)) return refuse("The call does not go to the Uniswap Universal Router this wallet has pinned for this network.")
        if (valueWei.signum() <= 0) return refuse("A swap of ETH must send ETH with the call.")
        val d = dataHex.lowercase().removePrefix("0x")
        if (!d.startsWith(SELECTOR)) return refuse("The call is not a Universal Router execute call.")
        val b = d.substring(8)
        fun word(i: Int): BigInteger? = if (b.length >= 64 * (i + 1)) BigInteger(b.substring(64 * i, 64 * i + 64), 16) else null
        val unreadable = refuse("The swap call is not in the form this wallet can verify.")

        // say what the call asks for when it is not the one verified pair of commands, before reading any further
        val cmdLenWord = word(3)
        if (word(0) == BigInteger.valueOf(0x60) && cmdLenWord != null && cmdLenWord.bitLength() < 6 && cmdLenWord.toInt() in 1..16) {
            val n = cmdLenWord.toInt()
            if (b.length >= 64 * 4 + 2 * n) {
                val cmds = b.substring(64 * 4, 64 * 4 + 2 * n)
                if (cmds == V4_COMMAND) return verifyV4(router, user, valueWei, b, nowSec, wrapped = false)
                if (cmds == V4_WRAPPED_COMMANDS) return verifyV4(router, user, valueWei, b, nowSec, wrapped = true)
                if (cmds != "0b00") {
                    return refuse("This swap uses the commands ${describeCommands(cmds)}. This wallet verifies only (1) WRAP_ETH followed by V3_SWAP_EXACT_IN (ETH for a token through one to $MAX_HOPS Uniswap v3 pools) and (2) a Uniswap v4 swap of ETH through one to $MAX_V4_HOPS pools, with or without a WRAP_ETH first; other routes, such as v2 pools, are refused.")
                }
            }
        }

        val deadline = word(2) ?: return unreadable
        val wrapAmount = word(10) ?: return unreadable
        val recipient = word(12) ?: return unreadable
        val amountIn = word(13) ?: return unreadable
        val amountOutMin = word(14) ?: return unreadable
        val pathLen = word(18) ?: return unreadable
        if (pathLen.bitLength() > 8) return unreadable
        val len = pathLen.toInt()
        if (len < 43 || len > 20 + 23 * MAX_HOPS || (len - 20) % 23 != 0) return refuse("The swap path is not one this wallet verifies (one to $MAX_HOPS pools).")
        val pathStart = 19 * 64
        if (b.length < pathStart + len * 2) return unreadable
        val pathHex = b.substring(pathStart, pathStart + len * 2)

        val userValue = try { BigInteger(user.removePrefix("0x"), 16) } catch (e: NumberFormatException) { return refuse("Your address is not readable.") }
        if (recipient != userValue && recipient != MSG_SENDER) return refuse("The swap would send the tokens to an address that is not yours.")
        if (wrapAmount != valueWei || amountIn != valueWei) return refuse("The amounts in the swap do not match the ETH sent with it.")
        if (amountOutMin.signum() <= 0) return refuse("The swap accepts any output (minimum received is zero).")
        if (deadline.bitLength() > 62) return unreadable
        val deadlineSec = deadline.toLong()
        if (deadlineSec < nowSec) return refuse("The swap's deadline has already passed.")
        if (deadlineSec > nowSec + ONE_DAY_SEC) return refuse("The swap's deadline is more than a day away.")

        val tokens = ArrayList<String>()
        val fees = ArrayList<Int>()
        tokens.add("0x" + pathHex.substring(0, 40))
        var pos = 40
        while (pos < pathHex.length) {
            fees.add(pathHex.substring(pos, pos + 6).toInt(16))
            tokens.add("0x" + pathHex.substring(pos + 6, pos + 46))
            pos += 46
        }
        if (!tokens.first().equals(router.wrappedNative, ignoreCase = true)) return refuse("The swap does not start from the wrapped coin of this network.")
        if (tokens.last().equals(tokens.first(), ignoreCase = true)) return refuse("The swap ends in the token it starts from.")
        if (fees.any { it !in FEE_TIERS }) return refuse("The swap uses a pool fee tier this wallet does not recognise.")

        val expected = encode(deadline, valueWei, recipient, valueWei, amountOutMin, pathHex)
        if (!b.startsWith(expected)) return refuse("The call is not the plain wrap-ETH-then-swap form this wallet verifies (other commands, flags or inputs are present).")
        val suffix = b.substring(expected.length)
        if (!suffixOk(suffix)) return refuse("The call has extra bytes after the swap that this wallet does not recognise.")
        return Result.Ok(
            Swap(
                router = router.address, amountInWei = valueWei, tokenOut = tokens.last(), path = tokens.map { it.lowercase() }, fees = fees,
                amountOutMin = amountOutMin, deadlineSec = deadlineSec, canonicalData = "0x$SELECTOR$expected"
            )
        )
    }
}
