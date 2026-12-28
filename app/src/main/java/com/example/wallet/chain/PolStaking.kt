package com.example.wallet.chain

import java.math.BigInteger

/** Polygon PoS delegation, settled on Ethereum mainnet. Addresses: docs.polygon.technology (genesis contracts) and PIP-42. */
object PolStaking {
    const val STAKE_MANAGER = "0x5e3Ef299fDDf15eAa0432E6e66473ace8c13D908"
    const val POL_TOKEN = "0x455e53CBB86018Ac2B8092FdCd39d8444aFFC3F6"

    /** For the picker only; the delegation contract is still resolved on chain from the id. */
    const val VALIDATORS_URL = "https://staking-api.polygon.technology/api/v2/validators?limit=100&offset=0"

    /** Field names from a captured response. Only validators that are active and accept delegation; best performance first. */
    fun parseValidators(json: String): List<ValidatorChoice> {
        val arr = org.json.JSONObject(json).getJSONArray("result")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optBoolean("delegationEnabled") && it.optString("status") == "active" }
            .map {
                val id = it.getInt("id")
                val performance = it.optDouble("performanceIndex", 0.0)
                val info = "ID %d · commission %d%% · performance %.1f%% · %.0f POL staked".format(
                    id, it.optInt("commissionPercent"), performance, it.optDouble("totalStaked", 0.0) / 1e18)
                ValidatorChoice(id.toString(), it.optString("name").trim().ifBlank { "Validator $id" }, info, performance)
            }
            .sortedByDescending { it.rank }
    }
}

sealed class PolAction {
    data class Stake(val wei: BigInteger) : PolAction()
    data class Unstake(val wei: BigInteger) : PolAction()
    data class Claim(val nonce: BigInteger) : PolAction()
    object Rewards : PolAction()
}

data class PolInfo(val validator: BigInteger, val liquid: BigInteger, val staked: BigInteger, val rewards: BigInteger, val lastNonce: BigInteger)
