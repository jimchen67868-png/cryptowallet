package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.wallet.chain.Chain
import com.example.wallet.chain.SwapAsset
import com.example.wallet.chain.TokenBalance
import java.math.BigDecimal

/** Liquid staking page. The quote, review and checks are the swap's own. */
@Composable
fun LiquidStakeForm(vm: WalletViewModel, chain: Chain, from: TokenBalance?, toSymbol: String, options: List<SwapAsset>, available: BigDecimal?) {
    val staking = from == null
    var symbol by remember(toSymbol) { mutableStateOf(toSymbol) }
    var amount by remember { mutableStateOf("") }
    val fromSymbol = from?.symbol ?: chain.symbol
    val target = options.firstOrNull { it.symbol == symbol }
    val wst = chain != Chain.SOL
    // keyed on the token, so a rate is never shown beside the wrong one while the next is loading
    var rate by remember { mutableStateOf<Pair<String, Double?>?>(null) }
    LaunchedEffect(symbol) { rate = symbol to (if (wst) vm.lidoApr() else vm.solApy(if (from == null) symbol else from.symbol)) }
    val apr = rate?.takeIf { it.first == symbol }?.second

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (staking) "Liquid stake $fromSymbol" else "Unstake $fromSymbol", style = MaterialTheme.typography.headlineSmall)
        if (staking && chain == Chain.SOL) Row {
            listOf("JitoSOL", "mSOL").forEach {
                FilterChip(selected = symbol == it, onClick = { symbol = it }, label = { Text(it) })
                Spacer(Modifier.width(8.dp))
            }
        }
        Text(
            when {
                apr == null -> "Yield: not available right now."
                !wst -> "%s APY: %.2f%% (%s). It changes and is not guaranteed.".format(
                    if (staking) symbol else fromSymbol, apr, if ((if (staking) symbol else fromSymbol) == "mSOL") "last 30 days, from Marinade" else "latest, from Jito")
                else -> "Lido APR: %.2f%% (7-day average, stETH and wstETH). It changes and is not guaranteed.".format(apr)
            }
        )
        Text("This is a market swap${if (staking) ": you receive $symbol, which earns the staking rewards" else " back to $symbol"}. The quote shows what you receive, the minimum and the fee. Price moves and the protocol's contracts are risks.")
        available?.let { Text("Available: ${it.stripTrailingZeros().toPlainString()} $fromSymbol") }
        OutlinedTextField(amount, { amount = it }, label = { Text("Amount ($fromSymbol)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = { vm.fillMaxSwap(chain, from) { amount = it } }, enabled = !vm.sending) { Text("Max") }
        if (vm.sending) CircularProgressIndicator()
        Button(
            enabled = !vm.sending && amount.isNotBlank() && target != null,
            onClick = { target?.let { vm.requestSwapQuote(chain, from, it, amount) } },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Get quote") }
        TextButton(onClick = vm::back) { Text("Back") }
    }
}
