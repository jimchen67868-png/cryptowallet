package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.TronFee
import com.example.wallet.chain.TronStakeAction

@Composable
fun TronStakeScreen(vm: WalletViewModel, activity: FragmentActivity) {
    LaunchedEffect(Unit) { vm.loadTronStake() }
    var amount by remember { mutableStateOf("") }
    var sr by remember { mutableStateOf("") }
    var energy by remember { mutableStateOf(true) }
    val info = vm.tronStake
    fun trx(sun: Long) = TronFee.sunToTrx(sun).stripTrailingZeros().toPlainString() + " TRX"
    fun sun() = amount.trim().replace(',', '.').toBigDecimalOrNull()?.let { runCatching { it.movePointRight(6).longValueExact() }.getOrNull() }
        ?.takeIf { it >= TronFee.SUN_PER_TRX }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { vm.goTo(Screen.Home) }) { Text("Back") }
        Text("Tron staking", style = MaterialTheme.typography.headlineSmall)
        Text("Staking gets you resources and voting power. Rewards come only after you vote. Unstaking takes 14 days. A small TRX fee may be burned.")
        // shown even when loading fails, because a rate limit is the reason to add a key
        val context = androidx.compose.ui.platform.LocalContext.current
        var key by remember { mutableStateOf("") }
        var saved by remember { mutableStateOf(com.example.wallet.chain.TronKey.value.isNotEmpty()) }
        var note by remember { mutableStateOf("") }
        Text(if (saved) "TronGrid API key: saved on this phone" else "Optional: your TronGrid API key, to avoid rate limits")
        OutlinedTextField(key, { key = it }, label = { Text("TronGrid API key") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        TextButton(onClick = {
            if (com.example.wallet.chain.TronKey.save(context, key)) {
                saved = key.isNotBlank(); note = if (saved) "Saved." else "Removed."; key = ""; vm.loadTronStake()
            } else note = "That does not look like an API key."
        }) { Text("Save (leave empty to remove)") }
        if (note.isNotEmpty()) Text(note)
        if (info == null) Text("Loading...") else {
            Text("Available: ${trx(info.liquid)}\nStaked: ${trx(info.energy)} Energy, ${trx(info.bandwidth)} Bandwidth\nUnstaking: ${trx(info.unstaking)}\nReady to withdraw: ${trx(info.withdrawable)}\nRewards: ${trx(info.reward)}")
            Row {
                FilterChip(selected = energy, onClick = { energy = true }, label = { Text("Energy") })
                Spacer(Modifier.width(8.dp))
                FilterChip(selected = !energy, onClick = { energy = false }, label = { Text("Bandwidth") })
            }
            OutlinedTextField(amount, { amount = it }, label = { Text("Amount (TRX)") }, modifier = Modifier.fillMaxWidth())
            val value = sun()
            val problem = when {
                amount.isBlank() -> "Enter an amount to enable Stake."
                value == null -> "Enter a number of at least 1 TRX."
                value > info.liquid -> "Over your balance: Stake shows a preview only."
                else -> null
            }
            problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Row {
                Button(enabled = sun() != null, onClick = { vm.pendingTron = TronStakeAction.Freeze(sun()!!, energy) }) { Text("Stake") }
                Spacer(Modifier.width(8.dp))
                Button(enabled = sun()?.let { it <= if (energy) info.energy else info.bandwidth } == true, onClick = { vm.pendingTron = TronStakeAction.Unfreeze(sun()!!, energy) }) { Text("Unstake") }
            }
            ValidatorPicker(vm, com.example.wallet.chain.Chain.TRX) { sr = it }
            OutlinedTextField(sr, { sr = it.trim() }, label = { Text("Super Representative address") }, modifier = Modifier.fillMaxWidth())
            if (sr.length == 34) {
                var rate by remember { mutableStateOf<Pair<String, Double?>?>(null) }
                LaunchedEffect(sr) { rate = sr to vm.tronSrApr(sr) }
                val shown = rate?.takeIf { it.first == sr }
                Text(if (shown == null) "Estimating APR..." else shown.second?.let { "Estimated APR with this representative: %.2f%%. Not guaranteed.".format(it) } ?: "APR estimate not available.")
            }
            Button(enabled = info.power > 0 && sr.length == 34, onClick = { vm.pendingTron = TronStakeAction.Vote(sr, info.power) }) { Text("Vote all ${info.power}") }
            Button(enabled = info.withdrawable > 0, onClick = { vm.pendingTron = TronStakeAction.Withdraw }) { Text("Withdraw") }
            Button(enabled = info.reward > 0, onClick = { vm.pendingTron = TronStakeAction.Claim }) { Text("Claim rewards") }
        }
    }
    vm.pendingTron?.let { a ->
        val short = if (a is TronStakeAction.Freeze && info != null) (a.sun - info.liquid).coerceAtLeast(0) else 0L
        val preview = if (short > 0 && info != null) "\n\nPreview only, nothing can be sent: you are ${trx(short)} short. After staking this you would have ${info.power + (a as TronStakeAction.Freeze).sun / TronFee.SUN_PER_TRX} TRON Power." else ""
        AlertDialog(
            onDismissRequest = { vm.pendingTron = null },
            title = { Text("Review") },
            text = { Text(a.describe() + preview) },
            confirmButton = { TextButton(enabled = !vm.sending && short == 0L, onClick = { vm.confirmTron(activity) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { vm.pendingTron = null }) { Text("Cancel") } }
        )
    }
}
