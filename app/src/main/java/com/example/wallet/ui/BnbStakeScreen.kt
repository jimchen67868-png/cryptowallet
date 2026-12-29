package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.BnbAction
import java.math.BigDecimal
import java.math.BigInteger

@Composable
fun BnbStakeScreen(vm: WalletViewModel, activity: FragmentActivity) {
    var operator by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    fun bnb(w: BigInteger) = BigDecimal(w, 18).stripTrailingZeros().toPlainString() + " BNB"
    val wei = amount.trim().toBigDecimalOrNull()?.let { runCatching { it.movePointRight(18).toBigIntegerExact() }.getOrNull() }?.takeIf { it.signum() > 0 }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { vm.goTo(Screen.Home) }) { Text("Back") }
        Text("Stake BNB", style = MaterialTheme.typography.headlineSmall)
        Text("Native delegation to a validator you choose. The usual minimum is 1 BNB. Unstaked BNB can be claimed after 7 days. Validators can be slashed. Keep some BNB for fees.")
        ValidatorPicker(vm, com.example.wallet.chain.Chain.BNB) { operator = it; vm.loadBnb(it) }
        Text("APY is an estimate from yesterday's reward. It changes daily and is not guaranteed.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(operator, { operator = it.trim(); vm.bnbInfo = null }, label = { Text("Validator operator address") }, modifier = Modifier.fillMaxWidth())
        Button(enabled = operator.length == 42 && operator.startsWith("0x"), onClick = { vm.loadBnb(operator) }) { Text("Load") }
        vm.bnbInfo?.let { i ->
            Text("Available: ${bnb(i.liquid)}\nStaked: ${bnb(i.staked)}\nAPY estimate: ${i.apy?.let { "%.2f%%".format(it) } ?: "not available"}\nMinimum stake: ${bnb(i.minimum)}\nRequests ready to claim: ${i.claimable}")
            OutlinedTextField(amount, { amount = it }, label = { Text("Amount (BNB)") })
            Button(enabled = wei != null && wei >= i.minimum, onClick = { vm.pendingBnb = BnbAction.Delegate(wei!!) to "Stake ${bnb(wei)} with validator ${i.operator}" }) { Text("Stake") }
            Button(enabled = wei != null && wei <= i.staked, onClick = { vm.pendingBnb = BnbAction.Undelegate(wei!!) to "Unstake ${bnb(wei)} from ${i.operator}. Claim it after 7 days." }) { Text("Unstake") }
            Button(enabled = i.claimable.signum() > 0, onClick = { vm.pendingBnb = BnbAction.Claim to "Claim all ready BNB from ${i.operator} to your address" }) { Text("Claim") }
        }
    }
    vm.pendingBnb?.let { (action, text) ->
        // the whole balance cannot be staked, because the fee is paid from it too
        val over = action is BnbAction.Delegate && action.wei >= (vm.bnbInfo?.liquid ?: BigInteger.ZERO)
        val preview = if (over) "\n\nPreview only, nothing can be sent: the amount plus the fee is more than your balance." else ""
        AlertDialog(
            onDismissRequest = { vm.pendingBnb = null },
            title = { Text("Review") },
            text = { Text(text + preview) },
            confirmButton = { TextButton(enabled = !vm.sending && !over, onClick = { vm.confirmBnb(activity) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { vm.pendingBnb = null }) { Text("Cancel") } }
        )
    }
}
