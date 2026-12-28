package com.example.wallet.chain

import java.math.BigInteger

/** Polygon PoS delegation, settled on Ethereum mainnet. Addresses: docs.polygon.technology (genesis contracts) and PIP-42. */
object PolStaking {
    const val STAKE_MANAGER = "0x5e3Ef299fDDf15eAa0432E6e66473ace8c13D908"
    const val POL_TOKEN = "0x455e53CBB86018Ac2B8092FdCd39d8444aFFC3F6"
}

sealed class PolAction {
    data class Stake(val wei: BigInteger) : PolAction()
    data class Unstake(val wei: BigInteger) : PolAction()
    data class Claim(val nonce: BigInteger) : PolAction()
    object Rewards : PolAction()
}

data class PolInfo(val validator: BigInteger, val liquid: BigInteger, val staked: BigInteger, val rewards: BigInteger, val lastNonce: BigInteger)
