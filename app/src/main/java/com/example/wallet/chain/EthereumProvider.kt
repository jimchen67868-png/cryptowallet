package com.example.wallet.chain

import com.example.wallet.crypto.Hd
import com.example.wallet.data.TokenInfo
import com.example.wallet.data.TokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.web3j.abi.FunctionEncoder
import org.web3j.abi.FunctionReturnDecoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Bool
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.Type
import org.web3j.abi.datatypes.Utf8String
import org.web3j.abi.datatypes.generated.Uint128
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.abi.datatypes.generated.Uint8
import org.web3j.crypto.Credentials
import org.web3j.crypto.WalletUtils
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.http.HttpService
import org.web3j.tx.RawTransactionManager
import org.web3j.utils.Convert
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant

/** Ethereum / EVM. Defaults to the Sepolia testnet. */
class EthereumProvider(
    private val tokenStore: TokenStore,
    rpcUrl: String = "https://ethereum-sepolia-rpc.publicnode.com",
    private val chainId: Long = 11155111L,
    /** Well-known tokens shown automatically when the balance is above zero. Verify addresses per network. */
    private val knownTokens: List<TokenInfo> = SEPOLIA_TOKENS,
    /** Blockscout REST API (no key needed) used for history. */
    private val explorerApi: String? = "https://eth-sepolia.blockscout.com/api/v2",
    private val explorerTxUrl: String = "https://sepolia.etherscan.io/tx/",
    /** Which EVM network this instance talks to (Ethereum, Base, Arbitrum, Polygon, BNB Chain). */
    private val evmChain: Chain = Chain.ETH,
    override val isTestnet: Boolean = true,
    testnetName: String = "Sepolia testnet",
    /** ParaSwap network id (1, 8453, 42161, 137, 56). Null disables swaps, e.g. on testnets. */
    private val swapNetworkId: Int? = null,
    /** Uniswap v3 deployment, used on testnets where no aggregator has liquidity. Null disables it. */
    private val uniswap: UniswapV3Config? = null,
    /** Across bridge routes (mainnets only). The route for this chain's own id must be among them. */
    private val bridgeRoutes: List<BridgeRoute> = emptyList(),
    /** Uniswap v2 (or a fork such as PancakeSwap v2): tried alongside [uniswap] on testnets, or used alone when [uniswap] is null. */
    private val uniswapV2: UniswapV2Config? = null,
    /** Bridge TEST ETH to the other Relay testnet (Sepolia <-> Base Sepolia). Never set on mainnet. */
    private val relayTestnet: Boolean = false,
    /** Bridge the CCIP-BnM test token between the CCIP test networks (Sepolia, BNB, Base, Arbitrum) through Chainlink CCIP. Never set on mainnet. */
    private val ccipTestnet: Boolean = false,
    /** THORChain swaps from the native coin to Bitcoin, Litecoin and Tron (mainnet only). */
    private val thor: ThorSwaps? = null,
    /** Optional NEAR Intents route (mainnet only). */
    private val near: NearIntentsRoute? = null,
    /** Where to reach NodeReal for BNB Chain mainnet history and token list: the build's proxy, else the user's own key. Null elsewhere. */
    private val nodeReal: (() -> NodeRealEndpoint?)? = null,
    /** Extra public RPC nodes, tried in order when [rpcUrl] refuses a request (see FailoverHttpService). */
    rpcFallbacks: List<String> = emptyList(),
    /** 0x as a second swap venue (mainnet chains whose AllowanceHolder is pinned in ZeroXGuard). Null = ParaSwap only. */
    private val zeroX: ZeroXProxyClient? = null,
    /** Optional SwapKit route (mainnet Base and Arbitrum only; see [SwapKitRoute]). */
    private val swapKit: SwapKitRoute? = null
) : ChainProvider {

    override val chain = evmChain
    override val supportsSend = true
    override val networkName = if (isTestnet) testnetName else "Mainnet"
    override val supportsCustomTokens = true
    override val supportsTokenSend = true

    private val web3: Web3j by lazy {
        Web3j.build(if (rpcFallbacks.isEmpty()) HttpService(rpcUrl) else FailoverHttpService(listOf(rpcUrl) + rpcFallbacks))
    }

    // m/44'/60'/0'/0/0
    private fun credentials(seed: ByteArray): Credentials = EvmKeys.credentials(seed)

    override fun deriveAddress(seed: ByteArray): String = credentials(seed).address

    override fun exportPrivateKey(seed: ByteArray): PrivateKeyExport = PrivateKeyExport(
        "Hex, 64 characters (import as a private key). The same key controls the same address on every EVM network in this wallet: Ethereum, Base, Arbitrum, Polygon and BNB Chain.",
        com.example.wallet.crypto.Wif.hex64(credentials(seed).ecKeyPair.privateKey)
    )

    override suspend fun getBalance(address: String): BigDecimal = withContext(Dispatchers.IO) {
        val res = web3.ethGetBalance(address, DefaultBlockParameterName.LATEST).send()
        if (res.hasError()) throw IllegalStateException(res.error.message)
        Convert.fromWei(BigDecimal(res.balance), Convert.Unit.ETHER)
    }

    // ---- ERC-20 ----

    override suspend fun getTokenBalances(address: String): List<TokenBalance> = withContext(Dispatchers.IO) {
        val custom = tokenStore.list(chain)
        val customKeys = custom.map { it.address.lowercase() }.toSet()
        val all = (custom + knownTokens.filter { it.address.lowercase() !in customKeys })
        val base = coroutineScope {
            all.map { t ->
                async {
                    runCatching {
                        val isCustom = t.address.lowercase() in customKeys
                        val bal = BigDecimal(balanceOf(t.address, address)).movePointLeft(t.decimals)
                        // Known tokens are hidden at zero; tokens the user added always show.
                        if (bal.signum() == 0 && !isCustom) null
                        else TokenBalance(t.address, t.symbol, bal, t.decimals, removable = isCustom)
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        base + discoverTokens(address, all.map { it.address.lowercase() }.toSet())
    }

    /**
     * Optional scan (BNB Chain mainnet, needs the user's NodeReal key): tokens the address holds that are not on the list yet.
     * NodeReal's answer is only a list of candidates. The decimals and the balance are read from the token contract itself, and
     * only a balance above zero is shown. Found tokens are marked unverified and get no Swap/Send until the user trusts them.
     * Any failure here just means no extra tokens; the normal list is unaffected.
     */
    private suspend fun discoverTokens(address: String, skip: Set<String>): List<TokenBalance> {
        val ep = nodeReal?.invoke() ?: return emptyList()
        val hidden = tokenStore.hidden(chain)
        val found = runCatching {
            NodeRealHistory.fetchHoldings(ep, address) { url, body -> Http.exchange(url, "POST", body, "application/json", ep.headers) }
        }.getOrNull() ?: return emptyList()
        val candidates = found
            .filter { it.address.lowercase() !in skip && it.address.lowercase() !in hidden && !NodeRealHistory.looksLikeSpam(it.symbol, it.name) }
            .distinctBy { it.address.lowercase() }
            .take(30)
        return coroutineScope {
            candidates.map { h ->
                async {
                    runCatching {
                        val dec = (callContract(h.address, DECIMALS_FN).firstOrNull()?.value as? BigInteger)?.toInt()
                        if (dec == null || dec !in 0..36) null
                        else {
                            val raw = balanceOf(h.address, address)
                            if (raw.signum() == 0) null
                            else TokenBalance(h.address, NodeRealHistory.cleanSymbol(h.symbol), BigDecimal(raw).movePointLeft(dec), dec, removable = true, discovered = true)
                        }
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
    }

    override suspend fun addToken(contract: String) {
        withContext(Dispatchers.IO) {
            require(WalletUtils.isValidAddress(contract)) { "Invalid contract address" }
            val decimals = (callContract(contract, DECIMALS_FN).firstOrNull()?.value as? BigInteger)
                ?: throw IllegalArgumentException("Not an ERC-20 token contract on this network")
            val symbol = runCatching { callContract(contract, SYMBOL_FN)[0].value as String }
                .getOrDefault("ERC20")
            tokenStore.add(chain, TokenInfo(contract, symbol, decimals.toInt()))
        }
    }

    /** Removes a token the user added, or hides one the scan found (so the scan does not bring it back). */
    override fun removeToken(id: String) {
        tokenStore.remove(chain, id)
        tokenStore.hide(chain, id)
    }

    private fun balanceOf(token: String, owner: String): BigInteger {
        val fn = Function(
            "balanceOf",
            listOf<Type<*>>(Address(owner)),
            listOf<TypeReference<*>>(TypeReference.create(Uint256::class.java))
        )
        val out = callContract(token, fn)
        return out.firstOrNull()?.value as? BigInteger
            ?: throw IllegalStateException("balanceOf returned nothing")
    }

    /** Read-only eth_call. Returns an empty list if the address isn't a contract. */
    private fun callContract(contract: String, fn: Function): List<Type<*>> {
        val tx = Transaction.createEthCallTransaction(ZERO_ADDRESS, contract, FunctionEncoder.encode(fn))
        val res = web3.ethCall(tx, DefaultBlockParameterName.LATEST).send()
        if (res.hasError()) throw IllegalStateException(res.error.message)
        return FunctionReturnDecoder.decode(res.value, fn.outputParameters)
    }

    // ---- history ----

    override fun explorerUrl(txId: String) = explorerTxUrl + txId

    override fun addressUrl(address: String): String? =
        if (explorerTxUrl.endsWith("/tx/")) explorerTxUrl.removeSuffix("tx/") + "address/" + address else null

    /** ETH transfers (value > 0) plus ERC-20 transfers, from Blockscout. */
    override suspend fun getHistory(address: String): List<TxRecord> = withContext(Dispatchers.IO) {
        val api = explorerApi
        if (api == null && nodeReal != null) {
            val ep = nodeReal.invoke() ?: throw HistoryKeyException(
                "${chain.label} has no free keyless history service. Add a free NodeReal API key to list it here (it is stored encrypted on this phone, never in the app's code). " +
                    "Balance and sending work without it, and the block explorer shows the history too."
            )
            return@withContext NodeRealHistory.fetch(ep, address) { url, body -> Http.exchange(url, "POST", body, "application/json", ep.headers) }
        }
        if (api == null) throw UnsupportedOperationException(
            "${chain.label} has no free public history service (the usual ones, such as BscScan, need an API key), so this app can't list its transactions itself. " +
                "Your balance and sending still work; open the address in the block explorer to see its history."
        )
        // Blockscout may answer 403 with a browser check; then the same list is read from Routescan
        try {
            blockscoutHistory(api, address)
        } catch (blocked: Exception) {
            runCatching { routescanHistory(address) }.getOrElse { throw blocked }
        }
    }

    private fun routescanHistory(address: String): List<TxRecord> {
        val me = address.lowercase()
        fun rows(action: String) = Routescan.parse(Http.get(Routescan.url(chainId, isTestnet, action, address)), if (chain == Chain.POL) "POL" else "ETH")
        val all = rows("txlist").map { "" to it } + rows("tokentx").mapIndexed { i, r -> "-$i" to r }
        return all.sortedByDescending { it.second.timeSec }.map { (suffix, r) ->
            historyRecord(r.hash + suffix, Instant.ofEpochSecond(r.timeSec).toString(), me, r.from, r.to, r.amount, r.symbol, r.failed)
        }
    }

    /** ETH transfers (value > 0) plus ERC-20 transfers from a Blockscout REST v2 base, for [address]. */
    private fun blockscoutHistory(api: String, address: String): List<TxRecord> {
        val me = address.lowercase()
        val out = ArrayList<TxRecord>()

        for (o in fetchItems("$api/addresses/$address/transactions")) {
            val wei = runCatching { BigInteger(o.optString("value", "0").ifBlank { "0" }) }.getOrNull() ?: continue
            if (wei.signum() == 0) continue // contract calls: token moves are listed below
            out.add(
                historyRecord(
                    id = o.optString("hash", ""),
                    ts = o.optString("timestamp", ""),
                    me = me,
                    from = o.optJSONObject("from")?.optString("hash", "").orEmpty().lowercase(),
                    to = o.optJSONObject("to")?.optString("hash", "").orEmpty().lowercase(),
                    amount = BigDecimal(wei).movePointLeft(18),
                    symbol = chain.symbol,
                    failed = o.optString("status") == "error"
                )
            )
        }

        val transfers = runCatching {
            fetchItems("$api/addresses/$address/token-transfers?type=ERC-20")
        }.getOrDefault(emptyList())
        for (o in transfers) {
            val id = o.optString("transaction_hash", "").ifBlank { o.optString("tx_hash", "") }
            val total = o.optJSONObject("total")
            val token = o.optJSONObject("token")
            val raw = runCatching { BigInteger(total?.optString("value", "").orEmpty()) }.getOrNull() ?: continue
            val decimals = total?.optString("decimals", "")?.toIntOrNull()
                ?: token?.optString("decimals", "")?.toIntOrNull()
                ?: 18
            if (id.isBlank()) continue
            out.add(
                historyRecord(
                    id = id,
                    ts = o.optString("timestamp", ""),
                    me = me,
                    from = o.optJSONObject("from")?.optString("hash", "").orEmpty().lowercase(),
                    to = o.optJSONObject("to")?.optString("hash", "").orEmpty().lowercase(),
                    amount = BigDecimal(raw).movePointLeft(decimals),
                    symbol = token?.optString("symbol", "")?.ifBlank { null } ?: "ERC20",
                    failed = false
                )
            )
        }
        return out
    }

    private fun fetchItems(url: String): List<JSONObject> {
        val arr = JSONObject(Http.get(url)).optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun historyRecord(
        id: String, ts: String, me: String, from: String, to: String,
        amount: BigDecimal, symbol: String, failed: Boolean
    ): TxRecord {
        val direction = when {
            from == me && to == me -> TxDirection.SELF
            from == me -> TxDirection.OUT
            else -> TxDirection.IN
        }
        val counterparty = if (direction == TxDirection.IN) from else to
        return TxRecord(
            id = id,
            timeSec = runCatching { Instant.parse(ts).epochSecond }.getOrNull(),
            direction = direction,
            amount = amount,
            symbol = symbol,
            counterparty = counterparty.ifBlank { null },
            status = if (failed) TxStatus.FAILED else TxStatus.CONFIRMED
        )
    }

    // ---- swaps (ParaSwap) ----

    override val supportsSwap: Boolean get() = swapNetworkId != null || uniswap != null || uniswapV2 != null
    override val swapProviderName: String
        get() = when {
            swapNetworkId != null -> "ParaSwap"
            uniswap == null && uniswapV2 != null -> uniswapV2.name
            uniswapV2 != null -> "Uniswap v3 and v2"
            else -> "Uniswap v3"
        }

    private val paraSwap: ParaSwapApi? by lazy { swapNetworkId?.let { ParaSwapApi(it) } }

    /** Native coin, the curated tokens, WETH (for wrap/unwrap on Uniswap networks) and tokens the user added. */
    override fun swapAssets(): List<SwapAsset> {
        if (!supportsSwap) return emptyList()
        val curated = listOf(SwapAsset(null, chain.symbol, 18)) +
            knownTokens.map { SwapAsset(it.address, it.symbol, it.decimals) }
        val have = curated.mapNotNull { it.id?.lowercase() }.toSet()
        val custom = tokenStore.list(chain)
            .filter { it.address.lowercase() !in have }
            .map { SwapAsset(it.address, it.symbol, it.decimals, curated = false) }
        val weth = (uniswap?.weth ?: if (uniswap == null) uniswapV2?.wrapped else null)
            ?.takeIf { w -> (curated + custom).none { it.id.equals(w, ignoreCase = true) } }
            ?.let { SwapAsset(it, "WETH", 18) }
        return curated + listOfNotNull(weth) + custom
    }

    private val zeroXEnabled: Boolean
        get() = zeroX?.isConfigured == true && !isTestnet && ZeroXGuard.ALLOWANCE_HOLDER.containsKey(chainId)

    override suspend fun quoteSwap(
        userAddress: String, from: SwapAsset, to: SwapAsset, amount: BigDecimal
    ): SwapQuote {
        if (swapNetworkId == null) return quoteUniswap(userAddress, from, to, amount)
        // 0x only handles ERC-20 to ERC-20 here (that is what was captured and checked); everything else stays on ParaSwap.
        if (!zeroXEnabled || from.id == null || to.id == null) return quoteParaSwap(userAddress, from, to, amount)
        // Ask both and keep the better output. A venue that fails (or whose transaction fails our checks) just drops out.
        return coroutineScope {
            val para = async { runCatching { quoteParaSwap(userAddress, from, to, amount) } }
            val zx = async { runCatching { quoteZeroX(userAddress, from, to, amount) } }
            val p = para.await()
            val z = zx.await()
            val pq = p.getOrNull()
            val zq = z.getOrNull()
            when {
                pq != null && zq != null -> if (zq.expectedOutRaw > pq.expectedOutRaw) zq else pq
                pq != null -> pq
                zq != null -> zq
                else -> throw (p.exceptionOrNull() ?: IllegalStateException("No swap route found"))
            }
        }
    }

    override suspend fun executeSwap(seed: ByteArray, quote: SwapQuote): SwapResult = when {
        swapNetworkId == null -> executeUniswap(seed, quote)
        quote.venue == VENUE_ZEROX -> executeZeroX(seed, quote)
        else -> executeParaSwap(seed, quote)
    }

    // ---- 0x (AllowanceHolder): see ZeroXGuard for exactly what is checked before anything is signed ----

    private fun isGenuineSettler(target: String, feature: Int = 2): Boolean {
        fun query(name: String, arg: Type<*>): String? = runCatching {
            callContract(
                ZeroXGuard.DEPLOYER,
                Function(name, listOf(arg), listOf<TypeReference<*>>(TypeReference.create(Address::class.java)))
            ).firstOrNull()?.value as? String
        }.getOrNull()
        // ownerOf(2) = the current taker-submitted Settler. 0x's docs: if it reverts, Settler is paused and nothing must be signed.
        // prev(2) = the previous Settler, which 0x's API may still return during a changeover ("dwell" period).
        val id = BigInteger.valueOf(feature.toLong())
        val current = query("ownerOf", Uint256(id)) ?: return false
        if (current.equals(target, ignoreCase = true)) return true
        return query("prev", Uint128(id))?.equals(target, ignoreCase = true) == true
    }

    /** A fresh 0x quote that has passed every check, or an exception saying which one failed. */
    private fun checkedZeroXQuote(api: ZeroXProxyClient, user: String, from: SwapAsset, to: SwapAsset, raw: BigInteger, slippageBps: Int): ZeroXQuote {
        val q = api.quote(chainId, from.id!!, to.id!!, raw, user, slippageBps)
        ZeroXGuard.validate(chainId, q, user, from, to, raw, slippageBps)?.let { throw IllegalStateException(it) }
        val settler = ZeroXGuard.settlerOf(q.data) ?: throw IllegalStateException("Unrecognised 0x call data")
        check(isGenuineSettler(settler)) { "The 0x quote names a contract that is not 0x's registered Settler" }
        return q
    }

    // ---- Stargate V2 (LayerZero): USDC, USDT and ETH between Ethereum, Base, Arbitrum, Polygon and BNB Chain; the wallet builds the call itself, see [Stargate] ----

    override fun stargateDestinations(from: SwapAsset?): List<Chain> {
        if (isTestnet) return emptyList()
        val asset = Stargate.assetFor(chain, from?.id) ?: return emptyList()
        return Stargate.destinations(chain, asset)
    }

    private fun ethCallRaw(to: String, data: String): String {
        val res = web3.ethCall(
            org.web3j.protocol.core.methods.request.Transaction.createEthCallTransaction(null, to, data),
            org.web3j.protocol.core.DefaultBlockParameterName.LATEST
        ).send()
        if (res.hasError()) throw IllegalStateException(res.error.message)
        return res.value ?: throw IllegalStateException("Empty answer from the contract")
    }

    /** The pinned pool, after asking the pool itself which token it holds: a wrong pin makes this refuse, never send. */
    private fun verifiedStargatePool(asset: StargateAsset): Stargate.Pool {
        val pool = Stargate.pool(chain, asset) ?: throw UnsupportedOperationException("Stargate has no ${asset.symbol} pool on ${chain.label} in this wallet")
        val token = Stargate.decodeAddress(ethCallRaw(pool.address, Stargate.TOKEN_CALL))
        check(token.equals(pool.token, ignoreCase = true)) { "The ${asset.symbol} pool on ${chain.label} does not hold the token this wallet expects. Nothing was sent." }
        return pool
    }

    private fun stargateLimits(pool: Stargate.Pool, dstEid: Int, user: String, raw: BigInteger): Stargate.Limits {
        val lim = Stargate.decodeQuoteOft(ethCallRaw(pool.address, Stargate.encodeQuoteOft(dstEid, user, raw)))
        check(raw >= lim.minLD && raw <= lim.maxLD) {
            "Stargate accepts between ${BigDecimal(lim.minLD).movePointLeft(pool.decimals).toPlainString()} and ${BigDecimal(lim.maxLD).movePointLeft(pool.decimals).toPlainString()} on this route right now."
        }
        check(lim.receivedLD.signum() > 0) { "Stargate would deliver nothing for this amount." }
        return lim
    }

    /** Set by the bridge screen before a quote; the quote remembers it, so sending uses what was shown. */
    @Volatile var stargateEconomy = false

    private fun stargateNativeFee(pool: Stargate.Pool, dstEid: Int, user: String, raw: BigInteger, minLD: BigInteger, bus: Boolean): BigInteger =
        Stargate.decodeNativeFee(ethCallRaw(pool.address, Stargate.encodeQuoteSend(dstEid, user, raw, minLD, bus)))

    override suspend fun quoteStargate(userAddress: String, from: SwapAsset, dest: Chain, amount: BigDecimal): BridgeQuote =
        withContext(Dispatchers.IO) {
            check(!isTestnet) { "Stargate is mainnet only" }
            val asset = Stargate.assetFor(chain, from.id) ?: throw UnsupportedOperationException("Stargate has no pool for ${from.symbol} on ${chain.label}")
            check(dest in Stargate.destinations(chain, asset)) { "Stargate has no ${asset.symbol} pool on ${dest.label}" }
            val pool = verifiedStargatePool(asset)
            val destPool = Stargate.pool(dest, asset)!!
            val dstEid = Stargate.eid(dest)!!
            val raw = rawAmount(amount, pool.decimals)
            require(raw.signum() > 0) { "Invalid amount" }
            val lim = stargateLimits(pool, dstEid, userAddress, raw)
            val minLD = Stargate.minWithSlippage(lim.receivedLD)
            val bus = stargateEconomy
            val nativeFee = stargateNativeFee(pool, dstEid, userAddress, raw, minLD, bus)
            val needsApproval = asset != StargateAsset.ETH &&
                Stargate.decodeBool(ethCallRaw(pool.address, Stargate.APPROVAL_REQUIRED_CALL)) && allowance(pool.token, userAddress, pool.address) < raw
            val bridged = if (asset == StargateAsset.USDC && (chain == Chain.BNB || dest == Chain.BNB))
                "BNB Chain's USDC is a Binance-bridged token, not Circle's native USDC. " else ""
            BridgeQuote(
                chain = chain, destChain = dest, from = SwapAsset(if (asset == StargateAsset.ETH) null else pool.token, asset.symbol, pool.decimals),
                amountInRaw = raw, amountOutRaw = Stargate.convert(lim.receivedLD, pool.decimals, destPool.decimals),
                feeRaw = (raw - lim.receivedLD).max(BigInteger.ZERO), decimals = pool.decimals, outSymbol = asset.symbol,
                etaSeconds = if (bus) 900L else 120L, needsApproval = needsApproval, payload = StargatePlan(asset, nativeFee, minLD, lim.receivedLD, bus = bus),
                networkFeeRaw = nativeFee, networkFeeSymbol = chain.symbol, networkFeeDecimals = 18,
                destAddress = userAddress, outDecimals = destPool.decimals, minOutRaw = Stargate.convert(minLD, pool.decimals, destPool.decimals),
                note = (if (bus) "Economy (bus) mode: your transfer waits to be batched with others, so it can take much longer than the estimate. " else "") +
                    "Stargate (LayerZero): the wallet builds the call itself to Stargate's ${asset.symbol} pool on ${chain.label} (address pinned and checked on-chain) " +
                    "with your own address as the recipient. Nothing to claim: it arrives on ${dest.label} by itself, usually within a few minutes. " +
                    "The LayerZero fee is paid in ${chain.symbol} on top. The pool refuses to send if you would receive less than the minimum shown. $bridged" +
                    "It reverts before anything is sent if the route has no liquidity right now."
            )
        }

    private fun stargateTerms(quote: BridgeQuote, plan: StargatePlan, user: String): Triple<Stargate.Pool, Int, BigInteger> {
        check(!isTestnet) { "Stargate is mainnet only" }
        check((quote.destAddress ?: user).equals(user, ignoreCase = true)) { "Stargate sends to your own address, which is the same on every EVM network." }
        check(Stargate.assetFor(chain, quote.from.id) == plan.asset) { "The quote is for a different asset." }
        check(quote.destChain in Stargate.destinations(chain, plan.asset)) { "Stargate has no ${plan.asset.symbol} pool on ${quote.destChain.label}" }
        val pool = verifiedStargatePool(plan.asset)
        return Triple(pool, Stargate.eid(quote.destChain)!!, quote.amountInRaw)
    }

    /** The call, read back and compared with what the user chose, before anything is simulated or sent. */
    private fun stargateCall(pool: Stargate.Pool, dstEid: Int, user: String, raw: BigInteger, plan: StargatePlan, nativeFee: BigInteger): String {
        val data = Stargate.encodeSend(dstEid, user, raw, plan.minReceivedLD, nativeFee, user, plan.bus)
        Stargate.verifySend(data, dstEid, user, raw, plan.minReceivedLD, plan.bus)?.let { throw IllegalStateException(it) }
        return data
    }

    private suspend fun executeStargate(seed: ByteArray, quote: BridgeQuote, plan: StargatePlan): SwapResult = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        val (pool, dstEid, raw) = stargateTerms(quote, plan, user)
        val lim = stargateLimits(pool, dstEid, user, raw)
        check(lim.receivedLD >= plan.minReceivedLD) { "You would now receive less than the minimum in the quote. Please request a new quote." }
        val nativeFee = stargateNativeFee(pool, dstEid, user, raw, plan.minReceivedLD, plan.bus)
        check(nativeFee <= plan.nativeFeeWei.multiply(BigInteger.valueOf(2))) { "The LayerZero fee changed a lot since the quote. Please request a new quote." }
        val txManager = RawTransactionManager(web3, creds, chainId)
        val approvals = ArrayList<String>()
        if (plan.asset != StargateAsset.ETH && Stargate.decodeBool(ethCallRaw(pool.address, Stargate.APPROVAL_REQUIRED_CALL))) {
            // exactly this amount to this pool, never unlimited (USDT on Ethereum needs the old allowance cleared first)
            val current = allowance(pool.token, user, pool.address)
            if (current < raw) {
                if (current.signum() > 0) approvals.add(sendApproval(txManager, user, pool.token, pool.address, BigInteger.ZERO))
                approvals.add(sendApproval(txManager, user, pool.token, pool.address, raw))
            }
        }
        val data = stargateCall(pool, dstEid, user, raw, plan, nativeFee)
        val value = if (plan.asset == StargateAsset.ETH) raw + nativeFee else nativeFee
        val gas = gasForCall(user, pool.address, value, data) // fails here, before sending, if the route has no liquidity or the minimum cannot be met
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = txManager.sendTransaction(gasPrice, gas, pool.address, data, value)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        SwapResult(approvals, res.transactionHash)
    }

    private fun dryRunStargate(userAddress: String, quote: BridgeQuote, plan: StargatePlan): String {
        val (pool, dstEid, raw) = stargateTerms(quote, plan, userAddress)
        val lim = stargateLimits(pool, dstEid, userAddress, raw)
        val nativeFee = stargateNativeFee(pool, dstEid, userAddress, raw, plan.minReceivedLD, plan.bus)
        val data = stargateCall(pool, dstEid, userAddress, raw, plan, nativeFee)
        val value = if (plan.asset == StargateAsset.ETH) raw + nativeFee else nativeFee
        val needsApproval = plan.asset != StargateAsset.ETH && Stargate.decodeBool(ethCallRaw(pool.address, Stargate.APPROVAL_REQUIRED_CALL)) &&
            allowance(pool.token, userAddress, pool.address) < raw
        val sim = if (!needsApproval) "Simulation (eth_estimateGas): would succeed, gas about ${gasForCall(userAddress, pool.address, value, data)}"
        else "Simulation: skipped, because the approval of ${quote.amountIn.toPlainString()} ${plan.asset.symbol} to the pool has not been sent yet."
        fun d(v: BigInteger, dec: Int) = BigDecimal(v).movePointLeft(dec).stripTrailingZeros().toPlainString()
        return "DRY RUN (nothing was signed or sent)\n\n" +
            "Route: Stargate V2 (LayerZero), ${chain.label} to ${quote.destChain.label}\n" +
            "Call: send on ${pool.address} (Stargate ${plan.asset.symbol} pool, pinned; it reports holding ${if (plan.asset == StargateAsset.ETH) "the native coin" else pool.token})\n" +
            "Sends: ${d(raw, pool.decimals)} ${plan.asset.symbol} from your address\n" +
            "Recipient on ${quote.destChain.label} (read back from the call): $userAddress (your own address)\n" +
            "You receive: about ${d(lim.receivedLD, pool.decimals)} ${plan.asset.symbol}, never less than ${d(plan.minReceivedLD, pool.decimals)}\n" +
            "LayerZero fee, paid in ${chain.symbol}: ${d(nativeFee, 18)} (quoted ${d(plan.nativeFeeWei, 18)})\n" +
            "Approval needed: ${if (needsApproval) "yes, exactly this amount, to the pool" else "no"}\n" +
            "Nothing to claim afterwards: it arrives on ${quote.destChain.label} by itself.\n" +
            sim
    }

    // ---- Lido staking: Ethereum mainnet, and the Hoodi testnet (Lido's Sepolia deployment is deprecated); the wallet builds the call itself, see [Lido] ----

    private val lido: Lido.Deployment get() = if (isTestnet) Lido.HOODI else Lido.MAINNET

    /** Mainnet staking uses this provider's own connection; the testnet one talks to Hoodi, which the wallet's Sepolia connection cannot reach. */
    private val stakeWeb3: Web3j by lazy { if (isTestnet) Web3j.build(HttpService(Lido.HOODI.rpcUrl!!)) else web3 }

    override val supportsStaking: Boolean get() = chain == Chain.ETH
    override val evmChainId: Long? get() = chainId

    override fun tokenInfo(address: String): TokenInfo? =
        (tokenStore.list(chain) + knownTokens).firstOrNull { it.address.equals(address, ignoreCase = true) }

    override suspend fun estimateVerifiedCallFee(from: String, to: String, data: String, valueWei: BigInteger): BigDecimal? = withContext(Dispatchers.IO) {
        val gas = gasForCall(from, to, valueWei, data)
        BigDecimal(gas.multiply(web3.ethGasPrice().send().gasPrice)).movePointLeft(18)
    }

    override suspend fun sendVerifiedWethCall(seed: ByteArray, to: String, data: String, valueWei: BigInteger): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val v = com.example.wallet.walletconnect.WcWeth.decode(chainId, to, valueWei, data)
        val canonical = when (v) {
            is com.example.wallet.walletconnect.WcWeth.Decoded.Wrap -> v.data
            is com.example.wallet.walletconnect.WcWeth.Decoded.Unwrap -> v.data
            is com.example.wallet.walletconnect.WcWeth.Decoded.Refused -> throw IllegalStateException(v.reason)
            null -> throw IllegalStateException("This is not a wrap or unwrap call to the pinned wrapped-coin contract.")
        }
        val gas = gasForCall(creds.address, to, valueWei, canonical) // fails here, with the network's reason, if it would revert (for example not enough WETH)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = RawTransactionManager(web3, creds, chainId).sendTransaction(gasPrice, gas, to, canonical, valueWei)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    override suspend fun sendVerifiedSwap(seed: ByteArray, to: String, data: String, valueWei: BigInteger): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        // checked again here, on the final bytes, and the verified canonical call (without the app's trailing tag) is what gets signed
        val v = com.example.wallet.walletconnect.WcUniswap.verify(chainId, creds.address, to, valueWei, data, System.currentTimeMillis() / 1000)
        if (v is com.example.wallet.walletconnect.WcUniswap.Result.Refused) throw IllegalStateException(v.reason)
        val swap = (v as com.example.wallet.walletconnect.WcUniswap.Result.Ok).swap
        val gas = gasForCall(creds.address, swap.router, valueWei, swap.canonicalData) // fails here, with the network's reason, if the swap would revert
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = RawTransactionManager(web3, creds, chainId).sendTransaction(gasPrice, gas, swap.router, swap.canonicalData, valueWei)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    override suspend fun signPersonalMessage(seed: ByteArray, message: ByteArray): String = withContext(Dispatchers.IO) {
        com.example.wallet.walletconnect.WcSign.personalSign(credentials(seed).ecKeyPair, message)
    }
    override val stakeNetworkName: String? get() = if (chain == Chain.ETH) lido.label else null

    private fun ethText(wei: BigInteger): String = BigDecimal(wei).movePointLeft(18).stripTrailingZeros().toPlainString()

    private fun stakeCall(to: String, data: String): String {
        val res = stakeWeb3.ethCall(
            org.web3j.protocol.core.methods.request.Transaction.createEthCallTransaction(null, to, data),
            DefaultBlockParameterName.LATEST
        ).send()
        if (res.hasError()) throw IllegalStateException(res.error.message)
        return res.value ?: throw IllegalStateException("Empty answer from the contract")
    }

    private fun stakeGas(from: String, to: String, value: BigInteger, data: String): BigInteger {
        val res = stakeWeb3.ethEstimateGas(Transaction.createFunctionCallTransaction(from, null, null, null, to, value, data)).send()
        if (res.hasError()) throw IllegalStateException("Transaction would fail: ${res.error.message}")
        return res.amountUsed.multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN)
    }

    private fun stakeBalanceWei(address: String): BigInteger {
        val res = stakeWeb3.ethGetBalance(address, DefaultBlockParameterName.LATEST).send()
        if (res.hasError()) throw IllegalStateException(res.error.message)
        return res.balance
    }

    /** Asks the pinned contract who it is and whether it will take [raw] right now. A wrong pin or a paused pool refuses here, before anything is sent. */
    private fun verifiedLido(raw: BigInteger): BigInteger {
        check(supportsStaking) { "Staking with Lido is not available on ${chain.label}" }
        val symbol = Lido.decodeString(stakeCall(lido.steth, Lido.SYMBOL_CALL))
        check(symbol == Lido.SYMBOL) { "The pinned Lido address on ${lido.label} did not answer as ${Lido.SYMBOL}. Nothing was sent." }
        check(!Lido.decodeBool(stakeCall(lido.steth, Lido.IS_STAKING_PAUSED_CALL))) { "Lido staking is paused right now. Nothing was sent." }
        val limit = Lido.decodeUint(stakeCall(lido.steth, Lido.STAKE_LIMIT_CALL))
        check(limit >= raw) { "Lido accepts at most ${ethText(limit)} ETH right now. Try a smaller amount." }
        return limit
    }

    override suspend fun stakeEthBalance(userAddress: String): BigDecimal? = withContext(Dispatchers.IO) {
        if (!supportsStaking) null else BigDecimal(stakeBalanceWei(userAddress)).movePointLeft(18)
    }

    /**
     * Gas to show as a fee. Normally the real call. When the balance is below the amount the network refuses to simulate it, so a 1 wei stake stands in
     * (the gas hardly depends on the amount), and with no ETH at all the Lido contract itself stands in as sender. The second value says the figure is rough.
     * Only ever used for fee text and the Max button, never for sending.
     */
    private fun stakeGasForDisplay(user: String, raw: BigInteger, balance: BigInteger, data: String): Pair<BigInteger, Boolean> = when {
        balance >= raw -> Pair(stakeGas(user, lido.steth, raw, data), false)
        balance >= BigInteger.ONE -> Pair(stakeGas(user, lido.steth, BigInteger.ONE, data), true)
        else -> Pair(stakeGas(lido.steth, lido.steth, BigInteger.ONE, data), true)
    }

    override suspend fun maxStakeAmount(userAddress: String): BigDecimal? = withContext(Dispatchers.IO) {
        if (!supportsStaking) return@withContext null
        val balance = stakeBalanceWei(userAddress)
        if (balance.signum() == 0) return@withContext BigDecimal.ZERO
        val data = Lido.encodeSubmit()
        val gas = stakeGasForDisplay(userAddress, balance, balance, data).first
        // a tenth on top of the fee, because the gas price can move before the transaction is sent
        val fee = gas.multiply(stakeWeb3.ethGasPrice().send().gasPrice).multiply(BigInteger.valueOf(11)).divide(BigInteger.TEN)
        var max = balance - fee
        runCatching { Lido.decodeUint(stakeCall(lido.steth, Lido.STAKE_LIMIT_CALL)) }.getOrNull()?.let { if (it < max) max = it }
        if (max.signum() <= 0) BigDecimal.ZERO else BigDecimal(max).movePointLeft(18)
    }

    override suspend fun quoteStake(userAddress: String, amount: BigDecimal): StakeQuote = withContext(Dispatchers.IO) {
        check(supportsStaking) { "Staking with Lido is not available on ${chain.label}" }
        val raw = rawAmount(amount, 18)
        check(raw.signum() > 0) { "The amount must be more than zero" }
        val limit = verifiedLido(raw)
        val data = Lido.encodeSubmit()
        Lido.verifyStake(lido.steth, raw, data, raw, lido.steth)?.let { throw IllegalStateException(it) }
        val balance = stakeBalanceWei(userAddress)
        // With enough ETH the real call is simulated here (it fails before anything is shown if Lido would refuse). With too little ETH the preview
        // still shows a fee, from a stand-in simulation, plus a shortfall, so it can be looked at and never sent.
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        val est = if (balance >= raw) stakeGasForDisplay(userAddress, raw, balance, data) else runCatching { stakeGasForDisplay(userAddress, raw, balance, data) }.getOrNull()
        val fee = est?.first?.multiply(gasPrice)
        val shortfall = when {
            balance < raw -> "Not enough ETH on ${lido.label}: you have ${ethText(balance)} ETH, this needs ${ethText(raw)} ETH" +
                (fee?.let { " plus about ${ethText(it)} ETH network fee" } ?: " plus the network fee") + ". Nothing can be sent yet."
            fee != null && balance < raw + fee -> "Not enough ETH: you need the amount plus about ${ethText(fee)} ETH for the network fee. Nothing can be sent yet."
            else -> null
        }
        StakeQuote(
            chain = chain, user = userAddress, contract = lido.steth, amount = amount, amountWei = raw,
            outSymbol = Lido.SYMBOL, expectedOutWei = raw, feeEth = fee?.let { BigDecimal(it).movePointLeft(18) }, stakeLimitWei = limit, shortfall = shortfall,
            networkName = lido.label, explorerTxUrl = lido.explorerTx, feeRough = est?.second == true
        )
    }

    private fun checkStakeQuote(user: String, quote: StakeQuote) {
        check(supportsStaking && quote.chain == chain) { "The quote is not for this network." }
        check(quote.user.equals(user, ignoreCase = true)) { "The quote was made for a different address. Please request a new quote." }
        check(quote.contract.equals(lido.steth, ignoreCase = true)) { "The quote names a contract this wallet has not pinned for ${lido.label}." }
    }

    override suspend fun dryRunStake(userAddress: String, quote: StakeQuote): String = withContext(Dispatchers.IO) {
        checkStakeQuote(userAddress, quote)
        val raw = quote.amountWei
        val limit = verifiedLido(raw)
        val data = Lido.encodeSubmit()
        Lido.verifyStake(lido.steth, raw, data, raw, lido.steth)?.let { throw IllegalStateException(it) }
        val balance = stakeBalanceWei(userAddress)
        val head = "DRY RUN (nothing was signed or sent)\n\n" +
            "Route: Lido staking, ${lido.label} (chain id ${lido.chainId})\n" +
            "To: ${lido.steth} (Lido and stETH contract, pinned; it reports its symbol as ${Lido.SYMBOL})\n" +
            "Call: submit(address) with the zero address as referral, call data read back and compared with what this wallet builds\n" +
            "Sends: ${ethText(raw)} ETH from your address $userAddress\n"
        if (balance < raw) {
            return@withContext head +
                "Lido staking: not paused; it accepts up to ${ethText(limit)} ETH right now\n" +
                "Your ETH balance on ${lido.label}: ${ethText(balance)} (NOT enough)\n" +
                (runCatching { stakeGasForDisplay(userAddress, raw, balance, data) }.getOrNull()?.let { (g, _) ->
                    "Network fee: about ${ethText(g.multiply(stakeWeb3.ethGasPrice().send().gasPrice))} ETH (rough: simulated with a stand-in, because the balance is below the amount; gas $g)\n"
                } ?: "Network fee: could not be estimated\n") +
                "Simulation of the real amount: skipped, because the balance is below it, so the network cannot estimate the call."
        }
        val gas = stakeGas(userAddress, lido.steth, raw, data)
        val fee = gas.multiply(stakeWeb3.ethGasPrice().send().gasPrice)
        head +
            "You receive: about ${ethText(quote.expectedOutWei)} ${Lido.SYMBOL}, minted to the address that sends the transaction (your own); the call has no recipient field\n" +
            "Lido staking: not paused; it accepts up to ${ethText(limit)} ETH right now\n" +
            "Network fee: about ${ethText(fee)} ETH (gas $gas)\n" +
            "Your ETH balance on ${lido.label}: ${ethText(balance)}${if (balance >= raw + fee) "" else " (NOT enough for the amount plus the fee)"}\n" +
            "Simulation (eth_estimateGas): would succeed\n" +
            "Not covered: ${Lido.SYMBOL} is not ETH. Getting ETH back means selling it on an exchange or using Lido's withdrawal queue, which this wallet does not do."
    }

    override suspend fun executeStake(seed: ByteArray, quote: StakeQuote): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        checkStakeQuote(user, quote)
        val raw = quote.amountWei
        verifiedLido(raw)
        val data = Lido.encodeSubmit()
        Lido.verifyStake(lido.steth, raw, data, raw, lido.steth)?.let { throw IllegalStateException(it) }
        val gas = stakeGas(user, lido.steth, raw, data)
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        check(stakeBalanceWei(user) >= raw + gas.multiply(gasPrice)) { "Not enough ETH on ${lido.label} for the amount plus the network fee." }
        val res = RawTransactionManager(stakeWeb3, creds, lido.chainId).sendTransaction(gasPrice, gas, lido.steth, data, raw)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    override suspend fun stakeHistory(userAddress: String): List<TxRecord> = withContext(Dispatchers.IO) {
        check(supportsStaking) { "Staking history is not available on ${chain.label}" }
        if (!isTestnet) return@withContext getHistory(userAddress)
        val api = lido.explorerApi ?: throw UnsupportedOperationException("${lido.label} has no history service in this wallet. Open your address in the block explorer.")
        blockscoutHistory(api, userAddress)
    }

    override fun stakeExplorerUrl(txId: String): String? = if (supportsStaking) lido.explorerTx + txId else null

    override fun stakeAddressUrl(address: String): String? = if (supportsStaking) lido.explorerTx.removeSuffix("tx/") + "address/" + address else null

    // ---- Lido unstaking: withdrawal queue (approve exactly the amount, request, wait for Lido to finalize, claim) ----

    private fun stakeSend(creds: org.web3j.crypto.Credentials, gasPrice: BigInteger, gas: BigInteger, to: String, data: String): String {
        val res = RawTransactionManager(stakeWeb3, creds, lido.chainId).sendTransaction(gasPrice, gas, to, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        return res.transactionHash
    }

    private fun stakeWaitForReceipt(hash: String) {
        repeat(80) {
            val r = stakeWeb3.ethGetTransactionReceipt(hash).send().transactionReceipt
            if (r.isPresent) {
                check(r.get().isStatusOK) { "The transaction $hash failed on the network" }
                return
            }
            Thread.sleep(3000)
        }
        throw IllegalStateException("The transaction $hash is still pending after four minutes. Check it in the block explorer, then try again.")
    }

    private fun stethBalanceWei(owner: String): BigInteger = Lido.decodeUint(stakeCall(lido.steth, Lido.encodeBalanceOf(owner)))

    private fun queueAllowance(owner: String): BigInteger = Lido.decodeUint(stakeCall(lido.steth, Lido.encodeAllowance(owner, lido.queue)))

    /** The pinned queue must answer a plain read before anything is sent to it. */
    private fun checkQueueAnswers() {
        check(supportsStaking && lido.queue.isNotEmpty()) { "Unstaking with Lido is not available on ${chain.label}" }
        Lido.decodeUint(stakeCall(lido.queue, Lido.LAST_REQUEST_ID_CALL))
    }

    override suspend fun quoteUnstake(userAddress: String, amount: BigDecimal): UnstakeQuote = withContext(Dispatchers.IO) {
        check(supportsStaking) { "Unstaking with Lido is not available on ${chain.label}" }
        val raw = rawAmount(amount, 18)
        check(raw >= Lido.MIN_WITHDRAWAL && raw <= Lido.MAX_WITHDRAWAL) { "One Lido withdrawal request must be between 100 wei and 1000 ETH" }
        checkQueueAnswers()
        val stBal = stethBalanceWei(userAddress)
        val ethBal = stakeBalanceWei(userAddress)
        val needsApproval = queueAllowance(userAddress) < raw
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        val approveData = Lido.encodeApprove(lido.queue, raw)
        Lido.verifyApprove(lido.steth, BigInteger.ZERO, approveData, raw, lido.steth, lido.queue)?.let { throw IllegalStateException(it) }
        Lido.verifyRequest(lido.queue, BigInteger.ZERO, Lido.encodeRequest(raw, userAddress), raw, userAddress, lido.queue)?.let { throw IllegalStateException(it) }
        // The approval can be estimated at any time (it needs neither stETH nor ETH); the request itself only with the stETH in hand and the queue approved,
        // so with an approval to make only its fee is known, and with too little stETH and no approval needed no fee can be shown.
        val feeData = if (needsApproval) approveData else Lido.encodeRequest(raw, userAddress)
        val feeTo = if (needsApproval) lido.steth else lido.queue
        val fee: BigInteger? = runCatching { stakeGas(userAddress, feeTo, BigInteger.ZERO, feeData).multiply(gasPrice) }.getOrNull()
        val shortfall: String? = when {
            stBal < raw -> "Not enough stETH on ${lido.label}: you have ${ethText(stBal)}, this needs ${ethText(raw)}." +
                (fee?.let { " The network fee would be about ${ethText(it)} ETH." } ?: "") + " Nothing can be sent yet."
            fee != null && ethBal < fee -> "Not enough ETH for the network fee: about ${ethText(fee)} ETH needed, you have ${ethText(ethBal)}. Nothing can be sent yet."
            ethBal.signum() == 0 -> "No ETH on ${lido.label} to pay the network fee. Nothing can be sent yet."
            else -> null
        }
        UnstakeQuote(
            chain = chain, user = userAddress, steth = lido.steth, queue = lido.queue, amount = amount, amountWei = raw,
            steps = if (needsApproval) 2 else 1, feeEth = fee?.let { BigDecimal(it).movePointLeft(18) }, shortfall = shortfall,
            networkName = lido.label, explorerTxUrl = lido.explorerTx
        )
    }

    private fun checkUnstakeQuote(user: String, q: UnstakeQuote) {
        check(supportsStaking && q.chain == chain) { "The quote is not for this network." }
        check(q.user.equals(user, ignoreCase = true)) { "The quote was made for a different address. Please request a new quote." }
        check(q.steth.equals(lido.steth, ignoreCase = true) && q.queue.equals(lido.queue, ignoreCase = true)) { "The quote names contracts this wallet has not pinned for ${lido.label}." }
    }

    override suspend fun dryRunUnstake(userAddress: String, quote: UnstakeQuote): String = withContext(Dispatchers.IO) {
        checkUnstakeQuote(userAddress, quote)
        val raw = quote.amountWei
        checkQueueAnswers()
        val approveData = Lido.encodeApprove(lido.queue, raw)
        val requestData = Lido.encodeRequest(raw, userAddress)
        Lido.verifyApprove(lido.steth, BigInteger.ZERO, approveData, raw, lido.steth, lido.queue)?.let { throw IllegalStateException(it) }
        Lido.verifyRequest(lido.queue, BigInteger.ZERO, requestData, raw, userAddress, lido.queue)?.let { throw IllegalStateException(it) }
        val stBal = stethBalanceWei(userAddress)
        val ethBal = stakeBalanceWei(userAddress)
        val allowance = queueAllowance(userAddress)
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        val sb = StringBuilder("DRY RUN (nothing was signed or sent)\n\n")
        sb.append("Route: Lido withdrawal, ${lido.label} (chain id ${lido.chainId})\n")
        sb.append("Gives up: ${ethText(raw)} ${Lido.SYMBOL} from your address $userAddress (balance ${ethText(stBal)}${if (stBal >= raw) "" else ", NOT enough"})\n")
        sb.append("Gets back: ETH at the same amount, claimed to your own address after Lido finalizes the request (days, not minutes); no rewards are earned while waiting\n")
        sb.append("Queue: ${lido.queue} (Lido WithdrawalQueueERC721, pinned; it answers read calls)\n")
        if (allowance < raw) {
            sb.append("Step 1: approve exactly ${ethText(raw)} ${Lido.SYMBOL} to the queue (${lido.steth}), call data compared with what this wallet builds\n")
        } else {
            sb.append("Step 1: not needed, the queue is already approved for at least this amount\n")
        }
        sb.append("Step 2: requestWithdrawals([${ethText(raw)}], your address), no ETH sent, the withdrawal NFT is minted to you\n")
        if (stBal >= raw && ethBal.signum() > 0) {
            if (allowance < raw) {
                val g = stakeGas(userAddress, lido.steth, BigInteger.ZERO, approveData)
                sb.append("Fee, step 1: about ${ethText(g.multiply(gasPrice))} ETH (gas $g). Step 2 can only be estimated after step 1 is mined.\n")
            } else {
                val g = stakeGas(userAddress, lido.queue, BigInteger.ZERO, requestData)
                sb.append("Fee, step 2: about ${ethText(g.multiply(gasPrice))} ETH (gas $g)\n")
                sb.append("Simulation (eth_estimateGas): would succeed\n")
            }
        } else {
            sb.append("Simulation: skipped, because your stETH or ETH balance is too low for the network to estimate the calls.\n")
        }
        sb.append("Your ETH balance on ${lido.label}: ${ethText(ethBal)}")
        sb.toString()
    }

    override suspend fun executeUnstake(seed: ByteArray, quote: UnstakeQuote): SwapResult = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        checkUnstakeQuote(user, quote)
        val raw = quote.amountWei
        checkQueueAnswers()
        check(stethBalanceWei(user) >= raw) { "Not enough ${Lido.SYMBOL}: you have ${ethText(stethBalanceWei(user))}." }
        val approveData = Lido.encodeApprove(lido.queue, raw)
        val requestData = Lido.encodeRequest(raw, user)
        Lido.verifyApprove(lido.steth, BigInteger.ZERO, approveData, raw, lido.steth, lido.queue)?.let { throw IllegalStateException(it) }
        Lido.verifyRequest(lido.queue, BigInteger.ZERO, requestData, raw, user, lido.queue)?.let { throw IllegalStateException(it) }
        val approvals = ArrayList<String>()
        if (queueAllowance(user) < raw) {
            val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
            val gas = stakeGas(user, lido.steth, BigInteger.ZERO, approveData)
            check(stakeBalanceWei(user) >= gas.multiply(gasPrice)) { "Not enough ETH for the network fee." }
            val h = stakeSend(creds, gasPrice, gas, lido.steth, approveData)
            approvals.add(h)
            stakeWaitForReceipt(h)
        }
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        val gas = stakeGas(user, lido.queue, BigInteger.ZERO, requestData) // fails here, with Lido's reason, if the queue would refuse (for example paused)
        check(stakeBalanceWei(user) >= gas.multiply(gasPrice)) { "Not enough ETH for the network fee. The approval was already sent; it is for exactly this amount." }
        SwapResult(approvals, stakeSend(creds, gasPrice, gas, lido.queue, requestData))
    }

    override suspend fun withdrawals(userAddress: String): List<WithdrawalInfo> = withContext(Dispatchers.IO) {
        if (!supportsStaking || lido.queue.isEmpty()) return@withContext emptyList()
        val ids = Lido.decodeUintArray(stakeCall(lido.queue, Lido.encodeGetRequests(userAddress))).takeLast(20)
        if (ids.isEmpty()) return@withContext emptyList()
        val statuses = Lido.decodeStatuses(stakeCall(lido.queue, Lido.encodeGetStatus(ids)))
        check(statuses.size == ids.size) { "Unexpected answer from the withdrawal queue" }
        ids.indices.map { i -> WithdrawalInfo(ids[i], statuses[i].amountOfStETH, statuses[i].timestampSec, statuses[i].finalized, statuses[i].claimed) }
            .filter { !it.claimed }
    }

    override suspend fun claimWithdrawal(seed: ByteArray, requestId: BigInteger): String = withContext(Dispatchers.IO) {
        check(supportsStaking && lido.queue.isNotEmpty()) { "Unstaking with Lido is not available on ${chain.label}" }
        val creds = credentials(seed)
        val user = creds.address
        val st = Lido.decodeStatuses(stakeCall(lido.queue, Lido.encodeGetStatus(listOf(requestId)))).singleOrNull()
            ?: throw IllegalStateException("The queue does not know this request")
        check(st.owner.equals(user, ignoreCase = true)) { "This withdrawal request does not belong to your address." }
        check(st.finalized) { "Lido has not finalized this request yet. Try again later." }
        check(!st.claimed) { "This request was already claimed." }
        val data = Lido.encodeClaim(requestId)
        Lido.verifyClaim(lido.queue, BigInteger.ZERO, data, requestId, lido.queue)?.let { throw IllegalStateException(it) }
        val gas = stakeGas(user, lido.queue, BigInteger.ZERO, data)
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        check(stakeBalanceWei(user) >= gas.multiply(gasPrice)) { "Not enough ETH for the network fee (about ${ethText(gas.multiply(gasPrice))} ETH)." }
        stakeSend(creds, gasPrice, gas, lido.queue, data)
    }

    // ---- Lista DAO on BNB Chain: deposit BNB for slisBNB; leave by request (after approving the stake manager) and claim, see [Lista] ----

    override val supportsLista: Boolean get() = chain == Chain.BNB && !isTestnet

    private fun listaCheck() {
        check(supportsLista) { "Lista is available on BNB Chain mainnet only" }
        check(Lido.decodeString(ethCallRaw(Lista.SLIS_BNB, Lido.SYMBOL_CALL)) == Lista.SYMBOL) { "The pinned slisBNB address did not answer as slisBNB. Nothing was sent." }
        val code = web3.ethGetCode(Lista.MANAGER, DefaultBlockParameterName.LATEST).send()
        check(!code.hasError() && (code.code ?: "0x").length > 2) { "The pinned Lista stake manager has no contract code. Nothing was sent." }
    }

    private fun bnbWei(address: String): BigInteger {
        val res = web3.ethGetBalance(address, DefaultBlockParameterName.LATEST).send()
        if (res.hasError()) throw IllegalStateException(res.error.message)
        return res.balance
    }

    private fun listaWaitForReceipt(hash: String) {
        repeat(80) {
            val r = web3.ethGetTransactionReceipt(hash).send().transactionReceipt
            if (r.isPresent) {
                check(r.get().isStatusOK) { "The transaction $hash failed on the network" }
                return
            }
            Thread.sleep(3000)
        }
        throw IllegalStateException("The transaction $hash is still pending after four minutes. Check it in the block explorer, then try again.")
    }

    /** Gas to show as a fee: the real call when the balance covers it, else a 1 wei stand-in (the gas hardly depends on the amount). Never used for sending. */
    private fun listaGasForDisplay(user: String, raw: BigInteger, balance: BigInteger): Pair<BigInteger, Boolean> = when {
        balance >= raw -> Pair(gasForCall(user, Lista.MANAGER, raw, Lista.DEPOSIT_CALL), false)
        balance >= BigInteger.ONE -> Pair(gasForCall(user, Lista.MANAGER, BigInteger.ONE, Lista.DEPOSIT_CALL), true)
        else -> Pair(gasForCall(Lista.MANAGER, Lista.MANAGER, BigInteger.ONE, Lista.DEPOSIT_CALL), true)
    }

    override suspend fun quoteListaStake(userAddress: String, amount: BigDecimal): StakeQuote = withContext(Dispatchers.IO) {
        val raw = rawAmount(amount, 18)
        check(raw.signum() > 0) { "The amount must be more than zero" }
        listaCheck()
        Lista.verifyDeposit(Lista.MANAGER, raw, Lista.DEPOSIT_CALL, raw)?.let { throw IllegalStateException(it) }
        val balance = bnbWei(userAddress)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        // with enough BNB the real deposit is simulated, so a stake manager that refuses (paused, below the minimum) is reported before a review is shown
        val est = if (balance >= raw) listaGasForDisplay(userAddress, raw, balance) else runCatching { listaGasForDisplay(userAddress, raw, balance) }.getOrNull()
        val fee = est?.first?.multiply(gasPrice)
        val shortfall = when {
            balance < raw -> "Not enough BNB: you have ${ethText(balance)} BNB, this needs ${ethText(raw)} BNB" +
                (fee?.let { " plus about ${ethText(it)} BNB network fee" } ?: " plus the network fee") + ". Nothing can be sent yet."
            fee != null && balance < raw + fee -> "Not enough BNB: you need the amount plus about ${ethText(fee)} BNB for the network fee. Nothing can be sent yet."
            else -> null
        }
        val expectedOut = runCatching { Lido.decodeUint(ethCallRaw(Lista.MANAGER, Lista.encodeBnbToSlis(raw))) }.getOrDefault(raw)
        StakeQuote(
            chain = chain, user = userAddress, contract = Lista.MANAGER, amount = amount, amountWei = raw,
            outSymbol = Lista.SYMBOL, expectedOutWei = expectedOut, feeEth = fee?.let { BigDecimal(it).movePointLeft(18) },
            stakeLimitWei = BigInteger.ZERO, shortfall = shortfall, networkName = "BNB Chain", explorerTxUrl = explorerUrl(""), feeRough = est?.second == true
        )
    }

    private fun checkListaQuote(user: String, contract: String, quoteUser: String) {
        check(supportsLista) { "Lista is available on BNB Chain mainnet only" }
        check(quoteUser.equals(user, ignoreCase = true)) { "The quote was made for a different address. Please request a new quote." }
        check(contract.equals(Lista.MANAGER, ignoreCase = true)) { "The quote names a contract this wallet has not pinned." }
    }

    override suspend fun dryRunListaStake(userAddress: String, quote: StakeQuote): String = withContext(Dispatchers.IO) {
        checkListaQuote(userAddress, quote.contract, quote.user)
        val raw = quote.amountWei
        listaCheck()
        Lista.verifyDeposit(Lista.MANAGER, raw, Lista.DEPOSIT_CALL, raw)?.let { throw IllegalStateException(it) }
        val balance = bnbWei(userAddress)
        val head = "DRY RUN (nothing was signed or sent)\n\n" +
            "Route: Lista liquid staking, BNB Chain (chain id 56)\n" +
            "To: ${Lista.MANAGER} (ListaStakeManager, pinned; the slisBNB token ${Lista.SLIS_BNB} reports its symbol as ${Lista.SYMBOL})\n" +
            "Call: deposit() with ${ethText(raw)} BNB as the value, call data compared with what this wallet builds\n" +
            "From your address $userAddress, which receives the slisBNB: the call has no recipient field\n" +
            "You receive: about ${ethText(quote.expectedOutWei)} ${Lista.SYMBOL} at the current rate (the contract sets the exact amount)\n"
        if (balance < raw) {
            return@withContext head + "Your BNB balance: ${ethText(balance)} (NOT enough)\n" +
                (runCatching { listaGasForDisplay(userAddress, raw, balance) }.getOrNull()?.let { (g, _) ->
                    "Network fee: about ${ethText(g.multiply(web3.ethGasPrice().send().gasPrice))} BNB (rough: simulated with a stand-in; gas $g)\n"
                } ?: "Network fee: could not be estimated\n") +
                "Simulation of the real amount: skipped, because the balance is below it."
        }
        val gas = gasForCall(userAddress, Lista.MANAGER, raw, Lista.DEPOSIT_CALL)
        val fee = gas.multiply(web3.ethGasPrice().send().gasPrice)
        head + "Network fee: about ${ethText(fee)} BNB (gas $gas)\n" +
            "Your BNB balance: ${ethText(balance)}${if (balance >= raw + fee) "" else " (NOT enough for the amount plus the fee)"}\n" +
            "Simulation (eth_estimateGas): would succeed\n" +
            "Not covered: ${Lista.SYMBOL} is not BNB. Leaving takes a withdrawal request and about seven days before you can claim the BNB."
    }

    override suspend fun executeListaStake(seed: ByteArray, quote: StakeQuote): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        checkListaQuote(user, quote.contract, quote.user)
        val raw = quote.amountWei
        listaCheck()
        Lista.verifyDeposit(Lista.MANAGER, raw, Lista.DEPOSIT_CALL, raw)?.let { throw IllegalStateException(it) }
        val gas = gasForCall(user, Lista.MANAGER, raw, Lista.DEPOSIT_CALL)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        check(bnbWei(user) >= raw + gas.multiply(gasPrice)) { "Not enough BNB for the amount plus the network fee." }
        val res = RawTransactionManager(web3, creds, chainId).sendTransaction(gasPrice, gas, Lista.MANAGER, Lista.DEPOSIT_CALL, raw)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    override suspend fun maxListaStakeAmount(userAddress: String): BigDecimal? = withContext(Dispatchers.IO) {
        if (!supportsLista) return@withContext null
        val balance = bnbWei(userAddress)
        if (balance.signum() == 0) return@withContext BigDecimal.ZERO
        listaCheck()
        val gas = listaGasForDisplay(userAddress, balance, balance).first
        // a tenth on top of the fee, because the gas price can move before the transaction is sent
        val fee = gas.multiply(web3.ethGasPrice().send().gasPrice).multiply(BigInteger.valueOf(11)).divide(BigInteger.TEN)
        val max = balance - fee
        if (max.signum() <= 0) BigDecimal.ZERO else BigDecimal(max).movePointLeft(18)
    }

    override suspend fun listaBalances(userAddress: String): ListaBalances? = withContext(Dispatchers.IO) {
        if (!supportsLista) return@withContext null
        val bal = Lido.decodeUint(ethCallRaw(Lista.SLIS_BNB, Lido.encodeBalanceOf(userAddress)))
        val rate = runCatching { Lido.decodeUint(ethCallRaw(Lista.MANAGER, Lista.encodeSlisToBnb(BigInteger.TEN.pow(18)))) }.getOrNull()
        ListaBalances(BigDecimal(bal).movePointLeft(18), rate?.let { BigDecimal(it).movePointLeft(18) })
    }

    override suspend fun quoteListaUnstake(userAddress: String, amount: BigDecimal): UnstakeQuote = withContext(Dispatchers.IO) {
        val raw = rawAmount(amount, 18)
        check(raw.signum() > 0) { "The amount must be more than zero" }
        listaCheck()
        val approveData = Lido.encodeApprove(Lista.MANAGER, raw)
        val requestData = Lista.encodeRequestWithdraw(raw)
        Lido.verifyApprove(Lista.SLIS_BNB, BigInteger.ZERO, approveData, raw, Lista.SLIS_BNB, Lista.MANAGER)?.let { throw IllegalStateException(it) }
        Lista.verifyRequest(Lista.MANAGER, BigInteger.ZERO, requestData, raw)?.let { throw IllegalStateException(it) }
        val slisBal = Lido.decodeUint(ethCallRaw(Lista.SLIS_BNB, Lido.encodeBalanceOf(userAddress)))
        val allowance = Lido.decodeUint(ethCallRaw(Lista.SLIS_BNB, Lido.encodeAllowance(userAddress, Lista.MANAGER)))
        val needsApproval = allowance < raw
        val bnbBal = bnbWei(userAddress)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        // the approval can be estimated at any time; the request itself only with the slisBNB in hand and the stake manager approved, so with an approval to
        // make only its fee is known, and with too little slisBNB and no approval needed no fee can be shown
        val fee: BigInteger? =
            if (needsApproval) runCatching { gasForCall(userAddress, Lista.SLIS_BNB, BigInteger.ZERO, approveData).multiply(gasPrice) }.getOrNull()
            else if (slisBal >= raw) gasForCall(userAddress, Lista.MANAGER, BigInteger.ZERO, requestData).multiply(gasPrice) // fails here, with the reason, if the manager would refuse (for example below the minimum)
            else null
        val shortfall = when {
            slisBal < raw -> "Not enough ${Lista.SYMBOL}: you have ${ethText(slisBal)}, this needs ${ethText(raw)}. Nothing can be sent yet."
            fee != null && bnbBal < fee -> "Not enough BNB for the network fee: about ${ethText(fee)} BNB needed, you have ${ethText(bnbBal)}. Nothing can be sent yet."
            bnbBal.signum() == 0 -> "No BNB to pay the network fee. Nothing can be sent yet."
            else -> null
        }
        UnstakeQuote(
            chain = chain, user = userAddress, steth = Lista.SLIS_BNB, queue = Lista.MANAGER, amount = amount, amountWei = raw,
            steps = if (needsApproval) 2 else 1, feeEth = fee?.let { BigDecimal(it).movePointLeft(18) }, shortfall = shortfall,
            networkName = "BNB Chain", explorerTxUrl = explorerUrl("")
        )
    }

    private fun checkListaUnstakeQuote(user: String, q: UnstakeQuote) {
        checkListaQuote(user, q.queue, q.user)
        check(q.steth.equals(Lista.SLIS_BNB, ignoreCase = true)) { "The quote names a token this wallet has not pinned." }
    }

    override suspend fun dryRunListaUnstake(userAddress: String, quote: UnstakeQuote): String = withContext(Dispatchers.IO) {
        checkListaUnstakeQuote(userAddress, quote)
        val raw = quote.amountWei
        listaCheck()
        val approveData = Lido.encodeApprove(Lista.MANAGER, raw)
        val requestData = Lista.encodeRequestWithdraw(raw)
        Lido.verifyApprove(Lista.SLIS_BNB, BigInteger.ZERO, approveData, raw, Lista.SLIS_BNB, Lista.MANAGER)?.let { throw IllegalStateException(it) }
        Lista.verifyRequest(Lista.MANAGER, BigInteger.ZERO, requestData, raw)?.let { throw IllegalStateException(it) }
        val slisBal = Lido.decodeUint(ethCallRaw(Lista.SLIS_BNB, Lido.encodeBalanceOf(userAddress)))
        val allowance = Lido.decodeUint(ethCallRaw(Lista.SLIS_BNB, Lido.encodeAllowance(userAddress, Lista.MANAGER)))
        val bnbBal = bnbWei(userAddress)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val bnbOut = runCatching { Lido.decodeUint(ethCallRaw(Lista.MANAGER, Lista.encodeSlisToBnb(raw))) }.getOrNull()
        val sb = StringBuilder("DRY RUN (nothing was signed or sent)\n\n")
        sb.append("Route: Lista withdrawal, BNB Chain (chain id 56)\n")
        sb.append("Gives up: ${ethText(raw)} ${Lista.SYMBOL} from your address $userAddress (balance ${ethText(slisBal)}${if (slisBal >= raw) "" else ", NOT enough"})\n")
        sb.append("Gets back: ${bnbOut?.let { "about ${ethText(it)} BNB at the current rate" } ?: "BNB at the contract's rate"}, claimed to your own address after the 7-day unbonding period (not minutes); the rate is fixed by the contract when the request is processed\n")
        sb.append("Stake manager: ${Lista.MANAGER} (pinned)\n")
        if (allowance < raw) sb.append("Step 1: approve exactly ${ethText(raw)} ${Lista.SYMBOL} to the stake manager (token ${Lista.SLIS_BNB}), call data compared with what this wallet builds\n")
        else sb.append("Step 1: not needed, the stake manager is already approved for at least this amount\n")
        sb.append("Step 2: requestWithdraw(${ethText(raw)}), no BNB sent\n")
        if (slisBal >= raw && bnbBal.signum() > 0) {
            if (allowance < raw) {
                val g = gasForCall(userAddress, Lista.SLIS_BNB, BigInteger.ZERO, approveData)
                sb.append("Fee, step 1: about ${ethText(g.multiply(gasPrice))} BNB (gas $g). Step 2 can only be estimated after step 1 is mined.\n")
            } else {
                val g = gasForCall(userAddress, Lista.MANAGER, BigInteger.ZERO, requestData)
                sb.append("Fee, step 2: about ${ethText(g.multiply(gasPrice))} BNB (gas $g)\nSimulation (eth_estimateGas): would succeed\n")
            }
        } else sb.append("Simulation: skipped, because your slisBNB or BNB balance is too low for the network to estimate the calls.\n")
        sb.append("Your BNB balance: ${ethText(bnbBal)}")
        sb.toString()
    }

    override suspend fun executeListaUnstake(seed: ByteArray, quote: UnstakeQuote): SwapResult = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        checkListaUnstakeQuote(user, quote)
        val raw = quote.amountWei
        listaCheck()
        val approveData = Lido.encodeApprove(Lista.MANAGER, raw)
        val requestData = Lista.encodeRequestWithdraw(raw)
        Lido.verifyApprove(Lista.SLIS_BNB, BigInteger.ZERO, approveData, raw, Lista.SLIS_BNB, Lista.MANAGER)?.let { throw IllegalStateException(it) }
        Lista.verifyRequest(Lista.MANAGER, BigInteger.ZERO, requestData, raw)?.let { throw IllegalStateException(it) }
        val slisBal = Lido.decodeUint(ethCallRaw(Lista.SLIS_BNB, Lido.encodeBalanceOf(user)))
        check(slisBal >= raw) { "Not enough ${Lista.SYMBOL}: you have ${ethText(slisBal)}." }
        val approvals = ArrayList<String>()
        if (Lido.decodeUint(ethCallRaw(Lista.SLIS_BNB, Lido.encodeAllowance(user, Lista.MANAGER))) < raw) {
            val gasPrice = web3.ethGasPrice().send().gasPrice
            val gas = gasForCall(user, Lista.SLIS_BNB, BigInteger.ZERO, approveData)
            check(bnbWei(user) >= gas.multiply(gasPrice)) { "Not enough BNB for the network fee." }
            val res = RawTransactionManager(web3, creds, chainId).sendTransaction(gasPrice, gas, Lista.SLIS_BNB, approveData, BigInteger.ZERO)
            if (res.hasError()) throw IllegalStateException(res.error.message)
            approvals.add(res.transactionHash)
            listaWaitForReceipt(res.transactionHash)
        }
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val gas = gasForCall(user, Lista.MANAGER, BigInteger.ZERO, requestData) // fails here, with the reason, if the manager would refuse (paused, below the minimum)
        check(bnbWei(user) >= gas.multiply(gasPrice)) { "Not enough BNB for the network fee. The approval was already sent; it is for exactly this amount." }
        val res = RawTransactionManager(web3, creds, chainId).sendTransaction(gasPrice, gas, Lista.MANAGER, requestData, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        SwapResult(approvals, res.transactionHash)
    }

    override suspend fun listaWithdrawals(userAddress: String): List<WithdrawalInfo> = withContext(Dispatchers.IO) {
        if (!supportsLista) return@withContext emptyList()
        val n = Lista.decodeCount(ethCallRaw(Lista.MANAGER, Lista.encodeGetRequests(userAddress))).toInt()
        val first = maxOf(0, n - 20)
        (first until n).map { i ->
            val (claimable, bnb) = Lista.decodeStatus(ethCallRaw(Lista.MANAGER, Lista.encodeStatus(userAddress, BigInteger.valueOf(i.toLong()))))
            WithdrawalInfo(id = BigInteger.valueOf(i.toLong()), amountWei = bnb, timestampSec = 0L, finalized = claimable, claimed = false)
        }
    }

    override suspend fun claimListaWithdrawal(seed: ByteArray, index: BigInteger, expectedAmountWei: BigInteger): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        listaCheck()
        // the index is a position in a list that shifts when requests are claimed, so the request is read again here and must be the one the user saw
        val (claimable, bnb) = Lista.decodeStatus(ethCallRaw(Lista.MANAGER, Lista.encodeStatus(user, index)))
        check(claimable) { "This withdrawal is not claimable yet. The unbonding period takes about seven days." }
        check(bnb == expectedAmountWei) { "Your list of requests changed since you looked at it. Refresh it and try again." }
        val data = Lista.encodeClaim(index)
        Lista.verifyClaim(Lista.MANAGER, BigInteger.ZERO, data, index)?.let { throw IllegalStateException(it) }
        val gas = gasForCall(user, Lista.MANAGER, BigInteger.ZERO, data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        check(bnbWei(user) >= gas.multiply(gasPrice)) { "Not enough BNB for the network fee (about ${ethText(gas.multiply(gasPrice))} BNB)." }
        val res = RawTransactionManager(web3, creds, chainId).sendTransaction(gasPrice, gas, Lista.MANAGER, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    // ---- Rocket Pool: deposit ETH for rETH, burn rETH for ETH; the contracts are resolved through the pinned RocketStorage, see [RocketPool] ----

    private val rocket: RocketPool.Network get() = if (isTestnet) RocketPool.HOODI else RocketPool.MAINNET

    private class RocketAddrs(val pool: String, val reth: String)

    /** Reads the deposit pool address from RocketStorage and checks it against everything that can be checked: see [RocketPool]. Fails closed with a plain reason. */
    private fun rocketResolve(): RocketAddrs {
        check(supportsStaking) { "Rocket Pool is not available on ${chain.label}" }
        val net = rocket
        val reth = RocketPool.decodeAddress(stakeCall(net.storage, RocketPool.encodeGetAddress("rocketTokenRETH")))
        check(reth != null && reth.equals(net.reth, ignoreCase = true)) { "Rocket Pool's storage contract names a different rETH token than its documentation lists. Nothing was sent." }
        check(Lido.decodeString(stakeCall(net.reth, Lido.SYMBOL_CALL)) == RocketPool.SYMBOL) { "The rETH address did not answer as rETH. Nothing was sent." }
        val pool = RocketPool.decodeAddress(stakeCall(net.storage, RocketPool.encodeGetAddress("rocketDepositPool")))
        check(pool != null && !pool.equals(RocketPool.ZERO_ADDRESS, ignoreCase = true)) { "Rocket Pool's storage contract did not return a deposit contract. Nothing was sent." }
        val code = stakeWeb3.ethGetCode(pool, DefaultBlockParameterName.LATEST).send()
        check(!code.hasError() && (code.code ?: "0x").length > 2) { "The Rocket Pool deposit address has no contract code. Nothing was sent." }
        return RocketAddrs(pool, net.reth)
    }

    /** Gas to show as a fee; the real call when the balance covers it, else a stand-in (see [stakeGasForDisplay]). Never used for sending. */
    private fun rocketGasForDisplay(user: String, to: String, raw: BigInteger, balance: BigInteger, data: String): Pair<BigInteger, Boolean> = when {
        balance >= raw -> Pair(stakeGas(user, to, raw, data), false)
        balance >= BigInteger.ONE -> Pair(stakeGas(user, to, BigInteger.ONE, data), true)
        else -> Pair(stakeGas(to, to, BigInteger.ONE, data), true)
    }

    private fun rocketMaxDeposit(pool: String): BigInteger? = runCatching { Lido.decodeUint(stakeCall(pool, RocketPool.MAX_DEPOSIT_CALL)) }.getOrNull()

    override suspend fun quoteRocketStake(userAddress: String, amount: BigDecimal): StakeQuote = withContext(Dispatchers.IO) {
        val raw = rawAmount(amount, 18)
        check(raw.signum() > 0) { "The amount must be more than zero" }
        val a = rocketResolve()
        val maxDeposit = rocketMaxDeposit(a.pool)
        if (maxDeposit != null) check(maxDeposit >= raw) { "Rocket Pool accepts at most ${ethText(maxDeposit)} ETH right now. Try a smaller amount." }
        RocketPool.verifyDeposit(a.pool, raw, RocketPool.DEPOSIT_CALL, raw, a.pool)?.let { throw IllegalStateException(it) }
        val balance = stakeBalanceWei(userAddress)
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        // with enough ETH the real deposit is simulated here, so a pool that refuses (deposits off, below the minimum) is reported before anything is shown
        val est = if (balance >= raw) rocketGasForDisplay(userAddress, a.pool, raw, balance, RocketPool.DEPOSIT_CALL)
        else runCatching { rocketGasForDisplay(userAddress, a.pool, raw, balance, RocketPool.DEPOSIT_CALL) }.getOrNull()
        val fee = est?.first?.multiply(gasPrice)
        val shortfall = when {
            balance < raw -> "Not enough ETH on ${rocket.label}: you have ${ethText(balance)} ETH, this needs ${ethText(raw)} ETH" +
                (fee?.let { " plus about ${ethText(it)} ETH network fee" } ?: " plus the network fee") + ". Nothing can be sent yet."
            fee != null && balance < raw + fee -> "Not enough ETH: you need the amount plus about ${ethText(fee)} ETH for the network fee. Nothing can be sent yet."
            else -> null
        }
        val expectedOut = runCatching { Lido.decodeUint(stakeCall(a.reth, RocketPool.encodeRethValue(raw))) }.getOrDefault(raw)
        StakeQuote(
            chain = chain, user = userAddress, contract = a.pool, amount = amount, amountWei = raw,
            outSymbol = RocketPool.SYMBOL, expectedOutWei = expectedOut, feeEth = fee?.let { BigDecimal(it).movePointLeft(18) },
            stakeLimitWei = maxDeposit ?: BigInteger.ZERO, shortfall = shortfall,
            networkName = rocket.label, explorerTxUrl = lido.explorerTx, feeRough = est?.second == true
        )
    }

    private fun checkRocketQuote(user: String, quote: StakeQuote, pool: String) {
        check(supportsStaking && quote.chain == chain) { "The quote is not for this network." }
        check(quote.user.equals(user, ignoreCase = true)) { "The quote was made for a different address. Please request a new quote." }
        check(quote.contract.equals(pool, ignoreCase = true)) { "Rocket Pool's deposit contract changed since the quote was made. Please request a new quote." }
    }

    override suspend fun dryRunRocketStake(userAddress: String, quote: StakeQuote): String = withContext(Dispatchers.IO) {
        val a = rocketResolve()
        checkRocketQuote(userAddress, quote, a.pool)
        val raw = quote.amountWei
        RocketPool.verifyDeposit(a.pool, raw, RocketPool.DEPOSIT_CALL, raw, a.pool)?.let { throw IllegalStateException(it) }
        val maxDeposit = rocketMaxDeposit(a.pool)
        val balance = stakeBalanceWei(userAddress)
        val head = "DRY RUN (nothing was signed or sent)\n\n" +
            "Route: Rocket Pool staking, ${rocket.label} (chain id ${lido.chainId})\n" +
            "Deposit contract: ${a.pool} (read from Rocket Pool's RocketStorage ${rocket.storage}, which is pinned; it has contract code)\n" +
            "rETH token: ${a.reth} (pinned; RocketStorage names the same address; it reports its symbol as ${RocketPool.SYMBOL})\n" +
            "Call: deposit() with ${ethText(raw)} ETH as the value, call data compared with what this wallet builds\n" +
            "From your address $userAddress, which receives the rETH: the call has no recipient field\n" +
            "You receive: about ${ethText(quote.expectedOutWei)} ${RocketPool.SYMBOL} at the current rate (the contract sets the exact amount when it mints)\n" +
            "Pool limit: ${maxDeposit?.let { "accepts up to ${ethText(it)} ETH right now" } ?: "not readable"}\n"
        if (balance < raw) {
            return@withContext head + "Your ETH balance on ${rocket.label}: ${ethText(balance)} (NOT enough)\n" +
                (runCatching { rocketGasForDisplay(userAddress, a.pool, raw, balance, RocketPool.DEPOSIT_CALL) }.getOrNull()?.let { (g, _) ->
                    "Network fee: about ${ethText(g.multiply(stakeWeb3.ethGasPrice().send().gasPrice))} ETH (rough: simulated with a stand-in; gas $g)\n"
                } ?: "Network fee: could not be estimated\n") +
                "Simulation of the real amount: skipped, because the balance is below it."
        }
        val gas = stakeGas(userAddress, a.pool, raw, RocketPool.DEPOSIT_CALL)
        val fee = gas.multiply(stakeWeb3.ethGasPrice().send().gasPrice)
        head + "Network fee: about ${ethText(fee)} ETH (gas $gas)\n" +
            "Your ETH balance on ${rocket.label}: ${ethText(balance)}${if (balance >= raw + fee) "" else " (NOT enough for the amount plus the fee)"}\n" +
            "Simulation (eth_estimateGas): would succeed\n" +
            "Not covered: ${RocketPool.SYMBOL} is not ETH. You can redeem it here for ETH while the rETH contract holds enough ETH, or sell it on an exchange."
    }

    override suspend fun executeRocketStake(seed: ByteArray, quote: StakeQuote): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        val a = rocketResolve()
        checkRocketQuote(user, quote, a.pool)
        val raw = quote.amountWei
        RocketPool.verifyDeposit(a.pool, raw, RocketPool.DEPOSIT_CALL, raw, a.pool)?.let { throw IllegalStateException(it) }
        val gas = stakeGas(user, a.pool, raw, RocketPool.DEPOSIT_CALL)
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        check(stakeBalanceWei(user) >= raw + gas.multiply(gasPrice)) { "Not enough ETH on ${rocket.label} for the amount plus the network fee." }
        val res = RawTransactionManager(stakeWeb3, creds, lido.chainId).sendTransaction(gasPrice, gas, a.pool, RocketPool.DEPOSIT_CALL, raw)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    override suspend fun maxRocketStakeAmount(userAddress: String): BigDecimal? = withContext(Dispatchers.IO) {
        if (!supportsStaking) return@withContext null
        val balance = stakeBalanceWei(userAddress)
        if (balance.signum() == 0) return@withContext BigDecimal.ZERO
        val a = rocketResolve()
        val maxDeposit = rocketMaxDeposit(a.pool)
        val forEstimate = if (maxDeposit != null && maxDeposit < balance) maxDeposit else balance
        if (forEstimate.signum() == 0) return@withContext BigDecimal.ZERO
        val gas = rocketGasForDisplay(userAddress, a.pool, forEstimate, balance, RocketPool.DEPOSIT_CALL).first
        // a tenth on top of the fee, because the gas price can move before the transaction is sent
        val fee = gas.multiply(stakeWeb3.ethGasPrice().send().gasPrice).multiply(BigInteger.valueOf(11)).divide(BigInteger.TEN)
        var max = balance - fee
        if (maxDeposit != null && maxDeposit < max) max = maxDeposit
        if (max.signum() <= 0) BigDecimal.ZERO else BigDecimal(max).movePointLeft(18)
    }

    override suspend fun rocketBalances(userAddress: String): RocketBalances? = withContext(Dispatchers.IO) {
        if (!supportsStaking) return@withContext null
        val net = rocket
        val bal = Lido.decodeUint(stakeCall(net.reth, RocketPool.encodeBalanceOf(userAddress)))
        val collateral = runCatching { Lido.decodeUint(stakeCall(net.reth, RocketPool.TOTAL_COLLATERAL_CALL)) }.getOrNull()
        val rate = runCatching { Lido.decodeUint(stakeCall(net.reth, RocketPool.encodeEthValue(BigInteger.TEN.pow(18)))) }.getOrNull()
        RocketBalances(
            reth = BigDecimal(bal).movePointLeft(18),
            collateralEth = collateral?.let { BigDecimal(it).movePointLeft(18) },
            ethPerReth = rate?.let { BigDecimal(it).movePointLeft(18) }
        )
    }

    private fun rocketBurnChecks(user: String, raw: BigInteger): Triple<BigInteger, BigInteger, BigInteger> {
        check(supportsStaking) { "Rocket Pool is not available on ${chain.label}" }
        val net = rocket
        check(Lido.decodeString(stakeCall(net.reth, Lido.SYMBOL_CALL)) == RocketPool.SYMBOL) { "The rETH address did not answer as rETH. Nothing was sent." }
        RocketPool.verifyBurn(net.reth, BigInteger.ZERO, RocketPool.encodeBurn(raw), raw, net.reth)?.let { throw IllegalStateException(it) }
        val rethBal = Lido.decodeUint(stakeCall(net.reth, RocketPool.encodeBalanceOf(user)))
        val ethOut = Lido.decodeUint(stakeCall(net.reth, RocketPool.encodeEthValue(raw)))
        val collateral = Lido.decodeUint(stakeCall(net.reth, RocketPool.TOTAL_COLLATERAL_CALL))
        return Triple(rethBal, ethOut, collateral)
    }

    override suspend fun quoteRocketUnstake(userAddress: String, amount: BigDecimal): RocketBurnQuote = withContext(Dispatchers.IO) {
        val raw = rawAmount(amount, 18)
        check(raw.signum() > 0) { "The amount must be more than zero" }
        val (rethBal, ethOut, collateral) = rocketBurnChecks(userAddress, raw)
        val ethBal = stakeBalanceWei(userAddress)
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        // the redemption is simulated only when it can succeed; with too little rETH or too little ETH in the contract the quote is a preview without a fee
        val fee = if (rethBal >= raw && collateral >= ethOut) stakeGas(userAddress, rocket.reth, BigInteger.ZERO, RocketPool.encodeBurn(raw)).multiply(gasPrice) else null
        val shortfall = when {
            rethBal < raw -> "Not enough ${RocketPool.SYMBOL} on ${rocket.label}: you have ${ethText(rethBal)}, this needs ${ethText(raw)}. Nothing can be sent yet."
            collateral < ethOut -> "The rETH contract holds only ${ethText(collateral)} ETH right now, less than the ${ethText(ethOut)} ETH this redemption pays. Redeem less, try again later, or sell the ${RocketPool.SYMBOL} on an exchange. Nothing can be sent yet."
            fee != null && ethBal < fee -> "Not enough ETH for the network fee: about ${ethText(fee)} ETH needed, you have ${ethText(ethBal)}. Nothing can be sent yet."
            else -> null
        }
        RocketBurnQuote(
            chain = chain, user = userAddress, reth = rocket.reth, amount = amount, amountWei = raw, expectedEthWei = ethOut,
            feeEth = fee?.let { BigDecimal(it).movePointLeft(18) }, feeRough = false, shortfall = shortfall,
            networkName = rocket.label, explorerTxUrl = lido.explorerTx
        )
    }

    private fun checkRocketBurnQuote(user: String, q: RocketBurnQuote) {
        check(supportsStaking && q.chain == chain) { "The quote is not for this network." }
        check(q.user.equals(user, ignoreCase = true)) { "The quote was made for a different address. Please request a new quote." }
        check(q.reth.equals(rocket.reth, ignoreCase = true)) { "The quote names a token this wallet has not pinned for ${rocket.label}." }
    }

    override suspend fun dryRunRocketUnstake(userAddress: String, quote: RocketBurnQuote): String = withContext(Dispatchers.IO) {
        checkRocketBurnQuote(userAddress, quote)
        val raw = quote.amountWei
        val (rethBal, ethOut, collateral) = rocketBurnChecks(userAddress, raw)
        val ethBal = stakeBalanceWei(userAddress)
        val head = "DRY RUN (nothing was signed or sent)\n\n" +
            "Route: Rocket Pool redemption, ${rocket.label} (chain id ${lido.chainId})\n" +
            "To: ${rocket.reth} (the rETH token contract, pinned; it reports its symbol as ${RocketPool.SYMBOL})\n" +
            "Call: burn(${ethText(raw)} ${RocketPool.SYMBOL}), no ETH attached, call data compared with what this wallet builds\n" +
            "Gives up: ${ethText(raw)} ${RocketPool.SYMBOL} from your address $userAddress (balance ${ethText(rethBal)}${if (rethBal >= raw) "" else ", NOT enough"})\n" +
            "You receive: ${ethText(ethOut)} ETH at the current rate, paid by the contract to the address that sends the call (yours); the call has no recipient field\n" +
            "The contract can pay out: ${ethText(collateral)} ETH right now${if (collateral >= ethOut) "" else " (NOT enough for this redemption)"}\n"
        if (rethBal < raw || collateral < ethOut) return@withContext head + "Simulation: skipped, because the redemption could not succeed as it is."
        val gas = stakeGas(userAddress, rocket.reth, BigInteger.ZERO, RocketPool.encodeBurn(raw))
        val fee = gas.multiply(stakeWeb3.ethGasPrice().send().gasPrice)
        head + "Network fee: about ${ethText(fee)} ETH (gas $gas)\n" +
            "Your ETH balance on ${rocket.label}: ${ethText(ethBal)}${if (ethBal >= fee) "" else " (NOT enough for the fee)"}\n" +
            "Simulation (eth_estimateGas): would succeed"
    }

    override suspend fun executeRocketUnstake(seed: ByteArray, quote: RocketBurnQuote): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        checkRocketBurnQuote(user, quote)
        val raw = quote.amountWei
        val (rethBal, ethOut, collateral) = rocketBurnChecks(user, raw)
        check(rethBal >= raw) { "Not enough ${RocketPool.SYMBOL}: you have ${ethText(rethBal)}." }
        check(collateral >= ethOut) { "The rETH contract holds only ${ethText(collateral)} ETH right now, less than this redemption pays." }
        val data = RocketPool.encodeBurn(raw)
        val gas = stakeGas(user, rocket.reth, BigInteger.ZERO, data)
        val gasPrice = stakeWeb3.ethGasPrice().send().gasPrice
        check(stakeBalanceWei(user) >= gas.multiply(gasPrice)) { "Not enough ETH on ${rocket.label} for the network fee." }
        val res = RawTransactionManager(stakeWeb3, creds, lido.chainId).sendTransaction(gasPrice, gas, rocket.reth, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    override suspend fun stakedBalance(userAddress: String): BigDecimal? = withContext(Dispatchers.IO) {
        if (!supportsStaking) return@withContext null
        BigDecimal(Lido.decodeUint(stakeCall(lido.steth, Lido.encodeBalanceOf(userAddress)))).movePointLeft(18)
    }

    // ---- Circle CCTP V2 (native USDC, burn here and claim there): the wallet builds the call itself, see [Cctp] ----

    override fun cctpDestinations(): List<Chain> =
        if (isTestnet || Cctp.domain(chain) == null) emptyList() else Cctp.chains.filter { it != chain }

    override suspend fun quoteCctp(userAddress: String, dest: Chain, amount: BigDecimal, fast: Boolean): BridgeQuote =
        withContext(Dispatchers.IO) {
            val usdc = Cctp.usdc(chain) ?: throw UnsupportedOperationException("Circle CCTP is not available for ${chain.label}")
            val srcDomain = Cctp.domain(chain)!!
            val dstDomain = Cctp.domain(dest)
            check(dstDomain != null && dest in cctpDestinations()) { "Circle CCTP does not reach ${dest.label} from ${chain.label}" }
            val raw = rawAmount(amount, 6)
            val terms = Cctp.terms(raw, fast, Cctp.fetchFees(srcDomain, dstDomain))
            BridgeQuote(
                chain = chain, destChain = dest, from = SwapAsset(usdc, "USDC", 6), amountInRaw = raw,
                amountOutRaw = raw - terms.feeEstimateRaw, feeRaw = terms.feeEstimateRaw, decimals = 6, outSymbol = "USDC",
                etaSeconds = if (fast) 20L else 900L, needsApproval = allowance(usdc, userAddress, Cctp.TOKEN_MESSENGER) < raw,
                payload = CctpPlan(fast, terms.maxFeeRaw), destAddress = userAddress, outDecimals = 6, minOutRaw = raw - terms.maxFeeRaw,
                note = "Circle's own USDC transfer (CCTP): the USDC is burned here and minted fresh on ${dest.label}. The wallet builds the call itself " +
                    "to Circle's contract with your own address as the recipient. After it is sent you must CLAIM it on ${dest.label} (a second step on " +
                    "the home screen), which needs a little ${dest.symbol} there for gas. ${if (fast) "Fast: about a minute." else "Standard: about 10 to 20 minutes, no fee."}"
            )
        }

    private fun cctpTerms(quote: BridgeQuote, plan: CctpPlan, user: String): Triple<String, Int, Cctp.Terms> {
        val usdc = Cctp.usdc(chain) ?: throw UnsupportedOperationException("Circle CCTP is not available for ${chain.label}")
        check(quote.from.id.equals(usdc, ignoreCase = true)) { "Circle CCTP moves native USDC only." }
        check((quote.destAddress ?: user).equals(user, ignoreCase = true)) { "CCTP sends to your own address, which is the same on every EVM network." }
        val dstDomain = Cctp.domain(quote.destChain)?.takeIf { quote.destChain in cctpDestinations() }
            ?: throw IllegalStateException("Circle CCTP does not reach ${quote.destChain.label} from ${chain.label}")
        val terms = Cctp.terms(quote.amountInRaw, plan.fast, Cctp.fetchFees(Cctp.domain(chain)!!, dstDomain))
        check(terms.maxFeeRaw <= plan.maxFeeRaw.multiply(BigInteger.valueOf(2))) { "The fee changed a lot since the quote. Please request a new quote." }
        return Triple(usdc, dstDomain, terms)
    }

    private suspend fun executeCctp(seed: ByteArray, quote: BridgeQuote, plan: CctpPlan): SwapResult = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val user = creds.address
        val (usdc, dstDomain, terms) = cctpTerms(quote, plan, user)
        val raw = quote.amountInRaw
        val txManager = RawTransactionManager(web3, creds, chainId)
        val approvals = ArrayList<String>()
        // Approve exactly this amount to Circle's TokenMessenger (never unlimited).
        val current = allowance(usdc, user, Cctp.TOKEN_MESSENGER)
        if (current < raw) {
            if (current.signum() > 0) approvals.add(sendApproval(txManager, user, usdc, Cctp.TOKEN_MESSENGER, BigInteger.ZERO))
            approvals.add(sendApproval(txManager, user, usdc, Cctp.TOKEN_MESSENGER, raw))
        }
        val data = Cctp.encodeDepositForBurn(raw, dstDomain, user, usdc, terms.maxFeeRaw, plan.fast)
        val gas = gasForCall(user, Cctp.TOKEN_MESSENGER, BigInteger.ZERO, data) // fails here, before sending, if Circle would refuse it (for example Fast allowance used up)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = txManager.sendTransaction(gasPrice, gas, Cctp.TOKEN_MESSENGER, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        SwapResult(approvals, res.transactionHash)
    }

    private fun dryRunCctp(userAddress: String, quote: BridgeQuote, plan: CctpPlan): String {
        val (usdc, dstDomain, terms) = cctpTerms(quote, plan, userAddress)
        val data = Cctp.encodeDepositForBurn(quote.amountInRaw, dstDomain, userAddress, usdc, terms.maxFeeRaw, plan.fast)
        val approved = allowance(usdc, userAddress, Cctp.TOKEN_MESSENGER)
        val sim = if (approved >= quote.amountInRaw) "Simulation (eth_estimateGas): would succeed, gas about ${gasForCall(userAddress, Cctp.TOKEN_MESSENGER, BigInteger.ZERO, data)}"
        else "Simulation: skipped, because the approval of ${quote.amountIn.toPlainString()} USDC to Circle's TokenMessenger has not been sent yet."
        return "DRY RUN (nothing was signed or sent)\n\n" +
            "Route: Circle CCTP V2 (${if (plan.fast) "Fast" else "Standard"}), ${chain.label} to ${quote.destChain.label}\n" +
            "Call: depositForBurn on ${Cctp.TOKEN_MESSENGER} (Circle TokenMessengerV2, pinned)\n" +
            "Burns: ${quote.amountIn.toPlainString()} USDC from your address\n" +
            "Mints to: $userAddress on ${quote.destChain.label} (your own address; anyone may submit the claim, only you can receive it)\n" +
            "Max fee you allow: ${java.math.BigDecimal(terms.maxFeeRaw).movePointLeft(6).toPlainString()} USDC (expected ${java.math.BigDecimal(terms.feeEstimateRaw).movePointLeft(6).toPlainString()})\n" +
            "Approval needed: ${if (approved >= quote.amountInRaw) "no" else "yes, exactly this amount, to Circle's TokenMessenger"}\n" +
            "After sending: claim on ${quote.destChain.label} from the home screen (needs a little ${quote.destChain.symbol} for gas).\n" +
            sim
    }

    override suspend fun cctpClaim(seed: ByteArray, message: String, attestation: String): String = withContext(Dispatchers.IO) {
        check(!isTestnet && Cctp.domain(chain) != null) { "Circle CCTP is not available for ${chain.label}" }
        val creds = credentials(seed)
        val data = Cctp.encodeReceiveMessage(message, attestation)
        val gas = gasForCall(creds.address, Cctp.MESSAGE_TRANSMITTER, BigInteger.ZERO, data) // reverts if it was already claimed or is not valid
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = RawTransactionManager(web3, creds, chainId).sendTransaction(gasPrice, gas, Cctp.MESSAGE_TRANSMITTER, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    // ---- 0x cross-chain, Across routes only (ZeroXBridgeGuard): see its notes for exactly what is checked ----

    override fun zeroXStatus(): String? = when {
        isTestnet || !ZeroXGuard.ALLOWANCE_HOLDER.containsKey(chainId) -> null
        zeroX == null || !zeroX.isConfigured -> "0x is not set up in this build: ${zeroX?.problem() ?: "no 0x settings."} " +
            "Fix them in GitHub (Settings, Secrets and variables, Actions: variable ZEROX_PROXY_URL, secret ZEROX_PROXY_TOKEN), run the workflow again and install the new APK."
        ZeroXBridgeGuard.spokePool(chainId) == null -> "0x is not available from ${chain.label}."
        else -> null
    }

    override fun zeroXDestinations(): List<Chain> {
        val origin = originRoute
        if (!zeroXEnabled || ZeroXBridgeGuard.spokePool(origin?.chainId ?: return emptyList()) == null) return emptyList()
        return bridgeRoutes.filter { it.chain != chain }.map { it.chain }
    }

    /** The best Across route that passes every check, or an exception saying why none did. */
    private fun checkedZeroXBridge(api: ZeroXProxyClient, user: String, plan: BridgePlan, raw: BigInteger): ZeroXBridgeQuote {
        val offers = api.crossChainOffers(plan.route.chainId, plan.dest.chainId, plan.inputToken, plan.outputToken, raw, user, SWAP_SLIPPAGE_BPS)
        val across = offers.quotes.filter { it.provider == ZeroXBridgeGuard.ACROSS }
        if (across.isEmpty()) {
            val offered = (offers.quotes.map { it.provider } + offers.skipped).distinct()
            throw ZeroXNoAcrossRoute(
                "0x offered no Across route for this pair and amount right now" +
                    (if (offered.isEmpty()) " (it offered no route at all)" else " (it offered: ${offered.joinToString(", ")})") +
                    ". Only Across routes can be checked, so no other route is used. Very small amounts often have no Across route: try 10 or more, or use the normal route.",
                offers.raw
            )
        }
        var firstError: String? = null
        val best = across.sortedByDescending { it.buyAmount }.firstOrNull { q ->
            val err = ZeroXBridgeGuard.validate(
                q, plan.route.chainId, plan.dest.chainId, ZeroXBridgeGuard.spokePool(plan.route.chainId).orEmpty(), user,
                plan.inputToken, plan.outputToken, raw, plan.decimals, plan.outDecimals
            )
            if (err != null && firstError == null) firstError = err
            err == null
        } ?: throw (
            // a shape the wallet cannot read: hand over 0x's raw reply (public data) so the message can be copied and the new shape examined
            if (firstError?.startsWith("Unrecognised") == true) ZeroXNoAcrossRoute(firstError!!, offers.raw)
            else IllegalStateException(firstError ?: "No 0x route passed the checks")
        )
        val settler = ZeroXBridgeGuard.settlerOf(best.data) ?: throw IllegalStateException("Unrecognised 0x bridge call data")
        check(isGenuineSettler(settler, ZeroXBridgeGuard.BRIDGE_FEATURE)) { "The 0x quote names a contract that is not 0x's registered bridge Settler" }
        return best
    }

    private fun zeroXBridgePlan(from: SwapAsset, dest: Chain, user: String, destAddress: String): BridgePlan {
        check(zeroXDestinations().contains(dest)) { "The 0x route is not available from ${chain.label} to ${dest.label}" }
        check(from.id != null) { "The 0x route moves tokens such as USDC, not ${chain.symbol} itself." }
        check(destAddress.equals(user, ignoreCase = true)) { "The 0x route sends to your own address, which is the same on every EVM network." }
        return bridgePlan(from, dest) // decimals may differ between networks (BNB Chain's USDC has 18): the guard compares on a common scale
    }

    override suspend fun quoteZeroXBridge(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        withContext(Dispatchers.IO) {
            val api = zeroX ?: throw UnsupportedOperationException("0x is not available on ${chain.label}")
            val plan = zeroXBridgePlan(from, dest, userAddress, destAddress)
            val raw = rawAmount(amount, from.decimals)
            val q = checkedZeroXBridge(api, userAddress, plan, raw)
            val out = ZeroXBridgeGuard.decode(q.data)!!.outputAmount
            val holder = ZeroXGuard.ALLOWANCE_HOLDER.getValue(chainId)
            // The cost, in units of what you send: the amount minus the payout converted to the sending token's decimals.
            val outInSendUnits = if (plan.decimals >= plan.outDecimals) out.multiply(BigInteger.TEN.pow(plan.decimals - plan.outDecimals))
            else out.divide(BigInteger.TEN.pow(plan.outDecimals - plan.decimals))
            BridgeQuote(
                chain = chain, destChain = dest, from = from, amountInRaw = raw, amountOutRaw = out,
                feeRaw = (raw - outInSendUnits).max(BigInteger.ZERO), decimals = plan.decimals, outSymbol = plan.outSymbol,
                etaSeconds = q.etaSeconds, needsApproval = allowance(from.id!!, userAddress, holder) < raw,
                payload = ZeroXBridgePlan(), destAddress = destAddress, outDecimals = plan.outDecimals, minOutRaw = out,
                note = "Sent through 0x, which routes it over Across. The wallet checked the transaction: it goes to 0x's pinned contract, " +
                    "moves exactly your amount, and deposits into Across's pinned contract with your own address as the recipient and an empty message."
            )
        }

    private suspend fun executeZeroXBridge(seed: ByteArray, quote: BridgeQuote): SwapResult = withContext(Dispatchers.IO) {
        val api = zeroX ?: throw UnsupportedOperationException("0x is not available on ${chain.label}")
        val holder = ZeroXGuard.ALLOWANCE_HOLDER[chainId] ?: throw UnsupportedOperationException("0x is not enabled on ${chain.label}")
        val creds = credentials(seed)
        val user = creds.address
        val plan = zeroXBridgePlan(quote.from, quote.destChain, user, quote.destAddress ?: user)
        val raw = quote.amountInRaw
        val txManager = RawTransactionManager(web3, creds, chainId)
        val approvals = ArrayList<String>()

        fun fresh(): ZeroXBridgeQuote {
            val q = checkedZeroXBridge(api, user, plan, raw)
            val out = ZeroXBridgeGuard.decode(q.data)!!.outputAmount
            val floor = quote.amountOutRaw.multiply(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
            check(out >= floor) { "The payout moved by more than 1%. Please request a new quote." }
            return q
        }

        var q = fresh()
        // Approve exactly this amount, only to the pinned AllowanceHolder (never to the bridge Settler).
        val current = allowance(plan.inputToken, user, holder)
        if (current < raw) {
            if (current.signum() > 0) approvals.add(sendApproval(txManager, user, plan.inputToken, holder, BigInteger.ZERO))
            approvals.add(sendApproval(txManager, user, plan.inputToken, holder, raw))
            q = fresh()
        }
        val gas = gasForCall(user, q.to, q.value, q.data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = txManager.sendTransaction(gasPrice, gas, q.to, q.data, q.value)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        SwapResult(approvals, res.transactionHash)
    }

    private fun dryRunZeroXBridge(userAddress: String, quote: BridgeQuote): String {
        val api = zeroX ?: throw UnsupportedOperationException("0x is not available on ${chain.label}")
        val holder = ZeroXGuard.ALLOWANCE_HOLDER[chainId] ?: throw UnsupportedOperationException("0x is not enabled on ${chain.label}")
        val plan = zeroXBridgePlan(quote.from, quote.destChain, userAddress, quote.destAddress ?: userAddress)
        val q = checkedZeroXBridge(api, userAddress, plan, quote.amountInRaw)
        val d = ZeroXBridgeGuard.decode(q.data)!!
        val approved = allowance(plan.inputToken, userAddress, holder)
        val sim = if (approved >= quote.amountInRaw) {
            "Simulation (eth_estimateGas): would succeed, gas about ${gasForCall(userAddress, q.to, q.value, q.data)}"
        } else {
            "Simulation: skipped, because the approval of ${quote.amountIn.toPlainString()} ${quote.from.symbol} to 0x's AllowanceHolder has not been sent yet. It runs after the approval."
        }
        return "DRY RUN (nothing was signed or sent)\n\n" +
            "Route: 0x via Across, ${chain.label} to ${quote.destChain.label}\n" +
            "Transaction goes to: ${q.to} (0x AllowanceHolder, pinned)\n" +
            "Bridge Settler: ${d.operator} (confirmed against 0x's registry)\n" +
            "Across SpokePool: ${d.spokePool} (pinned)\n" +
            "Sends: ${quote.amountIn.toPlainString()} ${quote.from.symbol}\n" +
            "Deposited into Across: ${java.math.BigDecimal(d.inputAmount).movePointLeft(plan.decimals).toPlainString()} ${quote.from.symbol}\n" +
            "You receive at least: ${java.math.BigDecimal(d.outputAmount).movePointLeft(plan.outDecimals).toPlainString()} ${plan.outSymbol} on ${quote.destChain.label}\n" +
            "Recipient: ${d.recipient} (your own address)\n" +
            "0x fee: ${java.math.BigDecimal(d.feePerMillion).movePointLeft(4).toPlainString()}%\n" +
            "Approval needed: ${if (approved >= quote.amountInRaw) "no" else "yes, exactly this amount"}\n" +
            sim
    }

    private suspend fun quoteZeroX(userAddress: String, from: SwapAsset, to: SwapAsset, amount: BigDecimal): SwapQuote =
        withContext(Dispatchers.IO) {
            val api = zeroX ?: throw UnsupportedOperationException("0x is not available on ${chain.label}")
            require(SwapGuard.tokenKey(from) != SwapGuard.tokenKey(to)) { "Choose two different assets" }
            val raw = rawAmount(amount, from.decimals)
            val q = checkedZeroXQuote(api, userAddress, from, to, raw, SWAP_SLIPPAGE_BPS)
            val holder = ZeroXGuard.ALLOWANCE_HOLDER.getValue(chainId)
            SwapQuote(chain, from, to, raw, q.buyAmount, SWAP_SLIPPAGE_BPS, allowance(from.id!!, userAddress, holder) < raw, null, VENUE_ZEROX)
        }

    private suspend fun executeZeroX(seed: ByteArray, quote: SwapQuote): SwapResult = withContext(Dispatchers.IO) {
        val api = zeroX ?: throw UnsupportedOperationException("0x is not available on ${chain.label}")
        val holder = ZeroXGuard.ALLOWANCE_HOLDER[chainId] ?: throw UnsupportedOperationException("0x is not enabled on ${chain.label}")
        val creds = credentials(seed)
        val user = creds.address
        val txManager = RawTransactionManager(web3, creds, chainId)
        val approvals = ArrayList<String>()
        val sell = quote.from.id ?: throw IllegalStateException("0x swaps need an ERC-20 token to sell")

        fun fresh(): ZeroXQuote {
            val q = checkedZeroXQuote(api, user, quote.from, quote.to, quote.amountInRaw, quote.slippageBps)
            val floor = quote.expectedOutRaw.multiply(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
            check(q.buyAmount >= floor) { "The price moved by more than 1%. Please request a new quote." }
            return q
        }

        // 1. Fresh, fully checked quote; refuse if the price moved against the user since the quote they saw.
        var q = fresh()

        // 2. Approve exactly this amount (never unlimited) to the pinned AllowanceHolder, never to the Settler.
        val current = allowance(sell, user, holder)
        if (current < quote.amountInRaw) {
            if (current.signum() > 0) approvals.add(sendApproval(txManager, user, sell, holder, BigInteger.ZERO))
            approvals.add(sendApproval(txManager, user, sell, holder, quote.amountInRaw))
            q = fresh() // the wait may have moved the price
        }

        // 3. Simulate (eth_estimateGas fails if it would revert), then send exactly the transaction that was checked.
        val gas = gasForCall(user, q.to, q.value, q.data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = txManager.sendTransaction(gasPrice, gas, q.to, q.data, q.value)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        SwapResult(approvals, res.transactionHash)
    }

    private suspend fun quoteParaSwap(
        userAddress: String, from: SwapAsset, to: SwapAsset, amount: BigDecimal
    ): SwapQuote = withContext(Dispatchers.IO) {
        val api = paraSwap ?: throw UnsupportedOperationException("Swaps are not available on ${chain.label}")
        require(SwapGuard.tokenKey(from) != SwapGuard.tokenKey(to)) { "Choose two different assets" }
        val raw = rawAmount(amount, from.decimals)
        val route = api.route(userAddress, from, to, raw)
        var needsApproval = false
        if (from.id != null) {
            val spender = route.spender ?: SwapGuard.AUGUSTUS_V6
            check(SwapGuard.isAllowedSpender(spender)) { "Unexpected token spender in the quote" }
            needsApproval = allowance(from.id, userAddress, spender) < raw
        }
        SwapQuote(chain, from, to, raw, route.destAmount, SWAP_SLIPPAGE_BPS, needsApproval, route.gasUsd)
    }

    private suspend fun executeParaSwap(seed: ByteArray, quote: SwapQuote): SwapResult = withContext(Dispatchers.IO) {
        val api = paraSwap ?: throw UnsupportedOperationException("Swaps are not available on ${chain.label}")
        val creds = credentials(seed)
        val user = creds.address
        val txManager = RawTransactionManager(web3, creds, chainId)
        val approvals = ArrayList<String>()

        // 1. Fresh route; refuse if the price moved against the user since the quote they saw.
        var route = api.route(user, quote.from, quote.to, quote.amountInRaw)
        ensurePriceHeld(quote, route)

        // 2. ERC-20 sources: approve exactly this amount (never unlimited) to an allow-listed spender.
        val srcToken = quote.from.id
        if (srcToken != null) {
            val spender = route.spender ?: SwapGuard.AUGUSTUS_V6
            check(SwapGuard.isAllowedSpender(spender)) { "Unexpected token spender in the quote" }
            val current = allowance(srcToken, user, spender)
            if (current < quote.amountInRaw) {
                // Some tokens (e.g. USDT) refuse a new non-zero approval while an old one is outstanding.
                if (current.signum() > 0) approvals.add(sendApproval(txManager, user, srcToken, spender, BigInteger.ZERO))
                approvals.add(sendApproval(txManager, user, srcToken, spender, quote.amountInRaw))
                route = api.route(user, quote.from, quote.to, quote.amountInRaw) // the wait may have moved the price
                ensurePriceHeld(quote, route)
            }
        }

        // 3. Build the swap transaction, then verify it ourselves before signing.
        val tx = api.build(user, quote.from, quote.to, route, quote.amountInRaw, quote.slippageBps)
        SwapGuard.validateSwapTx(
            tx.to, tx.value, tx.data, quote.from, quote.to, quote.amountInRaw, route.destAmount, user
        )?.let { throw IllegalStateException(it) }
        route.contractAddress?.let {
            check(it.equals(tx.to, ignoreCase = true)) { "Router differs from the one in the quote" }
        }
        check(tx.chainId == 0L || tx.chainId == chainId) { "Transaction is for a different network" }

        // 4. Simulate (eth_estimateGas fails if it would revert), then send.
        val gas = gasForCall(user, tx.to, tx.value, tx.data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = txManager.sendTransaction(gasPrice, gas, tx.to, tx.data, tx.value)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        SwapResult(approvals, res.transactionHash)
    }

    // ---- bridging to another network (Across): call data is built here, the API only supplies fee/timing numbers ----

    private val lifi: LiFiApi by lazy { LiFiApi() }
    private val originRoute: BridgeRoute? get() = bridgeRoutes.firstOrNull { it.chain == chain }

    private val ccipLane: CcipTestnet.Lane? get() = if (ccipTestnet) CcipTestnet.laneOf(chain) else null

    override val supportsBridge: Boolean
        get() = if (relayTestnet || ccipTestnet) {
            (relayTestnet && RelayTestnet.chainIdOf(chain) != null) || ccipLane != null
        } else (originRoute != null && bridgeRoutes.size > 1) || thorDestinations().isNotEmpty() || nearDestinations().isNotEmpty() || swapKitDestinations().isNotEmpty()

    override fun swapKitDestinations(): List<Chain> =
        if (isTestnet || swapKit?.isConfigured != true) emptyList()
        else (swapKit.destinationsFrom(chain) + swapKit.nativeDestinationsFrom(chain) + swapKit.usdtDestinationsFrom(chain)).distinct()

    override fun swapKitSupports(from: SwapAsset?, dest: Chain): Boolean {
        val r = swapKit ?: return false
        if (isTestnet || !r.isConfigured) return false
        return when {
            from == null || from.id == null -> r.supports(chain, SwapKitKind.NATIVE, dest)
            from.id.equals(SwapKitAssets.usdc(chain), ignoreCase = true) -> r.supports(chain, SwapKitKind.USDC, dest)
            from.id.equals(SwapKitAssets.usdt(chain), ignoreCase = true) -> r.supports(chain, SwapKitKind.USDT, dest)
            else -> false
        }
    }

    override suspend fun quoteSwapKit(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        (swapKit ?: throw UnsupportedOperationException("SwapKit is not available here")).quote(this, userAddress, from, dest, destAddress, amount)

    override fun nearDestinations(): List<Chain> = if (isTestnet) emptyList() else near?.destinationsFrom(chain).orEmpty()

    override suspend fun quoteNearIntents(userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        (near ?: throw UnsupportedOperationException("NEAR Intents is not available here")).quote(this, userAddress, from, dest, destAddress, amount)

    private fun thorDestinations(): List<Chain> = if (isTestnet) emptyList() else thor?.destinationsFrom(chain).orEmpty()

    override fun bridgeDestinations(): List<Chain> = when {
        relayTestnet || ccipTestnet ->
            ((if (relayTestnet) RelayTestnet.destinations(chain) else emptyList()) +
                (if (ccipTestnet) CcipTestnet.destinations(chain) else emptyList())).distinct()
        else -> ((if (originRoute != null && bridgeRoutes.size > 1) bridgeRoutes.map { it.chain }.filter { it != chain } else emptyList()) +
            thorDestinations()).distinct()
    }

    // ---- THORChain: native coin -> BTC / LTC / TRX, paid into THORChain's router contract ----

    override suspend fun quoteBridgeTo(
        userAddress: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal
    ): BridgeQuote =
        if (dest in thorDestinations()) quoteThor(userAddress, from, dest, destAddress, amount)
        else quoteBridge(userAddress, from, dest, amount)

    private suspend fun quoteThor(user: String, from: SwapAsset, dest: Chain, destAddress: String, amount: BigDecimal): BridgeQuote =
        withContext(Dispatchers.IO) {
            val t = thor ?: throw UnsupportedOperationException("Swaps are not supported here")
            val token = from.id
            if (token != null) {
                // Only the built-in token list: a hand-added token could be anything, and THORChain only has pools for major assets.
                require(knownTokens.any { it.address.equals(token, ignoreCase = true) }) { "Only built-in tokens can be swapped to ${dest.label}" }
            }
            val decimals = if (token == null) 18 else from.decimals
            val raw = rawAmount(amount, decimals)
            val units = ThorTokens.toUnits(raw, decimals)
            val tokenAsset = token?.let { ThorAssets.evmTokenAsset(chain, from.symbol, it) ?: throw IllegalArgumentException("This token can't be swapped to ${dest.label}") }
            val plan = t.plan(chain, dest, destAddress, units, tokenAsset, token, decimals)
            val call = thorCall(plan)
            val needsApproval = token != null && allowance(token, user, plan.router) < call.raw
            // A token that is not approved yet can't be simulated: use a typical figure for the display, the real call is simulated before sending.
            // Too little of the coin or token for the deposit: the node refuses to simulate it, so the quote is a preview with a stand-in fee (a 1 wei
            // deposit for the coin when there is some ETH, else the typical figure), which the screen marks as impossible to send. The send simulates the real call.
            val short = if (token == null) web3.ethGetBalance(user, org.web3j.protocol.core.DefaultBlockParameterName.LATEST).send().balance < call.value
            else balanceOf(token, user) < call.raw
            val typicalGas = BigInteger.valueOf(250_000)
            val gas = when {
                needsApproval -> typicalGas
                short && token == null -> runCatching { gasForCall(user, plan.router, BigInteger.ONE, call.data) }.getOrDefault(typicalGas)
                short -> typicalGas
                else -> gasForCall(user, plan.router, call.value, call.data)
            }
            val gasPrice = web3.ethGasPrice().send().gasPrice
            t.toBridgeQuote(plan, from, gas.multiply(gasPrice), 18, needsApproval)
        }

    private class ThorCall(val data: String, val value: BigInteger, val raw: BigInteger)

    /** Calldata, transaction value and token amount for the router deposit of [plan]. Also checks both addresses are well-formed. */
    private fun thorCall(plan: ThorPlan): ThorCall {
        check(WalletUtils.isValidAddress(plan.vault) && WalletUtils.isValidAddress(plan.router)) { "THORChain gave an address this wallet can't pay" }
        val token = plan.tokenAddress
        val raw = ThorTokens.fromUnits(plan.amountIn, if (token == null) 18 else plan.tokenDecimals)
        val expiry = nowSeconds() + ThorRouter.EXPIRY_SECONDS
        val data = ThorRouter.depositWithExpiry(plan.vault, raw, plan.memo, expiry, token ?: ThorRouter.NATIVE_ASSET)
        return ThorCall(data, if (token == null) raw else BigInteger.ZERO, raw)
    }

    private fun checkRouterHasCode(router: String) {
        val code = web3.ethGetCode(router, org.web3j.protocol.core.DefaultBlockParameterName.LATEST).send().code
        check(code != null && code.length > 2) { "THORChain's router has no contract code on this network. Nothing was sent." }
    }

    private fun executeThor(seed: ByteArray, quote: BridgeQuote, plan: ThorPlan): SwapResult {
        val t = thor ?: throw UnsupportedOperationException("Swaps are not supported here")
        check(plan.from == chain && quote.chain == chain) { "Quote is for another network" }
        t.recheck(plan)
        checkRouterHasCode(plan.router)
        val creds = credentials(seed)
        val user = creds.address
        val txManager = RawTransactionManager(web3, creds, chainId)
        val token = plan.tokenAddress
        if (token != null) {
            check(knownTokens.any { it.address.equals(token, ignoreCase = true) }) { "Only built-in tokens can be swapped" }
        }
        val approvals = ArrayList<String>()
        val call = thorCall(plan)
        if (token != null) {
            // Approve exactly this amount to THORChain's (agreed) router, never unlimited; some tokens (USDT) need a reset first.
            val current = allowance(token, user, plan.router)
            if (current < call.raw) {
                if (current.signum() > 0) approvals.add(sendApproval(txManager, user, token, plan.router, BigInteger.ZERO))
                approvals.add(sendApproval(txManager, user, token, plan.router, call.raw))
            }
        }
        // eth_estimateGas inside sendCall fails closed if the router would reject this call.
        val hash = sendCall(txManager, user, plan.router, call.value, call.data)
        return SwapResult(approvals, hash)
    }

    override suspend fun dryRunBridge(userAddress: String, quote: BridgeQuote): String = withContext(Dispatchers.IO) {
        (quote.payload as? CctpPlan)?.let { return@withContext dryRunCctp(userAddress, quote, it) }
        (quote.payload as? StargatePlan)?.let { return@withContext dryRunStargate(userAddress, quote, it) }
        if (quote.payload is ZeroXBridgePlan) return@withContext dryRunZeroXBridge(userAddress, quote)
        if (quote.payload is NearPlan) return@withContext (near ?: throw UnsupportedOperationException("NEAR Intents is not available here")).dryRun(this@EthereumProvider, userAddress, quote)
        if (quote.payload is SwapKitPlan) return@withContext (swapKit ?: throw UnsupportedOperationException("SwapKit is not available here")).dryRun(this@EthereumProvider, userAddress, quote)
        val plan = quote.payload as? ThorPlan ?: return@withContext "A dry run is not available for this route."
        val t = thor ?: throw UnsupportedOperationException("Swaps are not supported here")
        check(plan.from == chain && quote.chain == chain) { "Quote is for another network" }
        val report = t.dryRunReport(plan)
        checkRouterHasCode(plan.router)
        val call = thorCall(plan)
        val token = plan.tokenAddress
        val needsApproval = token != null && allowance(token, userAddress, plan.router) < call.raw
        val what = if (token == null) "${Convert.fromWei(BigDecimal(call.value), Convert.Unit.ETHER).toPlainString()} ${chain.symbol}"
        else "${BigDecimal(call.raw).movePointLeft(plan.tokenDecimals).toPlainString()} of token $token"
        val sim = if (needsApproval) {
            "- the token is not approved yet: the wallet would first approve exactly this amount to the router (and reset a leftover\n" +
                "  allowance if there is one), wait for it, then simulate and send the deposit. The deposit can't be simulated before that."
        } else {
            val gas = gasForCall(userAddress, plan.router, call.value, call.data)
            val fee = Convert.fromWei(BigDecimal(gas.multiply(web3.ethGasPrice().send().gasPrice)), Convert.Unit.ETHER)
            "- the node simulated the call: it would succeed\n- gas about $gas units, network fee about ${fee.toPlainString()} ${chain.symbol}"
        }
        report + "\nTransaction that would be sent:\n" +
            "- call depositWithExpiry on the router with $what\n" +
            "- the router has contract code on ${chain.label}\n" + sim
    }

    // ---- Chainlink CCIP (testnet): CCIP-BnM between Sepolia and BNB testnet, called on the Router directly ----

    /** The Router's fee for this exact transfer, in the native coin. A Router refuses an unsupported token or lane here. */
    private fun ccipFee(lane: CcipTestnet.Lane, dest: CcipTestnet.Lane, user: String, raw: BigInteger): BigInteger {
        // Not every pair of CCIP testnets is connected: ask the source Router before asking for a fee.
        val supported = web3.ethCall(
            Transaction.createEthCallTransaction(user, lane.router, CcipAbi.isChainSupported(dest.selector)), DefaultBlockParameterName.LATEST
        ).send()
        if (supported.hasError() || !CcipAbi.isTrue(supported.value)) {
            throw IllegalStateException("CCIP has no lane from ${chain.label} to ${dest.chain.label} on testnet. Try another destination.")
        }
        val data = CcipAbi.getFee(dest.selector, user, lane.bnm, raw)
        val res = web3.ethCall(Transaction.createEthCallTransaction(user, lane.router, data), DefaultBlockParameterName.LATEST).send()
        if (res.hasError()) throw IllegalStateException("The CCIP router refused this transfer: ${res.error.message.orEmpty().take(160)}")
        val fee = CcipAbi.feeFromResult(res.value)
        CcipGuard.validateFee(fee)?.let { throw IllegalStateException(it) }
        return fee!!
    }

    private fun quoteCcip(user: String, from: SwapAsset, dest: Chain, raw: BigInteger): BridgeQuote {
        val lane = ccipLane
        val destLane = CcipTestnet.laneOf(dest)
        CcipGuard.validateRequest(lane, destLane, from.id, raw)?.let { throw IllegalStateException(it) }
        lane!!; destLane!!
        val fee = ccipFee(lane, destLane, user, raw)
        val needsApproval = allowance(lane.bnm, user, lane.router) < raw
        // CCIP-BnM is burned here and minted there one for one; the fee is paid separately in the native coin.
        return BridgeQuote(
            chain, dest, from, raw, raw, BigInteger.ZERO, CcipTestnet.BNM_DECIMALS, CcipTestnet.BNM_SYMBOL, 0L, needsApproval,
            networkFeeRaw = fee, networkFeeSymbol = chain.symbol
        )
    }

    private fun executeCcip(seed: ByteArray, quote: BridgeQuote): SwapResult {
        val lane = ccipLane
        val destLane = CcipTestnet.laneOf(quote.destChain)
        val raw = quote.amountInRaw
        CcipGuard.validateRequest(lane, destLane, quote.from.id, raw)?.let { throw IllegalStateException(it) }
        lane!!; destLane!!
        val creds = credentials(seed)
        val user = creds.address
        val txManager = RawTransactionManager(web3, creds, chainId)

        // Exact-amount approval to the Router (never unlimited).
        val approvals = ArrayList<String>()
        val current = allowance(lane.bnm, user, lane.router)
        if (current < raw) {
            if (current.signum() > 0) approvals.add(sendApproval(txManager, user, lane.bnm, lane.router, BigInteger.ZERO))
            approvals.add(sendApproval(txManager, user, lane.bnm, lane.router, raw))
        }

        // Read the fee after the approval confirmed, so it is current; refuse if it moved a lot since the user saw it.
        val fee = ccipFee(lane, destLane, user, raw)
        check(CcipGuard.freshFeeAcceptable(quote.networkFeeRaw, fee)) { "The CCIP fee changed. Please request a new quote." }

        // eth_estimateGas inside sendCall fails closed if the Router would reject this call.
        val hash = sendCall(txManager, user, lane.router, fee, CcipAbi.ccipSend(destLane.selector, user, lane.bnm, raw))
        return SwapResult(approvals, hash, "ccip:$hash")
    }

    override val faucetTokenSymbol: String? get() = ccipLane?.let { CcipTestnet.BNM_SYMBOL }

    /** CCIP-BnM's public faucet: drip(address) mints a small amount to the caller. */
    override suspend fun requestFaucetToken(seed: ByteArray): String = withContext(Dispatchers.IO) {
        val lane = ccipLane ?: throw UnsupportedOperationException("No test-token faucet on this network")
        val creds = credentials(seed)
        val txManager = RawTransactionManager(web3, creds, chainId)
        sendCall(txManager, creds.address, lane.bnm, BigInteger.ZERO, CcipAbi.drip(creds.address))
    }

    private val relay: RelayApi by lazy { RelayApi() }

    /** A fresh Relay testnet quote for exactly what the user asked for, checked by [RelayGuard]. */
    private fun freshRelayQuote(user: String, dest: Chain, raw: BigInteger): RelayQuote {
        val destId = RelayTestnet.chainIdOf(dest) ?: throw IllegalArgumentException("${dest.label} is not a supported destination")
        val req = RelayRequest(user, chainId, destId, raw)
        val quote = relay.quote(req)
        RelayGuard.validate(quote, req)?.let { throw IllegalStateException(it) }
        return quote
    }

    private class BridgePlan(
        val route: BridgeRoute, val dest: BridgeRoute,
        val inputToken: String, val outputToken: String, val decimals: Int, val outSymbol: String,
        /** Decimals of the output token (differs from [decimals] between BNB Chain and the other networks). */
        val outDecimals: Int = decimals
    )

    private fun bridgePlan(from: SwapAsset, destChain: Chain): BridgePlan {
        val origin = originRoute ?: throw UnsupportedOperationException("Bridging is not available on ${chain.label}")
        val dest = bridgeRoutes.firstOrNull { it.chain == destChain && it.chain != chain }
            ?: throw IllegalArgumentException("${destChain.label} is not a supported destination")
        if (from.id == null) {
            // Native ETH only between networks whose native coin is ETH and for which a real native quote was captured and pinned.
            check(LiFiPins.WRAPPED_NATIVE.containsKey(origin.chainId) && LiFiPins.WRAPPED_NATIVE.containsKey(dest.chainId)) {
                "${chain.symbol} can't be bridged to ${dest.chain.label} here. Bridge a token such as USDC instead."
            }
            // The deposit travels as WETH inside Across; the receiver gets ETH. Both ends are asked for the native coin.
            return BridgePlan(origin, dest, LiFiPins.ZERO, LiFiPins.ZERO, 18, "ETH")
        }
        val src = origin.tokens.firstOrNull { it.address.equals(from.id, ignoreCase = true) }
            ?: throw IllegalArgumentException("${from.symbol} can't be bridged from ${chain.label}")
        val dst = dest.tokens.firstOrNull { it.symbol == src.symbol }
            ?: throw IllegalArgumentException("${src.symbol} isn't available on ${dest.chain.label}")
        return BridgePlan(origin, dest, src.address, dst.address, src.decimals, dst.symbol, dst.decimals)
    }

    private fun nowSeconds() = System.currentTimeMillis() / 1000

    /** A fresh LI.FI quote for exactly what the user asked for, checked by [LiFiGuard]. Throws with a user-facing reason. */
    private fun freshQuote(plan: BridgePlan, from: SwapAsset, raw: BigInteger, user: String): LiFiQuote {
        val req = LiFiRequest(user, plan.route.chainId, plan.dest.chainId, from.id, plan.outputToken, raw, plan.decimals, plan.outDecimals)
        val quote = lifi.quote(req)
        LiFiGuard.validate(quote, req, nowSeconds())?.let { throw IllegalStateException(it) }
        return quote
    }

    override suspend fun quoteBridge(
        userAddress: String, from: SwapAsset, dest: Chain, amount: BigDecimal
    ): BridgeQuote = withContext(Dispatchers.IO) {
        if (relayTestnet || ccipTestnet) {
            if (ccipLane != null && from.id != null && CcipTestnet.laneOf(dest) != null) {
                return@withContext quoteCcip(userAddress, from, dest, rawAmount(amount, from.decimals))
            }
            if (!relayTestnet || from.id != null || RelayTestnet.chainIdOf(dest) == null) throw IllegalStateException(TestnetRoutes.UNSUPPORTED)
            val rawEth = rawAmount(amount, from.decimals)
            val rq = freshRelayQuote(userAddress, dest, rawEth)
            return@withContext BridgeQuote(
                chain, dest, from, rawEth, rq.amountOut, rawEth.subtract(rq.amountOut),
                18, dest.symbol, rq.etaSeconds, false
            )
        }
        val plan = bridgePlan(from, dest)
        val raw = rawAmount(amount, from.decimals)
        val q = freshQuote(plan, from, raw, userAddress)
        val needsApproval = from.id != null && allowance(from.id, userAddress, q.approvalAddress) < raw
        // Total cost = LI.FI's 0.25% service fee plus the Across fee, in the input token's units.
        val outInInputUnits = when {
            plan.outDecimals == plan.decimals -> q.toAmount
            plan.outDecimals > plan.decimals -> q.toAmount.divide(BigInteger.TEN.pow(plan.outDecimals - plan.decimals))
            else -> q.toAmount.multiply(BigInteger.TEN.pow(plan.decimals - plan.outDecimals))
        }
        BridgeQuote(
            chain, dest, from, raw, q.toAmount, raw.subtract(outInInputUnits).max(BigInteger.ZERO),
            plan.decimals, plan.outSymbol, q.executionSeconds, needsApproval,
            outDecimals = plan.outDecimals, minOutRaw = q.toAmountMin
        )
    }

    override suspend fun executeBridge(seed: ByteArray, quote: BridgeQuote): SwapResult = withContext(Dispatchers.IO) {
        (quote.payload as? ThorPlan)?.let { return@withContext executeThor(seed, quote, it) }
        (quote.payload as? CctpPlan)?.let { return@withContext executeCctp(seed, quote, it) }
        (quote.payload as? StargatePlan)?.let { return@withContext executeStargate(seed, quote, it) }
        if (quote.payload is ZeroXBridgePlan) return@withContext executeZeroXBridge(seed, quote)
        if (quote.payload is NearPlan) return@withContext (near ?: throw UnsupportedOperationException("NEAR Intents is not available here")).execute(this@EthereumProvider, seed, quote)
        if (quote.payload is SwapKitPlan) return@withContext (swapKit ?: throw UnsupportedOperationException("SwapKit is not available here")).execute(this@EthereumProvider, seed, quote)
        if (relayTestnet || ccipTestnet) {
            if (ccipLane != null && quote.from.id != null && CcipTestnet.laneOf(quote.destChain) != null) {
                return@withContext executeCcip(seed, quote)
            }
            if (!relayTestnet || quote.from.id != null || RelayTestnet.chainIdOf(quote.destChain) == null) throw IllegalStateException(TestnetRoutes.UNSUPPORTED)
            val rcreds = credentials(seed)
            val ruser = rcreds.address
            val rtx = RawTransactionManager(web3, rcreds, chainId)
            val rq = freshRelayQuote(ruser, quote.destChain, quote.amountInRaw)
            val rfloor = quote.amountOutRaw.multiply(BigInteger.valueOf(95)).divide(BigInteger.valueOf(100))
            check(rq.amountOut >= rfloor) { "Relay's fee changed. Please request a new quote." }
            // eth_estimateGas inside sendCall fails closed if the depository would reject this call.
            val hash = sendCall(rtx, ruser, rq.txTo, rq.txValue, rq.txData)
            return@withContext SwapResult(emptyList(), hash, rq.requestId)
        }
        val plan = bridgePlan(quote.from, quote.destChain)
        val creds = credentials(seed)
        val user = creds.address
        val txManager = RawTransactionManager(web3, creds, chainId)
        val raw = quote.amountInRaw
        val srcToken = quote.from.id // null = the native coin: no approval, the amount travels as the transaction value
        val floor = quote.amountOutRaw.multiply(BigInteger.valueOf(98)).divide(BigInteger.valueOf(100))

        var q = freshQuote(plan, quote.from, raw, user)
        check(q.toAmount >= floor) { "The bridge fee changed. Please request a new quote." }

        // Approve exactly this amount to LI.FI's (pinned) Diamond, never unlimited.
        val approvals = ArrayList<String>()
        val current = if (srcToken == null) raw else allowance(srcToken, user, q.approvalAddress)
        if (srcToken != null && current < raw) {
            if (current.signum() > 0) approvals.add(sendApproval(txManager, user, srcToken, q.approvalAddress, BigInteger.ZERO))
            approvals.add(sendApproval(txManager, user, srcToken, q.approvalAddress, raw))
            // LI.FI says to re-fetch after an approval: quote timestamps and gas estimates go stale while it confirms.
            q = freshQuote(plan, quote.from, raw, user)
            check(q.toAmount >= floor) { "The bridge fee changed. Please request a new quote." }
        }

        // eth_estimateGas inside sendCall fails closed if the Diamond would reject this call.
        // The guard guarantees q.txValue is 0 for a token and exactly the amount for the native coin.
        SwapResult(approvals, sendCall(txManager, user, q.txTo, q.txValue, q.txData))
    }

    override suspend fun bridgeFillStatus(depositTxId: String): FillStatus = withContext(Dispatchers.IO) {
        try {
            when {
                depositTxId.startsWith("ccip:") -> FillStatus.UNKNOWN // CCIP is followed by the destination balance
                relayTestnet -> relay.status(depositTxId)
                ccipTestnet -> FillStatus.UNKNOWN
                else -> lifi.status(depositTxId, chainId.toLong())
            }
        } catch (e: Exception) { FillStatus.UNKNOWN }
    }

    // ---- swaps on testnets (Uniswap v3): calldata is built here, nothing third-party is signed ----

    private fun isWrap(cfg: UniswapV3Config, from: SwapAsset, to: SwapAsset) =
        from.id == null && to.id.equals(cfg.weth, ignoreCase = true)

    private fun isUnwrap(cfg: UniswapV3Config, from: SwapAsset, to: SwapAsset) =
        to.id == null && from.id.equals(cfg.weth, ignoreCase = true)

    private suspend fun quoteUniswap(
        userAddress: String, from: SwapAsset, to: SwapAsset, amount: BigDecimal
    ): SwapQuote = withContext(Dispatchers.IO) {
        val cfg = uniswap ?: return@withContext quoteV2Only(userAddress, from, to, amount)
        require(SwapGuard.tokenKey(from) != SwapGuard.tokenKey(to)) { "Choose two different assets" }
        val raw = rawAmount(amount, from.decimals)
        // ETH <-> WETH is a 1:1 wrap/unwrap on the WETH contract: no pool, no slippage.
        if (isWrap(cfg, from, to) || isUnwrap(cfg, from, to)) {
            return@withContext SwapQuote(chain, from, to, raw, raw, 0, false, null)
        }
        val v3 = runCatching { bestUniswapQuote(cfg, from, to, raw) }
        val v2cfg = uniswapV2
        if (v2cfg == null) {
            // No v2 configured: behave exactly as v3-only (a missing pool surfaces v3's own error message).
            val best = v3.getOrThrow()
            val needsApproval = from.id != null && allowance(from.id, userAddress, cfg.router) < raw
            return@withContext SwapQuote(chain, from, to, raw, best.second, UNISWAP_SLIPPAGE_BPS, needsApproval, null, VENUE_V3)
        }
        val v2 = runCatching { bestV2Quote(v2cfg, from, to, raw) }
        val v3out = v3.getOrNull()?.second
        val v2out = v2.getOrNull()?.second
        val useV2 = UniswapVenue.preferV2(v3out, v2out) ?: throw IllegalStateException(
            "No Uniswap v3 or v2 pool with liquidity for this pair on $networkName. " +
                "Pick another pair, or create a pool at app.uniswap.org."
        )
        val router = if (useV2) v2cfg.router else cfg.router
        val needsApproval = from.id != null && allowance(from.id, userAddress, router) < raw
        SwapQuote(
            chain, from, to, raw, (if (useV2) v2out else v3out)!!, UNISWAP_SLIPPAGE_BPS, needsApproval, null,
            if (useV2) VENUE_V2 else VENUE_V3
        )
    }

    private suspend fun executeUniswap(seed: ByteArray, quote: SwapQuote): SwapResult = withContext(Dispatchers.IO) {
        val cfg = uniswap ?: return@withContext executeV2Only(seed, quote)
        val creds = credentials(seed)
        val user = creds.address
        val txManager = RawTransactionManager(web3, creds, chainId)
        val from = quote.from
        val to = quote.to
        val amount = quote.amountInRaw

        if (isWrap(cfg, from, to)) {
            return@withContext SwapResult(emptyList(), sendCall(txManager, user, cfg.weth, amount, UniswapV3Abi.wethDeposit()))
        }
        if (isUnwrap(cfg, from, to)) {
            return@withContext SwapResult(
                emptyList(), sendCall(txManager, user, cfg.weth, BigInteger.ZERO, UniswapV3Abi.wethWithdraw(amount))
            )
        }

        if (quote.venue == VENUE_V2) {
            return@withContext executeUniswapV2(txManager, user, quote)
        }

        // Fresh on-chain quote; refuse if the price moved against the user since they confirmed.
        val (fee, out) = bestUniswapQuote(cfg, from, to, amount)
        val floor = quote.expectedOutRaw.multiply(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
        check(out >= floor) { "The price moved by more than 1%. Please request a new quote." }

        // ERC-20 source: approve exactly this amount to the router (never unlimited).
        val approvals = ArrayList<String>()
        val srcToken = from.id
        if (srcToken != null) {
            val current = allowance(srcToken, user, cfg.router)
            if (current < amount) {
                if (current.signum() > 0) approvals.add(sendApproval(txManager, user, srcToken, cfg.router, BigInteger.ZERO))
                approvals.add(sendApproval(txManager, user, srcToken, cfg.router, amount))
            }
        }

        val minOut = SwapGuard.minOut(out, quote.slippageBps)
        val tokenIn = srcToken ?: cfg.weth   // native in: the router wraps the attached ETH
        val tokenOut = to.id ?: cfg.weth
        val data = if (to.id == null) {
            // Native out: receive WETH inside the router, then unwrap it straight to the user.
            UniswapV3Abi.multicall(
                listOf(
                    UniswapV3Abi.exactInputSingle(tokenIn, tokenOut, fee, UniswapV3Abi.ADDRESS_THIS, amount, minOut),
                    UniswapV3Abi.unwrapWeth9(minOut, user)
                )
            )
        } else {
            UniswapV3Abi.exactInputSingle(tokenIn, tokenOut, fee, user, amount, minOut)
        }
        val value = if (srcToken == null) amount else BigInteger.ZERO
        SwapResult(approvals, sendCall(txManager, user, cfg.router, value, data))
    }

    // ---- networks that have a v2 router only (BNB Chain testnet: PancakeSwap v2) ----

    private fun quoteV2Only(user: String, from: SwapAsset, to: SwapAsset, amount: BigDecimal): SwapQuote {
        val v2 = uniswapV2 ?: throw UnsupportedOperationException("Swaps are not available on ${chain.label} $networkName")
        require(SwapGuard.tokenKey(from) != SwapGuard.tokenKey(to)) { "Choose two different assets" }
        val raw = rawAmount(amount, from.decimals)
        val weth = v2Weth // read from the router itself
        // Native coin <-> its wrapped form is a 1:1 deposit/withdraw on the wrapped-coin contract: no pool, no slippage.
        if ((from.id == null && to.id.equals(weth, ignoreCase = true)) || (to.id == null && from.id.equals(weth, ignoreCase = true))) {
            return SwapQuote(chain, from, to, raw, raw, 0, false, null)
        }
        val (_, out) = bestV2Quote(v2, from, to, raw)
        val needsApproval = from.id != null && allowance(from.id, user, v2.router) < raw
        return SwapQuote(chain, from, to, raw, out, UNISWAP_SLIPPAGE_BPS, needsApproval, null, v2.name)
    }

    private fun executeV2Only(seed: ByteArray, quote: SwapQuote): SwapResult {
        val v2 = uniswapV2 ?: throw UnsupportedOperationException("Swaps are not available on ${chain.label} $networkName")
        val creds = credentials(seed)
        val user = creds.address
        val txManager = RawTransactionManager(web3, creds, chainId)
        val weth = v2Weth
        val amount = quote.amountInRaw
        if (quote.from.id == null && quote.to.id.equals(weth, ignoreCase = true)) {
            return SwapResult(emptyList(), sendCall(txManager, user, weth, amount, UniswapV3Abi.wethDeposit()))
        }
        if (quote.to.id == null && quote.from.id.equals(weth, ignoreCase = true)) {
            return SwapResult(emptyList(), sendCall(txManager, user, weth, BigInteger.ZERO, UniswapV3Abi.wethWithdraw(amount)))
        }
        check(v2.name == quote.venue) { "Quote is for another venue" }
        return executeUniswapV2(txManager, user, quote)
    }

    /** The router's own WETH (v2 and v3 deployments on a testnet do not share one). Re-read if a lookup failed. */
    private val v2Weth: String by lazy {
        val router = uniswapV2?.router ?: throw UnsupportedOperationException("Uniswap v2 is not available on ${chain.label} $networkName")
        val res = web3.ethCall(
            Transaction.createEthCallTransaction(ZERO_ADDRESS, router, UniswapV2Abi.wethCall()), DefaultBlockParameterName.LATEST
        ).send()
        check(!res.hasError()) { "Could not read WETH from the Uniswap v2 router" }
        UniswapV2Abi.addressFromWord(res.value) ?: throw IllegalStateException("The Uniswap v2 router returned an invalid WETH address")
    }

    /** Best output over the direct pair and a hop through WETH. Returns (path, amountOut). */
    private fun bestV2Quote(v2: UniswapV2Config, from: SwapAsset, to: SwapAsset, raw: BigInteger): Pair<List<String>, BigInteger> {
        val weth = v2Weth
        val tokenIn = from.id ?: weth
        val tokenOut = to.id ?: weth
        check(!tokenIn.equals(tokenOut, ignoreCase = true)) { "Choose two different assets" }
        var best: Pair<List<String>, BigInteger>? = null
        for (path in UniswapV2Abi.candidatePaths(tokenIn, tokenOut, weth)) {
            val out = runCatching {
                val tx = Transaction.createEthCallTransaction(ZERO_ADDRESS, v2.router, UniswapV2Abi.getAmountsOut(raw, path))
                val res = web3.ethCall(tx, DefaultBlockParameterName.LATEST).send()
                if (res.hasError()) null else UniswapV2Abi.lastAmount(res.value, path.size)
            }.getOrNull() ?: continue // a missing pair reverts
            if (out.signum() > 0 && (best == null || out > best.second)) best = path to out
        }
        return best ?: throw IllegalStateException("No Uniswap v2 pool with liquidity for this pair on $networkName")
    }

    private fun executeUniswapV2(txManager: RawTransactionManager, user: String, quote: SwapQuote): SwapResult {
        val v2 = uniswapV2 ?: throw UnsupportedOperationException("Uniswap v2 is not available on ${chain.label} $networkName")
        val from = quote.from
        val to = quote.to
        val amount = quote.amountInRaw

        // Fresh on-chain quote; refuse if the price moved against the user since they confirmed.
        val (path, out) = bestV2Quote(v2, from, to, amount)
        val floor = quote.expectedOutRaw.multiply(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
        check(out >= floor) { "The price moved by more than 1%. Please request a new quote." }

        // ERC-20 source: approve exactly this amount to the v2 router (never unlimited).
        val approvals = ArrayList<String>()
        val srcToken = from.id
        if (srcToken != null) {
            val current = allowance(srcToken, user, v2.router)
            if (current < amount) {
                if (current.signum() > 0) approvals.add(sendApproval(txManager, user, srcToken, v2.router, BigInteger.ZERO))
                approvals.add(sendApproval(txManager, user, srcToken, v2.router, amount))
            }
        }

        val minOut = SwapGuard.minOut(out, quote.slippageBps)
        val deadline = nowSeconds() + UniswapV2Abi.DEADLINE_SECONDS
        val data = when {
            srcToken == null -> UniswapV2Abi.swapExactEthForTokens(minOut, path, user, deadline)
            to.id == null -> UniswapV2Abi.swapExactTokensForEth(amount, minOut, path, user, deadline)
            else -> UniswapV2Abi.swapExactTokensForTokens(amount, minOut, path, user, deadline)
        }
        val value = if (srcToken == null) amount else BigInteger.ZERO
        return SwapResult(approvals, sendCall(txManager, user, v2.router, value, data))
    }

    /** Best output over the fee tiers that have a pool with liquidity. Returns (fee tier, amountOut). */
    private fun bestUniswapQuote(cfg: UniswapV3Config, from: SwapAsset, to: SwapAsset, raw: BigInteger): Pair<Int, BigInteger> {
        val tokenIn = from.id ?: cfg.weth
        val tokenOut = to.id ?: cfg.weth
        var best: Pair<Int, BigInteger>? = null
        for (fee in UniswapV3Abi.FEE_TIERS) {
            val out = runCatching {
                val tx = Transaction.createEthCallTransaction(
                    ZERO_ADDRESS, cfg.quoter, UniswapV3Abi.quoteExactInputSingle(tokenIn, tokenOut, raw, fee)
                )
                val res = web3.ethCall(tx, DefaultBlockParameterName.LATEST).send()
                if (res.hasError()) null else UniswapV3Abi.firstWord(res.value)
            }.getOrNull() ?: continue // no pool at this tier reverts
            if (out.signum() > 0 && (best == null || out > best.second)) best = fee to out
        }
        return best ?: throw IllegalStateException(
            "No Uniswap v3 pool with liquidity for this pair on $networkName. " +
                "Pick another pair, or create a pool at app.uniswap.org."
        )
    }

    private fun sendCall(
        txManager: RawTransactionManager, from: String, to: String, value: BigInteger, data: String
    ): String {
        val gas = gasForCall(from, to, value, data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = txManager.sendTransaction(gasPrice, gas, to, data, value)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        return res.transactionHash
    }

    private fun ensurePriceHeld(quote: SwapQuote, route: ParaSwapApi.Route) {
        val floor = quote.expectedOutRaw.multiply(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
        check(route.destAmount >= floor) { "The price moved by more than 1%. Please request a new quote." }
    }

    // ---- CoW limit orders (Ethereum, Arbitrum) ----

    private fun cowSign(creds: Credentials, digest: ByteArray): String {
        val s = org.web3j.crypto.Sign.signMessage(digest, creds.ecKeyPair, false)
        return org.web3j.utils.Numeric.toHexString(s.r + s.s + s.v)
    }

    /** [openSell] is what earlier open orders may still take of the same token, so their approval is kept. */
    suspend fun cowPlace(seed: ByteArray, sellToken: String, buyToken: String, sellAmount: BigInteger, buyAmount: BigInteger,
                         validTo: Long, buy: Boolean, openSell: BigInteger): String = withContext(Dispatchers.IO) {
        val api = Cow.api(chain)?.takeIf { !isTestnet } ?: throw IllegalStateException("CoW orders are on Ethereum and Arbitrum mainnet only")
        require(sellAmount.signum() > 0 && buyAmount.signum() > 0)
        val creds = credentials(seed)
        check(polRead(sellToken, "balanceOf", Address(creds.address)) >= sellAmount) { "Not enough balance for this order" }
        // the domain we sign for must be the one the settlement contract itself reports
        val call = FunctionEncoder.encode(Function("domainSeparator", emptyList<Type<*>>(), emptyList<TypeReference<*>>()))
        check(ethCallRaw(Cow.SETTLEMENT, call).equals(org.web3j.utils.Numeric.toHexString(Cow.domainSeparator(chainId)), true)) { "CoW contract check failed" }
        val needed = sellAmount + openSell
        if (allowance(sellToken, creds.address, Cow.RELAYER) < needed) {
            sendApproval(RawTransactionManager(web3, creds, chainId), creds.address, sellToken, Cow.RELAYER, needed)
        }
        val order = Cow.Order(sellToken, buyToken, creds.address, sellAmount, buyAmount, validTo, buy)
        val digest = Cow.digest(chainId, order)
        val body = org.json.JSONObject()
            .put("sellToken", sellToken).put("buyToken", buyToken).put("receiver", creds.address)
            .put("sellAmount", sellAmount.toString()).put("buyAmount", buyAmount.toString()).put("validTo", validTo)
            .put("appData", Cow.APP_DATA).put("appDataHash", org.web3j.utils.Numeric.toHexString(org.web3j.crypto.Hash.sha3(Cow.APP_DATA.toByteArray())))
            .put("feeAmount", "0").put("kind", order.kind).put("partiallyFillable", false)
            .put("sellTokenBalance", "erc20").put("buyTokenBalance", "erc20")
            .put("signingScheme", "eip712").put("signature", cowSign(creds, digest)).put("from", creds.address)
        val reply = Http.postJson("$api/orders", body.toString()).trim().trim('"')
        val expected = Cow.uid(digest, creds.address, validTo)
        check(reply.equals(expected, true)) { "CoW answered with a different order id: $reply. Check explorer.cow.fi." }
        expected
    }

    suspend fun cowStatus(uid: String): String = withContext(Dispatchers.IO) {
        org.json.JSONObject(Http.get("${Cow.api(chain)}/orders/$uid")).getString("status")
    }

    suspend fun cowCancel(seed: ByteArray, uid: String): Unit = withContext(Dispatchers.IO) {
        val signature = cowSign(credentials(seed), Cow.cancelDigest(chainId, uid))
        Http.deleteJson("${Cow.api(chain)}/orders",
            org.json.JSONObject().put("orderUids", org.json.JSONArray().put(uid)).put("signature", signature).put("signingScheme", "eip712").toString())
        Unit
    }

    // ---- Curve 3pool (Ethereum) ----

    suspend fun curveInfo(user: String, coin: Int): CurveInfo = withContext(Dispatchers.IO) {
        check(chain == Chain.ETH && !isTestnet) { "Curve is on Ethereum mainnet only" }
        val lp = polRead(Curve3Pool.LP, "balanceOf", Address(user))
        val value = lp * polRead(Curve3Pool.POOL, "get_virtual_price") / BigInteger.TEN.pow(18)
        CurveInfo(coin, polRead(Curve3Pool.COINS[coin].second, "balanceOf", Address(user)), lp, value)
    }

    /** Deposit: [amount] is in the coin. Withdraw: [amount] is pool tokens, paid out in the coin. */
    suspend fun curveExecute(seed: ByteArray, coin: Int, amount: BigInteger, deposit: Boolean): String = withContext(Dispatchers.IO) {
        check(chain == Chain.ETH && !isTestnet) { "Curve is on Ethereum mainnet only" }
        require(amount.signum() > 0)
        val creds = credentials(seed)
        val token = Curve3Pool.COINS[coin].second
        val manager = RawTransactionManager(web3, creds, chainId)
        fun amounts() = org.web3j.abi.datatypes.generated.StaticArray3(
            Uint256::class.java, List(3) { Uint256(if (it == coin) amount else BigInteger.ZERO) })
        val data = if (deposit) {
            check(polRead(token, "balanceOf", Address(creds.address)) >= amount) { "Not enough balance" }
            val approved = allowance(token, creds.address, Curve3Pool.POOL)
            if (approved < amount) {
                if (approved.signum() > 0) sendApproval(manager, creds.address, token, Curve3Pool.POOL, BigInteger.ZERO) // USDT needs this
                sendApproval(manager, creds.address, token, Curve3Pool.POOL, amount)
            }
            val min = Curve3Pool.minimum(polRead(Curve3Pool.POOL, "calc_token_amount", amounts(), org.web3j.abi.datatypes.Bool(true)))
            check(min.signum() > 0) { "Amount too small" }
            FunctionEncoder.encode(Function("add_liquidity", listOf<Type<*>>(amounts(), Uint256(min)), emptyList<TypeReference<*>>()))
        } else {
            val index = org.web3j.abi.datatypes.generated.Int128(coin.toLong())
            val min = Curve3Pool.minimum(polRead(Curve3Pool.POOL, "calc_withdraw_one_coin", Uint256(amount), index))
            check(min.signum() > 0) { "Amount too small" }
            FunctionEncoder.encode(Function("remove_liquidity_one_coin", listOf<Type<*>>(Uint256(amount), index, Uint256(min)), emptyList<TypeReference<*>>()))
        }
        val gas = gasForCall(creds.address, Curve3Pool.POOL, BigInteger.ZERO, data)
        val res = manager.sendTransaction(web3.ethGasPrice().send().gasPrice, gas, Curve3Pool.POOL, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    // ---- Aave Earn (Base, Arbitrum) ----

    private class AaveReserve(val pool: String, val token: String, val aToken: String, val apr: Double)

    /** Reads the reserve from the pinned pool and cross-checks the receipt token against it. */
    private fun aaveReserve(token: String): AaveReserve {
        val pool = AaveEarn.POOLS[chain]?.takeIf { !isTestnet } ?: throw IllegalStateException("Aave Earn is not available on this network")
        val data = FunctionEncoder.encode(Function("getReserveData", listOf<Type<*>>(Address(token)), emptyList<TypeReference<*>>()))
        val hex = ethCallRaw(pool, data).removePrefix("0x")
        check(hex.length >= 9 * 64) { "Aave did not return the market" }
        fun word(i: Int) = hex.substring(i * 64, (i + 1) * 64)
        val aToken = "0x" + word(8).takeLast(40)
        check(aToken.drop(2).any { it != '0' }) { "This token is not listed on Aave here" }
        fun addressOf(name: String): String {
            val fn = Function(name, emptyList<Type<*>>(), listOf<TypeReference<*>>(TypeReference.create(Address::class.java)))
            return callContract(aToken, fn).firstOrNull()?.value as? String ?: ""
        }
        check(addressOf("UNDERLYING_ASSET_ADDRESS").equals(token, true) && addressOf("POOL").equals(pool, true)) { "Aave market check failed" }
        return AaveReserve(pool, token, aToken, word(2).toBigInteger(16).toDouble() / 1e25) // ray to percent
    }

    suspend fun aaveInfo(user: String, symbol: String, token: String, decimals: Int): AaveInfo = withContext(Dispatchers.IO) {
        val r = aaveReserve(token)
        AaveInfo(symbol, polRead(token, "balanceOf", Address(user)), polRead(r.aToken, "balanceOf", Address(user)), r.apr, decimals)
    }

    suspend fun aaveExecute(seed: ByteArray, token: String, amount: BigInteger, supply: Boolean): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val r = aaveReserve(token)
        val manager = RawTransactionManager(web3, creds, chainId)
        val data = if (supply) {
            check(polRead(token, "balanceOf", Address(creds.address)) >= amount) { "Not enough balance" }
            val approved = allowance(token, creds.address, r.pool)
            if (approved < amount) {
                // USDT on Ethereum refuses to change a non-zero allowance directly
                if (approved.signum() > 0) sendApproval(manager, creds.address, token, r.pool, BigInteger.ZERO)
                sendApproval(manager, creds.address, token, r.pool, amount)
            }
            FunctionEncoder.encode(Function("supply", listOf<Type<*>>(Address(token), Uint256(amount), Address(creds.address), org.web3j.abi.datatypes.generated.Uint16(0L)), emptyList<TypeReference<*>>()))
        } else {
            // the maximum value means everything, including interest earned since the screen was loaded
            val all = amount >= polRead(r.aToken, "balanceOf", Address(creds.address))
            val wanted = if (all) BigInteger.ONE.shiftLeft(256) - BigInteger.ONE else amount
            FunctionEncoder.encode(Function("withdraw", listOf<Type<*>>(Address(token), Uint256(wanted), Address(creds.address)), emptyList<TypeReference<*>>()))
        }
        val gas = gasForCall(creds.address, r.pool, BigInteger.ZERO, data)
        val res = manager.sendTransaction(web3.ethGasPrice().send().gasPrice, gas, r.pool, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    // ---- BNB native delegation ----

    /** The validator's credit contract as StakeHub reports it; zero means the address is not a validator. */
    private fun bnbCredit(operator: String): String {
        check(chain == Chain.BNB && !isTestnet) { "BNB staking is on BNB Chain mainnet only" }
        val fn = Function("getValidatorCreditContract", listOf<Type<*>>(Address(operator)), listOf<TypeReference<*>>(TypeReference.create(Address::class.java)))
        val credit = callContract(BnbStaking.STAKE_HUB, fn).firstOrNull()?.value as? String
        check(credit != null && credit.drop(2).any { it != '0' }) { "That is not a validator operator address" }
        return credit
    }

    suspend fun bnbValidators(): List<ValidatorChoice> = withContext(Dispatchers.IO) {
        check(chain == Chain.BNB && !isTestnet) { "BNB staking is on BNB Chain mainnet only" }
        val addresses = object : TypeReference<org.web3j.abi.datatypes.DynamicArray<Address>>() {}
        val list = Function(
            "getValidators", listOf<Type<*>>(Uint256(BigInteger.ZERO), Uint256(BigInteger.valueOf(100))),
            listOf<TypeReference<*>>(addresses, object : TypeReference<org.web3j.abi.datatypes.DynamicArray<Address>>() {}, TypeReference.create(Uint256::class.java))
        )
        val operators = (callContract(BnbStaking.STAKE_HUB, list).first().value as List<*>).map { (it as Address).value }
        val yesterday = Uint256(BigInteger.valueOf(System.currentTimeMillis() / 86_400_000L - 1))
        operators.chunked(6).flatMap { group -> coroutineScope { group.map { op -> async {
            runCatching {
                val reward = polRead(BnbStaking.STAKE_HUB, "getValidatorRewardRecord", Address(op), yesterday)
                val pooled = polRead(BnbStaking.STAKE_HUB, "getValidatorTotalPooledBNBRecord", Address(op), yesterday)
                val apy = bnbApy(reward.toDouble(), pooled.toDouble())
                val name = runCatching { bnbMoniker(op) }.getOrDefault(op)
                ValidatorChoice(op, name, "APY about %.2f%% · %.0f BNB staked".format(apy, pooled.toDouble() / 1e18), apy)
            }.getOrNull()
        } }.awaitAll() } }.filterNotNull().sortedByDescending { it.rank }
    }

    /** First string of the Description struct returned by getValidatorDescription. */
    private fun bnbMoniker(operator: String): String {
        val data = FunctionEncoder.encode(Function("getValidatorDescription", listOf<Type<*>>(Address(operator)), emptyList<TypeReference<*>>()))
        val hex = ethCallRaw(BnbStaking.STAKE_HUB, data).removePrefix("0x")
        fun word(at: Int) = hex.substring(at * 2, at * 2 + 64).toBigInteger(16).toInt()
        val tuple = word(0)
        val text = tuple + word(tuple)
        val length = word(text).coerceAtMost(64)
        val bytes = ByteArray(length) { hex.substring((text + 32 + it) * 2, (text + 34 + it) * 2).toInt(16).toByte() }
        return String(bytes, Charsets.UTF_8).filter { !it.isISOControl() }.ifBlank { operator }
    }

    suspend fun bnbInfo(user: String, operator: String): BnbInfo = withContext(Dispatchers.IO) {
        val credit = bnbCredit(operator)
        BnbInfo(
            operator,
            web3.ethGetBalance(user, DefaultBlockParameterName.LATEST).send().balance,
            polRead(credit, "getPooledBNB", Address(user)),
            polRead(credit, "claimableUnbondRequest", Address(user)),
            polRead(BnbStaking.STAKE_HUB, "minDelegationBNBChange"),
            runCatching {
                val day = Uint256(BigInteger.valueOf(System.currentTimeMillis() / 86_400_000L - 1))
                bnbApy(
                    polRead(BnbStaking.STAKE_HUB, "getValidatorRewardRecord", Address(operator), day).toDouble(),
                    polRead(BnbStaking.STAKE_HUB, "getValidatorTotalPooledBNBRecord", Address(operator), day).toDouble()
                )
            }.getOrNull()
        )
    }

    suspend fun bnbExecute(seed: ByteArray, operator: String, action: BnbAction): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val credit = bnbCredit(operator)
        fun call(name: String, vararg args: Type<*>) = FunctionEncoder.encode(Function(name, args.toList(), emptyList<TypeReference<*>>()))
        var value = BigInteger.ZERO
        val data = when (action) {
            is BnbAction.Delegate -> {
                val min = polRead(BnbStaking.STAKE_HUB, "minDelegationBNBChange")
                check(action.wei >= min) { "The minimum stake is ${java.math.BigDecimal(min, 18).stripTrailingZeros().toPlainString()} BNB" }
                value = action.wei
                call("delegate", Address(operator), Bool(false))
            }
            is BnbAction.Undelegate -> {
                // undelegate takes shares; asking for the whole stake uses every share so no dust is left
                val all = polRead(credit, "getPooledBNB", Address(creds.address))
                val shares = if (action.wei >= all) polRead(credit, "balanceOf", Address(creds.address))
                    else polRead(credit, "getSharesByPooledBNB", Uint256(action.wei))
                call("undelegate", Address(operator), Uint256(shares))
            }
            BnbAction.Claim -> call("claim", Address(operator), Uint256(BigInteger.ZERO)) // 0 = all that are ready
        }
        val gas = gasForCall(creds.address, BnbStaking.STAKE_HUB, value, data) // fails here if the contract would refuse
        val res = RawTransactionManager(web3, creds, chainId)
            .sendTransaction(web3.ethGasPrice().send().gasPrice, gas, BnbStaking.STAKE_HUB, data, value)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    // ---- POL delegation (Ethereum mainnet) ----

    private fun polRead(contract: String, name: String, vararg args: Type<*>): BigInteger {
        val fn = Function(name, args.toList(), listOf<TypeReference<*>>(TypeReference.create(Uint256::class.java)))
        return callContract(contract, fn).firstOrNull()?.value as? BigInteger ?: throw IllegalStateException("$name returned nothing")
    }

    /** The validator's share contract, from the pinned StakeManager, cross-checked against the contract's own id. */
    private fun polShare(validator: BigInteger): String {
        check(chain == Chain.ETH && !isTestnet) { "POL staking is on Ethereum mainnet only" }
        val fn = Function("getValidatorContract", listOf<Type<*>>(Uint256(validator)), listOf<TypeReference<*>>(TypeReference.create(Address::class.java)))
        val share = callContract(PolStaking.STAKE_MANAGER, fn).firstOrNull()?.value as? String
        check(share != null && share.drop(2).any { it != '0' }) { "No delegation contract for validator $validator" }
        check(polRead(share, "validatorId") == validator) { "Validator contract does not match the id" }
        return share
    }

    suspend fun polInfo(user: String, validator: BigInteger): PolInfo = withContext(Dispatchers.IO) {
        val share = polShare(validator)
        PolInfo(
            validator,
            polRead(PolStaking.POL_TOKEN, "balanceOf", Address(user)),
            polRead(share, "getTotalStake", Address(user)),
            polRead(share, "getLiquidRewards", Address(user)),
            polRead(share, "unbondNonces", Address(user))
        )
    }

    suspend fun polExecute(seed: ByteArray, validator: BigInteger, action: PolAction): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val share = polShare(validator)
        val manager = RawTransactionManager(web3, creds, chainId)
        fun call(name: String, vararg args: BigInteger) =
            FunctionEncoder.encode(Function(name, args.map { Uint256(it) }, emptyList<TypeReference<*>>()))
        val data = when (action) {
            is PolAction.Stake -> {
                check(polRead(PolStaking.POL_TOKEN, "balanceOf", Address(creds.address)) >= action.wei) { "Not enough POL on Ethereum" }
                if (allowance(PolStaking.POL_TOKEN, creds.address, PolStaking.STAKE_MANAGER) < action.wei) {
                    sendApproval(manager, creds.address, PolStaking.POL_TOKEN, PolStaking.STAKE_MANAGER, action.wei)
                }
                call("buyVoucherPOL", action.wei, BigInteger.ZERO)
            }
            // the POL amount is fixed; the share limit is open because only a slashing would change the rate against you
            is PolAction.Unstake -> call("sellVoucher_newPOL", action.wei, BigInteger.ONE.shiftLeft(256) - BigInteger.ONE)
            is PolAction.Claim -> call("unstakeClaimTokens_newPOL", action.nonce)
            PolAction.Rewards -> call("withdrawRewardsPOL")
        }
        val gas = gasForCall(creds.address, share, BigInteger.ZERO, data) // fails here if the contract would refuse
        val res = manager.sendTransaction(web3.ethGasPrice().send().gasPrice, gas, share, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    private fun allowance(token: String, owner: String, spender: String): BigInteger {
        val fn = Function(
            "allowance",
            listOf<Type<*>>(Address(owner), Address(spender)),
            listOf<TypeReference<*>>(TypeReference.create(Uint256::class.java))
        )
        return callContract(token, fn).firstOrNull()?.value as? BigInteger
            ?: throw IllegalStateException("allowance returned nothing")
    }

    private fun sendApproval(
        txManager: RawTransactionManager, from: String, token: String, spender: String, amount: BigInteger
    ): String {
        val data = Erc20.approveData(spender, amount)
        val gas = gasForCall(from, token, BigInteger.ZERO, data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val res = txManager.sendTransaction(gasPrice, gas, token, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        waitForReceipt(res.transactionHash)
        return res.transactionHash
    }

    private fun waitForReceipt(hash: String) {
        repeat(50) { // about 2.5 minutes
            val receipt = web3.ethGetTransactionReceipt(hash).send().transactionReceipt
            if (receipt.isPresent) {
                check(receipt.get().isStatusOK) { "The approval transaction failed" }
                return
            }
            Thread.sleep(3_000)
        }
        throw IllegalStateException("The approval is still pending. Check the explorer, then try the swap again.")
    }

    /** Gas for an arbitrary call, with a 30% buffer (swap gas varies with the route). Fails early on revert. */
    private fun gasForCall(from: String, to: String, value: BigInteger, data: String): BigInteger {
        val tx = Transaction.createFunctionCallTransaction(from, null, null, null, to, value, data)
        val res = web3.ethEstimateGas(tx).send()
        if (res.hasError()) throw IllegalStateException("Transaction would fail: ${res.error.message}")
        return res.amountUsed.multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN)
    }

    private fun rawAmount(amount: BigDecimal, decimals: Int): BigInteger = try {
        amount.movePointRight(decimals).toBigIntegerExact()
    } catch (e: ArithmeticException) {
        throw IllegalArgumentException("At most $decimals decimal places are allowed")
    }

    // ---- sending ERC-20 ----

    override suspend fun estimateTokenFee(
        address: String, token: TokenBalance, to: String, amount: BigDecimal
    ): BigDecimal? = withContext(Dispatchers.IO) {
        val data = transferData(to, token, amount)
        val gas = gasForTransfer(address, token.id, data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        Convert.fromWei(BigDecimal(gas.multiply(gasPrice)), Convert.Unit.ETHER)
    }

    override suspend fun sendToken(
        seed: ByteArray, token: TokenBalance, to: String, amount: BigDecimal
    ): String = withContext(Dispatchers.IO) {
        val creds = credentials(seed)
        val data = transferData(to, token, amount)
        val gas = gasForTransfer(creds.address, token.id, data)
        val gasPrice = web3.ethGasPrice().send().gasPrice
        val txManager = RawTransactionManager(web3, creds, chainId)
        val res = txManager.sendTransaction(gasPrice, gas, token.id, data, BigInteger.ZERO)
        if (res.hasError()) throw IllegalStateException(res.error.message)
        res.transactionHash
    }

    private fun transferData(to: String, token: TokenBalance, amount: BigDecimal): String {
        require(WalletUtils.isValidAddress(to)) { "Invalid address" }
        require(!to.equals(token.id, ignoreCase = true)) {
            "Don't send tokens to the token's own contract address (they would be lost)"
        }
        val raw = try {
            amount.movePointRight(token.decimals).toBigIntegerExact()
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("${token.symbol} allows at most ${token.decimals} decimal places")
        }
        return Erc20.transferData(to, raw)
    }

    /** Gas estimate + 20% buffer. Fails early (with the node's reason) if the transfer would revert. */
    private fun gasForTransfer(from: String, token: String, data: String): BigInteger {
        val tx = Transaction.createFunctionCallTransaction(from, null, null, null, token, data)
        val res = web3.ethEstimateGas(tx).send()
        if (res.hasError()) throw IllegalStateException("Transfer would fail: ${res.error.message}")
        return res.amountUsed.multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN)
    }

    /**
     * Gas for a native transfer. Plain transfers return 21000 and are used as-is; anything higher
     * (Arbitrum includes the L1 data cost in gas, contract recipients need more) gets a 20% buffer.
     */
    private fun gasForNative(from: String, to: String, wei: BigInteger): BigInteger {
        val tx = Transaction.createEtherTransaction(from, null, null, null, to, wei)
        val res = web3.ethEstimateGas(tx).send()
        if (res.hasError()) throw IllegalStateException("Transfer would fail: ${res.error.message}")
        val g = res.amountUsed
        return if (g <= BigInteger.valueOf(21_000)) g else g.multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN)
    }

    // ---- sending native coin ----

    override suspend fun estimateFee(address: String, to: String, amount: BigDecimal): BigDecimal? =
        withContext(Dispatchers.IO) {
            val wei = Convert.toWei(amount, Convert.Unit.ETHER).toBigIntegerExact()
            val gas = gasForNative(address, to, wei)
            val gasPrice = web3.ethGasPrice().send().gasPrice
            Convert.fromWei(BigDecimal(gas.multiply(gasPrice)), Convert.Unit.ETHER)
        }

    override fun isValidAddress(address: String): Boolean = WalletUtils.isValidAddress(address)

    override suspend fun send(seed: ByteArray, to: String, amount: BigDecimal): String =
        withContext(Dispatchers.IO) {
            val creds = credentials(seed)
            val wei = Convert.toWei(amount, Convert.Unit.ETHER).toBigIntegerExact()
            val gasPrice = web3.ethGasPrice().send().gasPrice
            val txManager = RawTransactionManager(web3, creds, chainId)
            val gas = gasForNative(creds.address, to, wei)
            val res = txManager.sendTransaction(gasPrice, gas, to, "", wei)
            if (res.hasError()) throw IllegalStateException(res.error.message)
            res.transactionHash
        }

    companion object {
        private const val SWAP_SLIPPAGE_BPS = 50 // 0.5%
        private const val UNISWAP_SLIPPAGE_BPS = 100 // 1%: testnet pools are thin
        private const val VENUE_ZEROX = "0x"
        private const val VENUE_V3 = "Uniswap v3"
        private const val VENUE_V2 = "Uniswap v2"
        private const val ZERO_ADDRESS = "0x0000000000000000000000000000000000000000"

        private val DECIMALS_FN = Function(
            "decimals", emptyList<Type<*>>(),
            listOf<TypeReference<*>>(TypeReference.create(Uint8::class.java))
        )
        private val SYMBOL_FN = Function(
            "symbol", emptyList<Type<*>>(),
            listOf<TypeReference<*>>(TypeReference.create(Utf8String::class.java))
        )

        // Sepolia test tokens (double-check on a block explorer before relying on them)
        val SEPOLIA_TOKENS = listOf(
            TokenInfo("0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238", "USDC", 6),
            TokenInfo("0x779877A7B0D9E8603169DdbD7836e478b4624789", "LINK", 18),
            TokenInfo("0xfFf9976782d46CC05630D1f6eBAb18b2324d6B14", "WETH", 18)
        )

        // Ethereum mainnet. Verify each address on etherscan.io before trusting a balance.
        val MAINNET_TOKENS = listOf(
            TokenInfo("0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48", "USDC", 6),
            TokenInfo("0xdAC17F958D2ee523a2206206994597C13D831ec7", "USDT", 6),
            TokenInfo("0x514910771AF9Ca656af840dff83E8264EcF986CA", "LINK", 18),
            TokenInfo("0xC02aaA39b223FE8D0A0e5C4F27eAD9083C756Cc2", "WETH", 18),
            TokenInfo("0x6B175474E89094C44Da98b954EedeAC495271d0F", "DAI", 18),
            TokenInfo("0x2260FAC5E5542a773Aa44fBCfeDf7C193bc2C599", "WBTC", 8),
            TokenInfo("0x1f9840a85d5aF5bf1D1762F925BDADdC4201F984", "UNI", 18),
            TokenInfo("0x7Fc66500c84A76Ad7e9c93437bFc5Ac33E2DDaE9", "AAVE", 18)
        )
    }
}
