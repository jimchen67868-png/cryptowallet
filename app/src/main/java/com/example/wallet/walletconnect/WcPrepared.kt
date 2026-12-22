package com.example.wallet.walletconnect

import com.example.wallet.chain.Chain
import com.example.wallet.chain.TokenBalance
import java.math.BigDecimal

/** What the wallet will do once the user approves a verified request. Built only from a decoded, accepted request. */
sealed class WcAction {
    class SendNative(val to: String, val amount: BigDecimal) : WcAction()
    class SendToken(val token: TokenBalance, val to: String, val amount: BigDecimal) : WcAction()
    class SignText(val bytes: ByteArray) : WcAction()
    /** A Solana message ([WcSolana] verified it is readable text). */
    class SolSignText(val bytes: ByteArray) : WcAction()
    /** A Solana transaction [WcSolana] verified; [send] is true for solana_signAndSendTransaction (the wallet broadcasts it), false for solana_signTransaction. */
    class SolTransaction(val tx: ByteArray, val send: Boolean) : WcAction()
    /** Wrapping or unwrapping the network's coin, verified by [WcWeth]; [dataHex] is the canonical call and [valueWei] the ETH attached (zero for an unwrap). */
    class WethCall(val to: String, val dataHex: String, val valueWei: java.math.BigInteger) : WcAction()
    /** A Uniswap ETH-to-token swap that [WcUniswap] verified; [dataHex] is the canonical call, [valueWei] the ETH it swaps. */
    class UniswapSwap(val router: String, val dataHex: String, val valueWei: java.math.BigInteger) : WcAction()
}

class WcPrepared(
    val raw: WalletConnect.Raw,
    val chain: Chain,
    val title: String,
    val body: String,
    val action: WcAction
)
