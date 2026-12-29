package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.Chain
import java.math.BigDecimal
import java.math.BigInteger

@Composable
fun AaveEarnScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain) {
    var symbol by remember { mutableStateOf("USDC") }
    var amount by remember { mutableStateOf("") }
    LaunchedEffect(chain, symbol) { vm.loadAave(chain, symbol) }
    val decimals = vm.aaveInfo?.decimals ?: 6
    fun show(v: BigInteger) = BigDecimal(v, decimals).stripTrailingZeros().toPlainString() + " " + symbol
    val units = amount.trim().replace(',', '.').toBigDecimalOrNull()
        ?.let { runCatching { it.movePointRight(decimals).toBigIntegerExact() }.getOrNull() }?.takeIf { it.signum() > 0 }
    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { vm.goTo(Screen.Home) }) { Text("Back") }
        Text("Aave Earn", style = MaterialTheme.typography.headlineSmall)
        Text("This lends your tokens through Aave, a third-party protocol. The rate changes and is not guaranteed. A contract failure or bad debt can lose funds, a busy pool can delay withdrawal, and the token issuer can freeze tokens. Fees are paid in this chain's own coin.")
        Row {
            listOf("USDC", "USDT").forEach {
                FilterChip(selected = symbol == it, onClick = { symbol = it; amount = "" }, label = { Text(it) })
                Spacer(Modifier.width(8.dp))
            }
        }
        val i = vm.aaveInfo
        if (i == null || i.symbol != symbol) {
            TextButton(onClick = { vm.loadAave(chain, symbol) }) { Text("Load") }
        } else {
            Text("In wallet: ${show(i.wallet)}\nDeposited: ${show(i.deposited)}\nCurrent rate: %.2f%% a year".format(i.apr))
            OutlinedTextField(amount, { amount = it }, label = { Text("Amount ($symbol)") })
            Row {
                Button(enabled = units != null, onClick = { vm.pendingAave = units!! to true }) { Text("Deposit") }
                Spacer(Modifier.width(8.dp))
                Button(enabled = units != null && units <= i.deposited, onClick = { vm.pendingAave = units!! to false }) { Text("Withdraw") }
                TextButton(enabled = i.deposited.signum() > 0, onClick = { amount = BigDecimal(i.deposited, i.decimals).toPlainString() }) { Text("Max") }
            }
        }
    }
    val pending = vm.pendingAave
    val info = vm.aaveInfo
    if (pending != null && info != null) {
        val (value, supply) = pending
        val over = supply && value > info.wallet
        val text = if (supply) "Deposit ${show(value)} into Aave. An approval for exactly this amount may be sent first." else "Withdraw ${show(value)} from Aave to your own address."
        AlertDialog(
            onDismissRequest = { vm.pendingAave = null },
            title = { Text("Review") },
            text = { Text(text + if (over) "\n\nPreview only, nothing can be sent: this is more than your balance." else "") },
            confirmButton = { TextButton(enabled = !vm.sending && !over, onClick = { vm.confirmAave(activity, chain) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { vm.pendingAave = null }) { Text("Cancel") } }
        )
    }
}
