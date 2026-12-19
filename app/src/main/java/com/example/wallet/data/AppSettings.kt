package com.example.wallet.data

import android.content.Context

enum class Network { TESTNET, MAINNET }

object AppConfig {
    /**
     * Per-transaction cap on mainnet, in USD. Sends above it (or of assets with no known price)
     * are blocked. Raise it only after the code has been reviewed and proven with small amounts.
     */
    const val MAINNET_TX_LIMIT_USD = 100.0
}

/** Non-secret app settings. */
class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)

    var network: Network
        get() = runCatching { Network.valueOf(prefs.getString(KEY_NETWORK, null) ?: "TESTNET") }
            .getOrDefault(Network.TESTNET)
        set(value) { prefs.edit().putString(KEY_NETWORK, value.name).apply() }

    /** On the testnet home screen: show the Hoodi (Lido staking) test network instead of Sepolia. A view choice only, nothing secret. */
    var hoodiView: Boolean
        get() = prefs.getBoolean(KEY_HOODI_VIEW, false)
        set(value) { prefs.edit().putBoolean(KEY_HOODI_VIEW, value).apply() }

    /** The page the user was on when the app locked (see ui/ScreenMemory). Not secret: a page name and a network, nothing else. */
    val rememberedScreen: String? get() = prefs.getString(KEY_SCREEN, null)
    val rememberedScreenAt: Long get() = prefs.getLong(KEY_SCREEN_AT, 0L)

    fun rememberScreen(code: String?) {
        val e = prefs.edit()
        if (code == null) e.remove(KEY_SCREEN).remove(KEY_SCREEN_AT)
        else e.putString(KEY_SCREEN, code).putLong(KEY_SCREEN_AT, System.currentTimeMillis())
        e.apply()
    }

    /** Which wallet was open last (an id, not a secret). */
    var activeWalletId: String?
        get() = prefs.getString(KEY_ACTIVE_WALLET, null)
        set(value) { prefs.edit().apply { if (value == null) remove(KEY_ACTIVE_WALLET) else putString(KEY_ACTIVE_WALLET, value) }.apply() }

    private companion object {
        const val KEY_ACTIVE_WALLET = "active_wallet"
        const val KEY_NETWORK = "network"
        const val KEY_HOODI_VIEW = "hoodi_view"
        const val KEY_SCREEN = "last_screen"
        const val KEY_SCREEN_AT = "last_screen_at"
    }
}
