package com.example.wallet.walletconnect

import com.example.wallet.chain.Chain
import com.example.wallet.chain.TokenBalance
import java.math.BigDecimal

/** What the wallet will do once the user approves a verified request. Built only from a decoded, accepted request. */
sealed class WcAction {
    class SendNative(val to: String, val amount: BigDecimal) : WcAction()
    class SendToken(val token: TokenBalance, val to: String, val amount: BigDecimal) : WcAction()
    class SignText(val bytes: ByteArray) : WcAction()
}

class WcPrepared(
    val raw: WalletConnect.Raw,
    val chain: Chain,
    val title: String,
    val body: String,
    val action: WcAction
)
