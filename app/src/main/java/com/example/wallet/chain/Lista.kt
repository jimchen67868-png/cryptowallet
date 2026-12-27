package com.example.wallet.chain

import org.web3j.crypto.Hash
import java.math.BigDecimal
import java.math.BigInteger

/** What the Lista page shows: the slisBNB held and what one slisBNB is worth in BNB. */
class ListaBalances(val slis: BigDecimal, val bnbPerSlis: BigDecimal?)

/**
 * Staking BNB with Lista DAO on BNB Chain: `ListaStakeManager.deposit()` with the BNB as the transaction value mints slisBNB to the sender; leaving is two steps,
 * `requestWithdraw(amountInSlisBnb)` (after approving the stake manager on the slisBNB token, which it pulls with transferFrom), then about seven days later
 * `claimWithdraw(idx)`, which pays the BNB to the sender. None of the calls has a recipient field.
 *
 * Sources: Lista's developer documentation (docs.bsc.lista.org, "Liquid Staking (slisBNB)": Smart Contract and Mechanics, read 2026-12-23): the addresses of
 * ListaStakeManager and the slisBNB token, and the interface used here (deposit, requestWithdraw, claimWithdraw, getUserWithdrawalRequests,
 * getUserRequestStatus, convertBnbToSnBnb, convertSnBnbToBnb). The documentation lists BNB Chain mainnet only, so this is mainnet only; there is no testnet.
 *
 * `claimWithdraw` takes an index into the user's request list, and the list changes as requests are claimed, so the wallet reads the request's status and
 * amount again right before sending and refuses if the amount is not the one the user saw. The calls are rebuilt here and compared with what is sent.
 */
internal object Lista {
    const val MANAGER = "0x1adB950d8bB3dA4bE104211D5AB038628e477fE6"
    const val SLIS_BNB = "0xB0b84D294e0C75A6abe60171b70edEb2EFd14A1B"
    const val SYMBOL = "slisBNB"

    private fun selector(signature: String) = Hash.sha3String(signature).removePrefix("0x").substring(0, 8)

    private val REQUEST_WITHDRAW = selector("requestWithdraw(uint256)")
    private val CLAIM_WITHDRAW = selector("claimWithdraw(uint256)")
    private val GET_REQUESTS = selector("getUserWithdrawalRequests(address)")
    private val GET_STATUS = selector("getUserRequestStatus(address,uint256)")
    private val BNB_TO_SLIS = selector("convertBnbToSnBnb(uint256)")
    private val SLIS_TO_BNB = selector("convertSnBnbToBnb(uint256)")

    val DEPOSIT_CALL = "0x" + selector("deposit()")

    private fun word(n: BigInteger): String {
        require(n.signum() >= 0 && n.bitLength() <= 256) { "Number out of range" }
        return n.toString(16).padStart(64, '0')
    }

    private fun addressWord(a: String): String {
        val h = a.removePrefix("0x").lowercase()
        require(h.length == 40 && h.all { it in '0'..'9' || it in 'a'..'f' }) { "Not an address" }
        return "0".repeat(24) + h
    }

    fun encodeRequestWithdraw(slisWei: BigInteger): String = "0x" + REQUEST_WITHDRAW + word(slisWei)
    fun encodeClaim(index: BigInteger): String = "0x" + CLAIM_WITHDRAW + word(index)
    fun encodeGetRequests(user: String): String = "0x" + GET_REQUESTS + addressWord(user)
    fun encodeStatus(user: String, index: BigInteger): String = "0x" + GET_STATUS + addressWord(user) + word(index)
    fun encodeBnbToSlis(bnbWei: BigInteger): String = "0x" + BNB_TO_SLIS + word(bnbWei)
    fun encodeSlisToBnb(slisWei: BigInteger): String = "0x" + SLIS_TO_BNB + word(slisWei)

    private fun words(result: String): List<BigInteger> {
        val h = result.removePrefix("0x")
        require(h.isNotEmpty() && h.length % 64 == 0) { "Unexpected answer from the contract" }
        return h.chunked(64).map { BigInteger(it, 16) }
    }

    /** The number of entries in a dynamic array of structs (`getUserWithdrawalRequests`): only the count is read, because the struct's layout is not in the documentation. */
    fun decodeCount(result: String): BigInteger {
        val w = words(result)
        require(w.size >= 2 && w[0] == BigInteger.valueOf(32) && w[1].bitLength() < 16) { "Unexpected answer from the contract" }
        require(w.size - 2 >= w[1].toInt()) { "Unexpected answer from the contract" }
        return w[1]
    }

    /** `getUserRequestStatus`: (bool isClaimable, uint256 amount in BNB). Exactly two words. */
    fun decodeStatus(result: String): Pair<Boolean, BigInteger> {
        val w = words(result)
        require(w.size == 2 && (w[0] == BigInteger.ZERO || w[0] == BigInteger.ONE)) { "Unexpected answer from the contract" }
        return Pair(w[0] == BigInteger.ONE, w[1])
    }

    /** Null if the transaction is exactly `deposit()` on the stake manager with the BNB amount as value and nothing else. */
    fun verifyDeposit(to: String, valueWei: BigInteger, data: String, expectedWei: BigInteger): String? {
        if (!to.equals(MANAGER, ignoreCase = true)) return "The deposit does not go to the Lista stake manager this wallet has pinned"
        if (expectedWei.signum() <= 0) return "The amount must be more than zero"
        if (valueWei != expectedWei) return "The transaction value is not the amount you chose"
        if (!data.equals(DEPOSIT_CALL, ignoreCase = true)) return "The call is not the plain deposit() this wallet builds"
        return null
    }

    /** Null if the transaction is exactly `requestWithdraw(amount)` on the stake manager, no BNB attached. */
    fun verifyRequest(to: String, valueWei: BigInteger, data: String, amountWei: BigInteger): String? {
        if (!to.equals(MANAGER, ignoreCase = true)) return "The request does not go to the Lista stake manager this wallet has pinned"
        if (valueWei.signum() != 0) return "A withdrawal request must not carry any BNB"
        if (amountWei.signum() <= 0) return "The amount must be more than zero"
        if (!data.equals(encodeRequestWithdraw(amountWei), ignoreCase = true)) return "The call is not the plain requestWithdraw this wallet builds"
        return null
    }

    /** Null if the transaction is exactly `claimWithdraw(index)` on the stake manager, no BNB attached (the stake manager pays the BNB to the sender). */
    fun verifyClaim(to: String, valueWei: BigInteger, data: String, index: BigInteger): String? {
        if (!to.equals(MANAGER, ignoreCase = true)) return "The claim does not go to the Lista stake manager this wallet has pinned"
        if (valueWei.signum() != 0) return "A claim must not carry any BNB"
        if (!data.equals(encodeClaim(index), ignoreCase = true)) return "The call is not the plain claimWithdraw this wallet builds"
        return null
    }
}
