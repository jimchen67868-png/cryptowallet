package com.example.wallet.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.wallet.data.*

@Composable
fun PriceAlertsButton(vm: WalletViewModel) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("Limit and stop alerts") }
    if (!open) return
    val context = LocalContext.current
    var alerts by remember { mutableStateOf(PriceAlerts.load(context)) }
    var type by remember { mutableStateOf(OrderType.BUY_LIMIT) }
    var chosen by remember { mutableStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var maxFee by remember { mutableStateOf("") }
    var fast by remember { mutableStateOf(FastAlertService.enabled(context)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        note = if (it) "" else "Notifications are off, so you will only see alerts here."
    }
    // assets with a price, on chains that can swap
    val assets = vm.accounts.filter { acc -> vm.providers.first { it.chain == acc.chain }.supportsSwap }.flatMap { acc ->
        (listOf(acc.chain.symbol to null) + vm.tokens[acc.chain].orEmpty().filter { !it.discovered && it.symbol != "USDC" }.map { it.symbol to it.id })
            .mapNotNull { (symbol, id) -> CoinIds.forAsset(acc.chain, id)?.let { Triple(acc.chain, symbol, it) } }
    }
    fun store(list: List<PriceAlert>) { alerts = list; PriceAlerts.save(context, list) }

    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Price alerts") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("You get a notification; nothing trades by itself. Checks run about every 15 minutes and can be late, so this is not a guaranteed stop loss.")
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Switch(checked = fast, onCheckedChange = { fast = it; FastAlertService.set(context, it) }, enabled = fast || alerts.any { !it.triggered })
                    LaunchedEffect(Unit) { FastAlertService.resume(context) }
                    Spacer(Modifier.width(8.dp))
                    Text("Fast alerts: every second for major coins (Binance, USDT price). Uses much more battery and data.")
                }
                OrderType.values().toList().chunked(2).forEach { row ->
                    Row { row.forEach { t -> FilterChip(selected = type == t, onClick = { type = t }, label = { Text(t.label) }); Spacer(Modifier.width(8.dp)) } }
                }
                val asset = assets.getOrNull(chosen)
                Box {
                    OutlinedButton(onClick = { menu = true }) { Text(asset?.let { "${it.second} on ${it.first.label}" } ?: "No assets") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        assets.forEachIndexed { i, a -> DropdownMenuItem(text = { Text("${a.second} on ${a.first.label}") }, onClick = { chosen = i; menu = false }) }
                    }
                }
                OutlinedTextField(target, { target = it }, label = { Text("Target price (USD)") }, singleLine = true)
                OutlinedTextField(maxFee, { maxFee = it }, label = { Text("Max network fee in USD (optional)") }, singleLine = true)
                val price = target.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 }
                Button(enabled = price != null && asset != null, onClick = {
                    val (chain, symbol, coinId) = asset!!
                    store(alerts + PriceAlert(System.currentTimeMillis(), chain.name, symbol, coinId, type, price!!, maxFeeUsd = maxFee.trim().replace(',', '.').toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0))
                    PriceAlertWorker.schedule(context)
                    FastAlertService.resume(context)
                    target = ""
                    if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text("Add alert") }
                if (note.isNotEmpty()) Text(note)
                alerts.forEach { a ->
                    Text("${a.type.label} ${a.symbol} at ${a.target} USD" + if (a.triggered) " — REACHED" else "")
                    Row {
                        if (a.triggered) TextButton(onClick = {
                            val asset2 = assets.firstOrNull { it.first.name == a.chain && it.second == a.symbol }
                            val held = asset2?.let { vm.tokens[it.first].orEmpty() }.orEmpty()
                            val from = held.firstOrNull { it.symbol == if (a.type.buy) "USDC" else a.symbol }
                            if (asset2 == null || (a.type.buy && from == null) || (!a.type.buy && from == null && a.symbol != asset2.first.symbol)) {
                                note = "You need ${if (a.type.buy) "USDC" else a.symbol} on that chain to swap."
                            } else {
                                open = false
                                vm.goTo(Screen.Swap(asset2.first, from, if (a.type.buy) a.symbol else "USDC"))
                            }
                        }) { Text("Open swap") }
                        TextButton(onClick = { store(alerts - a) }) { Text("Delete") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
    )
}
