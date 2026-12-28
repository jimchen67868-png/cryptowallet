package com.example.wallet.chain

import com.example.wallet.crypto.Base58
import java.security.MessageDigest

/** Instructions of Solana's native Stake program, built locally (bincode: u32 LE tag, then fields). */
object SolStaking {
    private fun key(s: String) = Base58.decode(s)!!
    val PROGRAM = key("Stake11111111111111111111111111111111111111")
    private val CONFIG = key("StakeConfig11111111111111111111111111111111")
    private val CLOCK = key("SysvarC1ock11111111111111111111111111111111")
    private val RENT = key("SysvarRent111111111111111111111111111111111")
    private val HISTORY = key("SysvarStakeHistory1111111111111111111111111")
    const val SPACE = 200L
    const val SLOTS = 8

    private fun le(v: Long, n: Int) = ByteArray(n) { ((v shr (8 * it)) and 0xff).toByte() }
    private fun ro(k: ByteArray) = SolMeta(k, signer = false, writable = false)
    private fun rw(k: ByteArray) = SolMeta(k, signer = false, writable = true)

    fun seed(slot: Int) = "stake:$slot"

    /** createWithSeed address: only the wallet key can sign for it, and it can be found again from the recovery phrase. */
    fun address(owner: ByteArray, slot: Int): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(owner + seed(slot).toByteArray() + PROGRAM)

    /** Create, initialize (the owner is staker and withdrawer, no lockup) and delegate. */
    fun stake(owner: ByteArray, slot: Int, lamports: Long, vote: ByteArray): List<SolIx> {
        require(lamports > 0 && vote.size == 32)
        val account = address(owner, slot)
        val payer = SolMeta(owner, signer = true, writable = true)
        val s = seed(slot).toByteArray()
        val create = SolIx(SolanaTx.SYSTEM_PROGRAM, listOf(payer, rw(account)),
            le(3, 4) + owner + le(s.size.toLong(), 8) + s + le(lamports, 8) + le(SPACE, 8) + PROGRAM)
        val init = SolIx(PROGRAM, listOf(rw(account), ro(RENT)), le(0, 4) + owner + owner + ByteArray(8 + 8 + 32))
        val delegate = SolIx(PROGRAM, listOf(rw(account), ro(vote), ro(CLOCK), ro(HISTORY), ro(CONFIG), payer), le(2, 4))
        return listOf(create, init, delegate)
    }

    fun deactivate(owner: ByteArray, account: ByteArray) =
        SolIx(PROGRAM, listOf(rw(account), ro(CLOCK), SolMeta(owner, signer = true, writable = false)), le(5, 4))

    /** Withdraws back to the owner only. */
    fun withdraw(owner: ByteArray, account: ByteArray, lamports: Long) = SolIx(
        PROGRAM,
        listOf(rw(account), SolMeta(owner, signer = true, writable = true), ro(CLOCK), ro(HISTORY), SolMeta(owner, signer = true, writable = true)),
        le(4, 4) + le(lamports, 8))
}

class SolStakeAccount(val slot: Int, val lamports: Long, val voter: String?, val state: String)

sealed class SolStakeAction {
    class Stake(val lamports: Long, val vote: String) : SolStakeAction()
    class Deactivate(val slot: Int) : SolStakeAction()
    class Withdraw(val slot: Int, val lamports: Long) : SolStakeAction()
}
