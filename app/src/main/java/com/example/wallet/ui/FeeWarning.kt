package com.example.wallet.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.example.wallet.chain.BridgeQuote
import com.example.wallet.chain.SwapQuote
import com.example.wallet.data.CoinIds
import com.example.wallet.data.FeeCheck
import java.math.BigDecimal

@Composable
private fun Flag(text: String?) {
    if (text != null) Text(text, color = MaterialTheme.colorScheme.error)
}

/** Shown only when both the fee and the value of the amount are known. */
@Composable
fun SwapFeeWarning(vm: WalletViewModel, q: SwapQuote) {
    val price = CoinIds.forAsset(q.chain, q.from.id)?.let { vm.prices[it] } ?: return
    val fee = q.gasUsd?.trim()?.removePrefix("$")?.toDoubleOrNull() ?: return
    Flag(FeeCheck.warning(fee, q.amountIn.toDouble() * price))
}

/** Bridge fee (in the sent token) plus the network fee, against the amount sent. */
@Composable
fun BridgeFeeWarning(vm: WalletViewModel, q: BridgeQuote) {
    val price = CoinIds.forAsset(q.chain, q.from.id)?.let { vm.prices[it] } ?: return
    val amount = BigDecimal(q.amountInRaw, q.decimals).toDouble() * price
    val bridge = BigDecimal(q.feeRaw, q.decimals).toDouble() * price
    val native = CoinIds.forAsset(q.chain, null)?.let { vm.prices[it] } ?: 0.0
    val network = if (q.networkFeeSymbol == q.chain.symbol) BigDecimal(q.networkFeeRaw, q.networkFeeDecimals).toDouble() * native else 0.0
    Flag(FeeCheck.warning(bridge + network, amount))
}
