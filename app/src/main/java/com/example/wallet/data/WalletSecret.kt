package com.example.wallet.data

import com.example.wallet.crypto.ImportedKey
import com.example.wallet.crypto.KeySlot
import org.json.JSONObject

/** What a wallet's stored secret opens into. */
sealed interface WalletSecret {
    class Phrase(val words: List<String>) : WalletSecret
    /** The older single imported key (every network of its curve). */
    class Key(val curve: ImportedKey.Curve, val key: ByteArray) : WalletSecret
    /** Imported keys, at most one per network slot. */
    class Keys(val keys: Map<KeySlot, ByteArray>) : WalletSecret
}

/** The stored text form: "key:secp256k1:<hex>" or "key:ed25519:<hex>" for an imported key; anything else is the recovery phrase's words. */
object WalletSecrets {
    fun curveName(c: ImportedKey.Curve) = if (c == ImportedKey.Curve.SECP256K1) "secp256k1" else "ed25519"

    fun encodeKey(curve: ImportedKey.Curve, key: ByteArray): String = "key:${curveName(curve)}:" + key.joinToString("") { "%02x".format(it) }

    /** "keys:{"EVM":"<64 hex>","SOL":"<64 hex>"}" */
    fun encodeKeys(keys: Map<KeySlot, ByteArray>): String {
        val o = JSONObject()
        keys.forEach { (slot, k) -> o.put(slot.name, k.joinToString("") { "%02x".format(it) }) }
        return "keys:$o"
    }

    fun decode(text: String): WalletSecret {
        if (text.startsWith("keys:")) {
            val o = JSONObject(text.removePrefix("keys:"))
            val map = LinkedHashMap<KeySlot, ByteArray>()
            for (name in o.keys()) {
                val slot = KeySlot.byName(name) ?: throw IllegalArgumentException("Unknown key slot")
                val h = o.getString(name)
                require(h.length == 64 && h.all { it in '0'..'9' || it in 'a'..'f' }) { "Unreadable stored key" }
                map[slot] = ByteArray(32) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
            }
            require(map.isNotEmpty()) { "No keys" }
            return WalletSecret.Keys(map)
        }
        if (text.startsWith("key:")) {
            val parts = text.split(":")
            require(parts.size == 3 && parts[2].length == 64 && parts[2].all { it in '0'..'9' || it in 'a'..'f' }) { "Unreadable stored key" }
            val curve = when (parts[1]) {
                "secp256k1" -> ImportedKey.Curve.SECP256K1
                "ed25519" -> ImportedKey.Curve.ED25519
                else -> throw IllegalArgumentException("Unknown key type")
            }
            return WalletSecret.Key(curve, ByteArray(32) { parts[2].substring(2 * it, 2 * it + 2).toInt(16).toByte() })
        }
        return WalletSecret.Phrase(text.split(" "))
    }
}
