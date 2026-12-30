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
    val context = LocalContext.current
    // runs while the home screen is shown: opens the swap of a just-reached alert. It never quotes or confirms by itself.
    LaunchedEffect(Unit) {
        while (true) {
            val a = PriceAlerts.pendingOpen(context)
            if (a != null) {
                // recheck now: if the price has moved back past the target, do not open. Unknown price: try again
                val price = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        a.pairPrice(BinancePrices.fetch(setOf(a.coinId, a.quoteCoinId))) ?: a.pairPrice(PriceService().fetchUsd())
                    }.getOrNull()
                }
                if (price != null && (!a.type.hit(price, a.target) || openAlertSwap(vm, a))) PriceAlerts.clearOpen(context)
            }
            kotlinx.coroutines.delay(5_000) // gentle on the price services while something is pending
        }
    }
    if (!open) return
    var alerts by remember { mutableStateOf(PriceAlerts.load(context)) }
    var type by remember { mutableStateOf(OrderType.BUY_LIMIT) }
    var chosen by remember { mutableStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var quoteMenu by remember { mutableStateOf(false) }
    var quoteChoice by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var maxFee by remember { mutableStateOf("") }
    var fast by remember { mutableStateOf(FastAlertService.enabled(context)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        note = if (it) "" else "Notifications are off, so you will only see alerts here."
    }
    // assets with a price, on every chain; same-chain pairs also need swapping there
    val assets = vm.accounts.flatMap { acc ->
        (listOf(acc.chain.symbol to null) + vm.tokens[acc.chain].orEmpty().filter { !it.discovered }.map { it.symbol to it.id })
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
                // the other side of the pair: any other priced coin on the same chain
                val quotes = assets.filter { q ->
                    asset != null && if (q.first == asset.first) q.second != asset.second && vm.providers.first { it.chain == q.first }.supportsSwap else true
                }
                val other = quotes.firstOrNull { "${it.first.name}:${it.second}" == quoteChoice }
                    ?: quotes.firstOrNull { it.second == "USDC" && it.first == asset?.first } ?: quotes.firstOrNull()
                Box {
                    OutlinedButton(onClick = { quoteMenu = true }) { Text(other?.let { "Against ${it.second} on ${it.first.label}" } ?: "No second coin") }
                    DropdownMenu(expanded = quoteMenu, onDismissRequest = { quoteMenu = false }) {
                        quotes.forEach { q -> DropdownMenuItem(text = { Text("${q.second} on ${q.first.label}") }, onClick = { quoteChoice = "${q.first.name}:${q.second}"; quoteMenu = false }) }
                    }
                }
                OutlinedTextField(target, { target = it }, label = { Text("Price of 1 ${asset?.second ?: "coin"} in ${other?.second ?: "coin"}") }, singleLine = true)
                OutlinedTextField(maxFee, { maxFee = it }, label = { Text("Max network fee in USD (optional)") }, singleLine = true)
                val price = target.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 }
                Button(enabled = price != null && asset != null && other != null, onClick = {
                    val (chain, symbol, coinId) = asset!!
                    store(PriceAlerts.load(context) + PriceAlert(System.currentTimeMillis(), chain.name, symbol, coinId, type, price!!, maxFeeUsd = maxFee.trim().replace(',', '.').toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0, quoteSymbol = other!!.second, quoteCoinId = other.third, quoteChain = other.first.name))
                    PriceAlertWorker.schedule(context)
                    FastAlertService.resume(context)
                    target = ""
                    if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text("Add alert") }
                if (note.isNotEmpty()) Text(note)
                alerts.forEach { a ->
                    Text("${a.type.label} ${a.symbol}/${a.quoteSymbol} at ${a.target}" + if (a.triggered) " — REACHED" else "")
                    Row {
                        if (a.triggered) TextButton(onClick = {
                            if (openAlertSwap(vm, a)) { open = false; PriceAlerts.clearOpen(context) }
                            else note = "You need ${if (a.type.buy) a.quoteSymbol else a.symbol} on that chain to swap."
                        }) { Text("Open swap") }
                        TextButton(onClick = { store(PriceAlerts.load(context).filter { it.id != a.id }) }) { Text("Delete") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
    )
}

/** Goes to the swap screen for [a]. False if the token to spend is not (yet) loaded. */
private fun openAlertSwap(vm: WalletViewModel, a: PriceAlert): Boolean {
    val account = vm.accounts.firstOrNull { it.chain.name == a.chain } ?: return false
    val chain = account.chain
    val pay = if (a.type.buy) a.quoteSymbol else a.symbol
    val receive = if (a.type.buy) a.symbol else a.quoteSymbol
    if (a.crossChain) {
        val other = vm.accounts.firstOrNull { it.chain.name == a.quoteChain }?.chain ?: return false
        val source = if (a.type.buy) other else chain
        val destination = if (a.type.buy) chain else other
        vm.openAlertBridge(source, "Price alert: bridge $pay on ${source.label} to $receive on ${destination.label}. Check the quote before confirming.")
        return true
    }
    val from = vm.tokens[chain].orEmpty().firstOrNull { !it.discovered && it.symbol == pay }
    // a null source means the chain's own coin, which is only right when paying with that coin
    if (from == null && pay != chain.symbol) return false
    vm.goTo(Screen.Swap(chain, from, receive))
    return true
}
