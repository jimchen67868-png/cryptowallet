package com.example.wallet.chain

import android.content.Context

/** The user's own TronGrid key, typed on the phone and kept in app-private storage (backups are off). Never in the repo or APK. */
object TronKey {
    @Volatile var value: String = ""
        private set
    private fun prefs(c: Context) = c.getSharedPreferences("tron_api", Context.MODE_PRIVATE)

    fun load(c: Context) { value = prefs(c).getString("key", "").orEmpty() }

    /** Empty removes the key. Returns false, saving nothing, if the text cannot be a key. */
    fun save(c: Context, text: String): Boolean {
        val key = text.trim()
        if (key.isNotEmpty() && !Regex("[A-Za-z0-9-]{20,64}").matches(key)) return false
        prefs(c).edit().putString("key", key).apply()
        value = key
        return true
    }

    /** Sent to TronGrid mainnet only. */
    fun headers(url: String): Map<String, String> =
        if (value.isNotEmpty() && url.startsWith("https://api.trongrid.io/")) mapOf("TRON-PRO-API-KEY" to value) else emptyMap()
}
