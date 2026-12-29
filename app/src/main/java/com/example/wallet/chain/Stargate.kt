package com.example.wallet.chain

import org.web3j.crypto.Hash
import java.math.BigInteger

enum class StargateAsset(val symbol: String) { USDC("USDC"), USDT("USDT"), ETH("ETH") }

/** Marks a [BridgeQuote] that is executed through Stargate V2 (LayerZero): one transaction here, the funds arrive there by themselves. */
class StargatePlan(
    val asset: StargateAsset,
    /** LayerZero messaging fee in the source network's native coin, as quoted by the pool. */
    val nativeFeeWei: BigInteger,
    /** The least the destination may receive, in the SOURCE token's own units (the pool refuses to send if it would receive less). */
    val minReceivedLD: BigInteger,
    val expectedReceivedLD: BigInteger,
    /** Economy: ride the bus (batched, cheaper, slower) instead of a taxi. */
    val bus: Boolean = false
)

/**
 * Stargate V2 pools for USDC, USDT and ETH between Ethereum, Base, Arbitrum, Polygon and BNB Chain. Like [Cctp], the wallet builds the whole call
 * itself: `send(SendParam, MessagingFee, refundAddress)` on the pinned pool of the source network, with YOUR address as the recipient. There is
 * nothing to claim; LayerZero delivers it.
 *
 * Sources (2026-12-11): pool addresses, token addresses and decimals are from Stargate's own metadata API
 * (https://mainnet.stargate-api.com/v1/metadata?version=v2) as captured by the user; the Ethereum and Arbitrum USDC pools were also found on
 * Etherscan and Arbiscan under the name "Stargate: Pool USDC". LayerZero endpoint ids are from LayerZero's documentation and address book.
 * Before every quote and send the wallet also asks the pool itself which token it holds (`token()`) and refuses if that is not the pinned token,
 * so a wrong pin makes the route refuse instead of sending. Not offered: Stargate's USDT0 pools on Arbitrum and Polygon (a different token),
 * Solana, Tron, Bitcoin and Litecoin.
 *
 * Calldata is built by hand (no ABI library): the selectors and the byte layout were checked against an independent calculation, see StargateTest.
 */
internal object Stargate {
    const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"
    /** 0.5% below the quoted amount: the pool refuses to send if it would deliver less. */
    const val SLIPPAGE_NUMERATOR = 995L
    const val SLIPPAGE_DENOMINATOR = 1000L

    class Pool(val address: String, val token: String, val decimals: Int)

    private val EIDS = mapOf(Chain.ETH to 30101, Chain.BNB to 30102, Chain.POL to 30109, Chain.ARB to 30110, Chain.BASE to 30184)

    private val POOLS: Map<Pair<Chain, StargateAsset>, Pool> = mapOf(
        (Chain.ETH to StargateAsset.USDC) to Pool("0xc026395860Db2d07ee33e05fE50ed7bD583189C7", "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48", 6),
        (Chain.BASE to StargateAsset.USDC) to Pool("0x27a16dc786820B16E5c9028b75B99F6f604b5d26", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        (Chain.ARB to StargateAsset.USDC) to Pool("0xe8CDF27AcD73a434D661C84887215F7598e7d0d3", "0xaf88d065e77c8cC2239327C5EDb3A432268e5831", 6),
        (Chain.POL to StargateAsset.USDC) to Pool("0x9Aa02D4Fae7F58b8E8f34c66E756cC734DAc7fe4", "0x3c499c542cEF5E3811e1192ce70d8cC03d5c3359", 6),
        // Binance-Peg USDC (18 decimals), the same token the SwapKit route uses
        (Chain.BNB to StargateAsset.USDC) to Pool("0x962Bd449E630b0d928f308Ce63f1A21F02576057", "0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d", 18),
        (Chain.ETH to StargateAsset.USDT) to Pool("0x933597a323Eb81cAe705C5bC29985172fd5A3973", "0xdAC17F958D2ee523a2206206994597C13D831ec7", 6),
        (Chain.BNB to StargateAsset.USDT) to Pool("0x138EB30f73BC423c6455C53df6D89CB01d9eBc63", "0x55d398326f99059fF775485246999027B3197955", 18),
        (Chain.ETH to StargateAsset.ETH) to Pool("0x77b2043768d28E9C9aB44E1aBfC95944bcE57931", ZERO_ADDRESS, 18),
        (Chain.BASE to StargateAsset.ETH) to Pool("0xdc181Bd607330aeeBEF6ea62e03e5e1Fb4B6F7C7", ZERO_ADDRESS, 18),
        (Chain.ARB to StargateAsset.ETH) to Pool("0xA45B5130f36CDcA45667738e2a258AB09f4A5f7F", ZERO_ADDRESS, 18)
    )

    fun eid(chain: Chain): Int? = EIDS[chain]
    fun pool(chain: Chain, asset: StargateAsset): Pool? = POOLS[chain to asset]

    /** The Stargate asset a token (null = the network's native coin) is on this network, or null. */
    fun assetFor(chain: Chain, tokenId: String?): StargateAsset? {
        if (tokenId == null) return if (pool(chain, StargateAsset.ETH) != null) StargateAsset.ETH else null
        return StargateAsset.values().firstOrNull { a -> a != StargateAsset.ETH && pool(chain, a)?.token.equals(tokenId, ignoreCase = true) }
    }

    fun assetsOn(chain: Chain): List<StargateAsset> = StargateAsset.values().filter { pool(chain, it) != null }

    /** Networks where the same asset has a pool too. */
    fun destinations(chain: Chain, asset: StargateAsset): List<Chain> =
        if (pool(chain, asset) == null) emptyList() else Chain.values().filter { it != chain && pool(it, asset) != null }

    /** Rescales an amount between token decimals (the pools move value in 6 "shared" decimals; BNB Chain's tokens have 18). Rounds down. */
    fun convert(amount: BigInteger, fromDecimals: Int, toDecimals: Int): BigInteger =
        if (toDecimals >= fromDecimals) amount.multiply(BigInteger.TEN.pow(toDecimals - fromDecimals))
        else amount.divide(BigInteger.TEN.pow(fromDecimals - toDecimals))

    fun minWithSlippage(received: BigInteger): BigInteger =
        received.multiply(BigInteger.valueOf(SLIPPAGE_NUMERATOR)).divide(BigInteger.valueOf(SLIPPAGE_DENOMINATOR))

    // ---- calldata, written by hand ----

    private const val SP = "(uint32,bytes32,uint256,uint256,bytes,bytes,bytes)"
    private fun selector(signature: String) = Hash.sha3String(signature).removePrefix("0x").substring(0, 8)
    private val SEND = selector("send($SP,(uint256,uint256),address)")
    private val QUOTE_SEND = selector("quoteSend($SP,bool)")
    private val QUOTE_OFT = selector("quoteOFT($SP)")
    val TOKEN_CALL = "0x" + selector("token()")
    val APPROVAL_REQUIRED_CALL = "0x" + selector("approvalRequired()")

    private fun word(n: BigInteger): String {
        require(n.signum() >= 0 && n.bitLength() <= 256) { "Number out of range" }
        return n.toString(16).padStart(64, '0')
    }
    private fun word(n: Long) = word(BigInteger.valueOf(n))
    private fun addressWord(a: String): String {
        val h = a.removePrefix("0x").lowercase()
        require(h.length == 40 && h.all { it in '0'..'9' || it in 'a'..'f' }) { "Not an address" }
        return "0".repeat(24) + h
    }

    /** SendParam: dstEid, to, amountLD, minAmountLD, extraOptions "", composeMsg "", oftCmd "" (empty = taxi mode, delivered right away). */
    private fun sendParam(dstEid: Int, recipient: String, amountLD: BigInteger, minAmountLD: BigInteger, bus: Boolean = false): String =
        word(dstEid.toLong()) + addressWord(recipient) + word(amountLD) + word(minAmountLD) +
            word(7 * 32L) + word(8 * 32L) + word(9 * 32L) + // offsets of the three empty byte strings, from the start of the tuple
            word(0) + word(0) + // extraOptions and composeMsg are empty
            // oftCmd: empty = taxi; a single zero byte (new bytes(1) in Stargate's docs) = bus
            (if (bus) word(1) + word(0) else word(0))

    fun encodeSend(dstEid: Int, recipient: String, amountLD: BigInteger, minAmountLD: BigInteger, nativeFee: BigInteger, refund: String, bus: Boolean = false): String =
        "0x" + SEND + word(4 * 32L) + word(nativeFee) + word(0) + addressWord(refund) + sendParam(dstEid, recipient, amountLD, minAmountLD, bus)

    fun encodeQuoteSend(dstEid: Int, recipient: String, amountLD: BigInteger, minAmountLD: BigInteger, bus: Boolean = false): String =
        "0x" + QUOTE_SEND + word(2 * 32L) + word(0) + sendParam(dstEid, recipient, amountLD, minAmountLD, bus)

    fun encodeQuoteOft(dstEid: Int, recipient: String, amountLD: BigInteger): String =
        "0x" + QUOTE_OFT + word(32L) + sendParam(dstEid, recipient, amountLD, BigInteger.ZERO)

    // ---- answers ----

    private fun words(result: String): List<BigInteger> {
        val h = result.removePrefix("0x")
        require(h.length % 64 == 0 && h.isNotEmpty()) { "Unexpected answer from the contract" }
        return h.chunked(64).map { BigInteger(it, 16) }
    }

    fun decodeAddress(result: String): String {
        val w = words(result)[0]
        require(w.bitLength() <= 160) { "Not an address" }
        return "0x" + w.toString(16).padStart(40, '0')
    }

    fun decodeBool(result: String): Boolean = words(result)[0].signum() != 0

    /** quoteSend returns MessagingFee(nativeFee, lzTokenFee). The LZ-token fee must be zero because we pay in the native coin. */
    fun decodeNativeFee(result: String): BigInteger {
        val w = words(result)
        require(w.size >= 2 && w[1].signum() == 0) { "Unexpected fee answer" }
        return w[0]
    }

    class Limits(val minLD: BigInteger, val maxLD: BigInteger, val sentLD: BigInteger, val receivedLD: BigInteger)

    /** quoteOFT returns (OFTLimit{min,max}, OFTFeeDetail[], OFTReceipt{amountSentLD, amountReceivedLD}); the two static structs sit in the head. */
    fun decodeQuoteOft(result: String): Limits {
        val w = words(result)
        require(w.size >= 6) { "Unexpected quote answer" }
        return Limits(w[0], w[1], w[3], w[4])
    }

    // ---- reading our own call back ----

    class Decoded(val dstEid: Int, val recipient: String, val amountLD: BigInteger, val minAmountLD: BigInteger, val nativeFee: BigInteger, val refund: String, val bus: Boolean)

    /** The fields of a `send` call built by [encodeSend], or null if the bytes are anything else. Strict: exact length, offsets, empty extras. */
    fun decodeSend(data: String): Decoded? {
        val h = data.removePrefix("0x").lowercase()
        val count = (h.length - 8) / 64
        if (!h.startsWith(SEND) || (h.length - 8) % 64 != 0 || count !in 14..15) return null
        val w = words(h.substring(8))
        if (w[0] != BigInteger.valueOf(4 * 32L) || w[2].signum() != 0) return null // tuple offset; no LayerZero-token fee
        if (w[8] != BigInteger.valueOf(7 * 32L) || w[9] != BigInteger.valueOf(8 * 32L) || w[10] != BigInteger.valueOf(9 * 32L)) return null
        if (w[11].signum() != 0 || w[12].signum() != 0) return null // extraOptions and composeMsg empty
        val bus = count == 15
        // taxi: empty oftCmd. Bus: exactly one byte, and it is zero
        if (w[13] != (if (bus) BigInteger.ONE else BigInteger.ZERO) || (bus && w[14].signum() != 0)) return null
        if (w[4].bitLength() > 32 || w[5].shiftRight(160).signum() != 0 || w[3].shiftRight(160).signum() != 0) return null
        return Decoded(
            w[4].toInt(), "0x" + w[5].toString(16).padStart(40, '0'), w[6], w[7], w[1], "0x" + w[3].toString(16).padStart(40, '0'), bus
        )
    }

    /** Null if [data] is exactly the transfer the user asked for: right network, YOUR address as recipient and refund, your amount, your minimum. */
    fun verifySend(data: String, dstEid: Int, user: String, amountLD: BigInteger, minAmountLD: BigInteger, bus: Boolean = false): String? {
        val d = decodeSend(data) ?: return "The call is not the plain Stargate transfer this wallet builds"
        if (d.bus != bus) return "The call uses a different delivery mode than the quote"
        if (d.dstEid != dstEid) return "The call goes to a different network than the one you chose"
        if (!d.recipient.equals(user, ignoreCase = true)) return "The call would pay somebody other than you"
        if (!d.refund.equals(user, ignoreCase = true)) return "The call would refund somebody other than you"
        if (d.amountLD != amountLD) return "The call has a different amount than the one you chose"
        if (d.minAmountLD != minAmountLD) return "The call has a different minimum than the one quoted"
        return null
    }
}
