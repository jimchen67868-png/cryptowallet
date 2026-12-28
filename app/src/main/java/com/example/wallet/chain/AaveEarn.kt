package com.example.wallet.chain

import java.math.BigInteger

/** Aave V3 supply and withdraw. Pool addresses: Aave address book (github.com/aave-dao/aave-address-book). */
object AaveEarn {
    val POOLS = mapOf(
        Chain.BASE to "0xA238Dd80C259a72e81d7e4664a9801593F98d1c5",
        Chain.ARB to "0x794a61358D6845594F94dc1DB02A252b5b4814aD"
    )
}

/** Amounts in the token's smallest unit (USDC and USDT have 6 decimals). */
data class AaveInfo(val symbol: String, val wallet: BigInteger, val deposited: BigInteger, val apr: Double)
