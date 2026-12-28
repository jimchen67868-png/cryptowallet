package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.PolAction
import java.math.BigDecimal

@Composable
fun PolStakeScreen(vm: WalletViewModel, activity: FragmentActivity) {
    var id by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    fun pol(wei: java.math.BigInteger) = BigDecimal(wei, 18).stripTrailingZeros().toPlainString() + " POL"
    val wei = amount.trim().toBigDecimalOrNull()?.let { runCatching { it.movePointRight(18).toBigIntegerExact() }.getOrNull() }?.takeIf { it.signum() > 0 }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { vm.goTo(Screen.Home) }) { Text("Back") }
        Text("Stake POL", style = MaterialTheme.typography.headlineSmall)
        Text("This uses POL on Ethereum, not on the Polygon chain, and fees are paid in ETH. Unstaked POL has a waiting period of a few days before you can claim it. Validators can be slashed.")
        ValidatorPicker(vm, com.example.wallet.chain.Chain.POL) { id = it; vm.loadPol(it.toBigInteger()) }
        OutlinedTextField(id, { id = it.filter(Char::isDigit).take(6); vm.polInfo = null }, label = { Text("Validator ID") })
        Button(enabled = id.isNotEmpty(), onClick = { vm.loadPol(id.toBigInteger()) }) { Text("Load") }
        vm.polInfo?.let { i ->
            Text("Validator ${i.validator}\nAvailable: ${pol(i.liquid)}\nStaked: ${pol(i.staked)}\nRewards: ${pol(i.rewards)}")
            OutlinedTextField(amount, { amount = it }, label = { Text("Amount (POL)") })
            Button(enabled = wei != null, onClick = { vm.pendingPol = PolAction.Stake(wei!!) to "Stake ${pol(wei)} with validator ${i.validator}. An approval for exactly this amount may be sent first." }) { Text("Stake") }
            Button(enabled = wei != null && wei <= i.staked, onClick = { vm.pendingPol = PolAction.Unstake(wei!!) to "Unstake ${pol(wei)} from validator ${i.validator}" }) { Text("Unstake") }
            Button(enabled = i.rewards.signum() > 0, onClick = { vm.pendingPol = PolAction.Rewards to "Claim ${pol(i.rewards)} of rewards" }) { Text("Claim rewards") }
            var n = i.lastNonce
            var shown = 0
            while (n.signum() > 0 && shown < 3) {
                val nonce = n
                OutlinedButton(onClick = { vm.pendingPol = PolAction.Claim(nonce) to "Claim unstake request #$nonce. It is refused if not ready or already claimed." }) { Text("Claim unstake #$nonce") }
                n -= java.math.BigInteger.ONE
                shown++
            }
        }
    }
    vm.pendingPol?.let { (action, text) ->
        val liquid = vm.polInfo?.liquid ?: java.math.BigInteger.ZERO
        val over = action is PolAction.Stake && action.wei > liquid
        val preview = if (over) "\n\nPreview only, nothing can be sent: the amount is more than your POL on Ethereum." else ""
        AlertDialog(
            onDismissRequest = { vm.pendingPol = null },
            title = { Text("Review") },
            text = { Text(text + preview) },
            confirmButton = { TextButton(enabled = !vm.sending && !over, onClick = { vm.confirmPol(activity) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { vm.pendingPol = null }) { Text("Cancel") } }
        )
    }
}
