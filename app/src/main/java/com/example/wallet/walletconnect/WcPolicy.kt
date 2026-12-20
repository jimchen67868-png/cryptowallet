package com.example.wallet.walletconnect

/**
 * What this wallet tells WalletConnect apps, and how it answers them. Plain Kotlin on purpose (no SDK types), so it is unit-tested.
 *
 * What an app may ask for: personal_sign (readable text only) and eth_sendTransaction (a plain coin transfer, an ERC-20 transfer of a token already in the
 * wallet, or one verified form of Uniswap ETH-for-token swap, see [WcUniswap]; nothing else), each decoded by [WcTx] and each approved by the user with a fingerprint. Everything else is refused with a reason: typed data
 * (permits and orders), eth_sign, eth_signTransaction, raw transactions, approvals and every other contract call.
 */
object WcPolicy {
    /** The only methods announced to apps, and the only ones ever queued for approval. Anything else is refused at once. */
    val METHODS = listOf("personal_sign", "eth_sendTransaction")
    val EVENTS = listOf("chainChanged", "accountsChanged")

    /** EIP-1193 "user rejected the request". */
    const val REJECT_CODE = 4001
    const val REJECT_MESSAGE = "This wallet does not support this request. It only signs plain coin and token transfers, readable text messages and one verified form of Uniswap swap (ETH for a token), each approved on the phone."

    fun chain(chainId: Long): String = "eip155:$chainId"
    fun account(chainId: Long, address: String): String = "eip155:$chainId:$address"

    fun refusedNotice(method: String, app: String?): String =
        "Refused a $method request from ${app?.takeIf { it.isNotBlank() } ?: "an app"}: this wallet only signs plain coin and token transfers, readable text messages and one verified form of Uniswap ETH-for-token swap."

    /** How much to trust the origin check, in words for the connection screen. */
    fun verificationText(validation: String): String = when (validation.uppercase()) {
        "VALID" -> "Verified: the request comes from the website this app registered."
        "INVALID" -> "WARNING: the request does NOT come from the website it claims. Do not connect."
        else -> "Not verified: the origin of this request could not be checked."
    }

    fun isWarning(validation: String): Boolean = validation.uppercase() == "INVALID"

    fun looksLikePairingLink(text: String): Boolean = text.trim().startsWith("wc:")
}
