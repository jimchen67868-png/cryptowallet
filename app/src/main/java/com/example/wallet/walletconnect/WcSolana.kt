package com.example.wallet.walletconnect

import com.example.wallet.chain.SolanaSwapGuard
import com.example.wallet.chain.SolanaTxParser
import com.example.wallet.crypto.Base58
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * What an app may ask this wallet to sign over WalletConnect's Solana namespace, and the checks that decide it. Same rule as the EVM side: only what can be
 * read completely from the request itself.
 *
 *  - `solana_signMessage`: readable text only (same rules as personal_sign). Solana signs the raw bytes with no prefix, so a "message" that is really the bytes
 *    of a transaction would give the app a valid transaction signature; the text rules rule that out (a transaction message starts with a header byte that
 *    is a control character, or with the 0x80 version byte, which is not valid UTF-8).
 *  - `solana_signTransaction` and `solana_signAndSendTransaction`: a serialized transaction in which YOU are the only signer and fee payer, there are no address
 *    lookup tables (they hide accounts), the transaction ends exactly where it should, and every instruction is one of: a SOL transfer from you (the
 *    recipient and amount are in the instruction), a compute-budget limit or price (the priority fee is capped), or a memo that is readable text.
 *    Everything else is refused with the program named: token transfers (the destination is a token account whose owner is not in the transaction), account
 *    creation, swaps and any other program call.
 *
 * Layout source: the Solana wire format as the existing [SolanaTxParser] reads it (also used for Jupiter swaps), request formats from WalletConnect's Solana
 * documentation. No real app request has been captured yet; the first refusal's Copy button is how one is captured.
 */
object WcSolana {
    class Transfer(val to: String, val lamports: Long)

    sealed class TxDecoded {
        class Ok(val tx: ByteArray, val transfers: List<Transfer>, val memo: String?, val feeLamports: Long) : TxDecoded()
        class Refused(val reason: String) : TxDecoded()
    }

    const val MEMO_V2 = "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr"
    const val MEMO_V1 = "Memo1UhkJRfHyvLMcVucJwxXeuD728EqVDDwQDxFMNo"
    private const val BASE_FEE_LAMPORTS = 5_000L
    private const val DEFAULT_UNITS_PER_INSTRUCTION = 200_000L
    private const val MAX_MEMO_BYTES = 566

    private const val POLICY = "This wallet only signs readable text, and transactions made of SOL transfers from you, compute-budget settings and readable memos."

    /** The request's parameters are an object (WalletConnect's Solana documentation) or that object wrapped in an array (WalletConnect Pay). */
    private fun firstObject(paramsJson: String): JSONObject? = try {
        val t = paramsJson.trim()
        if (t.startsWith("[")) JSONArray(t).getJSONObject(0) else JSONObject(t)
    } catch (e: Exception) { null }

    /** `solana_signMessage`: params {message: base58, pubkey}. The text rules are [WcTx.readableText]. */
    fun decodeSignMessage(paramsJson: String, userAddress: String): WcTx.SignDecoded {
        val o = firstObject(paramsJson) ?: return WcTx.SignDecoded.Refused("The request is not a readable message.")
        val pubkey = o.optString("pubkey", "")
        if (pubkey != userAddress) return WcTx.SignDecoded.Refused("The message is not for your address on this network.")
        val bytes = Base58.decode(o.optString("message", "")) ?: return WcTx.SignDecoded.Refused("The message is not readable (bad encoding).")
        return WcTx.readableText(bytes)
    }

    /** `solana_signTransaction` / `solana_signAndSendTransaction`: params {transaction: base64}. */
    fun decodeTransaction(paramsJson: String, userAddress: String): TxDecoded {
        val o = firstObject(paramsJson) ?: return TxDecoded.Refused("The request is not a readable transaction.")
        if (!o.has("transaction") || o.optString("transaction", "").isEmpty()) {
            return TxDecoded.Refused("The request uses the old instruction-list format instead of a serialized transaction, which this wallet does not sign. $POLICY")
        }
        val tx = try { Base64.getDecoder().decode(o.getString("transaction")) } catch (e: IllegalArgumentException) {
            return TxDecoded.Refused("The transaction is not readable (bad encoding).")
        }
        return verifyTransaction(tx, userAddress)
    }

    private fun leUnsigned(d: ByteArray, from: Int, len: Int): BigInteger {
        var v = BigInteger.ZERO
        for (i in len - 1 downTo 0) v = v.shiftLeft(8).or(BigInteger.valueOf((d[from + i].toLong() and 0xff)))
        return v
    }

    /** Runs again right before signing, on the final bytes. */
    fun verifyTransaction(tx: ByteArray, userAddress: String): TxDecoded {
        val user = Base58.decode(userAddress)?.takeIf { it.size == 32 } ?: return TxDecoded.Refused("Your address is not readable.")
        val p = SolanaTxParser.parse(tx) ?: return TxDecoded.Refused("The transaction is not readable (malformed, truncated or with extra bytes).")
        if (p.signatureCount != 1 || p.requiredSignatures != 1) {
            return TxDecoded.Refused("The transaction needs signatures from other accounts; this wallet only signs transactions it alone has to sign.")
        }
        if (p.lookupTableCount != 0) return TxDecoded.Refused("The transaction uses address lookup tables, which hide accounts that cannot be verified.")
        if (p.staticKeys.isEmpty() || !p.staticKeys[0].contentEquals(user)) return TxDecoded.Refused("The fee payer of the transaction is not your address.")

        val keys = p.staticKeys.map { Base58.encode(it) }
        val me = userAddress
        val transfers = ArrayList<Transfer>()
        var memo: String? = null
        var limit: BigInteger? = null
        var price: BigInteger? = null
        var nonBudget = 0L

        for (ix in p.instructions) {
            val program = keys.getOrNull(ix.programIdIndex) ?: return TxDecoded.Refused("The transaction names a program that is not in it.")
            fun account(i: Int): String? = ix.accountIndexes.getOrNull(i)?.let { keys.getOrNull(it) }
            val d = ix.data
            when (program) {
                SolanaSwapGuard.COMPUTE_BUDGET -> {
                    if (d.isEmpty()) return TxDecoded.Refused("A compute-budget instruction is empty.")
                    when (d[0].toInt()) {
                        2 -> { if (d.size != 5) return TxDecoded.Refused("A compute-budget instruction is malformed."); limit = leUnsigned(d, 1, 4) }
                        3 -> { if (d.size != 9) return TxDecoded.Refused("A compute-budget instruction is malformed."); price = leUnsigned(d, 1, 8) }
                        else -> return TxDecoded.Refused("The transaction has a compute-budget instruction other than a limit or a price.")
                    }
                }
                SolanaSwapGuard.SYSTEM_PROGRAM -> {
                    nonBudget++
                    if (d.size != 12 || leUnsigned(d, 0, 4) != BigInteger.valueOf(2)) {
                        val kind = if (d.size >= 4) leUnsigned(d, 0, 4).toString() else "?"
                        return TxDecoded.Refused("The transaction has a system-program instruction (type $kind) that is not a plain SOL transfer (account creation and reassignment are refused). $POLICY")
                    }
                    if (ix.accountIndexes.size != 2) return TxDecoded.Refused("A SOL transfer in the transaction is malformed.")
                    if (account(0) != me) return TxDecoded.Refused("A SOL transfer in the transaction does not come from your address.")
                    val to = account(1) ?: return TxDecoded.Refused("A SOL transfer in the transaction has no recipient.")
                    val lamports = leUnsigned(d, 4, 8)
                    if (lamports.signum() <= 0 || lamports.bitLength() > 63) return TxDecoded.Refused("A SOL transfer in the transaction has an amount that is not valid.")
                    transfers.add(Transfer(to, lamports.toLong()))
                }
                MEMO_V1, MEMO_V2 -> {
                    nonBudget++
                    if (d.isEmpty() || d.size > MAX_MEMO_BYTES) return TxDecoded.Refused("A memo in the transaction is empty or too long.")
                    if (ix.accountIndexes.any { keys.getOrNull(it) != me }) return TxDecoded.Refused("A memo in the transaction asks another account to sign.")
                    val text = try {
                        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(d)).toString()
                    } catch (e: Exception) { return TxDecoded.Refused("A memo in the transaction is not readable text.") }
                    if (text.any { Character.isISOControl(it) && it != '\n' && it != '\r' && it != '\t' }) return TxDecoded.Refused("A memo in the transaction is not plain text.")
                    memo = if (memo == null) text else memo + "\n" + text
                }
                SolanaSwapGuard.TOKEN_PROGRAM, SolanaSwapGuard.TOKEN_2022_PROGRAM ->
                    return TxDecoded.Refused("The transaction has a token instruction. Token transfers name a token account whose owner is not in the transaction, so they cannot be verified from the request yet. $POLICY")
                SolanaSwapGuard.ATA_PROGRAM ->
                    return TxDecoded.Refused("The transaction creates a token account, which this wallet does not sign for apps yet. $POLICY")
                else -> return TxDecoded.Refused("The transaction calls the program $program, whose effect cannot be verified from the request. $POLICY")
            }
        }
        if (transfers.isEmpty()) return TxDecoded.Refused("The transaction contains no SOL transfer. $POLICY")

        // the priority fee (price in micro-lamports per compute unit times the unit limit) is capped, like in the Jupiter swap guard
        var priority = 0L
        if (price != null) {
            val units = limit ?: BigInteger.valueOf(DEFAULT_UNITS_PER_INSTRUCTION * maxOf(nonBudget, 1L))
            val lamports = price.multiply(units).add(BigInteger.valueOf(999_999)).divide(BigInteger.valueOf(1_000_000))
            if (lamports > BigInteger.valueOf(SolanaSwapGuard.MAX_PRIORITY_FEE_LAMPORTS)) {
                return TxDecoded.Refused("The transaction carries a priority fee of about ${lamports} lamports, above the limit of ${SolanaSwapGuard.MAX_PRIORITY_FEE_LAMPORTS} this wallet accepts.")
            }
            priority = lamports.toLong()
        }
        return TxDecoded.Ok(tx, transfers, memo, BASE_FEE_LAMPORTS + priority)
    }
}
