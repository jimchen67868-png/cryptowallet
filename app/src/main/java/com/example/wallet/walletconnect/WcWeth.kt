package com.example.wallet.walletconnect

import java.math.BigInteger

/**
 * Wrapping and unwrapping the network's coin (ETH to WETH and back), which Uniswap's app asks for when you "wrap". Both calls go to the wrapped-coin contract
 * pinned for the network (the same address [WcUniswap] pins) and are fully readable from the request:
 *
 *  - `deposit()` with ETH attached: the contract mints the same amount of WETH to whoever sent the call. There is no recipient field to get wrong.
 *  - `withdraw(uint256 amount)` with no ETH attached: the contract burns that much of the sender's WETH and sends the ETH back to the sender.
 *
 * Anything else sent to that contract is not handled here ([decode] returns null) and goes through the normal rules. Like the swap forms, the call must be
 * exactly the selector (and the one amount), optionally followed by the short tag Uniswap's app appends ("unix" + a few bytes), which the contract never reads;
 * the wallet sends the canonical bytes without it.
 *
 * Source: a real request captured from Uniswap's app on Sepolia (2026-12-21) for deposit(). withdraw(uint256) is the standard WETH9 function with a plain
 * ABI encoding; it was not captured.
 */
object WcWeth {
    sealed class Decoded {
        /** Wrap [amountWei] of the coin. [data] is the canonical call data to send. */
        class Wrap(val wrappedNative: String, val amountWei: BigInteger, val data: String) : Decoded()
        class Unwrap(val wrappedNative: String, val amountWei: BigInteger, val data: String) : Decoded()
        class Refused(val reason: String) : Decoded()
    }

    private const val DEPOSIT = "d0e30db0"
    private const val WITHDRAW = "2e1a7d4d"
    private const val SUFFIX_MARKER = "756e6978"
    private const val MAX_SUFFIX_BYTES = 64

    private fun suffixOk(suffix: String): Boolean =
        suffix.isEmpty() || (suffix.length % 2 == 0 && suffix.length / 2 <= MAX_SUFFIX_BYTES && suffix.startsWith(SUFFIX_MARKER))

    /** The wrapped-coin contract of a network, if this wallet pins one. */
    fun wrappedNativeOf(chainId: Long): String? = WcUniswap.ROUTERS[chainId]?.wrappedNative

    /** Null if the call is not to the pinned wrapped-coin contract with deposit() or withdraw(uint256); otherwise a verified call or a refusal. */
    fun decode(chainId: Long, to: String, valueWei: BigInteger, dataHex: String): Decoded? {
        val wrapped = wrappedNativeOf(chainId) ?: return null
        if (!to.equals(wrapped, ignoreCase = true)) return null
        val d = dataHex.lowercase().removePrefix("0x")
        when {
            d.startsWith(DEPOSIT) -> {
                if (!suffixOk(d.substring(8))) return Decoded.Refused("The wrap call has extra bytes after it that this wallet does not recognise.")
                if (valueWei.signum() <= 0) return Decoded.Refused("The wrap call sends no ETH, so there is nothing to wrap.")
                return Decoded.Wrap(wrapped, valueWei, "0x$DEPOSIT")
            }
            d.startsWith(WITHDRAW) -> {
                if (d.length < 8 + 64) return Decoded.Refused("The unwrap call is not readable.")
                if (!suffixOk(d.substring(8 + 64))) return Decoded.Refused("The unwrap call has extra bytes after it that this wallet does not recognise.")
                if (valueWei.signum() != 0) return Decoded.Refused("An unwrap must not send ETH with it; this one does.")
                val amount = BigInteger(d.substring(8, 8 + 64), 16)
                if (amount.signum() <= 0) return Decoded.Refused("The unwrap call asks for nothing.")
                return Decoded.Unwrap(wrapped, amount, "0x" + d.substring(0, 8 + 64))
            }
        }
        return null
    }
}
