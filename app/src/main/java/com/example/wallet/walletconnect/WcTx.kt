package com.example.wallet.walletconnect

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Reads what an app asks this wallet to sign, and says YES only to what can be verified from the request itself (recipient and amount):
 *
 *  - a plain coin transfer (no call data, an amount above zero),
 *  - an ERC-20 `transfer(address,uint256)` with exactly that call data, no coin attached,
 *  - a personal_sign message that is readable text.
 *
 * Everything else is refused with a reason: approvals, permits, transferFrom, router and any other contract call, contract creation, typed data,
 * binary "messages" (a hash could be anything). The wallet builds and signs its OWN transaction from the decoded recipient and amount; the gas and nonce
 * fields an app sends are ignored.
 */
object WcTx {
    sealed class Decoded {
        class Native(val to: String, val valueWei: BigInteger) : Decoded()
        class Erc20Transfer(val token: String, val to: String, val amount: BigInteger) : Decoded()
        class Refused(val reason: String) : Decoded()
    }

    sealed class SignDecoded {
        class Text(val text: String, val bytes: ByteArray) : SignDecoded()
        class Refused(val reason: String) : SignDecoded()
    }

    private val ADDRESS = Regex("^0x[0-9a-fA-F]{40}$")
    private val HEX = Regex("^[0-9a-f]*$")
    private const val TRANSFER = "a9059cbb"
    private const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"
    const val MAX_MESSAGE_BYTES = 8192

    /** Calls that look harmless but hand someone else control, named so the refusal explains itself. */
    private val RISKY = mapOf(
        "095ea7b3" to "a token approval (it lets another address spend your tokens)",
        "39509351" to "an allowance increase (it lets another address spend your tokens)",
        "d505accf" to "a token permit (it lets another address spend your tokens)",
        "a22cb465" to "an approval of ALL your NFTs for another address",
        "23b872dd" to "a transferFrom call",
        "42842e0e" to "an NFT transfer",
        "b88d4fde" to "an NFT transfer"
    )

    private const val POLICY = "This wallet only signs plain coin transfers, transfers of tokens already in your wallet, readable text messages, wrapping and unwrapping the network's coin, and Uniswap swaps of ETH for a token in verified forms."

    /** A JSON-RPC quantity: 0x-hex or decimal digits; empty means zero. Null if it is neither. */
    fun parseQuantity(s: String): BigInteger? {
        val t = s.trim()
        if (t.isEmpty()) return BigInteger.ZERO
        return try {
            if (t.startsWith("0x") || t.startsWith("0X")) {
                val h = t.substring(2)
                if (h.isEmpty()) BigInteger.ZERO else BigInteger(h, 16)
            } else if (t.all { it in '0'..'9' }) BigInteger(t) else null
        } catch (e: NumberFormatException) { null }
    }

    /** A transaction request that passed the basic checks: from the user, a valid recipient, readable amount and call data. [dataHex] is lowercase, no 0x. */
    class Call(val to: String, val valueWei: BigInteger, val dataHex: String)

    /** The checks every request must pass before anything is read from its call data. Returns the call, or a reason to refuse. */
    fun parseCall(paramsJson: String, userAddress: String, chainId: Long): Pair<Call?, String?> {
        val tx: JSONObject = try { JSONArray(paramsJson).getJSONObject(0) } catch (e: Exception) { return null to "The request is not a readable transaction." }
        for (k in listOf("authorizationList", "blobVersionedHashes", "maxFeePerBlobGas")) {
            if (tx.has(k)) return null to "The transaction carries \"$k\", which this wallet does not sign. $POLICY"
        }
        val from = tx.optString("from", "")
        if (!ADDRESS.matches(from) || !from.equals(userAddress, ignoreCase = true)) {
            return null to "The transaction is not from your address on this network."
        }
        val to = tx.optString("to", "")
        if (!ADDRESS.matches(to)) return null to "The transaction has no valid recipient (creating a contract is not supported). $POLICY"
        if (tx.has("chainId")) {
            val c = parseQuantity(tx.opt("chainId").toString())
            if (c == null || c != BigInteger.valueOf(chainId)) return null to "The transaction names a different network than the request."
        }
        val value = parseQuantity(tx.optString("value", "")) ?: return null to "The amount in the transaction is not readable."

        val d1 = tx.optString("data", "").trim()
        val d2 = tx.optString("input", "").trim()
        if (d1.isNotEmpty() && d2.isNotEmpty() && !d1.equals(d2, ignoreCase = true)) return null to "The transaction has two different call data fields."
        val raw = (d1.ifEmpty { d2 }).lowercase().removePrefix("0x")
        if (!HEX.matches(raw) || raw.length % 2 != 0) return null to "The call data of the transaction is not readable."
        return Call(to, value, raw) to null
    }

    fun decodeSendTransaction(paramsJson: String, userAddress: String, chainId: Long): Decoded {
        val (call, why) = parseCall(paramsJson, userAddress, chainId)
        if (call == null) return Decoded.Refused(why ?: "The request is not a readable transaction.")
        val to = call.to
        val value = call.valueWei
        val raw = call.dataHex

        if (raw.isEmpty()) {
            if (value.signum() == 0) return Decoded.Refused("The transaction sends nothing: no amount and no call.")
            if (to.equals(ZERO_ADDRESS, ignoreCase = true)) return Decoded.Refused("The recipient is the zero address (the coins would be burned).")
            return Decoded.Native(to, value)
        }

        if (raw.length < 8) return Decoded.Refused("The call data of the transaction is too short to be a call. $POLICY")
        val selector = raw.substring(0, 8)
        if (selector == TRANSFER && raw.length == 8 + 128) {
            if (value.signum() != 0) return Decoded.Refused("A token transfer must not carry coins; this one does.")
            val word = raw.substring(8, 72)
            if (!word.startsWith("0".repeat(24))) return Decoded.Refused("The recipient in the token transfer is not a valid address.")
            val recipient = "0x" + word.substring(24)
            if (recipient.equals(ZERO_ADDRESS, ignoreCase = true)) return Decoded.Refused("The recipient is the zero address (the tokens would be burned).")
            val amount = BigInteger(raw.substring(72), 16)
            if (amount.signum() == 0) return Decoded.Refused("The token transfer sends nothing.")
            return Decoded.Erc20Transfer(token = to, to = recipient, amount = amount)
        }
        val what = RISKY[selector]
        return if (what != null) Decoded.Refused("This is $what. $POLICY")
        else Decoded.Refused("This is a contract call (function 0x$selector) whose effect cannot be verified from the request. $POLICY")
    }

    /** personal_sign params are [message, address]; some apps send [address, message]. The message is hex (usual) or plain text. */
    fun decodePersonalSign(paramsJson: String, userAddress: String): SignDecoded {
        val arr = try { JSONArray(paramsJson) } catch (e: Exception) { return SignDecoded.Refused("The request is not a readable message.") }
        if (arr.length() < 2) return SignDecoded.Refused("The request has no message or no address.")
        val a = arr.optString(0, "")
        val b = arr.optString(1, "")
        val message = when {
            ADDRESS.matches(b) && b.equals(userAddress, ignoreCase = true) -> a
            ADDRESS.matches(a) && a.equals(userAddress, ignoreCase = true) -> b
            else -> return SignDecoded.Refused("The message is not for your address on this network.")
        }
        val hex = message.removePrefix("0x").removePrefix("0X")
        val bytes: ByteArray = if ((message.startsWith("0x") || message.startsWith("0X")) && hex.length % 2 == 0 && HEX.matches(hex.lowercase())) {
            ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        } else message.toByteArray(Charsets.UTF_8)
        return readableText(bytes)
    }

    /** The text rules shared by every message signature (EVM and Solana): non-empty, at most 8 KB, strict UTF-8, no control characters but newline, return, tab. */
    fun readableText(bytes: ByteArray): SignDecoded {
        if (bytes.isEmpty()) return SignDecoded.Refused("The message is empty.")
        if (bytes.size > MAX_MESSAGE_BYTES) return SignDecoded.Refused("The message is longer than $MAX_MESSAGE_BYTES bytes.")
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            return SignDecoded.Refused("The message is not readable text (it looks like binary data or a hash, which could stand for anything). $POLICY")
        }
        if (text.any { Character.isISOControl(it) && it != '\n' && it != '\r' && it != '\t' }) {
            return SignDecoded.Refused("The message contains control characters, so it is not plain text. $POLICY")
        }
        return SignDecoded.Text(text, bytes)
    }
}
