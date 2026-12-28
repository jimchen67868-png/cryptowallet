package com.example.wallet.chain

/** [address] is what the staking screen needs; [info] is the line shown under the name. */
class ValidatorChoice(val address: String, val name: String, val info: String, val rank: Double)

/** Daily reward over pooled BNB, compounded for a year (formula from docs.bnbchain.org), in percent. */
fun bnbApy(reward: Double, pooled: Double): Double = if (pooled <= 0) 0.0 else (Math.pow(1 + reward / pooled, 365.0) - 1) * 100
