package com.example.wallet.chain

import org.json.JSONArray
import org.json.JSONObject
import org.web3j.abi.FunctionEncoder
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.DynamicBytes
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.generated.Bytes32
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.abi.datatypes.generated.Uint32
import org.web3j.utils.Numeric
import java.io.IOException
import java.math.BigInteger

/** Marks a [BridgeQuote] that is executed through Circle's CCTP V2 (burn USDC here, claim it there). */
class CctpPlan(val fast: Boolean, val maxFeeRaw: BigInteger)

/** A burn that has been sent and whose USDC still has to be claimed on the destination network. */
class CctpPending(
    val id: String, // the burn transaction hash
    val origin: Chain,
    val dest: Chain,
    val amountRaw: BigInteger,
    val recipient: String,
    val fast: Boolean,
    val createdAtSec: Long,
    val claimTx: String? = null
)

/**
 * Circle CCTP V2 for native USDC between Ethereum, Base, Arbitrum and Polygon. Unlike an aggregator route, the wallet builds the whole call
 * itself: depositForBurn on Circle's TokenMessengerV2 (address, domains and signature from Circle's documentation), with the recipient being
 * your own address and `destinationCaller` zero (anyone may submit the claim, and the USDC can only ever be minted to YOUR address).
 * The claim is MessageTransmitterV2.receiveMessage(message, attestation) on the destination network; the contract verifies Circle's signature
 * itself, so a wrong or forged answer from the attestation API cannot move funds anywhere. The wallet additionally checks that the message
 * contains your address and the burned amount before it asks you to confirm.
 *
 * Sources: developers.circle.com (CCTP "EVM smart contracts", "Contract interfaces", "Fees", "Get messages"). BNB Chain is not a CCTP V2 EVM
 * domain in those tables, so it is not offered.
 */
internal object Cctp {
    /** TokenMessengerV2 and MessageTransmitterV2 are at the same address on Ethereum, Arbitrum, Base and Polygon PoS (Circle's address table). */
    const val TOKEN_MESSENGER = "0x28b5a0e9c621a5badaa536219b3a228c8168cf5d"
    const val MESSAGE_TRANSMITTER = "0x81d40f21f12a8f0e3252bccb954d722d4c464b64"
    const val IRIS = "https://iris-api.circle.com"

    /** CCTP domain ids (Circle: Ethereum 0, Arbitrum 3, Base 6, Polygon PoS 7). */
    private val DOMAINS = mapOf(Chain.ETH to 0, Chain.ARB to 3, Chain.BASE to 6, Chain.POL to 7)

    /** Native USDC (the only token CCTP burns) on each supported chain. A wrong entry could only make the burn revert. */
    private val USDC = mapOf(
        Chain.ETH to "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48",
        Chain.ARB to "0xaf88d065e77c8cc2239327c5edb3a432268e5831",
        Chain.BASE to "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913",
        Chain.POL to "0x3c499c542cef5e3811e1192ce70d8cc03d5c3359"
    )

    fun domain(chain: Chain): Int? = DOMAINS[chain]
    fun usdc(chain: Chain): String? = USDC[chain]
    val chains: List<Chain> get() = DOMAINS.keys.toList()

    const val FAST_THRESHOLD = 1000
    const val STANDARD_THRESHOLD = 2000

    /** The most a Fast Transfer may cost, in basis points (it costs about 0.01% to 0.02% today). More than this and Fast is refused. */
    const val MAX_FAST_FEE_BPS = 10.0

    class Fees(val fastBps: Double?, val standardBps: Double?)

    /** `GET /v2/burn/USDC/fees/{src}/{dst}`: [{finalityThreshold: 1000, minimumFee: 1}, {finalityThreshold: 2000, minimumFee: 0}], minimumFee in basis points. */
    fun parseFees(json: String): Fees {
        val a = runCatching { JSONArray(json) }.getOrElse { throw IOException("Circle sent something that is not a fee list.") }
        var fast: Double? = null
        var standard: Double? = null
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val fee = o.optDouble("minimumFee", Double.NaN)
            if (fee.isNaN() || fee < 0) continue
            when (o.optInt("finalityThreshold", -1)) {
                FAST_THRESHOLD -> fast = fee
                STANDARD_THRESHOLD -> standard = fee
            }
        }
        return Fees(fast, standard)
    }

    /** Circle's formula: amount * round(bps * 100) / 1,000,000, rounded up so it never under-pays. */
    fun feeFor(amount: BigInteger, bps: Double): BigInteger {
        val scaled = BigInteger.valueOf(Math.round(bps * 100))
        val num = amount.multiply(scaled)
        val million = BigInteger.valueOf(1_000_000L)
        return num.add(million).subtract(BigInteger.ONE).divide(million)
    }

    /** What the wallet passes as `maxFee`: the fee plus 50% headroom (the on-chain call reverts if the fee is higher), nothing if the fee is zero. */
    fun maxFeeFor(amount: BigInteger, bps: Double): BigInteger {
        val base = feeFor(amount, bps)
        return if (base.signum() == 0) BigInteger.ZERO else base.add(base.shiftRight(1)).add(BigInteger.ONE)
    }

    class Terms(val feeEstimateRaw: BigInteger, val maxFeeRaw: BigInteger)

    /** The fee terms for one transfer, or an exception saying why this speed is not available. */
    fun terms(amount: BigInteger, fast: Boolean, fees: Fees): Terms {
        val bps = if (fast) fees.fastBps ?: throw IllegalStateException("Fast transfer is not available on this route right now. Use Standard.")
        else fees.standardBps ?: 0.0
        if (fast && bps > MAX_FAST_FEE_BPS) throw IllegalStateException("The Fast fee is $bps bps, more than the ${MAX_FAST_FEE_BPS} bps this wallet allows. Use Standard.")
        if (!fast && bps > MAX_FAST_FEE_BPS) throw IllegalStateException("The Standard fee is $bps bps, more than the ${MAX_FAST_FEE_BPS} bps this wallet allows.")
        val max = maxFeeFor(amount, bps)
        check(amount > max) { "This amount is too small to cover the fee." }
        return Terms(feeFor(amount, bps), max)
    }

    private fun bytes32(address: String): Bytes32 {
        val a = Numeric.hexStringToByteArray(address)
        require(a.size == 20) { "Not an address" }
        val out = ByteArray(32)
        System.arraycopy(a, 0, out, 12, 20)
        return Bytes32(out)
    }

    /** depositForBurn(uint256 amount, uint32 destinationDomain, bytes32 mintRecipient, address burnToken, bytes32 destinationCaller, uint256 maxFee, uint32 minFinalityThreshold) */
    fun encodeDepositForBurn(amount: BigInteger, destDomain: Int, recipient: String, burnToken: String, maxFee: BigInteger, fast: Boolean): String =
        FunctionEncoder.encode(
            Function(
                "depositForBurn",
                listOf(
                    Uint256(amount), Uint32(destDomain.toLong()), bytes32(recipient), Address(burnToken),
                    Bytes32(ByteArray(32)), // destinationCaller = 0: anyone may submit the claim; the USDC can only go to the recipient
                    Uint256(maxFee), Uint32((if (fast) FAST_THRESHOLD else STANDARD_THRESHOLD).toLong())
                ),
                emptyList()
            )
        )

    /** receiveMessage(bytes message, bytes attestation) */
    fun encodeReceiveMessage(message: String, attestation: String): String =
        FunctionEncoder.encode(
            Function("receiveMessage", listOf(DynamicBytes(Numeric.hexStringToByteArray(message)), DynamicBytes(Numeric.hexStringToByteArray(attestation))), emptyList())
        )

    class Attestation(val message: String, val attestation: String)

    /**
     * `GET /v2/messages/{sourceDomain}?transactionHash=`: 404 until Circle has seen the burn; then {messages:[{message, attestation, status}]} where
     * attestation is "0x" and status "pending_confirmations" until it is signed. Returns null while it is not ready.
     */
    fun parseAttestation(status: Int, body: String): Attestation? {
        if (status == 404) return null
        if (status == 429) throw IOException("Circle is rate limiting. Try again in a minute.")
        if (status !in 200..299) throw IOException("Circle returned HTTP $status.")
        val m = runCatching { JSONObject(body).optJSONArray("messages")?.optJSONObject(0) }.getOrNull() ?: return null
        val message = m.optString("message", "")
        val attestation = m.optString("attestation", "")
        val hex = Regex("^0x[0-9a-fA-F]+$")
        if (m.optString("status") != "complete" || !hex.matches(message) || !hex.matches(attestation) || attestation.length <= 2) return null
        return Attestation(message, attestation)
    }

    fun fetchAttestation(sourceDomain: Int, burnTxHash: String): Attestation? {
        require(Regex("^0x[0-9a-fA-F]{64}$").matches(burnTxHash)) { "Not a transaction hash" }
        val r = Http.exchange("$IRIS/v2/messages/$sourceDomain?transactionHash=$burnTxHash", "GET", null, null, mapOf("Accept" to "application/json"))
        return parseAttestation(r.status, r.body)
    }

    fun fetchFees(srcDomain: Int, dstDomain: Int): Fees {
        val r = Http.exchange("$IRIS/v2/burn/USDC/fees/$srcDomain/$dstDomain", "GET", null, null, mapOf("Accept" to "application/json"))
        if (r.status !in 200..299) throw IOException("Circle's fee service returned HTTP ${r.status}.")
        return parseFees(r.body)
    }

    /** True if the signed message names this recipient and this burned amount (as 32-byte words). The contract still verifies the signature itself. */
    fun messageMatches(message: String, recipient: String, amountRaw: BigInteger): Boolean {
        val hex = message.removePrefix("0x").lowercase()
        val padRecipient = "0".repeat(24) + recipient.removePrefix("0x").lowercase()
        val padAmount = amountRaw.toString(16).padStart(64, '0')
        return padRecipient.length == 64 && padAmount.length == 64 && hex.contains(padRecipient) && hex.contains(padAmount)
    }
}
