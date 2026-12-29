package com.example.wallet.chain

import java.math.BigInteger

/** BNB Smart Chain's native delegation (system contract StakeHub, docs.bnbchain.org). */
object BnbStaking {
    const val STAKE_HUB = "0x0000000000000000000000000000000000002002"
}

sealed class BnbAction {
    class Delegate(val wei: BigInteger) : BnbAction()
    class Undelegate(val wei: BigInteger) : BnbAction()
    object Claim : BnbAction()
}

data class BnbInfo(val operator: String, val liquid: BigInteger, val staked: BigInteger, val claimable: BigInteger, val minimum: BigInteger, val apy: Double?)
