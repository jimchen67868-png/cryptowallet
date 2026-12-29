package com.example.wallet.data

import com.example.wallet.chain.Chain
import com.example.wallet.chain.Http
import org.json.JSONObject
import java.math.BigInteger

object FeeCheck {
    /** Fees above this share of the amount are flagged. */
    const val WARN_PERCENT = 5.0

    fun warning(feeUsd: Double, amountUsd: Double): String? =
        if (amountUsd > 0 && feeUsd / amountUsd * 100 > WARN_PERCENT)
            "HIGH FEES: about $%.2f, which is %.0f%% of the $%.2f you are moving.".format(feeUsd, feeUsd / amountUsd * 100, amountUsd)
        else null

    /**
     * Rough network fee of one swap in USD (250,000 gas at the current gas price), EVM chains only.
     * Null for other chains, where fees are small. L2 data fees are not counted.
     */
    fun swapFeeUsd(chain: Chain, prices: Map<String, Double>): Double? {
        val rpc = when (chain) {
            Chain.ETH -> "https://ethereum-rpc.publicnode.com"
            Chain.BASE -> "https://base-rpc.publicnode.com"
            Chain.ARB -> "https://arbitrum-one-rpc.publicnode.com"
            Chain.POL -> "https://polygon-bor-rpc.publicnode.com"
            Chain.BNB -> "https://bsc-rpc.publicnode.com"
            else -> return null
        }
        val nativeUsd = CoinIds.forAsset(chain, null)?.let { prices[it] } ?: return null
        val reply = Http.postJson(rpc, """{"jsonrpc":"2.0","id":1,"method":"eth_gasPrice","params":[]}""")
        val wei = BigInteger(JSONObject(reply).getString("result").removePrefix("0x"), 16)
        return wei.toDouble() * 250_000 / 1e18 * nativeUsd
    }
}
