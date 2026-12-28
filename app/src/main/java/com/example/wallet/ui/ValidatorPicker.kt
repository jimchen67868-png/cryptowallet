package com.example.wallet.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.wallet.chain.Chain
import com.example.wallet.chain.ValidatorChoice

@Composable
fun ValidatorPicker(vm: WalletViewModel, chain: Chain, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text("Choose validator") }
    if (!open) return
    val result by produceState<Result<List<ValidatorChoice>>?>(null) { value = runCatching { vm.validators(chain) } }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Validators") },
        text = {
            val r = result
            when {
                r == null -> Text("Loading, this can take a while...")
                r.isFailure -> Text("Could not load: ${r.exceptionOrNull()?.message}")
                else -> LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    items(r.getOrThrow()) { v ->
                        Column(Modifier.fillMaxWidth().clickable { open = false; onPick(v.address) }.padding(vertical = 8.dp)) {
                            Text(v.name)
                            Text(v.info, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
    )
}
