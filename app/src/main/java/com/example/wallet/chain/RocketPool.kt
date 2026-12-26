package com.example.wallet.chain

import org.web3j.crypto.Hash
import org.web3j.utils.Numeric
import java.math.BigDecimal
import java.math.BigInteger

/** What a Rocket Pool balance screen shows: the rETH held, what the rETH contract could pay out right now, and how much ETH one rETH is worth. */
class RocketBalances(val reth: BigDecimal, val collateralEth: BigDecimal?, val ethPerReth: BigDecimal?)

/** A reviewed rETH redemption (burn): what would be sent to the rETH contract and what comes back. Built by the provider, signed by nothing. */
class RocketBurnQuote(
    val chain: Chain,
    val user: String,
    val reth: String,
    val amount: BigDecimal,
    val amountWei: BigInteger,
    /** ETH the contract would pay for this rETH at the current rate. */
    val expectedEthWei: BigInteger,
    val feeEth: BigDecimal?,
    val feeRough: Boolean,
    /** Why this cannot be sent now (not enough rETH, or not enough ETH in the contract), or null. A quote with a shortfall is a preview only. */
    val shortfall: String? = null,
    val networkName: String = "Ethereum mainnet",
    val explorerTxUrl: String = "https://etherscan.io/tx/"
)

/**
 * Staking ETH with Rocket Pool: `RocketDepositPool.deposit()` with the ETH as the transaction value mints rETH to the sender, and `RocketTokenRETH.burn(uint256)`
 * burns the sender's rETH and pays the ETH back to the sender, while the rETH contract holds enough ETH. Neither call has a recipient field.
 *
 * Addresses (Rocket Pool documentation, docs.rocketpool.net, "Contracts & Integrations", 2026-12): `RocketStorage` and the rETH token are pinned per network below.
 * The documentation says other contract addresses must NOT be hard-coded, because upgrades change them (its own tables list two different deposit pool addresses),
 * and must be read from RocketStorage with `getAddress(keccak256("contract.address" + name))`. The wallet does that, then checks that RocketStorage names the same
 * rETH token as the pinned address and that the token answers `symbol()` as "rETH", that the resolved deposit pool is not empty and has code, and shows the
 * resolved address to the user. The calls are rebuilt here and compared with exactly what is sent.
 *
 * Mainnet and the Hoodi testnet (Rocket Pool lists both); the wallet's Sepolia has no Rocket Pool.
 */
internal object RocketPool {
    class Network(val storage: String, val reth: String, val label: String)

    val MAINNET = Network("0x1d8f8f00cfa6758d7bE78336684788Fb0ee0Fa46", "0xae78736Cd615f374D3085123A210448E74Fc6393", "Ethereum mainnet")
    val HOODI = Network("0x594Fb75D3dc2DFa0150Ad03F99F97817747dd4E1", "0x7322c24752f79c05FFD1E2a6FCB97020C1C264F1", "Hoodi testnet")

    const val SYMBOL = "rETH"
    const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"

    private fun selector(signature: String) = Hash.sha3String(signature).removePrefix("0x").substring(0, 8)

    private val GET_ADDRESS = selector("getAddress(bytes32)")
    private val DEPOSIT = selector("deposit()")
    private val BURN = selector("burn(uint256)")
    private val BALANCE_OF = selector("balanceOf(address)")
    private val GET_RETH_VALUE = selector("getRethValue(uint256)")
    private val GET_ETH_VALUE = selector("getEthValue(uint256)")

    val DEPOSIT_CALL = "0x$DEPOSIT"
    val MAX_DEPOSIT_CALL = "0x" + selector("getMaximumDepositAmount()")
    val TOTAL_COLLATERAL_CALL = "0x" + selector("getTotalCollateral()")

    private fun word(n: BigInteger): String {
        require(n.signum() >= 0 && n.bitLength() <= 256) { "Number out of range" }
        return n.toString(16).padStart(64, '0')
    }

    private fun addressWord(a: String): String {
        val h = a.removePrefix("0x").lowercase()
        require(h.length == 40 && h.all { it in '0'..'9' || it in 'a'..'f' }) { "Not an address" }
        return "0".repeat(24) + h
    }

    /** RocketStorage's key for a network contract: keccak256(abi.encodePacked("contract.address", name)). */
    fun storageKey(name: String): String = Numeric.toHexStringNoPrefix(Hash.sha3(("contract.address$name").toByteArray(Charsets.US_ASCII)))

    fun encodeGetAddress(name: String): String = "0x" + GET_ADDRESS + storageKey(name)
    fun encodeBalanceOf(owner: String): String = "0x" + BALANCE_OF + addressWord(owner)
    fun encodeRethValue(ethWei: BigInteger): String = "0x" + GET_RETH_VALUE + word(ethWei)
    fun encodeEthValue(rethWei: BigInteger): String = "0x" + GET_ETH_VALUE + word(rethWei)
    fun encodeBurn(rethWei: BigInteger): String = "0x" + BURN + word(rethWei)

    /** An address returned by `getAddress`: the last 20 bytes of a word whose first 12 bytes are zero. Null if the answer is not that. */
    fun decodeAddress(result: String): String? {
        val h = result.removePrefix("0x").lowercase()
        if (h.length != 64 || !h.all { it in '0'..'9' || it in 'a'..'f' }) return null
        if (!h.startsWith("0".repeat(24))) return null
        return "0x" + h.substring(24)
    }

    /** Null if the transaction is exactly `deposit()` on the resolved deposit pool with the ETH amount as value and nothing else. */
    fun verifyDeposit(to: String, valueWei: BigInteger, data: String, expectedWei: BigInteger, pool: String): String? {
        if (pool.isEmpty() || pool.equals(ZERO_ADDRESS, ignoreCase = true) || !to.equals(pool, ignoreCase = true)) return "The deposit does not go to the Rocket Pool deposit contract this wallet resolved"
        if (expectedWei.signum() <= 0) return "The amount must be more than zero"
        if (valueWei != expectedWei) return "The transaction value is not the amount you chose"
        if (!data.equals(DEPOSIT_CALL, ignoreCase = true)) return "The call is not the plain deposit() this wallet builds"
        return null
    }

    /** Null if the transaction is exactly `burn(amount)` on the pinned rETH token, with no ETH attached. */
    fun verifyBurn(to: String, valueWei: BigInteger, data: String, amountWei: BigInteger, reth: String): String? {
        if (reth.isEmpty() || !to.equals(reth, ignoreCase = true)) return "The redemption does not go to the rETH contract this wallet has pinned"
        if (valueWei.signum() != 0) return "A redemption must not carry any ETH"
        if (amountWei.signum() <= 0) return "The amount must be more than zero"
        if (!data.equals(encodeBurn(amountWei), ignoreCase = true)) return "The call is not the plain burn(amount) this wallet builds"
        return null
    }
}
