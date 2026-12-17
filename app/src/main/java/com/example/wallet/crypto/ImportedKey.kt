package com.example.wallet.crypto

import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.math.BigInteger
import java.security.MessageDigest

/**
 * A wallet made from one imported private key instead of a recovery phrase.
 *
 * The chain code asks [Hd] for keys derived from a 64-byte "seed". For an imported key that seed is a marked blob holding the key itself, and
 * [Hd] hands the key back directly: a secp256k1 key is the key of every secp256k1 network (Ethereum and the other EVM networks, Tron, Bitcoin,
 * Litecoin), and an ed25519 key is the Solana key. A key of the other kind simply has no account on that network.
 */
object ImportedKey {
    enum class Curve { SECP256K1, ED25519 }

    /** [slots]: the networks this key can belong to (a hex key is Ethereum-style or Tron, so the person chooses; a WIF or Solana key is clear). */
    class Parsed(val curve: Curve, val key: ByteArray, val description: String, val slots: List<KeySlot> = emptyList())

    private val MAGIC = "IMPKEY1!".toByteArray(Charsets.US_ASCII)
    private val MAGIC2 = "IMPKEY2!".toByteArray(Charsets.US_ASCII)
    private val ORDER = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)

    fun seedFor(curve: Curve, key: ByteArray): ByteArray {
        require(key.size == 32) { "A key is 32 bytes" }
        val s = ByteArray(64)
        MAGIC.copyInto(s, 0)
        s[8] = if (curve == Curve.SECP256K1) 1 else 2
        key.copyInto(s, 9)
        return s
    }

    fun isSingle(seed: ByteArray): Boolean = seed.size == 64 && seed.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)

    /** The marked blob of a wallet with one key per network slot: "IMPKEY2!", a count, then (slot id, 32-byte key) for each. */
    fun isMulti(seed: ByteArray): Boolean = seed.size >= 9 && seed.copyOfRange(0, MAGIC2.size).contentEquals(MAGIC2)

    fun isImported(seed: ByteArray): Boolean = isSingle(seed) || isMulti(seed)

    fun seedForSlots(keys: Map<KeySlot, ByteArray>): ByteArray {
        require(keys.isNotEmpty() && keys.values.all { it.size == 32 }) { "Keys are 32 bytes" }
        val out = ByteArray(9 + keys.size * 33)
        MAGIC2.copyInto(out, 0)
        out[8] = keys.size.toByte()
        var at = 9
        for ((slot, key) in keys) { out[at] = slot.id.toByte(); key.copyInto(out, at + 1); at += 33 }
        return out
    }

    /** The key of [slot] in a multi-key blob, or null if the wallet has none for it. */
    fun slotKey(seed: ByteArray, slot: KeySlot): ByteArray? {
        if (!isMulti(seed)) return null
        val n = seed[8].toInt() and 0xff
        if (seed.size != 9 + n * 33) return null
        for (i in 0 until n) {
            val at = 9 + i * 33
            if (seed[at].toInt() == slot.id) return seed.copyOfRange(at + 1, at + 33)
        }
        return null
    }

    fun curveOf(seed: ByteArray): Curve? =
        if (!isSingle(seed)) null else when (seed[8].toInt()) { 1 -> Curve.SECP256K1; 2 -> Curve.ED25519; else -> null }

    fun keyOf(seed: ByteArray): ByteArray = seed.copyOfRange(9, 41)

    private fun isHex(s: String) = s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun secp(key: ByteArray, what: String, slots: List<KeySlot>): Parsed {
        val k = BigInteger(1, key)
        require(k.signum() > 0 && k < ORDER) { "That is not a valid private key." }
        return Parsed(Curve.SECP256K1, key, what, slots)
    }

    /** The key in [text], or an IllegalArgumentException whose message is safe to show. Never logs or keeps the text. */
    fun parse(text: String): Parsed {
        val t = text.trim()
        require(t.isNotEmpty()) { "Paste a private key." }
        require(t.none { it.isWhitespace() }) {
            "A private key is one word with no spaces. If you have 12 or 24 words, use \"Import with recovery phrase\" instead."
        }
        val h = t.removePrefix("0x").removePrefix("0X")
        if (h.length == 64 && isHex(h)) return secp(unhex(h), "a private key in hex (Ethereum-style or Tron)", listOf(KeySlot.EVM, KeySlot.TRX))
        val b = Base58.decode(t) ?: throw IllegalArgumentException("That is not a private key this wallet can read. Supported: 64 hex characters, a Bitcoin or Litecoin WIF key, or a Solana key.")
        return when (b.size) {
            37 -> throw IllegalArgumentException("That is an old-style (uncompressed) Bitcoin key. This wallet only uses SegWit, which needs a compressed key.")
            38 -> {
                val sha = MessageDigest.getInstance("SHA-256")
                val check = sha.digest(sha.digest(b.copyOfRange(0, 34))).copyOfRange(0, 4)
                require(check.contentEquals(b.copyOfRange(34, 38))) { "That key has a typing mistake (its checksum does not match)." }
                require((b[0].toInt() and 0xff) in setOf(0x80, 0xB0, 0xEF) && b[33].toInt() == 1) { "That is not a Bitcoin or Litecoin key this wallet can read." }
                val slots = when (b[0].toInt() and 0xff) { 0x80 -> listOf(KeySlot.BTC); 0xB0 -> listOf(KeySlot.LTC); else -> listOf(KeySlot.BTC, KeySlot.LTC) } // 0xEF: a testnet key
                secp(b.copyOfRange(1, 33), "a Bitcoin-family key (WIF)", slots)
            }
            32 -> {
                require(b.any { it.toInt() != 0 }) { "That is not a valid private key." }
                Parsed(Curve.ED25519, b, "a Solana key", listOf(KeySlot.SOL))
            }
            64 -> {
                val sk = b.copyOfRange(0, 32)
                val pk = ByteArray(32)
                Ed25519.generatePublicKey(sk, 0, pk, 0)
                require(pk.contentEquals(b.copyOfRange(32, 64))) { "That Solana key is damaged: its two halves do not match." }
                Parsed(Curve.ED25519, sk, "a Solana key", listOf(KeySlot.SOL))
            }
            else -> throw IllegalArgumentException("That is not a private key this wallet can read. Supported: 64 hex characters, a Bitcoin or Litecoin WIF key, or a Solana key.")
        }
    }
}
