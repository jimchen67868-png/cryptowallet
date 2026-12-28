package com.example.wallet.ui

import com.example.wallet.chain.Chain

/**
 * Remembers WHICH page the user was on when the app locked, so unlocking brings them back to it instead of to Home. Only the page and the
 * network are remembered: never an amount, an address, a quote or any secret, and only pages that are safe to return to (not the recovery
 * phrase pages, the import page or the lock page). A remembered page expires, so a fresh launch hours later starts at Home.
 */
internal object ScreenMemory {
    const val MAX_AGE_MS = 30L * 60 * 1000

    /** A short code for a page that is safe to return to, or null. */
    fun encode(s: Screen): String? = when (s) {
        Screen.Home -> "home"
        Screen.NetworkSettings -> "network"
        Screen.Connect -> "connect" // the WalletConnect page: a static page, safe to return to after leaving the app for the dApp and coming back
        is Screen.Receive -> "receive|${s.chain.name}"
        is Screen.Send -> "send|${s.chain.name}"
        is Screen.History -> if (s.staking) null else "history|${s.chain.name}"
        is Screen.Swap -> "swap|${s.chain.name}"
        is Screen.Bridge -> "bridge|${s.chain.name}"
        is Screen.Stake -> "stake|${s.chain.name}"
        else -> null
    }

    /**
     * The page for a code, or null if the code is missing, unreadable or older than [MAX_AGE_MS]. A token that was selected is not
     * remembered across a process restart (only the page), so Send, Swap and Bridge come back with the network's own coin selected.
     */
    fun decode(code: String?, savedAtMs: Long, nowMs: Long): Screen? {
        if (code == null || nowMs - savedAtMs !in 0..MAX_AGE_MS) return null
        val parts = code.split("|")
        if (parts.size > 2) return null
        val chain = if (parts.size == 2) runCatching { Chain.valueOf(parts[1]) }.getOrNull() ?: return null else null
        return when (parts[0]) {
            "home" -> if (chain == null) Screen.Home else null
            "network" -> if (chain == null) Screen.NetworkSettings else null
            "connect" -> if (chain == null) Screen.Connect else null
            "receive" -> chain?.let { Screen.Receive(it) }
            "send" -> chain?.let { Screen.Send(it) }
            "history" -> chain?.let { Screen.History(it) }
            "swap" -> chain?.let { Screen.Swap(it) }
            "bridge" -> chain?.let { Screen.Bridge(it) }
            "stake" -> chain?.let { Screen.Stake(it) }
            else -> null
        }
    }

    /** The chain a page is about, for checking that this network still has it. */
    fun chainOf(s: Screen): Chain? = when (s) {
        is Screen.Receive -> s.chain
        is Screen.Send -> s.chain
        is Screen.History -> s.chain
        is Screen.Swap -> s.chain
        is Screen.Bridge -> s.chain
        is Screen.Stake -> s.chain
        else -> null
    }
}
