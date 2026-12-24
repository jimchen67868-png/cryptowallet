package com.example.wallet.chain

import com.example.wallet.crypto.Base58
import com.example.wallet.crypto.Bech32
import com.example.wallet.crypto.Hd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import kotlin.math.ceil

/**
 * Bitcoin, native SegWit (P2WPKH, BIP-84), single receive/change address at index 0.
 * Defaults to testnet; for mainnet use hrp "bc", coinType 0, versions 0x00/0x05 and a mainnet API.
 * Uses the mempool.space REST API for UTXOs, fee rates and broadcasting.
 *
 * The same class serves Litecoin ([Chain.LTC]): its SegWit transactions use the identical BIP-143 signing, only the
 * address prefixes, the SLIP-44 coin type, the dust limit and the (mempool-compatible) explorer API differ.
 * See [litecoin].
 */
class BitcoinProvider(
    private val apiBase: String = "https://mempool.space/testnet/api",
    private val hrp: String = "tb",
    private val coinType: Int = 1,
    private val p2pkhVersion: Int = 0x6f,
    private val p2shVersion: Int = 0xc4,
    private val explorerTxUrl: String = "https://mempool.space/testnet/tx/",
    override val chain: Chain = Chain.BTC,
    override val isTestnet: Boolean = hrp != "bc",
    /** Extra Base58 script-hash version bytes accepted as destinations (Litecoin's legacy "3..." / "2..." P2SH). */
    private val extraP2shVersions: Set<Int> = emptySet(),
    private val dust: Long = CoinSelection.DUST,
    /** THORChain swaps (mainnet only). */
    private val thor: ThorSwaps? = null,
    /** Optional NEAR Intents route (mainnet only). */
    private val near: NearIntentsRoute? = null
) : ChainProvider {

    override val supportsSend = true
    override val nativeDecimals = 8
    override val networkName = if (isTestnet) "Testnet" else "Mainnet"

    // m/84'/coinType'/0'/0/0
    private fun keyPair(seed: ByteArray) =
        Hd.secp256k1(seed, 84 or Hd.H, coinType or Hd.H, 0 or Hd.H, 0, 0)

    override fun deriveAddress(seed: ByteArray): String {
        val pub = keyPair(seed).publicKeyPoint.getEncoded(true)
        return Bech32.encodeSegwitV0(hrp, Hd.hash160(pub))
    }

    override fun exportPrivateKey(seed: ByteArray): PrivateKeyExport {
        val version = if (isTestnet) 0xEF else if (coinType == 2) 0xB0 else 0x80
        return PrivateKeyExport(
            "WIF, compressed. It controls the native SegWit address (${hrp}1...). In Electrum import it with the prefix p2wpkh: in front of the key.",
            com.example.wallet.crypto.Wif.encode(keyPair(seed).privateKey, version)
        )
    }

    override suspend fun getBalance(address: String): BigDecimal = withContext(Dispatchers.IO) {
        val json = JSONObject(Http.get("$apiBase/address/$address"))
        val s = json.getJSONObject("chain_stats")
        BigDecimal.valueOf(s.getLong("funded_txo_sum") - s.getLong("spent_txo_sum")).movePointLeft(8)
    }

    override fun isValidAddress(address: String): Boolean =
        runCatching { scriptForAddress(address.trim()) != null }.getOrDefault(false)

    override suspend fun estimateFee(address: String, to: String, amount: BigDecimal): BigDecimal =
        withContext(Dispatchers.IO) {
            val script = scriptForAddress(to.trim()) ?: throw IllegalArgumentException("Invalid address")
            BigDecimal.valueOf(plan(address, script, toSats(amount)).fee).movePointLeft(8)
        }

    override suspend fun send(seed: ByteArray, to: String, amount: BigDecimal): String =
        sendInternal(seed, to, amount, null)

    /** [memo] (THORChain swaps) becomes a third output: vault, change, OP_RETURN, in that order. */
    private suspend fun sendInternal(seed: ByteArray, to: String, amount: BigDecimal, memo: ByteArray?): String =
        withContext(Dispatchers.IO) {
            val kp = keyPair(seed)
            val pub = kp.publicKeyPoint.getEncoded(true)
            val pubHash = Hd.hash160(pub)
            val myAddress = Bech32.encodeSegwitV0(hrp, pubHash)
            val myScript = byteArrayOf(0x00, 0x14) + pubHash

            val destScript = scriptForAddress(to.trim()) ?: throw IllegalArgumentException("Invalid address")
            val sats = toSats(amount)
            val plan = plan(myAddress, destScript, sats, memo?.let { BitcoinTx.opReturnOutputBytes(it) } ?: 0)

            val outputs = buildList {
                add(TxOut(sats, destScript))
                if (plan.change > 0) add(TxOut(plan.change, myScript)) // change returns to our address
                if (memo != null) add(TxOut(0L, BitcoinTx.opReturnScript(memo)))
            }
            // Safety: inputs - outputs must equal exactly the planned fee
            val inTotal = plan.inputs.sumOf { it.value }
            val outTotal = outputs.sumOf { it.value }
            check(inTotal - outTotal == plan.fee) { "Fee mismatch, aborting" }

            val raw = BitcoinTx.signP2wpkh(plan.inputs, outputs, kp, pub, pubHash)
            val txid = Http.postText("$apiBase/tx", BitcoinTx.toHex(raw)).trim()
            check(txid.length == 64) { "Unexpected broadcast response: ${txid.take(100)}" }
            txid
        }

    // ---- history ----

    override fun explorerUrl(txId: String) = explorerTxUrl + txId

    /** Uses mempool.space: up to 25 unconfirmed + 25 confirmed transactions. */
    override suspend fun getHistory(address: String): List<TxRecord> = withContext(Dispatchers.IO) {
        val arr = JSONArray(Http.get("$apiBase/address/$address/txs"))
        (0 until arr.length()).map { arr.getJSONObject(it) }.map { tx ->
            var received = 0L   // outputs paying us
            var spent = 0L      // our coins used as inputs
            var firstOther: String? = null  // first recipient that isn't us
            var firstFrom: String? = null   // first sender that isn't us

            val vout = tx.getJSONArray("vout")
            for (i in 0 until vout.length()) {
                val o = vout.getJSONObject(i)
                val a = o.optString("scriptpubkey_address", "")
                if (a == address) received += o.optLong("value")
                else if (firstOther == null && a.isNotEmpty()) firstOther = a
            }
            val vin = tx.getJSONArray("vin")
            for (i in 0 until vin.length()) {
                val prev = vin.getJSONObject(i).optJSONObject("prevout") ?: continue
                val a = prev.optString("scriptpubkey_address", "")
                if (a == address) spent += prev.optLong("value")
                else if (firstFrom == null && a.isNotEmpty()) firstFrom = a
            }

            val fee = tx.optLong("fee")
            val status = tx.optJSONObject("status")
            val confirmed = status?.optBoolean("confirmed") ?: false
            val time = if (confirmed) status?.optLong("block_time") else null

            val sent = spent - received - fee // value that left to other people
            val direction: TxDirection
            val sats: Long
            val counterparty: String?
            when {
                spent == 0L -> { direction = TxDirection.IN; sats = received; counterparty = firstFrom }
                sent > 0 -> { direction = TxDirection.OUT; sats = sent; counterparty = firstOther }
                else -> { direction = TxDirection.SELF; sats = 0; counterparty = null }
            }
            TxRecord(
                id = tx.getString("txid"),
                timeSec = time,
                direction = direction,
                amount = BigDecimal.valueOf(sats).movePointLeft(8),
                symbol = chain.symbol,
                counterparty = counterparty,
                status = if (confirmed) TxStatus.CONFIRMED else TxStatus.PENDING
            )
        }
    }

    // ---- internals ----

    private fun toSats(amount: BigDecimal): Long {
        val sats = try {
            amount.movePointRight(8).toBigIntegerExact().toLong()
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("${chain.label} amounts allow at most 8 decimal places")
        }
        require(sats >= dust) { "Amount is below the dust limit ($dust sats)" }
        return sats
    }

    private fun fetchUtxos(address: String): List<Utxo> {
        val arr = JSONArray(Http.get("$apiBase/address/$address/utxo"))
        val list = ArrayList<Utxo>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.getJSONObject("status").getBoolean("confirmed")) { // skip unconfirmed
                list.add(Utxo(o.getString("txid"), o.getInt("vout"), o.getLong("value")))
            }
        }
        return list
    }

    /** sat/vB for roughly "next half hour" confirmation. */
    private fun feeRate(): Double {
        val j = JSONObject(Http.get("$apiBase/v1/fees/recommended"))
        return maxOf(1.0, j.getDouble("halfHourFee"))
    }

    private fun plan(address: String, destScript: ByteArray, sats: Long, extraBytes: Int = 0): CoinSelection.Plan =
        CoinSelection.select(fetchUtxos(address), sats, destScript.size, feeRate(), dust, extraBytes)

    // ---- THORChain swaps (Litecoin mainnet) ----

    override val supportsBridge: Boolean get() = thor != null || near != null

    override fun nearDestinations(): List<Chain> = if (isTestnet) emptyList() else near?.destinationsFrom(chain).orEmpty()

    override suspend fun quoteNearIntents(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        (near ?: throw UnsupportedOperationException("NEAR Intents is not available here")).quote(this, userAddress, from, dest, destAddress, amount)

    override fun bridgeDestinations(): List<Chain> = thor?.destinationsFrom(chain).orEmpty()

    override val bridgeProviderNote: String? get() = if (thor != null) ThorSwaps.PROVIDER_NOTE else null

    override suspend fun quoteBridgeTo(
        userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal
    ): BridgeQuote = withContext(Dispatchers.IO) {
        val t = thor ?: throw UnsupportedOperationException("Swaps are not supported on ${chain.label}")
        require(from.id == null) { "Only ${chain.symbol} itself can be swapped to another network" }
        val sats = toSats(amount)
        val plan = t.plan(chain, dest, destAddress, BigInteger.valueOf(sats))
        val vaultScript = scriptForAddress(plan.vault) ?: throw IllegalStateException("THORChain gave an address this wallet can't pay")
        val memo = plan.memo.toByteArray(Charsets.US_ASCII)
        val utxos = fetchUtxos(userAddress)
        val rate = feeRate()
        val extra = BitcoinTx.opReturnOutputBytes(memo)
        val fee = try {
            CoinSelection.select(utxos, sats, vaultScript.size, rate, dust, extra).fee
        } catch (e: IllegalStateException) {
            // Not enough coins for amount plus fee (or none confirmed): the quote still comes back so the screen can show it as a preview that cannot be sent,
            // with the fee of a one-input transaction. Sending re-runs the real coin selection and fails closed.
            CoinSelection.estimateFee(1, vaultScript.size, rate, extra)
        }
        t.toBridgeQuote(plan, from, BigInteger.valueOf(fee), nativeDecimals)
    }

    override suspend fun dryRunBridge(userAddress: String, quote: BridgeQuote): String {
        if (quote.payload is NearPlan) return (near ?: throw UnsupportedOperationException("NEAR Intents is not available here")).dryRun(this, userAddress, quote)
        return dryRunThor(userAddress, quote)
    }

    private suspend fun dryRunThor(userAddress: String, quote: BridgeQuote): String = withContext(Dispatchers.IO) {
        val t = thor ?: throw UnsupportedOperationException("Swaps are not supported on ${chain.label}")
        val plan = quote.payload as? ThorPlan ?: throw IllegalStateException("Not a THORChain quote")
        check(plan.from == chain && quote.chain == chain) { "Quote is for another network" }
        val report = t.dryRunReport(plan)
        val vaultScript = scriptForAddress(plan.vault) ?: throw IllegalStateException("This wallet can't pay THORChain's vault address")
        val memo = plan.memo.toByteArray(Charsets.US_ASCII)
        check(memo.size <= ThorMemo.MAX_BYTES) { "Memo too long" }
        val sats = plan.amountIn.longValueExact()
        val sel = CoinSelection.select(fetchUtxos(userAddress), sats, vaultScript.size, feeRate(), dust, BitcoinTx.opReturnOutputBytes(memo))
        report + "\nTransaction that would be built:\n" +
            "- ${sel.inputs.size} input(s) from your address\n" +
            "- output 1: $sats sats to the vault\n" +
            (if (sel.change > 0) "- output 2: ${sel.change} sats change back to you\n" else "- no change output (remainder goes to the miner)\n") +
            "- last output: OP_RETURN with the memo (${memo.size} bytes, limit ${ThorMemo.MAX_BYTES})\n" +
            "- miner fee ${sel.fee} sats"
    }

    override suspend fun executeBridge(seed: ByteArray, quote: BridgeQuote): SwapResult = withContext(Dispatchers.IO) {
        if (quote.payload is NearPlan) return@withContext (near ?: throw UnsupportedOperationException("NEAR Intents is not available here")).execute(this@BitcoinProvider, seed, quote)
        val t = thor ?: throw UnsupportedOperationException("Swaps are not supported on ${chain.label}")
        val plan = quote.payload as? ThorPlan ?: throw IllegalStateException("Not a THORChain quote")
        check(plan.from == chain && quote.chain == chain) { "Quote is for another network" }
        t.recheck(plan)
        val txid = sendInternal(seed, plan.vault, BigDecimal(plan.amountIn).movePointLeft(8), plan.memo.toByteArray(Charsets.US_ASCII))
        SwapResult(emptyList(), txid)
    }

    /** Output script for any supported destination address, or null if invalid. */
    internal fun scriptForAddress(address: String): ByteArray? {
        if (address.lowercase().startsWith("${hrp}1")) {
            val seg = Bech32.decodeSegwit(hrp, address) ?: return null
            val len = seg.program.size
            val ok = (seg.version == 0 && (len == 20 || len == 32)) || (seg.version == 1 && len == 32)
            if (!ok) return null
            val op = if (seg.version == 0) 0x00 else 0x50 + seg.version
            return byteArrayOf(op.toByte(), len.toByte()) + seg.program
        }
        // Legacy Base58Check (P2PKH / P2SH)
        val raw = Base58.decode(address) ?: return null
        if (raw.size != 25) return null
        val payload = raw.copyOfRange(0, 21)
        val md = MessageDigest.getInstance("SHA-256")
        val check = md.digest(md.digest(payload)).copyOfRange(0, 4)
        if (!check.contentEquals(raw.copyOfRange(21, 25))) return null
        val hash = payload.copyOfRange(1, 21)
        return when (payload[0].toInt() and 0xff) {
            p2pkhVersion -> byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
            p2shVersion -> byteArrayOf(0xa9.toByte(), 0x14) + hash + byteArrayOf(0x87.toByte())
            in extraP2shVersions -> byteArrayOf(0xa9.toByte(), 0x14) + hash + byteArrayOf(0x87.toByte())
            else -> null
        }
    }

    companion object {
        /**
         * Litecoin, BIP-84 native SegWit (`ltc1q...`, path m/84'/2'/0'/0/0), via the Litecoin Foundation's
         * mempool-compatible Litecoin Space API. Testnet uses `tltc1q...` and coin type 1.
         * Dust is set to 5460 sats (what Litecoin tooling uses; Litecoin's relay rules are stricter than Bitcoin's).
         * MWEB addresses (`ltcmweb1...`) are not supported and are rejected as invalid.
         */
        fun litecoin(testnet: Boolean = false) = if (testnet) BitcoinProvider(
            apiBase = "https://litecoinspace.org/testnet/api", hrp = "tltc", coinType = 1,
            p2pkhVersion = 0x6f, p2shVersion = 0x3a, explorerTxUrl = "https://litecoinspace.org/testnet/tx/",
            chain = Chain.LTC, isTestnet = true, extraP2shVersions = setOf(0xc4), dust = LTC_DUST
        ) else BitcoinProvider(
            apiBase = "https://litecoinspace.org/api", hrp = "ltc", coinType = 2,
            p2pkhVersion = 0x30, p2shVersion = 0x32, explorerTxUrl = "https://litecoinspace.org/tx/",
            chain = Chain.LTC, isTestnet = false, extraP2shVersions = setOf(0x05), dust = LTC_DUST,
            thor = ThorSwaps(), near = NearIntentsRoute()
        )

        const val LTC_DUST = 5460L
    }
}
