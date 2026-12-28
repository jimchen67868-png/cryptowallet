package com.example.wallet.chain

import org.json.JSONObject

sealed class TronStakeAction {
    data class Freeze(val sun: Long, val energy: Boolean) : TronStakeAction()
    data class Unfreeze(val sun: Long, val energy: Boolean) : TronStakeAction()
    object Withdraw : TronStakeAction()
    object Claim : TronStakeAction()
    data class Vote(val sr: String, val votes: Long) : TronStakeAction()

    fun describe(): String {
        fun trx(sun: Long) = TronFee.sunToTrx(sun).stripTrailingZeros().toPlainString() + " TRX"
        fun res(e: Boolean) = if (e) "Energy" else "Bandwidth"
        return when (this) {
            is Freeze -> "Stake ${trx(sun)} for ${res(energy)}"
            is Unfreeze -> "Unstake ${trx(sun)} from ${res(energy)}. It can be withdrawn after 14 days, and your votes may be reduced."
            Withdraw -> "Withdraw all unstaked TRX whose waiting period has ended"
            Claim -> "Claim voting rewards (once per 24 hours)"
            is Vote -> "Vote $votes TRON Power for $sr. This replaces your earlier votes."
        }
    }
}

/** All amounts in sun. */
data class TronStakeInfo(
    val liquid: Long, val bandwidth: Long, val energy: Long,
    val unstaking: Long, val withdrawable: Long, val reward: Long
) {
    /** One TRON Power per whole staked TRX. */
    val power: Long get() = (bandwidth + energy) / TronFee.SUN_PER_TRX

    companion object {
        fun parse(account: JSONObject?, reward: Long, nowMs: Long): TronStakeInfo {
            fun items(key: String) = account?.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
            val frozen = items("frozenV2")
            fun frozenSum(type: String) = frozen.filter { it.optString("type", "BANDWIDTH") == type }.sumOf { it.optLong("amount") }
            val (done, waiting) = items("unfrozenV2").partition { it.optLong("unfreeze_expire_time") <= nowMs }
            return TronStakeInfo(
                TronParse.trxBalanceSun(account), frozenSum("BANDWIDTH"), frozenSum("ENERGY"),
                waiting.sumOf { it.optLong("unfreeze_amount") }, done.sumOf { it.optLong("unfreeze_amount") }, reward
            )
        }
    }
}
