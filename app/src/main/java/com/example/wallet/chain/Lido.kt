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
    val explorerTxUrl: String = "https://etherscan.io/tx/",
    /** True if [feeEth] was simulated with a stand-in (the balance is below the amount), so it is a rough figure. */
    val feeRough: Boolean = false
)

/** One of the user's Lido withdrawal requests, as the queue reports it. */
class WithdrawalInfo(
    val id: BigInteger,
    val amountWei: BigInteger,
    val timestampSec: Long,
    /** Lido has set the final value: the ETH can be claimed. */
    val finalized: Boolean,
    val claimed: Boolean
)

/** A reviewed unstake (withdrawal request): what would be sent to Lido's queue and when it is signed. Built by the provider, signed by nothing. */
class UnstakeQuote(
    val chain: Chain,
    val user: String,
    val steth: String,
    val queue: String,
    val amount: java.math.BigDecimal,
    val amountWei: BigInteger,
    /** 2 if the queue must first be approved to take exactly this stETH, else 1. */
    val steps: Int,
    /** Estimated fee in ETH of the part that can be estimated now (the approval if needed, else the request), or null. */
    val feeEth: java.math.BigDecimal?,
    val shortfall: String? = null,
    val networkName: String = "Ethereum mainnet",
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
        val explorerApi: String? = null,
        /** WithdrawalQueueERC721 (also the unstETH NFT), from the same documentation page as [steth]. */
        val queue: String = ""
    )
    /** WithdrawalQueueERC721 on mainnet: docs.lido.fi/contracts/withdrawal-queue-erc721 ("Deployed contract"). */
    const val QUEUE = "0x889edC2eDab5f40e902b864aD4d7AdE8E412F9B1"
    /** WithdrawalQueueERC721 (proxy) on Hoodi: docs.lido.fi/deployed-contracts/hoodi, captured 2026-12-19. */
    const val HOODI_QUEUE = "0xfe56573178f1bcdf53F01A6E9977670dcBBD9186"
    val MAINNET = Deployment(STETH, 1L, "Ethereum mainnet", null, "https://etherscan.io/tx/", false, queue = QUEUE)
    val HOODI = Deployment(HOODI_STETH, 560048L, "Hoodi testnet", "https://rpc.hoodi.ethpandaops.io", "https://hoodi.etherscan.io/tx/", true,
        // Hoodi's Blockscout, from Hardhat's chain descriptor list (apiUrl https://eth-hoodi.blockscout.com/api); the v2 path is the same software as Sepolia's. No response was captured.
        "https://eth-hoodi.blockscout.com/api/v2", HOODI_QUEUE)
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

    // ---- withdrawals: WithdrawalQueueERC721 (requestWithdrawals, getWithdrawalRequests, getWithdrawalStatus, claimWithdrawal) ----

    /** The queue's documented bounds for one request: 100 wei to 1000 ETH. */
    val MIN_WITHDRAWAL: BigInteger = BigInteger.valueOf(100)
    val MAX_WITHDRAWAL: BigInteger = BigInteger.TEN.pow(18).multiply(BigInteger.valueOf(1000))

    private val REQUEST_WITHDRAWALS = selector("requestWithdrawals(uint256[],address)")
    private val CLAIM_WITHDRAWAL = selector("claimWithdrawal(uint256)")
    private val GET_REQUESTS = selector("getWithdrawalRequests(address)")
    private val GET_STATUS = selector("getWithdrawalStatus(uint256[])")
    private val APPROVE = selector("approve(address,uint256)")
    private val ALLOWANCE = selector("allowance(address,address)")
    val LAST_REQUEST_ID_CALL = "0x" + selector("getLastRequestId()")

    private fun word(n: BigInteger): String {
        require(n.signum() >= 0 && n.bitLength() <= 256) { "Number out of range" }
        return n.toString(16).padStart(64, '0')
    }
    private fun word(n: Long) = word(BigInteger.valueOf(n))

    fun encodeApprove(spender: String, amount: BigInteger): String = "0x" + APPROVE + addressWord(spender) + word(amount)
    fun encodeAllowance(owner: String, spender: String): String = "0x" + ALLOWANCE + addressWord(owner) + addressWord(spender)

    /** `requestWithdrawals([amount], owner)`: one request, the NFT goes to [owner]. */
    fun encodeRequest(amount: BigInteger, owner: String): String =
        "0x" + REQUEST_WITHDRAWALS + word(2 * 32L) + addressWord(owner) + word(1L) + word(amount)

    fun encodeClaim(requestId: BigInteger): String = "0x" + CLAIM_WITHDRAWAL + word(requestId)
    fun encodeGetRequests(owner: String): String = "0x" + GET_REQUESTS + addressWord(owner)
    fun encodeGetStatus(ids: List<BigInteger>): String =
        "0x" + GET_STATUS + word(32L) + word(ids.size.toLong()) + ids.joinToString("") { word(it) }

    /** Null if the call is exactly: approve [amount] of the pinned stETH to the pinned queue, no ETH. */
    fun verifyApprove(to: String, valueWei: BigInteger, data: String, amount: BigInteger, token: String, spender: String): String? {
        if (!to.equals(token, ignoreCase = true)) return "The approval does not go to the stETH contract this wallet has pinned"
        if (valueWei.signum() != 0) return "The approval must not carry any ETH"
        if (!data.equals(encodeApprove(spender, amount), ignoreCase = true)) return "The approval is not exactly this amount to Lido's withdrawal queue"
        return null
    }

    /** Null if the transaction is exactly one withdrawal request of [amount] to the pinned queue, owned by [owner], no ETH. */
    fun verifyRequest(to: String, valueWei: BigInteger, data: String, amount: BigInteger, owner: String, queue: String): String? {
        if (queue.isEmpty() || !to.equals(queue, ignoreCase = true)) return "The request does not go to the Lido withdrawal queue this wallet has pinned"
        if (valueWei.signum() != 0) return "The request must not carry any ETH"
        if (amount < MIN_WITHDRAWAL || amount > MAX_WITHDRAWAL) return "The amount is outside what one Lido withdrawal request accepts (100 wei to 1000 ETH)"
        if (!data.equals(encodeRequest(amount, owner), ignoreCase = true)) return "The call is not the plain requestWithdrawals this wallet builds, for your own address"
        return null
    }

    /** Null if the transaction is exactly a claim of [requestId] on the pinned queue, no ETH (the queue pays the ETH to the sender). */
    fun verifyClaim(to: String, valueWei: BigInteger, data: String, requestId: BigInteger, queue: String): String? {
        if (queue.isEmpty() || !to.equals(queue, ignoreCase = true)) return "The claim does not go to the Lido withdrawal queue this wallet has pinned"
        if (valueWei.signum() != 0) return "The claim must not carry any ETH"
        if (!data.equals(encodeClaim(requestId), ignoreCase = true)) return "The call is not the plain claimWithdrawal this wallet builds"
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

    /** `uint256[]` return value: offset, length, items. Exact length required. */
    fun decodeUintArray(result: String): List<BigInteger> {
        val w = words(result)
        require(w.size >= 2 && w[0] == BigInteger.valueOf(32) && w[1].bitLength() < 20) { "Unexpected answer from the contract" }
        val n = w[1].toInt()
        require(w.size == 2 + n) { "Unexpected answer from the contract" }
        return w.subList(2, 2 + n)
    }

    /** `WithdrawalRequestStatus[]`: six static words per item (amountOfStETH, amountOfShares, owner, timestamp, isFinalized, isClaimed). */
    class Status(val amountOfStETH: BigInteger, val amountOfShares: BigInteger, val owner: String, val timestampSec: Long, val finalized: Boolean, val claimed: Boolean)

    fun decodeStatuses(result: String): List<Status> {
        val w = words(result)
        require(w.size >= 2 && w[0] == BigInteger.valueOf(32) && w[1].bitLength() < 16) { "Unexpected answer from the contract" }
        val n = w[1].toInt()
        require(w.size == 2 + 6 * n) { "Unexpected answer from the contract" }
        return (0 until n).map { i ->
            val o = 2 + 6 * i
            require(w[o + 2].bitLength() <= 160 && w[o + 3].bitLength() < 63) { "Unexpected answer from the contract" }
            require((w[o + 4] == BigInteger.ZERO || w[o + 4] == BigInteger.ONE) && (w[o + 5] == BigInteger.ZERO || w[o + 5] == BigInteger.ONE)) { "Unexpected answer from the contract" }
            Status(w[o], w[o + 1], "0x" + w[o + 2].toString(16).padStart(40, '0'), w[o + 3].toLong(), w[o + 4] == BigInteger.ONE, w[o + 5] == BigInteger.ONE)
        }
    }
}
