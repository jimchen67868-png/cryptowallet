package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.SolStakeAction
import java.math.BigDecimal

@Composable
fun SolStakeScreen(vm: WalletViewModel, activity: FragmentActivity) {
    LaunchedEffect(Unit) { vm.loadSolStakes() }
    var amount by remember { mutableStateOf("") }
    var vote by remember { mutableStateOf("") }
    fun sol(l: Long) = BigDecimal.valueOf(l, 9).stripTrailingZeros().toPlainString() + " SOL"
    val lamports = amount.trim().replace(',', '.').toBigDecimalOrNull()?.let { runCatching { it.movePointRight(9).longValueExact() }.getOrNull() }?.takeIf { it > 0 }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { vm.goTo(Screen.Home) }) { Text("Back") }
        Text("Stake SOL", style = MaterialTheme.typography.headlineSmall)
        Text("Native staking with a validator you choose. Starting and stopping take effect at the next epoch, usually a few days. Keep some SOL free for fees.")
        val apy by produceState<Double?>(null) { value = vm.solNetworkApy() }
        Text(apy?.let { "Network APY about %.2f%% before validator commission (estimate)".format(it) } ?: "APY estimate: not available right now.")
        ValidatorPicker(vm, com.example.wallet.chain.Chain.SOL) { vote = it }
        OutlinedTextField(vote, { vote = it.trim() }, label = { Text("Validator vote account") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(amount, { amount = it }, label = { Text("Amount (SOL)") })
        Button(enabled = lamports != null && vote.length in 32..44, onClick = {
            vm.pendingSol = SolStakeAction.Stake(lamports!!, vote) to "Stake ${sol(lamports)} with vote account $vote. A small rent deposit is added and comes back when you withdraw."
        }) { Text("Stake") }
        vm.solLiquid?.let { Text("Available: ${sol(it)}") }
        TextButton(onClick = { vm.loadSolStakes() }) { Text("Refresh") }
        val list = vm.solStakes
        if (list == null) Text("Loading...") else if (list.isEmpty()) Text("No stake accounts yet.")
        list?.forEach { a ->
            Text("Stake #${a.slot}: ${sol(a.lamports)}, ${a.state}\n${a.voter ?: ""}")
            if (a.state == "active" || a.state == "activating") {
                OutlinedButton(onClick = { vm.pendingSol = SolStakeAction.Deactivate(a.slot) to "Stop staking account #${a.slot}. Withdraw it after the epoch ends." }) { Text("Unstake") }
            } else if (a.state == "inactive") {
                OutlinedButton(onClick = { vm.pendingSol = SolStakeAction.Withdraw(a.slot, a.lamports) to "Withdraw ${sol(a.lamports)} to your own address" }) { Text("Withdraw") }
            }
        }
    }
    vm.pendingSol?.let { (action, text) ->
        // rent deposit (about 0.0023 SOL) and fee come on top; the send itself checks the exact figures
        val liquid = vm.solLiquid
        val over = action is SolStakeAction.Stake && liquid != null && action.lamports > liquid - 2_300_000L
        val preview = if (over && liquid != null) "\n\nPreview only, nothing can be sent: with the rent deposit and fee this is more than your ${sol(liquid)}." else ""
        AlertDialog(
            onDismissRequest = { vm.pendingSol = null },
            title = { Text("Review") },
            text = { Text(text + preview) },
            confirmButton = { TextButton(enabled = !vm.sending && !over, onClick = { vm.confirmSol(activity) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { vm.pendingSol = null }) { Text("Cancel") } }
        )
    }
}
