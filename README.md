# CryptoWallet (Android, Kotlin, Compose)

Non-custodial multi-chain wallet starter. One BIP-39 seed derives all accounts.
Testnets by default: Ethereum Sepolia, Bitcoin testnet, Solana devnet.

## Open and run
1. Android Studio (Koala or newer) -> Open -> select this folder. Accept the Gradle sync / wrapper prompt.
2. Run on a device or emulator with Android 11+ (API 30) and a screen lock or biometric set up (the Keystore key requires it).
3. Create a wallet, write down the 12 words, confirm 3 of them. Fund the addresses from faucets:
   - Sepolia ETH: any Sepolia faucet (e.g. Alchemy, Google Cloud Web3)
   - Bitcoin testnet: any testnet faucet
   - Solana devnet: `solana airdrop` or faucet.solana.com

## Mainnet (opt-in)
Home screen -> **Network** -> *Switch to mainnet...* (type MAINNET to confirm). Same seed, all three chains move together:
Ethereum mainnet (publicnode RPC, Blockscout history), Bitcoin mainnet (`bc1q...`, path `m/84'/0'/0'/0/0`, mempool.space), Solana mainnet-beta.
Safeguards built in:
- Warning screen with typed confirmation; red MAINNET banner on the home screen
- Per-transaction cap `AppConfig.MAINNET_TX_LIMIT_USD`: OFF in this build (infinity; it was $100 until 2026-12-19). Set a finite number to bring it back; with a cap, assets with no known price (custom tokens, CoinGecko down) cannot be sent on mainnet
- Fingerprint/PIN required again right before every mainnet signature
- Custom tokens are stored per network
Public RPC endpoints are rate-limited; for real use put your own provider keys in `AppContainer`.
Ethereum sends use legacy gas pricing (works, slightly less efficient than EIP-1559).
**Do not use real funds until the code has had an independent security review.**

## Tests
`gradle testDebugUnitTest` (also runs in GitHub Actions before every build; the HTML report is uploaded as an artifact).
They are plain JVM unit tests, no device or network needed:
- BIP-39 seeds (Trezor vectors, 12 and 24 words), mnemonic validation
- BIP-32 test vector 1, SLIP-0010 ed25519 test vector 1
- Addresses of the standard mnemonic: BIP-84 `bc1qcr8te...`, Ethereum `0x9858...da94`, Solana `HAgk14...pqk`
- Base58 (Bitcoin Core vectors), Bech32/Bech32m (BIP-173/350 valid + invalid), every Bitcoin address type and wrong-network rejection
- Bitcoin: the BIP-143 sighash and the exact RFC 6979 signature, a full signed 2-input transaction, coin selection invariants
- Solana: RFC 8032 Ed25519 vector, SOL transfer and SPL transfer (+ account creation) transactions, PDA derivation
- Swap guards: EVM calldata decoding (many reject cases), Solana transaction allow-list, parser, and simulation balance checks
- ERC-20 `transfer` calldata, EIP-55 checksum of every hard-coded token address, price-lookup rules
Expected values come from published specs or from `tools/verify` (an independent Python reference implementation).
**Passing tests do not make the wallet safe**: they cover encoding and signing, not the Android key storage, network code or UI.

## Swaps (EVM mainnets only)
**Swap** button on the native coin and on token rows. Quotes and transactions come from the ParaSwap API (keyless);
there is no aggregator liquidity on testnets, so swaps are disabled there.
Because the wallet signs calldata supplied by a third-party API, `SwapGuard` re-checks it locally and fails closed:
- the router must be the allow-listed Augustus V6.2 address and equal the one named in the quote
- the calldata is decoded: source/destination token, exact input amount and payout address (must be you) must match your request
- minimum output may not be below the quote by more than 1%; the price must not move more than 1% before signing
- ERC-20 approvals are for the exact amount only, to an allow-listed spender (a leftover non-zero allowance is reset first)
- the transaction is simulated (`eth_estimateGas`) before sending; the mainnet USD cap and fingerprint/PIN re-check apply
- swap targets are limited to the native coin and the curated token list
Not verified against the live API from the development environment: the first real swap should be a few dollars.
If ParaSwap changes its calldata format, swaps are rejected rather than signed.

## Swaps on Solana (mainnet, via Jupiter)
SOL <-> USDC / USDT, and any token you hold into those. Jupiter returns a complete transaction, so the checks are layered:
1. **Instruction allow-list** (`SolanaSwapGuard`): the fee payer must be you and the only signer; only the ComputeBudget, System (Transfer only),
   Token (SyncNative, CloseAccount back to you), Associated Token Account (for you) and Jupiter v6 programs may appear; priority fee is capped.
2. **Simulation** (`SolSimulationGuard`): the transaction is simulated and compared with your accounts beforehand. It must spend at most the
   swap amount (+ small fees), return at least the minimum, and leave every other balance, owner, delegate and open account untouched.
3. Then it is signed. The price must also not move more than 1% between the quote and signing.
Unlike the EVM side, the Jupiter response format was not verified against the live API from the development environment, and the keyless
endpoint (`lite-api.jup.ag`) may change or need an API key: set `jupiterBaseUrl` in `SolanaProvider`. Anything unexpected is rejected, never signed.

## Swaps on testnets (Uniswap v3)
ParaSwap and Jupiter have no testnet liquidity, so on Sepolia, Base Sepolia and Arbitrum Sepolia swaps go straight to the official
Uniswap v3 contracts (QuoterV2 for the price, SwapRouter02 to trade). The wallet builds the calldata itself, so there is no third-party
transaction to trust. It picks the best of the four fee tiers, approves the exact amount, and sets the minimum output from a fresh
on-chain quote (1% slippage).
- **ETH <-> WETH** is a plain wrap/unwrap on the WETH contract (always works, handy for testing the flow).
- **Uniswap v2 fallback (Sepolia only).** On Sepolia the wallet also asks the official Uniswap v2 router (UniswapV2Router02) for a price,
  trying the direct pair and a hop through WETH, and uses whichever of v3 or v2 gives the higher output (a tie goes to v3). The swap
  confirmation shows "Route: Uniswap v2/v3". Calldata is built by the wallet and checked against an independent encoder
  (`tools/verify/uniswap_v2_golden.py`); the router's WETH is read from the router itself, since v2 and v3 use different WETH
  contracts on Sepolia. Uniswap publishes no official v2 for Base Sepolia or Arbitrum Sepolia, so those stay v3-only.
  UniswapX is not supported on any testnet, and v4 is not implemented.
- Any other pair works only if somebody created a pool for it: otherwise you get "No Uniswap v3 or v2 pool with liquidity". Tokens you add
  with *Add token* appear in the swap list marked "(custom)". Create a pool at app.uniswap.org on the same testnet if you need one.
- Solana devnet has no swap support (no deployed aggregator liquidity). Bitcoin has no swaps.

## More swap tokens
Mainnet EVM lists now include DAI, WBTC, UNI, AAVE, BTCB, WBNB, LINK where each exists (EIP-55 checked in the tests). Solana adds JUP,
BONK, WIF, mSOL and JitoSOL; because a mistyped base58 mint still looks valid, every Solana mint is verified on-chain (exists, is a mint,
expected decimals) before a quote is requested. Tokens you add yourself can be swap targets but carry a warning.

### Update 2026-11-23: more origins, native ETH and BNB Chain
Quotes captured with `tools/capture_lifi_all.sh` showed the same LI.FI Diamond, fee contract and fee recipient on Ethereum, Base, Polygon, Arbitrum and
BNB Chain, so all five are now pinned as origins. **Native ETH** can be bridged between Ethereum, Base and Arbitrum (the guard checks the
transaction value equals the amount, the native fee step `0x0e8ae67f`, and that the Across deposit uses each network's WETH). **BNB Chain**
USDC/USDT (18 decimals there, 6 elsewhere) are bridged with explicit decimal conversion in the guard and the quote. Not enabled: Polygon's native
coin (no quote available), BNB's native coin (LI.FI routes it over a different bridge, Relay, which the guard does not accept), and swap-on-arrival
for native or BNB routes. Real captured quotes are test fixtures (`app/src/test/resources/lifi/`); `tools/verify/lifi_guard_check.py` is an independent
port of the rules and passes on the same files. The transactions themselves have never been broadcast by this wallet: first use a few dollars.

## Moving funds to another network (LI.FI, routed over Across; EVM mainnets)
**Swap screen -> "Move X to another network..."** bridges a token between Ethereum, Base, Arbitrum and Polygon (USDC, USDT, DAI, WBTC,
WETH, LINK where both chains list it). To change asset as well, use **Bridge, then swap on arrival** below, or bridge first and swap after.

**Why LI.FI:** Across deprecated the unauthenticated API this bridge was first written against and now needs a manually approved API key
that must stay server-side; it also has no testnet. LI.FI's REST API is keyless, and with `allowBridges=across` it routes over Across anyway.
(`proxy/` and `AcrossProxy.kt` are a finished, tested Across-v1 proxy and client that are not used by default: a fallback if you get a key.)

**What is checked before anything is signed.** The transaction comes from LI.FI (calldata the wallet did not write), so `LiFiGuard`
decodes it and refuses unless ALL of this holds, with the checks tested against a real captured response
(`tools/verify/lifi_fixture_arb_base_usdc.json`, decoded independently by `tools/verify/lifi_decode.py`):
- the target and approval spender are LI.FI's Diamond contract, pinned per chain (`LiFiPins`); the sender is you; no native value;
- the function is exactly `swapAndStartBridgeTokensViaAcrossV4`, with nothing before or after the expected data;
- receiver, token, destination chain and amounts match your request; no destination call, no referrer;
- the one extra step is LI.FI's fee collection: the known fee contract, a single known recipient, at most 1% of the amount, and
  `bridged amount = amount - fee` exactly (LI.FI's service fee is 0.25%);
- the Across deposit pays you (recipient and refund address), in the right tokens, with a sane output share and deadlines;
- you receive at least 95% of what you put in. Total cost = LI.FI 0.25% + Across fee (about 0.4% on a $2 test).
Also: exact-amount approval only, a fresh quote after the approval confirms, simulation before sending, the mainnet cap (currently off) and a
fingerprint/PIN prompt. Status comes from LI.FI `/v1/status` by deposit hash.

**Limits of this release.** Only Arbitrum as the origin chain is pinned: its fee-step contract and recipient were observed in a real
quote. For Ethereum, Base and Polygon capture a quote with `tools/capture_lifi.sh`, decode it, and add the addresses to `LiFiPins`
(until then those origins say "isn't enabled in this build yet"). Native ETH is not supported through LI.FI yet (needs a captured sample
too). The facet layout is pinned by its function selector; a different LI.FI facet or version is refused, not guessed at.
Unauthenticated LI.FI limit: 75 quotes per 2 hours per IP. Not run against live networks from the development environment, and
bridges are the riskiest operation in this app: use a small amount first. BNB Chain and Solana are not bridge targets.

### Relay testnet bridge (test ETH, Sepolia <-> Base Sepolia)
So the bridge and bridge-then-swap flows can be tried with worthless funds. **Switch to testnet, Swap on the Ethereum (Sepolia) or Base card,
tap "Move ETH to another network...".** Only ETH, and only between Sepolia and Base Sepolia (Relay's testnets support nothing else; Relay also
caps test transfers at about $1, so use roughly 0.0001 ETH). With "Then swap on arrival" the job card, arrival watcher and swap step work exactly
as on mainnet, with the swap done by the Uniswap testnet routes.

How it is checked (`RelayGuard`, tested against a real captured quote, `tools/verify/relay_fixture_sepolia_basesepolia_eth.json`): exactly one
`deposit` transaction step; the target is Relay's depository contract (pinned; it is the one Relay lists for both testnets); the function is
`depositNative(address,bytes32)` with you as depositor and the exact amount as value; the status link belongs to the quote; and Relay's own response
names you as sender and recipient with consistent amounts (fees up to 50% are accepted on testnet because fixed costs dominate tiny amounts: the real
quote was 11%). Progress is followed by Relay's `requestId` through `/intents/status/v3`.

**Why it is testnet-only:** in Relay's flow the deposit only carries the depositor and an opaque order id. Relay's server, not the transaction, decides where
the funds go, so unlike the LI.FI route the wallet cannot prove the recipient from calldata; it can only check what Relay claims. Fine for test ETH,
not for real money. The API is called keyless; Relay may start requiring a key on testnet too, in which case the app says so and `proxy/relay-worker.js`
(tested, not wired in) is the way to keep a key out of the APK. Not run against live networks from the development environment.

### CCIP testnet bridge (CCIP-BnM test token, Sepolia <-> BNB testnet)
Chainlink CCIP has an official Sepolia <-> BNB Chain testnet lane. **Switch to testnet, tap "Get test CCIP-BnM" on the Ethereum (Sepolia) or BNB card**
(it calls the token's public `drip(address)` faucet), wait for the balance to appear, then **Swap -> "Move CCIP-BnM to another network..."**.
You need a little ETH (Sepolia) or BNB (testnet) on the source chain for the CCIP fee and gas. Only CCIP-BnM moves: CCIP cannot bridge native coins.

How it works, and why it is safer than the Relay testnet route: the wallet calls Chainlink's on-chain Router directly (no API, no key) and builds the transaction
itself, so your address, the token and the amount are in calldata the wallet wrote. It reads the exact fee from the Router (`getFee`; the Router refuses an unsupported
token or lane there), refuses a zero or above-0.05 fee, approves the exact amount to the Router (never unlimited), re-reads the fee after the approval confirms and
refuses if it rose by more than 50%, then sends `ccipSend` with the fee as `msg.value` (a simulation runs first). Arrival is detected by the destination balance, as for
the other routes (CCIP jobs are tagged `ccip:<tx>` so no status API is consulted).

Verified against Chainlink's docs: router addresses and chain selectors for both chains, the CCIP-BnM addresses (matched to the official token directory and an
independent source), the `EVM2AnyMessage` field order, and the `GenericExtraArgsV2` tag (still accepted on CCIP 2.0 lanes). All four addresses pass EIP-55 and the function
selectors match their signatures. `tools/verify/ccip_golden.py` is an independent ABI encoder that produced the golden values in `CcipTest`; the test also cross-checks web3j's
own encoder. Not verified: delivery time, fee size, and anything on live networks. Bridge-then-swap with CCIP-BnM only works if a Uniswap pool exists for the pair on the
destination (unlikely for a faucet token), so expect "no pool" there; it is bridge-only in practice. Base Sepolia and Arbitrum Sepolia are not included yet (their
CCIP-BnM addresses are not verified).

### Bridge, then swap on arrival
On the bridge screen, pick **"Swap to X"** under the destination to move funds *and* change asset. It is two separately
authorised steps, because Across fills on the destination chain after the deposit and a swap cannot be part of that transaction:
1. **Bridge** (as above: caps, `LiFiGuard`, fingerprint/PIN). Before sending, the wallet checks you have gas on the destination
   chain (not needed when bridging native ETH to an ETH-gas chain), takes an indicative swap quote, and records your destination
   balances. Nothing is sent if any of that fails.
2. **Swap on arrival.** A job card appears on Home and the wallet polls LI.FI `/v1/status` plus your destination balance.
   Arrival = balance up by >= 99.9% of the quoted amount **and** LI.FI reports DONE/COMPLETED (or the status API is unreachable or does not know the transfer yet). When it lands
   you tap **Review swap**: a FRESH ParaSwap quote is taken from the real arrived amount (never more than quoted), `SwapGuard`
   checks the calldata as for any swap, the cap (currently off) would be re-applied, and you confirm with fingerprint/PIN again. A warning shows
   if the price is more than 3% worse than the preview.
Jobs are saved (non-secret: chains, amounts, deposit tx id) so a bridge in flight survives the app being closed. Polling only
runs while the app is unlocked; the wallet is locked in the background by design, so reopen it to resume. If the swap fails or you
cancel, the funds simply stay on the destination chain and **Review swap** can be tried again. Native-coin arrivals keep a small
reserve for the swap's network fee (0.006 ETH on Ethereum, 0.0002 on Base/Arbitrum, 0.05 POL on Polygon; a heuristic).
Only built-in (curated) tokens can be the target. Not verified against the live APIs.

## EVM networks
Ethereum, Base, Arbitrum, Polygon and BNB Chain, on mainnet and testnet. All share one address (`m/44'/60'/0'/0/0`)
but balances are per network: **a token sent on the wrong network is not visible on another one.** Each network has its own card,
custom-token list, fee estimate (via `eth_estimateGas`) and explorer links.
- History needs a Blockscout API: configured for Ethereum, Base, Arbitrum and Polygon mainnet (and Sepolia, Base/Arbitrum Sepolia).
  Not configured for Polygon Amoy and BNB testnet: the History screen says so. Pass a `historyApi` in `AppContainer` to enable it.
  **BNB Chain mainnet** has no keyless indexer (checked: Blockchair's chain list has no BNB/BSC). Its history uses an *optional* free
  NodeReal key that you paste in on the History screen. It is stored encrypted on the phone (Android Keystore, no fingerprint needed to
  read it), never in the repo or the APK, and it can only read public data. Without a key the screen explains how to add one and offers
  the block explorer link. Uses `nr_getTransactionByAddress`; **untested against the live service** (see `NodeRealHistoryTest`, whose
  responses are written from NodeReal's docs, not captured).
- Adding another EVM chain = one `evm(...)` line in `AppContainer` plus a `Chain` enum entry and a CoinGecko id in `CoinIds`.
- Gas uses legacy pricing (`eth_gasPrice`); fee shown for L2s excludes the small L1 data fee on Base.

## Litecoin and Tron
**Litecoin (LTC)**: native SegWit (`ltc1q...`, BIP-84 path `m/84'/2'/0'/0/0`; testnet `tltc1q...`, coin type 1). It reuses the Bitcoin
implementation (BIP-143 signing is identical): UTXOs, fee rate and broadcast come from the Litecoin Foundation's keyless
`litecoinspace.org` API (a mempool.space fork), explorer links go to the same site. Destinations may be `ltc1...`, `L...`, `M...`
and legacy `3...` addresses. MWEB (`ltcmweb1...`) addresses are rejected. Dust limit is 5460 sats.
Testnet coins: any Litecoin testnet faucet (e.g. tltc.bitaps.com).

**Tron (TRX) and USDT (TRC-20)**: address `T...` from path `m/44'/195'/0'/0/0` (same as TronLink/Ledger). Transactions are built and signed
locally (hand-written protobuf in `TronTx`); TronGrid (keyless) only supplies a block reference, balances, fee parameters and the broadcast.
The transaction id reported by the node must equal the locally computed one. Testnet is Nile (faucet: nileex.io), mainnet lists USDT only
(Circle stopped issuing USDC on Tron, so it is not listed). Only tokens from the built-in list are shown or sendable.
Things that differ from other chains and are included in the fee shown before you confirm:
- Sending TRX to an address that has never been used burns an extra ~1 TRX (account creation).
- A USDT transfer needs "energy". Without staked TRX the energy is burned from your TRX balance: several TRX, more if the recipient holds no USDT yet.
  You need TRX in the same wallet to send USDT. The fee estimate comes from a `triggerconstantcontract` simulation; `fee_limit` is the estimate + 25% (max 200 TRX).
- The mainnet cap (currently off) applies to the amount of TRX/USDT, not to the fee.
Not supported: staking/resources, TRC-10 tokens, custom TRC-20 tokens, swapping USDT-TRON.
Verified here: addresses (priv key 1 and the standard mnemonic), the protobuf bytes and txID against published TronGrid captures,
signing against an independent Python implementation. **Not run against live networks from the dev environment:** the first real use
should be a few dollars (or Nile/Litecoin testnet coins).

### Swaps and bridging for Litecoin and Tron (THORChain, mainnet only)
Neither chain is covered by LI.FI or ParaSwap, so LTC and TRX use THORChain (native swaps, no wrapped coins). On the LTC and TRX cards
tap **Swap**. From **LTC** you can go to BTC, ETH, Base ETH, BNB, TRX and SOL; from **BTC** to LTC, ETH, Base ETH, BNB, TRX and SOL; from **TRX** to LTC, BTC, ETH, Base ETH, BNB and SOL. **Solana is a destination only** (the wallet can't send FROM Solana through THORChain yet). THORChain pauses networks at times: on 2026-11-26 `inbound_addresses` showed BTC and Base halted, all others open. The app checks both ends before quoting and names a paused one. The output arrives as the
native coin at your own address on the destination network. **From ETH, Base and BNB Chain** (native coin, and built-in tokens such as USDC/USDT: the token is first approved to THORChain's router for exactly the swap amount, never unlimited, and the call is simulated before sending; a token with no THORChain pool is refused at the quote) you can swap to BTC, LTC and TRX: the wallet pays THORChain's router contract with
`depositWithExpiry(vault, 0x0, amount, memo, expiry)` and the native coin as the transaction value. The router address must be identical on at
least two nodes (same rule as the vault), the app checks that it has contract code on that network, and `eth_estimateGas` simulates the exact call
before anything is signed (it fails closed). Amounts for these swaps are limited to 8 decimal places (THORChain uses 1e8 units). Reported in 2026:
THORChain had halted BNB Chain trading, in which case the quote is refused. Not offered: swapping *tokens* (USDC, USDT...) from EVM chains
(handled: see below), USDT-TRON, Solana/Arbitrum/Polygon, and testnets (THORChain has no matching public testnet).
How it is made safe against a bad API (the vault address and memo decide where funds go):
- the memo (`=:ASSET:YOUR_ADDRESS:MIN_OUT`) is built in the app; the API's memo is only compared with ours;
- the inbound vault must be identical on at least two THORChain data sources, checked again right before signing. **Honest limit:** Nine Realms
  retired its public endpoints in April 2026, so the sources are now Liquify's public gateway (`gateway.liquify.com`) and the cosmos.directory proxy (EcoStake,
  `rest.cosmos.directory/thorchain`), two different operators; requests carry an `x-client-id` header. Probed from a phone on 2026-11-25: Liquify and cosmos.directory
  answered, Liquify's Midgard has no inbound path (404), the THORSwap hosts returned 403 and others did not resolve. The proxy forwards to several public upstreams from the
  Cosmos chain registry, so if one of them is Liquify the two are not fully independent; a lying source causes a disagreement and a refusal, never a send. Add more to
  `ThorApi.DEFAULT_SOURCES` if you find them. A refusal lists which source failed and why;
- refused: paused/halted chains, quotes close to expiry, amounts under the quote's minimum, fees over 30% of the swap. Between 5% and 30% the confirmation and the dry run show a **warning** and you decide: THORChain charges a roughly fixed payout fee (about the same for every destination), so small swaps pay a large share (measured on 2026-11-26 for LTC: 11% at 0.05 LTC, 5% at 0.1, 2% at 0.25);
- minimum output is 1% under the quote; if the price moves more, or the swap fails, THORChain refunds the input minus fees.
Litecoin: three outputs (vault, change, OP_RETURN memo, max 80 bytes). Tron: memo in `raw_data.data`; Tron burns an extra network
memo fee (read from the network, shown in the fee line).
**Dry run (no send):** in the swap confirmation, **Dry run** re-checks the vault with the nodes, expiry and fees, and shows the exact vault,
memo, minimum output and the transaction that would be built (Litecoin: inputs, change, OP_RETURN, miner fee; Tron: transfer, memo
field, network fee, balance check). It signs and sends nothing and needs no fingerprint/PIN. Use it first: it exercises the live THORChain API and
every guard at zero cost.
**Not run live from the dev environment.** The THORNode JSON shapes come from THORChain's docs; the Tron memo placement
(`raw_data.data`) follows how other wallets and THORChain's TRON client do it but was not confirmed against a live swap. Reported
during 2026: THORChain had paused some chains and had TRON vault-observation issues, so a route may be unavailable (the app then
refuses and sends nothing). A few dollars first, and check the refund path.

### Swapping on Tron itself (SunSwap V2, mainnet only)
On the TRX card (and the USDT row) tap **Swap**: TRX ↔ USDT through SunSwap V2, a Uniswap V2 fork. The wallet builds the router call
itself and reads the quote straight from the router contract (`getAmountsOut`, a read-only simulation), so no third-party API supplies
transaction data. Before TRX is sent to the router the app checks on chain that it is SunSwap's V2 router (`WETH()` = WTRX, `factory()` =
factory). Router/factory/WTRX addresses come from SunSwap's V2 documentation and an independent on-chain verification.
- Minimum output is 1% under the quote, re-checked right before signing; the deadline is 5 minutes.
- Price impact is measured against a tiny trade through the same pool; trades that move it more than 3% are refused.
- Selling USDT needs an approval for exactly the swap amount (never unlimited), sent and confirmed on chain before the swap. USDT may
  require resetting a leftover non-zero allowance first, which the app does (an extra transaction).
- The swap is simulated read-only with the exact call before it is signed, to get the energy cost and to refuse a swap that would revert
  (a reverting Tron transaction still burns TRX). Energy is paid by burning TRX: this is typically tens of TRX, so a swap needs a TRX
  balance beyond the amount (the quote shows the estimate and refuses if the balance can't cover it).
- Only pairs of TRX and the built-in token list (USDT) are offered. More tokens need verified contract addresses first.
- Only V2 pools are used (not SunSwap V3 / the Smart Router): liquidity may be thinner or pricier than the best route.
**Testnet (Nile):** the same swap works on Nile with the faucet's test USDT (`TXYZop...`, get it and TRX at nileex.io). Sources disagree
about which SunSwap V2 router is current on Nile, so the wallet probes both candidates on chain and uses the first that answers
`WETH()`/`factory()` and has a pool for the pair (WTRX and factory are discovered there, pinned only on mainnet). **Whether a TRX/USDT
V2 pool with liquidity exists on Nile is not known**: TronLink's tooling notes that TRX→USDT on Nile is routed through non-V2 pools.
If there is none, the quote says "No usable SunSwap V2 pool found" and lists what each router answered; paste that to me.
**Litecoin has no tokens or exchange on its own network**, so there is nothing to swap "within" Litecoin; LTC swaps are the THORChain
cross-chain ones above.
Verified here: selectors (keccak) and calldata against an independent Python encoder. **Not run live.**

### Same-network swaps on BNB Chain testnet (PancakeSwap v2)
The BNB testnet card has **Swap**: tBNB ↔ the BUSD test token and any token you add, through PancakeSwap V2 (a Uniswap V2 fork), using the same Uniswap v2
code as Sepolia (quote from the router on chain, exact approval, 1% minimum output, deposit/withdraw for tBNB ↔ WBNB). Router and WBNB come from
PancakeSwap's published testnet deployment, found in several independent references, and pass their EIP-55 checksums; the wallet reads the router's own
`WETH()` on chain instead of trusting the constant. Whether a given testnet pool has liquidity is unknown: the quote tells you if a pair has no pool; then add a token that has a pool (testnet.pancakeswap.finance lists them) or create one.

### Testnet one-way transfers between EVM networks (CCIP-BnM)
The free **CCIP-BnM** test token now moves one way (or back) between **Sepolia, BNB testnet, Base Sepolia and Arbitrum Sepolia** through
Chainlink CCIP, called directly on each network's Router (calldata built in the wallet). Use "Get test CCIP-BnM" on the home screen, then
**Move** it to another network. Before every quote the wallet asks the source Router `isChainSupported(destination)`, because not every
pair of CCIP testnets has a lane; if there is none you get "CCIP has no lane from X to Y". Router, selectors and Base's token match Chainlink's
directory (which shows addresses truncated; all four addresses here also pass their EIP-55 checksum). Arbitrum Sepolia's token address is
from memory and not confirmed by the docs I could read, only by its checksum: a wrong one would show a zero/odd balance or be refused by the
Router, never lose real money. Polygon Amoy is not added (addresses unverified). CCIP carries tokens, not native coins; there is no testnet
service for Bitcoin, Litecoin, Solana or Tron cross-chain.

### Testnet cross-chain for Tron (research status)
THORChain and the other bridges here have no Tron/Litecoin testnet. The one candidate found is **TRAIN Protocol** (atomic swaps locked by a
secret, filled by market makers): its official deployment list has contracts on Tron **Nile** (`Train` TRooTQxWa3pgP6oA5QiyASxGKcRFRKY8k9)
and on Sepolia, Base Sepolia, Arbitrum Sepolia, OP Sepolia, BSC testnet (`0x265978c3e2E5dB9C3Ea665cC40C5925A5fc13Ee8`); the contracts are not
externally audited. **Not built**: the Station API (quotes, solver address, revealing the secret) is not documented publicly, GitHub's
SDK source can't be read automatically, and the solver gateway uses scoped API keys (test keys for testnet), so keyless access is unconfirmed.
`tools/capture_train.sh` reads the public web app to find the API address and endpoint names; paste its output to continue.

## Optional cheaper route: NEAR Intents (mainnet, max about $25 per swap)
For small amounts THORChain's roughly fixed payout fee dominates (0.03 LTC -> ETH: THORChain 0.00064158 ETH, NEAR Intents 0.00076007 ETH on 2026-11-29). The Bridge
screen offers a checkbox "Use NEAR Intents instead" (or the only route, for networks THORChain doesn't serve, e.g. LTC -> Arbitrum). It uses the public 1Click API
(keyless, 0.2% platform fee, this wallet adds none): the wallet asks for a quote naming YOUR receiving and refund addresses, the service returns a one-time deposit address,
the wallet sends the native coin there as a plain transfer, and the service pays out to your address. **Trust: ONE service.** There is no second source to check the deposit
address against (the THORChain route checks its vault with two), and the service's docs describe a trusted swapping agent holding funds for the minutes a swap takes. Checks:
the quote must echo your exact amount, assets, receiving and refund address; the deposit address must be valid for the source network, not yours, and need no memo; the
minimum output must be within 5% of the quoted output; the payout must be within 30% of the sent value at the app's prices (the confirmation warns from 5%; its costs are mostly fixed, about $0.06 per payout on Ethereum, so a $0.30 swap loses roughly 20%); the live quote must not pay more than 1.5% less than the
preview; quotes older than 10 minutes are refused; every swap is capped at about $25. Native coin of the source network only (BTC, LTC, ETH/Base/Arbitrum, BNB, POL, TRX as sources; those plus
Solana as destinations). The preview quote format is from a REAL capture (`app/src/test/resources/near/`); the live response with the deposit address follows the public docs and
was **not captured**: the first real swap is the test, and **Dry run** shows what will happen before you commit.

## Pricing details before you confirm
Swap and bridge confirmations list, like other wallets do: what you pay and get in coins and dollars, the rate, the total cost against the market price (fees and price
impact together), the minimum you receive, the provider fee, the network fee, the max slippage, and "Wallet fee: none". Dollar figures use the app's price list; without a
price that part is left out. (`PricingDetails`)

## Screenshots are blocked on purpose
The app sets `FLAG_SECURE`, so Android blocks screenshots and screen recording (a screenshot could capture a recovery phrase). To share what you see:
every message (errors, status) has a **Copy** action in its bar, the swap **Dry run** report has a **Copy** button, and the crash report screen has one too.
Paste it into a chat or a note. Messages and reports never contain your recovery phrase or PIN.

## Typing amounts
Amount boxes accept a dot or a comma as the decimal separator ("0.01" or "0,01"), spaces and 1,234.56-style thousands separators (`AmountParser`).
Earlier builds only understood a dot and answered "Enter a valid amount" to a comma.

## What works
- Create / import wallet, backup confirmation, biometric/PIN unlock
- Mnemonic encrypted with an AES-256-GCM key in the Android Keystore; seed kept in memory only while unlocked and wiped when the app is backgrounded
- Token balances: ERC-20 (known Sepolia tokens + any contract you add via "Add token") and SPL (auto-discovered via getTokenAccountsByOwner, Token + Token-2022 programs)
- Send SOL (SystemProgram transfer) with pre-flight checks for rent-exempt minimums (recipient account creation, leftover balance)
- Send tokens: ERC-20 `transfer` (gas estimated up front, fails early if it would revert) and SPL `TransferChecked` (recipient's associated token account is created automatically if missing; the fee shown includes that one-time rent)
- Transaction history per chain (tap a row to open the block explorer): BTC via mempool.space, ETH + ERC-20 via Blockscout (Sepolia), SOL + SPL via RPC (last 20 transactions)
- USD values (CoinGecko public API, cached 60 s): per coin, per token, portfolio total, live estimate on the send screen and in the confirmation dialog. Tokens are priced by contract/mint address only (never by symbol). Testnet figures are mainnet reference prices and are labelled as such.
- Receive (address + QR + copy) and live balances on ETH, BTC, SOL
- Send ETH (Sepolia) and BTC (testnet) with address validation, fee estimate and a confirmation dialog
- BTC: UTXO fetch (confirmed only), largest-first coin selection, fee from mempool.space (half-hour target), native SegWit signing (BIP-143), change back to the wallet address, RBF enabled, recipients can be bech32/bech32m/P2PKH/P2SH

## Not implemented yet
- Sending SOL (build transfer message, sign with ed25519, `sendTransaction`)
- Token-2022 extensions such as transfer fees, fiat values in history rows (needs historical prices), other currencies (change `vs_currencies`), multiple accounts
- Mainnet: change RPC URLs, ETH chain id (1), BTC path `m/84'/0'/0'/0/0` with hrp `bc`, SOL RPC to mainnet. Do not do this before a professional security audit.

## Layout
- `security/`  Keystore encryption + biometric prompt
- `crypto/`    BIP-39, BIP-32, SLIP-10, Base58, Bech32
- `chain/`     `ChainProvider` interface + ETH/BTC/LTC/SOL/TRX implementations
- `data/`      `WalletRepository`
- `ui/`        ViewModel + Compose screens

## Notes
- Dependency versions are pinned to known-good releases; Android Studio may suggest upgrades.
- web3j on Android can need packaging excludes (already set in app/build.gradle.kts). If R8 is enabled for release, add keep rules for web3j/BouncyCastle.
- targetSdk is 34; raise it to the current Play Store requirement before publishing.
- Back up `local.properties`-style secrets never; this app has none. Don't add API keys to source control.

## Crash reports and a known Compose bug
- **Crash reporter:** if the app crashes, the stack trace is saved privately on the phone and shown on the next launch with Copy / Dismiss
  (no keys or seed, but it can contain addresses or amounts; never uploaded automatically). Unexpected errors in background work show
  "Something went wrong (...)" instead of closing the app.
- **Compose cursor-anchor crash:** a `NullPointerException` in `LegacyCursorAnchorInfoController.updateCursorAnchorInfo` closes the app when the
  keyboard asks for cursor positions while a text field is being laid out (Google issue tracker 313010266, still reported on 2026 Compose
  versions). `UiCrashGuard` swallows exactly that error and nothing else (everything else still crashes and is recorded), and gives up if it
  repeats more than 20 times in 2 seconds. If minification (R8) is ever enabled for release builds, keep the class and method names
  `*CursorAnchorInfoController.updateCursorAnchorInfo`, or the guard will not recognise the error.

### RPC fallback (BNB Chain mainnet)
publicnode answered a BNB swap with HTTP 403 "Archive requests require a personal token". BNB mainnet now lists BNB Chain's own public nodes
(`bsc-dataseed.bnbchain.org`, `bsc-dataseed.defibit.io`, `bsc-dataseed.ninicoin.io`) after publicnode, and `FailoverHttpService` skips a node
that errors (HTTP error, timeout) and asks the next. A normal JSON-RPC answer, such as a revert, is never retried. If every node fails, the
message names the call (for example `eth_getTransactionCount(pending)`) and each node's reason. **Untested live**: the cause of the 403 is
not confirmed, this makes the app robust to it and shows which call triggers it. Other chains still use one node each.

### ParaSwap v6.2 request fix
A BNB USDC -> USDT swap failed with "Unrecognised swap call data". Velora's v6.2 docs say `excludeDirectContractMethods` is no longer supported
in `/prices`, so the app's request was ignoring it and the API could return a specialised router method (such as `swapExactAmountInOnUniswapV2`)
that the guard refuses, correctly, because it only knows how to check `swapExactAmountIn`. The request now sends
`includeContractMethods=swapExactAmountIn`. The guard error also names the function selector and data length (never the arguments), so a
different rejected method can be identified. **Untested live.**

### Automatic token list (BNB Chain mainnet, optional)
BNB Chain has no keyless token indexer, so with the optional NodeReal key saved (History screen -> Enter NodeReal key) the BNB card also lists
tokens the address holds that are not on the built-in list (`nr_getTokenHoldings`, first 50, at most 30 checked). NodeReal's answer is only a list
of candidates: decimals and balance are read from each token contract, and only balances above zero are shown. Unsolicited "airdrop" tokens are a
common scam, so found tokens are marked **(unverified)**, get no Swap or Send, and have two buttons: **Trust** (adds it like Add token, enabling
Swap/Send) and **Hide** (the scan will not bring it back). A rough name filter drops tokens that advertise a website or a claim; it can hide a real
token (use Add token for that one) and cannot catch every scam. Without the key nothing changes. **Untested live**; the response shape follows
NodeReal's docs (whose own example spells a field `tokenDecimails`; the parser ignores it and reads decimals from the contract).

## NodeReal proxy (BNB Chain history and token list, no key typed in)
`proxy/nodereal-worker.js` holds the NodeReal key server-side. It accepts only `POST /bsc` with one JSON-RPC request for `nr_getTransactionByAddress` or
`nr_getTokenHoldings`, checks every field and forwards a rebuilt copy, so no other method, extra field or batch can pass through your key. It needs
`X-App-Token`, scrubs the key from replies, and reports a refusal of its own key as 502 (never as a 401 the app could mistake for its own token).
Secrets: `NODEREAL_API_KEY` (a NodeReal BNB Smart Chain mainnet key) and `APP_TOKEN` (a token of its own). Tests: `node --test nodereal-worker.test.mjs`.

To switch the app to it, set a repository **variable** `NODEREAL_PROXY_URL` (`https://wallet-nodereal-proxy.YOURNAME.workers.dev`, https only) and a
**secret** `NODEREAL_PROXY_TOKEN` (the same value as the Worker's `APP_TOKEN`) in GitHub (Settings -> Secrets and variables -> Actions), then run the
workflow again. With them set, BNB history and the automatic token list work with nothing typed in; without them the app still offers the old
"Enter NodeReal key" route. A proxy token inside a public repo's APK is extractable, so keep a Cloudflare rate-limit rule on the Worker.

## 0x as a swap venue (Ethereum, Base, Arbitrum, Polygon, BNB Chain; ERC-20 to ERC-20)
With the 0x proxy deployed (see "0x proxy" above) and a repository **variable** `ZEROX_PROXY_URL` plus a **secret** `ZEROX_PROXY_TOKEN` (same value as the
Worker's `APP_TOKEN`) set in GitHub, swaps between two ERC-20 tokens on those five chains ask both ParaSwap and 0x and use the better output. A venue that fails, or whose
transaction fails the checks below, simply drops out. Everything else (native ETH, other chains, tokens not on Base) stays on ParaSwap.

What is checked before anything is signed (`ZeroXGuard`, decoded from a real captured quote in `app/src/test/resources/zerox/`; the only edit to the
capture is the wallet address replaced by `0x1111...`): the transaction goes to the pinned AllowanceHolder; value is 0; it is `exec(operator, token, amount,
target, data)` with the exact sell token and the exact amount you chose, `operator == target`, and no extra or missing bytes; the inner Settler call
pays the result to your own address, in the token you chose, with a minimum output that respects your slippage; the Settler it runs is confirmed on chain
against 0x's registry (`ownerOf(2)` or `prev(2)` of `0x00000000000004533Fe15556B1E086BB1A72cEae`); the approval is for exactly the amount, to the AllowanceHolder
only (never the Settler). **Not checked:** the individual swap actions inside the Settler call are not decoded. Their safety rests on the genuine, audited
Settler reverting unless your address receives at least the minimum.

**Untested live.** Open points: (1) the capture was made at 0x's default 1% slippage; the app asks for 0.5% (`slippageBps=50`), so capture one more quote with
that parameter to confirm 0x honours it (the guard will refuse a quote whose minimum is looser than 0.5%); (2) the on-chain registry check is not unit-tested
(it needs a node); (3) all five chains use the one AllowanceHolder address that 0x's Settler README lists for Cancun-hardfork chains (Ethereum, Polygon, Base, Arbitrum
and BNB are in that list), but only Base has a captured quote; the other four are pinned from the official list. The guard fails closed, so a wrong pin could only
turn 0x off on that chain. Capture one quote per chain (same curl, other `chainId` and token addresses) to confirm. If 0x's `ownerOf(2)` registry call reverts (0x
documents that as "Settler is paused"), the app refuses to sign.

### 0x cross-chain (beta): Across routes only
On the bridge screen, for token transfers (such as USDC) between Ethereum, Base, Arbitrum, Polygon and BNB Chain, a checkbox "Use 0x instead (routed over Across)" asks the 0x
Cross-Chain API (through the same proxy, `GET /cross-chain/quotes`, up to 10 routes). **Only routes whose provider is `across_v4` are ever used**, because Across is the only one
whose transaction spells out where the money goes. Relay hides the destination behind an order id and Mayan was not decoded, so those routes are discarded, never signed.
BNB Chain works because it has a second real capture (`bnb_to_base_usdc_cross_chain.json`: 18-decimal USDC in, 6-decimal USDC out); the payout check compares amounts on a
common scale, and BNB's Across SpokePool is pinned from Across's own documentation ("Integrate BNB Smart Chain": `0x4e8E101924eDE233C13e2D8622DC8aED2872d505`), which is also what the
captured quote deposits into. Bridge Settlers differ per chain (Base `0x7d19...f466`, BNB `0xb9a4...15d8`), so they are never pinned: 0x's on-chain registry confirms them. Only
BNB to Base has been captured with BNB as origin; any pair to or from BNB uses the same checks. The same route already exists natively through LI.FI/Across, where the wallet
builds more of the call itself; the 0x option is an extra, not a replacement. Its own fee is about 0.15%.

`ZeroXBridgeGuard` decodes the whole transaction (from a real capture, `app/src/test/resources/zerox/base_to_arbitrum_usdc_cross_chain.json`, wallet address replaced by `0x1111...`)
and refuses unless: it goes to the pinned AllowanceHolder with value 0; `exec` moves exactly your token and amount to a bridge Settler that 0x's on-chain registry confirms
(feature 5; if the registry call reverts the app refuses); the bridge call has exactly three actions in the captured order (pull your amount, 0x's fee as a transfer capped at
0.5% of the amount, deposit into Across); the Across deposit goes to the pinned SpokePool of the origin chain, with depositor and recipient both YOU, your token and the output
token, the right destination chain, at least 99.5% of your amount deposited, a payout of at least 98% of it, and an EMPTY message. Every offset, length and padding byte must be
canonical, so nothing can hide in the encoding. Approval is for exactly the amount, to the AllowanceHolder only. A dry run shows all of it without signing.

**Untested live.** Not known: how the Settler treats the amounts at run time (the checks cap what 0x can take and what you can lose); only Base to Arbitrum has been captured;
the registry check needs a node and is not unit-tested; arrival is not tracked by the app beyond your balance on the destination network.

## Swaps.xyz proxy (capture step; the app does not use it yet)
`proxy/swaps-worker.js` is a fifth Worker, for the Swaps.xyz API (`https://api-v2.swaps.xyz/api`, key in an `x-api-key` header). Its request parameters come from their OpenAPI file.
It forwards only `GET /getQuote` (price only) and `GET /getAction` with `actionType=swap-action` (the signable transaction), adds the key itself, scrubs it from replies, and needs
`X-App-Token`. Allowed parameters, each strictly checked: `srcChainId` / `dstChainId` (1, 8453, 42161, 137, 56), `srcToken` / `dstToken` (`native` or a 0x address), `amount` (digits),
`swapDirection` (`exact-amount-in` only), `slippage` (0 to 300 bps), and for `getAction` also `sender` and optional `recipient` (EVM addresses). **Refused, never dropped:** the other action
types (`evm-calldata-tx` would let a caller submit arbitrary calldata), `to`/`data`/`value`/`erc20*`, `refundTo`, `appFees`, `returnDepositAddress`, `gasless`, `bridgeIds`, `solanaSponsor`
and the Polymarket fields. Secrets: `SWAPS_API_KEY` (your own key from Swaps.xyz; do not use the demo key printed in their docs) and `APP_TOKEN` (a token of its own).
Tests: `node --test swaps-worker.test.mjs`.

Deploy like the 0x Worker (name it e.g. `wallet-swaps-proxy`), then capture one price and one transaction (nothing is signed or sent):
```
export SPROXY=https://wallet-swaps-proxy.YOURNAME.workers.dev
export STOKEN=the_token_you_made
ME=0xYOUR_ADDRESS
USDC_BASE=0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913
USDC_ARB=0xaf88d065e77c8cC2239327C5EDb3A432268e5831
curl -s -H "X-App-Token: $STOKEN" "$SPROXY/getQuote?srcChainId=8453&srcToken=$USDC_BASE&dstChainId=42161&dstToken=$USDC_ARB&amount=10000000&swapDirection=exact-amount-in&slippage=50" | tee swaps-quote.json | jq .
curl -s -H "X-App-Token: $STOKEN" "$SPROXY/getAction?actionType=swap-action&sender=$ME&recipient=$ME&srcChainId=8453&srcToken=$USDC_BASE&dstChainId=42161&dstToken=$USDC_ARB&amount=10000000&swapDirection=exact-amount-in&slippage=50" | tee swaps-action.json | jq .
```
What the app can safely do with a Swaps.xyz transaction is decided only after a real `getAction` response has been read: which contract it calls, whether the destination, recipient and
amounts can be read from the transaction, and which bridge it uses. Routes whose destination cannot be verified from the transaction are not signed (same rule as 0x cross-chain).

## Returning to the page after the app was in the background
The app locks (and wipes the seed from memory) whenever it leaves the foreground, and unlocking used to start at Home. It now returns to the page you were on: Receive, Send, History,
Swap, Bridge or Network settings. In memory the whole page comes back (with the selected token); after Android has killed the app, only the page and its network come back (30 minutes at most,
then Home). Nothing but a page name and a network is stored: no amounts, addresses, quotes or secrets, and the recovery-phrase, import and setup pages are never remembered. What you had typed
on the page (amount, address) is not kept, and a quote you were confirming is dropped on lock as before, so you start the action again.

### Examining a 0x route the wallet cannot sign yet (for example Stargate)
When 0x offers no Across route, the error message names what it did offer. Tapping **Copy** on that message copies the message plus 0x's raw reply (public data: your own address,
token addresses, call data; no keys). Paste it where the route is to be examined. A route is only added after a real response has been decoded and its destination, recipient, amounts
and any native-coin fee can be checked from the transaction, the same rule as for Across.

## Circle CCTP V2 (native USDC between Ethereum, Base, Arbitrum and Polygon)
On the bridge screen, when you send native USDC to one of those networks, two extra choices appear: **CCTP Fast** (about a minute, fee about 0.01%) and **CCTP Standard** (free, about 10 to 20
minutes). This is Circle's own transfer: the USDC is burned on the source network and minted fresh on the destination. Unlike the aggregator routes, **the wallet builds the whole call itself**:
`depositForBurn` on Circle's TokenMessengerV2 (`0x28b5...cf5d`, the same address on all four networks per Circle's address table), the recipient is your own address, `destinationCaller` is zero
(anyone may submit the claim, but the USDC can only be minted to you), the amount is approved exactly (never unlimited), and `maxFee` is the fee from Circle's fee API plus 50% headroom, refused
above 10 bps for Fast. No API key is needed (Circle's attestation service is public).

It is a two-step transfer ("Claim required"): after the burn, a card on the home screen waits for Circle to sign it. Tap **Claim**: the app asks Circle for the message and attestation, checks that
the message contains your address and the burned amount, asks for your fingerprint and calls `receiveMessage` on MessageTransmitterV2 on the destination network. The contract verifies Circle's signature
itself, so a wrong answer from the attestation API cannot move funds. You need a little of the destination network's coin for that gas (ETH on Base, Arbitrum and Ethereum, POL on Polygon); the app tells
you if you have none. The pending burn is stored on the phone (public data only), so closing the app does not lose it; **Remove** only hides a card (for example one you claimed elsewhere).

Sources are Circle's documentation (CCTP EVM contract addresses, contract interfaces, fees, get-messages). Function selectors in the tests (`depositForBurn` `0x8e0250ee`, `receiveMessage` `0x57ecfd28`)
were computed independently of web3j. **Not offered:** BNB Chain (not a CCTP V2 EVM domain in Circle's tables), other tokens (CCTP burns native USDC only), the Circle Forwarding Service (auto-claim,
extra fee). **Untested live:** the on-chain calls, Circle's live API and the Fast allowance (if Fast is out of allowance the simulation fails before anything is sent; use Standard).

## SwapKit proxy (capture step; the app does not use it yet)
`proxy/swapkit-worker.js` is a sixth Worker, for SwapKit (`https://api.swapkit.dev`, key in an `x-api-key` header, free key from SwapKit's partner dashboard). It accepts only
`POST /v3/quote` and `POST /v3/swap`, checks every field of the JSON body and forwards a rebuilt copy, adds the key itself, scrubs it from replies, and needs `X-App-Token`.
**Refused, never dropped:** `affiliateFee`, `quoteType`/`buyAmount` (exact-output), privacy mode, sweep, `cfBoost`, `gasCheck`, multi-address sources, any refund address that is not the
sender, and on `/v3/swap` the bypass flags (`disableSecurityChecks`, `allowSmartContract*`, `overrideSlippage`, `slippageSetting: OVERRIDE`). Slippage is capped at 3%.
Secrets: `SWAPKIT_API_KEY` and `APP_TOKEN` (a token of its own). Tests: `node --test swapkit-worker.test.mjs`.

**Added 2026-12-09, UNTESTED live:** an optional SwapKit route for USDC between Ethereum, Base, Arbitrum, Polygon and BNB Chain, and for the native coin of Ethereum or BNB Chain to ETH, BNB or Bitcoin (fixtures for the native and BNB cases are built from captured values, not verbatim replies) (BNB Chain's is the Binance-bridged 18-decimal token, not native; its guard test fixture is built from captured ids and amounts, not a verbatim reply) (ids pinned as captured; the ETH and Polygon swap replies were read only for their asset ids, provider and transaction target, not in full) (build settings SWAPKIT_PROXY_URL variable and SWAPKIT_PROXY_TOKEN secret; empty = switched off). It accepts only a route whose single provider is NEAR (SwapKit's NEAR route is 1Click behind SwapKit), builds the USDC transfer itself and checks SwapKit's reply against the captured shape (`SwapKitGuard`). It is capped at $25, trusts one service, and adds nothing CCTP or Across do not already do for this pair. FLASHNET and every other provider are never signed.

SwapKit aggregates THORChain, Maya, Chainflip, NEAR Intents, Mayan and others. Whether a route can be signed safely depends on its transaction: a memo transfer to a THORChain or Maya vault
can be checked (the wallet already verifies THORChain vaults on two sources), a Chainflip or NEAR deposit address and a Mayan contract call cannot be verified from the transaction alone.
That is decided only from real responses, which is what the capture below is for. Deploy like the 0x Worker (name it e.g. `wallet-swapkit-proxy`), then capture a quote and a swap (nothing is signed or sent;
`disableBuildTx` and `disableBalanceCheck` mean no funds are needed):
```
export KPROXY=https://wallet-swapkit-proxy.YOURNAME.workers.dev
export KTOKEN=the_token_you_made
ME=0xYOUR_ADDRESS
curl -s -X POST -H "X-App-Token: $KTOKEN" -H "Content-Type: application/json" "$KPROXY/v3/quote" -d '{"sellAsset":"BASE.USDC-0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913","buyAsset":"ARB.USDC-0xaf88d065e77c8cC2239327C5EDb3A432268e5831","sellAmount":"10","sourceAddress":"'$ME'","destinationAddress":"'$ME'","slippage":1}' | tee swapkit-quote.json | jq .
ROUTE=$(jq -r '.routes[0].routeId' swapkit-quote.json)
curl -s -X POST -H "X-App-Token: $KTOKEN" -H "Content-Type: application/json" "$KPROXY/v3/swap" -d '{"routeId":"'$ROUTE'","sourceAddress":"'$ME'","destinationAddress":"'$ME'","disableBalanceCheck":true,"includeAttestation":true}' | tee swapkit-swap.json | jq .
```

## WalletConnect

Reown WalletKit (`com.reown:walletkit`, via `com.reown:android-bom`). An app pairs with a `wc:` link (pasted, or opened from a browser: the app is registered for `wc:` links; there is no QR scanner), sees the wallet's EVM addresses on the active network set, and can ask for two things, each approved by the user with a fingerprint and shown in full first:

- `eth_sendTransaction`: only a plain coin transfer or an ERC-20 `transfer(address,uint256)` of a token already in the wallet. Recipient and amount are read from the request itself (`walletconnect/WcTx.kt`); the wallet builds and signs its OWN transaction from them (gas and nonce fields from the app are ignored) through the same send code as the Send screen.
- `eth_sendTransaction` as a Uniswap swap: only these forms, all ETH-for-token swaps through the Universal Router 2.1.2; the first is `execute` with exactly WRAP_ETH then V3_SWAP_EXACT_IN (`walletconnect/WcUniswap.kt`). The wallet reads the values, rebuilds the whole call byte for byte, and refuses it if anything differs (other commands, flags, inputs); it sends its own canonical bytes, not the app's. Pinned router and wrapped-coin address per network (Ethereum, Arbitrum, Base, Sepolia, Base Sepolia, from Uniswap's release notes); the tokens go to your own address; the token must already be in the wallet; on mainnet a minimum output below 90% of the value sent (at market prices) is refused. The layout comes from a real request captured on Sepolia; the other networks are untested. Two more verified forms are a Uniswap v4 swap through one to three pools (none with a hook contract), either of the native coin directly (`V4_SWAP`: swap, settle, take) or after a `WRAP_ETH` (the wrapped coin is swapped and settled from the router's own balance), rebuilt the same way, only for pools without a hook contract and with the output paid to your own address. The layouts come from four real requests captured on Sepolia (v3; v4 one pool; v4 wrapped one pool; v4 two pools); more than two v4 pools and the wrapped form with several pools follow the same rule but were not captured. Selling a token (needs a Permit2 signature), v2 pools and every other route are refused.
- `eth_sendTransaction` that wraps or unwraps the network's coin (`walletconnect/WcWeth.kt`): `deposit()` with ETH attached, or `withdraw(uint256)` with none, sent to the wrapped-coin contract pinned for the network; the amount is the only variable, there is no recipient field (WETH is minted to, or ETH paid to, the sender), and the wallet sends its own canonical bytes without the app's trailing tag. Captured on Sepolia for `deposit()`; `withdraw` is the standard WETH9 encoding and was not captured.
- `personal_sign`: only readable UTF-8 text (no binary, no hashes, no control characters, up to 8 KB), EIP-191.

Everything else is refused with a reason that is also sent to the app: token approvals and permits, `transferFrom`, NFT approvals, swaps and every other contract call, typed data (`eth_signTypedData*`), `eth_sign`, `eth_signTransaction`, raw transactions, contract creation, EIP-7702 authorizations, and requests whose origin check says INVALID. Only `personal_sign` and `eth_sendTransaction` are announced to apps. Requests arrive only while the app is open (it locks when it leaves the foreground, wiping the seed); a request that arrives while locked waits up to five minutes. Sign-in (SIWE) requests are not handled (this SDK version has no callback for them). Off unless the build has the GitHub Actions **Variable** `WALLETCONNECT_PROJECT_ID` (a public identifier from Reown Cloud, not a secret). Needs Kotlin 2.x, AGP 8.9.1+ and compileSdk 36 (the SDK pulls in newer AndroidX). Not tested against real apps.

### WalletConnect on Solana

The Solana namespace is announced next to the EVM one (`solana:5eykt4UsFv8P8NJdTREpY1vzqKqZKvdp` mainnet, `solana:EtWTRABZaYq6iMfeYKouRu166VU2xqa1` devnet, following the active network set; methods `solana_signMessage`, `solana_signTransaction`, `solana_signAndSendTransaction`). Accepted (`walletconnect/WcSolana.kt`, each approved with a fingerprint): a readable text message (raw bytes could be a transaction, so binary is refused), and a transaction in which you are the only signer and fee payer, with no address lookup tables and nothing after the last instruction, made only of SOL transfers from you, compute-budget limit/price instructions (priority fee capped like the Jupiter guard) and readable memos. Refused with the program named: token transfers (the destination token account's owner is not in the transaction), token-account creation, swaps, system-program account creation or reassignment, and every other program. The check runs again on the final bytes before signing. The test vectors were serialized by an independent encoder; no real app request has been captured yet. Not supported: `solana_signAllTransactions`.

### Pairing by QR code

On the WalletConnect page: **Scan QR** opens a camera scanner (the `zxing-android-embedded` library; Android asks for the camera permission only when you tap it) and **QR from photo** reads a picture or screenshot you choose (zxing core, no permission, the picture is decoded on the phone and not kept). Either way only text that starts with `wc:` is accepted; any other QR code (a web address, a payment request) is refused with a message. The connection request still has to be approved on the page.

### Staking

- **Ethereum (mainnet and Hoodi testnet):** Lido (`Stake` button on the Ethereum card): stake ETH for stETH with the pinned Lido contract, unstake through Lido's withdrawal queue (request, wait for finalization, claim). See `chain/Lido.kt`.
- **Ethereum, Rocket Pool (mainnet and Hoodi testnet):** a second protocol on the same Stake page (picker at the top). Deposit ETH for rETH with `deposit()` on Rocket Pool's deposit contract, and redeem rETH for ETH with `burn(uint256)` on the rETH token while that contract holds enough ETH (no waiting). `chain/RocketPool.kt`. Rocket Pool's documentation says contract addresses must not be hard-coded (its own tables list two different deposit pool addresses), so only `RocketStorage` (mainnet `0x1d8f8f00cfa6758d7bE78336684788Fb0ee0Fa46`, Hoodi `0x594Fb75D3dc2DFa0150Ad03F99F97817747dd4E1`) and the rETH token (mainnet `0xae78736Cd615f374D3085123A210448E74Fc6393`, Hoodi `0x7322c24752f79c05FFD1E2a6FCB97020C1C264F1`) are pinned, from that documentation. The deposit pool is read from RocketStorage (`getAddress(keccak256("contract.address" + "rocketDepositPool"))`); before every quote, dry run and send the wallet checks that RocketStorage names the same rETH token as the pinned one, that the token's `symbol()` is "rETH", and that the resolved deposit address has contract code, and the call is rebuilt and compared with what is signed. Neither call has a recipient field (rETH is minted to, and ETH paid to, the sender). The pool's own limits and minimum are enforced by simulating the real deposit before a review is shown.
- **BNB Chain, Lista DAO (mainnet only):** `Stake` on the BNB card. Deposit BNB for slisBNB with `deposit()` on the pinned ListaStakeManager `0x1adB950d8bB3dA4bE104211D5AB038628e477fE6` (slisBNB token `0xB0b84D294e0C75A6abe60171b70edEb2EFd14A1B`, both from Lista's developer documentation, docs.bsc.lista.org, Liquid Staking: Smart Contract and Mechanics). Leaving is two steps: `requestWithdraw(amount)` (after approving the stake manager for exactly that much slisBNB; the wallet waits for the approval to confirm) and, after the unbonding period of about seven days, `claimWithdraw(idx)`, which pays the BNB to the sender. `claimWithdraw` takes an index into a list that shifts as requests are claimed, so the wallet reads the request's status and amount again right before sending and refuses if it is not claimable or the amount is not the one shown. No call has a recipient field. The struct layout of `getUserWithdrawalRequests` is not in the documentation, so only the number of requests is read from it and each request's status comes from `getUserRequestStatus`. No testnet. `chain/Lista.kt`.
- **Solana (mainnet):** liquid staking through the existing Jupiter swap: `Stake` on the Solana card opens the swap with JitoSOL preselected (mSOL is the other choice in the list), and `Unstake` on a JitoSOL or mSOL row swaps back to SOL. It is a market swap, not a deposit into the staking pool, so the rate can differ from the pool's own; the Jupiter swap guard and simulation apply as for every Solana swap. The mints are `J1toso1uCk3RLmjorhTtrVwY9HJ7X8V9yYac6Y7kGCPn` (JitoSOL) and `mSoLzYCxHdYgdzU16g5QSh3i5K3z3KZK7ytfqcJm7So` (mSOL), 9 decimals; confirmed by several independent sources, not from Jito's or Marinade's own pages.
- **Not available:** Bitcoin and Litecoin have no staking. Tron (Stake 2.0 freeze and vote), BNB Chain, Polygon, Rocket Pool and staking-style yield on tokens are not built.
