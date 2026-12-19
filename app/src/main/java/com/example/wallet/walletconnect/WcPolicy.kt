package com.example.wallet.walletconnect

/**
 * What this wallet tells WalletConnect apps, and how it answers them. Plain Kotlin on purpose (no SDK types), so it is unit-tested.
 *
 * Stage 1 is CONNECT ONLY: an app can pair, see this wallet's EVM addresses on the networks listed and stay connected, but every request to sign or
 * send is refused. Nothing in this build signs for an app. The usual methods are still announced, because many apps list them as required and could
 * not connect otherwise; the refusal tells the app (and the user) why.
 */
object WcPolicy {
    /** Methods announced to apps so they can connect. Every one of them is answered with [REJECT_MESSAGE]. */
    val METHODS = listOf("personal_sign", "eth_sendTransaction", "eth_signTypedData", "eth_signTypedData_v4")
    val EVENTS = listOf("chainChanged", "accountsChanged")

    /** EIP-1193 "user rejected the request". */
    const val REJECT_CODE = 4001
    const val REJECT_MESSAGE = "This wallet is connect-only for now: it does not sign or send anything for apps."

    fun chain(chainId: Long): String = "eip155:$chainId"
    fun account(chainId: Long, address: String): String = "eip155:$chainId:$address"

    fun refusedNotice(method: String, app: String?): String =
        "Refused a $method request from ${app?.takeIf { it.isNotBlank() } ?: "an app"}: this wallet is connect-only and does not sign for apps yet."

    /** How much to trust the origin check, in words for the connection screen. */
    fun verificationText(validation: String): String = when (validation.uppercase()) {
        "VALID" -> "Verified: the request comes from the website this app registered."
        "INVALID" -> "WARNING: the request does NOT come from the website it claims. Do not connect."
        else -> "Not verified: the origin of this request could not be checked."
    }

    fun isWarning(validation: String): Boolean = validation.uppercase() == "INVALID"

    fun looksLikePairingLink(text: String): Boolean = text.trim().startsWith("wc:")
}
