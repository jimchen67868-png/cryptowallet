package com.example.wallet.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.Chain
import com.example.wallet.data.EvmTokens
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/** A placed order, remembered on this phone. */
class CowRecord(val uid: String, val chain: Chain, val text: String, val sellToken: String, val sellAmount: BigInteger, val validTo: Long)

private fun prefs(c: Context) = c.getSharedPreferences("cow_orders", Context.MODE_PRIVATE)

private fun loadOrders(c: Context): List<CowRecord> = runCatching {
    val a = JSONArray(prefs(c).getString("list", "[]"))
    (0 until a.length()).map { a.getJSONObject(it) }.map {
        CowRecord(it.getString("uid"), Chain.valueOf(it.getString("chain")), it.getString("text"), it.getString("sellToken"),
            BigInteger(it.getString("sellAmount")), it.getLong("validTo"))
    }
}.getOrDefault(emptyList())

private fun saveOrders(c: Context, list: List<CowRecord>) {
    val a = JSONArray()
    list.forEach {
        a.put(JSONObject().put("uid", it.uid).put("chain", it.chain.name).put("text", it.text).put("sellToken", it.sellToken)
            .put("sellAmount", it.sellAmount.toString()).put("validTo", it.validTo))
    }
    prefs(c).edit().putString("list", a.toString()).apply()
}

@Composable
fun CowOrdersButton(vm: WalletViewModel, activity: FragmentActivity) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("CoW limit orders (works while offline)") }
    if (!open) return
    val context = LocalContext.current
    var orders by remember { mutableStateOf(loadOrders(context)) }
    var chain by remember { mutableStateOf(Chain.ARB) }
    var buy by remember { mutableStateOf(true) }
    var amount by remember { mutableStateOf("") }
    var limit by remember { mutableStateOf("") }
    var days by remember { mutableStateOf(1) }
    var review by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    val list = if (chain == Chain.ETH) com.example.wallet.chain.EthereumProvider.MAINNET_TOKENS else EvmTokens.ARBITRUM
    val usdc = list.first { it.symbol == "USDC" }
    val weth = list.first { it.symbol == "WETH" }
    fun number(s: String) = s.trim().replace(',', '.').toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
    val qty = number(amount)?.movePointRight(18)?.setScale(0, RoundingMode.DOWN)?.toBigInteger()
    val price = number(limit)
    // USDC side, rounded in your favour: pay no more when buying, receive no less when selling
    val quote = if (qty != null && price != null)
        BigDecimal(qty, 18).multiply(price).movePointRight(6).setScale(0, if (buy) RoundingMode.DOWN else RoundingMode.UP).toBigInteger() else null
    val sellToken = if (buy) usdc.address else weth.address
    val text = "${if (buy) "Buy" else "Sell"} $amount WETH at $limit USDC or ${if (buy) "less" else "more"} on ${chain.label}, expires in $days day(s)"

    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("CoW limit order") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("WETH and USDC. CoW's solvers fill it at your price or better, even with your phone off. It may never fill. Wrap ETH into WETH first by swapping.")
                Row {
                    listOf(Chain.ARB, Chain.ETH).forEach { c -> FilterChip(selected = chain == c, onClick = { chain = c }, label = { Text(c.label) }); Spacer(Modifier.width(8.dp)) }
                }
                Row {
                    FilterChip(selected = buy, onClick = { buy = true }, label = { Text("Buy limit") })
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = !buy, onClick = { buy = false }, label = { Text("Sell limit") })
                }
                OutlinedTextField(amount, { amount = it }, label = { Text("Amount (WETH)") }, singleLine = true)
                OutlinedTextField(limit, { limit = it }, label = { Text("Limit price (USDC per WETH)") }, singleLine = true)
                Row { listOf(1, 7, 30).forEach { d -> FilterChip(selected = days == d, onClick = { days = d }, label = { Text("$d d") }); Spacer(Modifier.width(8.dp)) } }
                Button(enabled = quote != null && quote.signum() > 0 && !vm.sending, onClick = { review = true }) { Text("Review") }
                if (status.isNotEmpty()) Text(status)
                orders.forEach { o ->
                    Text(o.text)
                    Row {
                        TextButton(onClick = { vm.cowStatus(o.chain, o.uid) { status = it } }) { Text("Status") }
                        TextButton(onClick = {
                            vm.cowCancel(activity, o.chain, o.uid) { orders = orders.filter { it.uid != o.uid }; saveOrders(context, orders); status = "Cancellation sent." }
                        }) { Text("Cancel order") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
    )
    if (review && qty != null && quote != null) AlertDialog(
        onDismissRequest = { review = false },
        title = { Text("Sign order") },
        text = { Text("$text.\n\nThe token is approved for CoW first if needed (costs gas). Signing the order itself costs nothing.") },
        confirmButton = {
            TextButton(onClick = {
                review = false
                val validTo = System.currentTimeMillis() / 1000 + days * 86_400L
                val sell = if (buy) quote else qty
                val held = orders.filter { it.chain == chain && it.sellToken == sellToken && it.validTo > System.currentTimeMillis() / 1000 }
                    .fold(BigInteger.ZERO) { sum, o -> sum + o.sellAmount }
                val record = text
                val target = chain
                vm.cowPlace(activity, chain, sellToken, if (buy) weth.address else usdc.address, sell, if (buy) qty else quote, validTo, buy, held) { uid ->
                    orders = orders + CowRecord(uid, target, record, sellToken, sell, validTo)
                    saveOrders(context, orders)
                    status = "Order placed."
                }
            }) { Text("Sign") }
        },
        dismissButton = { TextButton(onClick = { review = false }) { Text("Cancel") } }
    )
}
