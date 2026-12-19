package com.example.wallet.chain

import org.web3j.crypto.Hash
import java.math.BigDecimal
import java.math.BigInteger

/** A staking quote the user reviewed: what would be sent, to which contract, and what comes back. Built by the provider, signed by nothing. */
class StakeQuote(
    val chain: Chain,
    /** The address that stakes and receives the stETH (Lido mints to the sender; the call has no recipient field). */
    val user: String,
    /** The contract the ETH goes to: the pinned Lido contract of that network, see [Lido.MAINNET] and [Lido.HOODI]. */
    val contract: String,
    val amount: BigDecimal,
    val amountWei: BigInteger,
    val outSymbol: String,
    /** About what you receive, in wei of stETH. stETH is minted one for one; the balance can be a wei or two lower because of share rounding. */
    val expectedOutWei: BigInteger,
    /** Estimated network fee in ETH, or null if unknown. */
    val feeEth: BigDecimal?,
    /** How much Lido accepts at this moment (its own stake limit), in wei. */
    val stakeLimitWei: BigInteger,
    /** Why this cannot be sent yet (balance too low), or null. A quote with a shortfall is a preview only: it is shown, never signed. */
    val shortfall: String? = null,
    /** "Ethereum mainnet" or "Hoodi testnet". */
    val networkName: String = "Ethereum mainnet",
    /** Block explorer transaction page prefix of that network. */
    val explorerTxUrl: String = "https://etherscan.io/tx/"
)

/**
 * Ethereum staking through Lido: `submit(address _referral)` on the Lido / stETH contract, with the ETH as the transaction value. The contract mints stETH
 * to whoever sent the transaction, so there is no recipient to get wrong; the wallet always passes the zero address as referral.
 *
 * Sources (2026-12-19): the address is the "Lido and stETH token" proxy on Ethereum mainnet in Lido's own documentation
 * (docs.lido.fi, deployed contracts and the stETH guides); Ledger's published clear-signing description for the same address names
 * `submit(address _referral)` as "Stake ETH". Before every quote and send the wallet also asks the contract itself for `symbol()` and refuses unless it
 * answers "stETH", checks that staking is not paused and that Lido's current stake limit covers the amount. Mainnet Ethereum only: no testnet address is pinned.
 *
 * Testnet: Lido's Sepolia deployment is marked fully deprecated in its documentation; the active Lido testnet is Hoodi (chain id 560048). The Hoodi
 * address below is the "Lido and stETH token" proxy on docs.lido.fi/deployed-contracts/hoodi, and the RPC is the ethPandaOps one from the viem chain
 * definition. The wallet's own Ethereum testnet is Sepolia, so staking talks to Hoodi through its own connection and balance; nothing else uses it.
 *
 * Not built: withdrawals through Lido's own queue (request, wait, claim). stETH can be sold on a DEX instead; see the screen text.
 *
 * Calldata is built by hand, like [Stargate]; the selectors and the byte layout were checked against an independent Keccak-256, see LidoTest.
 */
internal object Lido {
    /** Lido (core pool) and the stETH token, Ethereum mainnet. */
    const val STETH = "0xae7ab96520DE3A18E5e111B5EaAb095312D7fE84"
    /** Lido and stETH token on the Hoodi testnet (docs.lido.fi/deployed-contracts/hoodi, captured 2026-12-19). */
    const val HOODI_STETH = "0x3508A952176b3c15387C97BE809eaffB1982176a"
    const val SYMBOL = "stETH"

    /** [explorerApi]: a Blockscout REST v2 base for the history list (the same software as the Sepolia one the app already reads); null where the provider has its own. */
    class Deployment(
        val steth: String, val chainId: Long, val label: String, val rpcUrl: String?, val explorerTx: String, val testnet: Boolean,
        val explorerApi: String? = null
    )
    val MAINNET = Deployment(STETH, 1L, "Ethereum mainnet", null, "https://etherscan.io/tx/", false)
    val HOODI = Deployment(HOODI_STETH, 560048L, "Hoodi testnet", "https://rpc.hoodi.ethpandaops.io", "https://hoodi.etherscan.io/tx/", true,
        // Hoodi's Blockscout, from Hardhat's chain descriptor list (apiUrl https://eth-hoodi.blockscout.com/api); the v2 path is the same software as Sepolia's. No response was captured.
        "https://eth-hoodi.blockscout.com/api/v2")
    const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"

    private fun selector(signature: String) = Hash.sha3String(signature).removePrefix("0x").substring(0, 8)
    private val SUBMIT = selector("submit(address)")
    private val BALANCE_OF = selector("balanceOf(address)")

    val SYMBOL_CALL = "0x" + selector("symbol()")
    val IS_STAKING_PAUSED_CALL = "0x" + selector("isStakingPaused()")
    val STAKE_LIMIT_CALL = "0x" + selector("getCurrentStakeLimit()")

    private fun addressWord(a: String): String {
        val h = a.removePrefix("0x").lowercase()
        require(h.length == 40 && h.all { it in '0'..'9' || it in 'a'..'f' }) { "Not an address" }
        return "0".repeat(24) + h
    }

    /** `submit(address)` with no referral. */
    fun encodeSubmit(): String = "0x" + SUBMIT + addressWord(ZERO_ADDRESS)

    fun encodeBalanceOf(owner: String): String = "0x" + BALANCE_OF + addressWord(owner)

    /**
     * Null if the transaction is exactly the plain Lido stake the user asked for: to the pinned contract, the ETH amount as value, and call data that is
     * nothing but `submit(0x0)`. Run on the final values, right before signing.
     */
    fun verifyStake(to: String, valueWei: BigInteger, data: String, expectedWei: BigInteger, pinned: String = STETH): String? {
        if (!to.equals(pinned, ignoreCase = true)) return "The transaction does not go to the Lido contract this wallet has pinned"
        if (valueWei != expectedWei) return "The transaction value is not the amount you chose"
        if (expectedWei.signum() <= 0) return "The amount must be more than zero"
        if (!data.equals(encodeSubmit(), ignoreCase = true)) return "The call is not the plain Lido submit(address) this wallet builds"
        return null
    }

    // ---- answers ----

    private fun words(result: String): List<BigInteger> {
        val h = result.removePrefix("0x")
        require(h.length % 64 == 0 && h.isNotEmpty()) { "Unexpected answer from the contract" }
        return h.chunked(64).map { BigInteger(it, 16) }
    }

    fun decodeUint(result: String): BigInteger = words(result)[0]

    fun decodeBool(result: String): Boolean {
        val w = words(result)[0]
        require(w == BigInteger.ZERO || w == BigInteger.ONE) { "Unexpected answer from the contract" }
        return w == BigInteger.ONE
    }

    /** An ABI-encoded `string` return value (offset, length, bytes). Strict about the offset and about the data fitting. */
    fun decodeString(result: String): String {
        val h = result.removePrefix("0x")
        val w = words(result)
        require(w.size >= 2 && w[0] == BigInteger.valueOf(32)) { "Unexpected answer from the contract" }
        require(w[1].bitLength() < 31) { "Unexpected answer from the contract" }
        val len = w[1].toInt()
        require(h.length >= 128 + len * 2) { "Unexpected answer from the contract" }
        val bytes = ByteArray(len) { i -> h.substring(128 + i * 2, 130 + i * 2).toInt(16).toByte() }
        return String(bytes, Charsets.UTF_8)
    }
}
