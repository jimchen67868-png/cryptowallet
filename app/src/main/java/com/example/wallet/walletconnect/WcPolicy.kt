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

    /** Solana methods announced to apps (the signing methods of WalletConnect's Solana namespace); see [WcSolana] for what is accepted. */
    val SOLANA_METHODS = listOf("solana_signMessage", "solana_signTransaction", "solana_signAndSendTransaction")

    /** CAIP-2 ids of the Solana clusters: the first 32 characters of the genesis hash (mainnet is the one in WalletConnect's Solana documentation). */
    const val SOLANA_MAINNET = "solana:5eykt4UsFv8P8NJdTREpY1vzqKqZKvdp"
    const val SOLANA_DEVNET = "solana:EtWTRABZaYq6iMfeYKouRu166VU2xqa1"

    fun solanaChain(testnet: Boolean): String = if (testnet) SOLANA_DEVNET else SOLANA_MAINNET
    fun solanaAccount(chain: String, address: String): String = "$chain:$address"

    /** A method that is queued for the user's approval; anything else is refused at once. */
    fun isQueuedMethod(method: String): Boolean = method in METHODS || method in SOLANA_METHODS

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

    /** What a connection shares, in words, from the account ids of its session ("eip155:1:0x…", "solana:…:…"). */
    fun sharedSummary(accountIds: List<String>): String {
        val evm = accountIds.count { it.startsWith("eip155:") }
        val sol = accountIds.count { it.startsWith("solana:") }
        val parts = ArrayList<String>()
        if (evm > 0) parts.add("$evm EVM network${if (evm == 1) "" else "s"}")
        if (sol > 0) parts.add("Solana")
        return if (parts.isEmpty()) "nothing" else parts.joinToString(" and ")
    }

    /** Whether a connection request asks for a Solana account (in its required or optional networks). */
    fun asksForSolana(requestedChains: List<String>): Boolean = requestedChains.any { it.startsWith("solana:") }

    fun isWarning(validation: String): Boolean = validation.uppercase() == "INVALID"

    fun looksLikePairingLink(text: String): Boolean = text.trim().startsWith("wc:")

    private val LINK = Regex("""wc:[^\s"'<>]+""")

    /** The first `wc:` link inside a piece of shared text (a chat message or a page that says "connect with ..."), or null. A pairing link has no spaces. */
    fun extractPairingLink(text: String): String? = LINK.find(text)?.value?.takeIf { it.length > 8 }
}
