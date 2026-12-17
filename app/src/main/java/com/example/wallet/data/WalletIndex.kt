package com.example.wallet.data

import org.json.JSONArray
import org.json.JSONObject

/** A wallet made from a recovery phrase, or from one imported private key. */
enum class WalletKind { PHRASE, KEY }

/** What the app may know about a wallet without unlocking it. Public data only: a name, how it was made and which curve its key is on. */
data class WalletEntry(
    val id: String, val name: String, val kind: WalletKind, val curve: String? = null,
    /** A wallet of imported keys: which network slots it has a key for, e.g. "EVM,BTC" (null for a phrase wallet and for the older one-key wallets). */
    val slots: String? = null
)

object WalletIndex {
    /** The wallet that existed before there could be several. Its secret stays under the old storage keys. */
    const val LEGACY_ID = "main"
    const val MAX_NAME = 24

    fun encode(list: List<WalletEntry>): String = JSONArray().also { arr ->
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind.name).put("curve", it.curve ?: JSONObject.NULL).put("slots", it.slots ?: JSONObject.NULL))
        }
    }.toString()

    /** Empty for anything unreadable; entries that cannot be read are skipped, never guessed. */
    fun decode(json: String?): List<WalletEntry> {
        if (json == null) return emptyList()
        return runCatching {
            val a = JSONArray(json)
            (0 until a.length()).mapNotNull { i ->
                runCatching {
                    val o = a.getJSONObject(i)
                    WalletEntry(
                        o.getString("id"), o.getString("name"), WalletKind.valueOf(o.getString("kind")),
                        if (o.isNull("curve")) null else o.getString("curve"),
                        if (!o.has("slots") || o.isNull("slots")) null else o.getString("slots")
                    )
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    fun nextName(existing: List<WalletEntry>): String {
        var n = existing.size + 1
        while (existing.any { it.name == "Wallet $n" }) n++
        return "Wallet $n"
    }

    /** A name the user typed, tidied: single spaces, at most [MAX_NAME] characters; empty if nothing is left. */
    fun cleanName(raw: String): String = raw.trim().replace(Regex("\\s+"), " ").take(MAX_NAME).trim()
}
