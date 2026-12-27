package com.example.wallet.chain

import java.math.BigDecimal

/** [symbol] is the native coin. Base and Arbitrum use ETH as gas, so their symbol is "ETH". */
enum class Chain(val symbol: String, val label: String, val isEvm: Boolean = false) {
    ETH("ETH", "Ethereum", true),
    BTC("BTC", "Bitcoin"),
    SOL("SOL", "Solana"),
    BASE("ETH", "Base", true),
    ARB("ETH", "Arbitrum", true),
    POL("POL", "Polygon", true),
    BNB("BNB", "BNB Chain", true),
    LTC("LTC", "Litecoin"),
    TRX("TRX", "Tron")
}

/** A fungible token balance (ERC-20 contract or SPL mint). */
data class TokenBalance(
    val id: String,          // contract address or mint
    val symbol: String,
    val balance: BigDecimal,
    val decimals: Int,
    val removable: Boolean = false,
    /** Found by the optional token scan (not on the built-in list, not added by the user): shown as unverified, no Swap/Send until trusted. */
    val discovered: Boolean = false
)

enum class TxDirection { IN, OUT, SELF }
enum class TxStatus { CONFIRMED, PENDING, FAILED }

/** One line of transaction history. [amount] is always positive; [direction] gives the sign. */
data class TxRecord(
    val id: String,
    val timeSec: Long?,          // null while pending / unknown
    val direction: TxDirection,
    val amount: BigDecimal,
    val symbol: String,
    val counterparty: String?,
    val status: TxStatus
)

/** One implementation per blockchain. Add new coins by implementing this. */
interface ChainProvider {
    val chain: Chain
    val supportsSend: Boolean

    /** True when this provider points at a test network (coins have no real value). */
    val isTestnet: Boolean

    /** Human-readable network, e.g. "Mainnet" or "Sepolia testnet". */
    val networkName: String

    /** True if [sendToken] is implemented (ERC-20 / SPL transfers). */
    val supportsTokenSend: Boolean get() = false

    /** True if the user can add token contracts manually (chains without free token discovery). */
    val supportsCustomTokens: Boolean get() = false

    /** Derives the receive address from the 64-byte BIP-39 seed. */
    fun deriveAddress(seed: ByteArray): String

    suspend fun getBalance(address: String): BigDecimal

    /** Token balances for [address]. Chains without token support return an empty list. */
    suspend fun getTokenBalances(address: String): List<TokenBalance> = emptyList()

    /** Registers a custom token by contract address. Throws if it isn't a valid token. */
    suspend fun addToken(contract: String) {
        throw UnsupportedOperationException("Custom tokens are not supported on ${chain.symbol}")
    }

    fun removeToken(id: String) {}

    fun isValidAddress(address: String): Boolean

    /** Recent transactions for [address] (newest data the public APIs return). */
    suspend fun getHistory(address: String): List<TxRecord> = emptyList()

    /** True if [quoteSwap] / [executeSwap] work on this network (EVM mainnets only). */
    val supportsSwap: Boolean get() = false

    /** Name of the swap aggregator shown in the UI ("ParaSwap", "Jupiter"). */
    val swapProviderName: String get() = ""

    /** Decimals of the native coin (18 for EVM chains, 9 for SOL, 8 for BTC). */
    val nativeDecimals: Int get() = 18

    /** Assets the user can swap between on this network (native coin + curated tokens). */
    fun swapAssets(): List<SwapAsset> = emptyList()

    suspend fun quoteSwap(userAddress: String, from: SwapAsset, to: SwapAsset, amount: BigDecimal): SwapQuote {
        throw UnsupportedOperationException("Swaps are not supported on ${chain.label}")
    }

    /** Approves (if needed), validates the aggregator's transaction, then signs and broadcasts the swap. */
    suspend fun executeSwap(seed: ByteArray, quote: SwapQuote): SwapResult {
        throw UnsupportedOperationException("Swaps are not supported on ${chain.label}")
    }

    /** True if this network can move funds to another EVM network (mainnets, via Across). */
    val supportsBridge: Boolean get() = false

    fun bridgeDestinations(): List<Chain> = emptyList()

    suspend fun quoteBridge(userAddress: String, from: SwapAsset, dest: Chain, amount: BigDecimal): BridgeQuote {
        throw UnsupportedOperationException("Bridging is not supported on ${chain.label}")
    }

    /**
     * Like [quoteBridge] for providers that must name the receiving address on [dest] (THORChain). The default ignores it,
     * so the EVM bridges are unchanged. [destAddress] is always one of this wallet's own addresses.
     */
    suspend fun quoteBridgeTo(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        quoteBridge(userAddress, from, dest, amount)

    /**
     * Dry run of a quote: re-checks everything that can be checked and builds what would be sent, but signs and sends
     * nothing and needs no seed. Returns a human-readable report. Throws if any check fails.
     */
    suspend fun dryRunBridge(userAddress: String, quote: BridgeQuote): String =
        "A dry run is not available for this route."

    /** Networks this provider can also reach through the optional NEAR Intents route (single-operator, capped; see [NearIntentsRoute]). */
    fun nearDestinations(): List<Chain> = emptyList()

    suspend fun quoteNearIntents(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        throw UnsupportedOperationException("NEAR Intents is not available for ${chain.label}")

    /** Networks this provider can reach through the optional SwapKit route (NEAR-only, native USDC Base/Arbitrum, capped; see [SwapKitRoute]). */
    fun swapKitDestinations(): List<Chain> = emptyList()

    /**
     * The private key of this chain's account in a format other wallets can import, or null if the chain has none to show. Only ever called after
     * the fingerprint, and the result is shown on a secure screen that hides itself when the app leaves the foreground.
     */
    fun exportPrivateKey(seed: ByteArray): PrivateKeyExport? = null

    /** Whether the SwapKit route can send [from] (null = the native coin) to [dest]. */
    fun swapKitSupports(from: SwapAsset?, dest: Chain): Boolean = false

    suspend fun quoteSwapKit(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        throw UnsupportedOperationException("SwapKit is not available for ${chain.label}")

    /** Fee of a contract call this wallet has verified (see walletconnect/WcUniswap.kt), in the native coin, or null if it cannot be estimated. */
    suspend fun estimateVerifiedCallFee(from: String, to: String, data: String, valueWei: java.math.BigInteger): BigDecimal? = null

    /** Signs a Solana message (raw bytes, no prefix) with this account; returns the base58 signature. Only called with text the wallet has verified is readable. */
    suspend fun signSolanaMessage(seed: ByteArray, message: ByteArray): String =
        throw UnsupportedOperationException("Solana signing is not available for ${chain.label}")

    /** Checks the transaction again (see walletconnect/WcSolana.kt), signs it, and sends it too if [send]. Returns the signature (the transaction id when sent). */
    suspend fun signSolanaTransaction(seed: ByteArray, tx: ByteArray, send: Boolean): SolSigned =
        throw UnsupportedOperationException("Solana signing is not available for ${chain.label}")

    /** Sends a wrap or unwrap of the network's coin after checking it again, byte for byte, right before signing (see walletconnect/WcWeth.kt). Returns the transaction hash. */
    suspend fun sendVerifiedWethCall(seed: ByteArray, to: String, data: String, valueWei: java.math.BigInteger): String =
        throw UnsupportedOperationException("Wrapping through apps is not available for ${chain.label}")

    /** Sends a Uniswap swap call after checking it again, byte for byte, right before signing. Returns the transaction hash. */
    suspend fun sendVerifiedSwap(seed: ByteArray, to: String, data: String, valueWei: java.math.BigInteger): String =
        throw UnsupportedOperationException("Swaps through apps are not available for ${chain.label}")

    /** A token this wallet already knows on this network (built in or added by the user), by contract address; null if unknown. */
    fun tokenInfo(address: String): com.example.wallet.data.TokenInfo? = null

    /** personal_sign (EIP-191) with this network's account key: returns 0x + r + s + v. */
    suspend fun signPersonalMessage(seed: ByteArray, message: ByteArray): String =
        throw UnsupportedOperationException("Message signing is not available for ${chain.label}")

    /** The EVM chain id (1, 8453, ...) if this is an EVM network, else null. Used to tell WalletConnect apps which networks this wallet offers. */
    val evmChainId: Long? get() = null

    /** True if this network can stake its native coin from the wallet (Ethereum mainnet, through Lido; see [Lido]). */
    val supportsStaking: Boolean get() = false

    /** The most ETH that can be staked now: the balance minus the network fee (and Lido's current limit), or null if unknown. Zero if there is not enough. */
    suspend fun maxStakeAmount(userAddress: String): BigDecimal? = null

    // ---- Lista DAO (BNB to slisBNB and back), BNB Chain mainnet only: see chain/Lista.kt ----

    val supportsLista: Boolean get() = false

    suspend fun quoteListaStake(userAddress: String, amount: BigDecimal): StakeQuote =
        throw UnsupportedOperationException("Lista is not available for ${chain.label}")

    suspend fun dryRunListaStake(userAddress: String, quote: StakeQuote): String = "A dry run is not available for Lista on ${chain.label}."

    suspend fun executeListaStake(seed: ByteArray, quote: StakeQuote): String =
        throw UnsupportedOperationException("Lista is not available for ${chain.label}")

    suspend fun maxListaStakeAmount(userAddress: String): BigDecimal? = null

    suspend fun listaBalances(userAddress: String): ListaBalances? = null

    /** Leaving Lista: approves the stake manager for exactly this much slisBNB if needed, then queues the withdrawal. */
    suspend fun quoteListaUnstake(userAddress: String, amount: BigDecimal): UnstakeQuote =
        throw UnsupportedOperationException("Lista is not available for ${chain.label}")

    suspend fun dryRunListaUnstake(userAddress: String, quote: UnstakeQuote): String = "A dry run is not available for Lista on ${chain.label}."

    suspend fun executeListaUnstake(seed: ByteArray, quote: UnstakeQuote): SwapResult =
        throw UnsupportedOperationException("Lista is not available for ${chain.label}")

    /** The user's open Lista withdrawal requests: [WithdrawalInfo.id] is the index to claim, [WithdrawalInfo.amountWei] the BNB, [WithdrawalInfo.finalized] true when claimable. */
    suspend fun listaWithdrawals(userAddress: String): List<WithdrawalInfo> = emptyList()

    /** Claims one request: the index and the BNB amount the user saw; refuses if the list changed or the request is not claimable. */
    suspend fun claimListaWithdrawal(seed: ByteArray, index: java.math.BigInteger, expectedAmountWei: java.math.BigInteger): String =
        throw UnsupportedOperationException("Lista is not available for ${chain.label}")

    // ---- Rocket Pool (ETH to rETH and back), Ethereum only: see chain/RocketPool.kt ----

    suspend fun quoteRocketStake(userAddress: String, amount: BigDecimal): StakeQuote =
        throw UnsupportedOperationException("Rocket Pool is not available for ${chain.label}")

    suspend fun dryRunRocketStake(userAddress: String, quote: StakeQuote): String =
        "A dry run is not available for Rocket Pool on ${chain.label}."

    suspend fun executeRocketStake(seed: ByteArray, quote: StakeQuote): String =
        throw UnsupportedOperationException("Rocket Pool is not available for ${chain.label}")

    /** The most ETH that can be deposited now (balance minus the fee, up to the pool's limit), or null if unknown. */
    suspend fun maxRocketStakeAmount(userAddress: String): BigDecimal? = null

    suspend fun rocketBalances(userAddress: String): RocketBalances? = null

    suspend fun quoteRocketUnstake(userAddress: String, amount: BigDecimal): RocketBurnQuote =
        throw UnsupportedOperationException("Rocket Pool is not available for ${chain.label}")

    suspend fun dryRunRocketUnstake(userAddress: String, quote: RocketBurnQuote): String =
        "A dry run is not available for Rocket Pool on ${chain.label}."

    suspend fun executeRocketUnstake(seed: ByteArray, quote: RocketBurnQuote): String =
        throw UnsupportedOperationException("Rocket Pool is not available for ${chain.label}")

    /** Name of the network staking happens on ("Ethereum mainnet", "Hoodi testnet"), or null if this provider cannot stake. */
    val stakeNetworkName: String? get() = null

    /** The native-coin balance on the network staking happens on (it can differ from the wallet's own balance on testnets), or null. */
    suspend fun stakeEthBalance(userAddress: String): BigDecimal? = null

    /** Transaction list of the network staking happens on (Hoodi on testnet), which is not the wallet's own history there. */
    suspend fun stakeHistory(userAddress: String): List<TxRecord> =
        throw UnsupportedOperationException("No staking history for ${chain.label}")

    /** Asks Lido to turn [amount] of stETH back into ETH: approves the queue (exactly this amount), then files a withdrawal request. */
    suspend fun quoteUnstake(userAddress: String, amount: BigDecimal): UnstakeQuote =
        throw UnsupportedOperationException("Unstaking is not available for ${chain.label}")

    suspend fun dryRunUnstake(userAddress: String, quote: UnstakeQuote): String =
        "A dry run is not available for unstaking on ${chain.label}."

    /** Returns the approval transaction (if one was needed) and the request transaction. */
    suspend fun executeUnstake(seed: ByteArray, quote: UnstakeQuote): SwapResult =
        throw UnsupportedOperationException("Unstaking is not available for ${chain.label}")

    /** The user's open Lido withdrawal requests (waiting or ready to claim). */
    suspend fun withdrawals(userAddress: String): List<WithdrawalInfo> = emptyList()

    /** Claims one finalized withdrawal: the queue pays the ETH to the sender. Returns the transaction hash. */
    suspend fun claimWithdrawal(seed: ByteArray, requestId: java.math.BigInteger): String =
        throw UnsupportedOperationException("Unstaking is not available for ${chain.label}")

    fun stakeExplorerUrl(txId: String): String? = null

    fun stakeAddressUrl(address: String): String? = null

    suspend fun quoteStake(userAddress: String, amount: BigDecimal): StakeQuote =
        throw UnsupportedOperationException("Staking is not available for ${chain.label}")

    /** Re-checks a staking quote and shows what would be sent, signing and sending nothing. Throws if any check fails. */
    suspend fun dryRunStake(userAddress: String, quote: StakeQuote): String =
        "A dry run is not available for staking on ${chain.label}."

    /** Stakes exactly what [quote] says. Returns the transaction hash. */
    suspend fun executeStake(seed: ByteArray, quote: StakeQuote): String =
        throw UnsupportedOperationException("Staking is not available for ${chain.label}")

    /** The staked token balance (stETH on Ethereum) of this address, or null if this network has none. */
    suspend fun stakedBalance(userAddress: String): BigDecimal? = null

    /** Networks a Stargate (LayerZero) transfer of [from] (null = the native coin) can reach from here. Empty if Stargate has no pool for it. */
    fun stargateDestinations(from: SwapAsset?): List<Chain> = emptyList()

    suspend fun quoteStargate(userAddress: String, from: SwapAsset, dest: Chain, amount: BigDecimal): BridgeQuote =
        throw UnsupportedOperationException("Stargate is not available for ${chain.label}")

    /** Networks this provider can reach through the optional 0x route (Across routes only, fully checked; see [ZeroXBridgeGuard]). */
    fun zeroXDestinations(): List<Chain> = emptyList()

    /** Networks this provider can reach with Circle's CCTP V2 (native USDC only; see [Cctp]). */
    fun cctpDestinations(): List<Chain> = emptyList()

    suspend fun quoteCctp(userAddress: String, dest: Chain, amount: BigDecimal, fast: Boolean): BridgeQuote =
        throw UnsupportedOperationException("Circle CCTP is not available for ${chain.label}")

    /** Claims the minted USDC on THIS network with Circle's signed message (the contract verifies the signature). Returns the transaction hash. */
    suspend fun cctpClaim(seed: ByteArray, message: String, attestation: String): String =
        throw UnsupportedOperationException("Circle CCTP is not available for ${chain.label}")

    /** Why the 0x route is missing on this network (shown on the bridge screen), or null if it is available or not meant for this network. */
    fun zeroXStatus(): String? = null

    suspend fun quoteZeroXBridge(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        throw UnsupportedOperationException("The 0x route is not available for ${chain.label}")

    /** One-paragraph description of the bridge provider for the bridge screen, or null for the default (LI.FI). */
    val bridgeProviderNote: String? get() = null

    suspend fun executeBridge(seed: ByteArray, quote: BridgeQuote): SwapResult {
        throw UnsupportedOperationException("Bridging is not supported on ${chain.label}")
    }

    /** Symbol of a free test token this network can mint to the user (testnets only), or null. */
    val faucetTokenSymbol: String? get() = null

    /** Mints the free test token to the user. Returns the transaction id. */
    suspend fun requestFaucetToken(seed: ByteArray): String = throw UnsupportedOperationException("No test-token faucet on this network")

    /** Fill status of a bridge deposit made from this network (Across). UNKNOWN if it can't be determined. */
    suspend fun bridgeFillStatus(depositTxId: String): FillStatus = FillStatus.UNKNOWN

    /** Block explorer page for a transaction id. */
    fun explorerUrl(txId: String): String

    /** The block explorer page of an address, for networks whose history can't be read in the app. Null if unknown. */
    fun addressUrl(address: String): String? = null

    /**
     * Estimated network fee in the chain's main unit, or null if unknown.
     * Throws if funds are insufficient so the UI can warn before confirming.
     */
    suspend fun estimateFee(address: String, to: String, amount: BigDecimal): BigDecimal? = null

    /** Signs and broadcasts. Returns the transaction id/hash. */
    suspend fun send(seed: ByteArray, to: String, amount: BigDecimal): String

    /** Fee (in the chain's native coin) for sending [amount] of [token]. Throws if it would fail. */
    suspend fun estimateTokenFee(address: String, token: TokenBalance, to: String, amount: BigDecimal): BigDecimal? = null

    /** Sends a token. Returns the transaction id/hash. */
    suspend fun sendToken(seed: ByteArray, token: TokenBalance, to: String, amount: BigDecimal): String {
        throw UnsupportedOperationException("Token transfers are not supported on ${chain.symbol}")
    }
}

/** A private key as text, with a plain description of the format. */
class PrivateKeyExport(val format: String, val key: String)

/** A signed Solana transaction: its base58 signature (the transaction id) and the whole signed transaction in base64. */
class SolSigned(val signature: String, val signedTxBase64: String)
