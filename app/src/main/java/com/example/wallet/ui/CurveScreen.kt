package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.Curve3Pool
import java.math.BigDecimal
import java.math.BigInteger

@Composable
fun CurveScreen(vm: WalletViewModel, activity: FragmentActivity) {
    var coin by remember { mutableStateOf(1) }
    var amount by remember { mutableStateOf("") }
    var taking by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<BigInteger?>(null) }
    var reload by remember { mutableStateOf(0) }
    val result by produceState<Result<com.example.wallet.chain.CurveInfo>?>(null, coin, reload) { value = null; value = vm.curveInfo(coin) }
    val (name, _, decimals) = Curve3Pool.COINS[coin]
    fun show(v: BigInteger, d: Int) = BigDecimal(v, d).stripTrailingZeros().toPlainString()
    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { vm.goTo(Screen.Home) }) { Text("Back") }
        Text("Curve 3pool (DAI, USDC, USDT)", style = MaterialTheme.typography.headlineSmall)
        Text("You provide liquidity and earn a share of trading fees. If one of the three coins loses its peg you can be left holding mostly that coin. Contract failure can lose funds. Ethereum gas can cost more than a small deposit earns. CRV rewards are not included, and no APY is shown.")
        Row { Curve3Pool.COINS.forEachIndexed { i, c -> FilterChip(selected = coin == i, onClick = { coin = i }, label = { Text(c.first) }); Spacer(Modifier.width(8.dp)) } }
        val r = result
        val i = r?.getOrNull()?.takeIf { it.coin == coin }
        if (i == null) Text(r?.exceptionOrNull()?.message ?: "Loading...") else {
            Text("In wallet: ${show(i.wallet, decimals)} $name\nPool tokens: ${show(i.lp, 18)}\nApproximate value: ${BigDecimal(i.value, 18).setScale(2, java.math.RoundingMode.DOWN)} USD")
            Row {
                FilterChip(selected = !taking, onClick = { taking = false; amount = "" }, label = { Text("Deposit") })
                Spacer(Modifier.width(8.dp))
                FilterChip(selected = taking, onClick = { taking = true; amount = "" }, label = { Text("Withdraw") })
            }
            val d = if (taking) 18 else decimals
            val units = amount.trim().replace(',', '.').toBigDecimalOrNull()
                ?.let { runCatching { it.movePointRight(d).toBigIntegerExact() }.getOrNull() }?.takeIf { it.signum() > 0 }
            OutlinedTextField(amount, { amount = it }, label = { Text(if (taking) "Pool tokens to withdraw as $name" else "Amount ($name)") })
            if (taking) TextButton(onClick = { amount = BigDecimal(i.lp, 18).toPlainString() }) { Text("Max") }
            Button(enabled = !vm.sending && units != null, onClick = { pending = units }) { Text("Review") }
        }
        TextButton(onClick = { reload++ }) { Text("Refresh") }
    }
    val value = pending
    val info = result?.getOrNull()
    if (value != null && info != null) {
        val over = value > if (taking) info.lp else info.wallet
        val text = (if (taking) "Withdraw ${show(value, 18)} pool tokens as $name." else "Deposit ${show(value, decimals)} $name. An approval may be sent first.") +
            " The transaction fails if you would get more than 0.5% less than the pool's estimate." +
            if (over) "\n\nPreview only, nothing can be sent: this is more than you have." else ""
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Review") },
            text = { Text(text) },
            confirmButton = { TextButton(enabled = !over && !vm.sending, onClick = { pending = null; vm.confirmCurve(activity, coin, value, !taking) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } }
        )
    }
}
