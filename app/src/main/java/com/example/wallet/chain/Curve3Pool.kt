package com.example.wallet.chain

import java.math.BigInteger

/** Curve 3pool on Ethereum. Addresses and coin order: curvefi/curve-contract, contracts/pools/3pool/pooldata.json. */
object Curve3Pool {
    const val POOL = "0xbEbc44782C7dB0a1A60Cb6fe97d0b483032FF1C7"
    const val LP = "0x6c3F90f043a72FA612cbac8115EE7e52BDe6E490"
    val COINS = listOf(
        Triple("DAI", "0x6B175474E89094C44Da98b954EedeAC495271d0F", 18),
        Triple("USDC", "0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48", 6),
        Triple("USDT", "0xdAC17F958D2ee523a2206206994597C13D831ec7", 6)
    )

    /** The least accepted: 0.5% under the pool's own estimate. */
    fun minimum(expected: BigInteger): BigInteger = expected.multiply(BigInteger.valueOf(995)).divide(BigInteger.valueOf(1000))
}

/** wallet: the chosen coin; lp: pool tokens held (18 decimals); value: pool tokens times virtual price, about USD (18 decimals). */
data class CurveInfo(val coin: Int, val wallet: BigInteger, val lp: BigInteger, val value: BigInteger)
