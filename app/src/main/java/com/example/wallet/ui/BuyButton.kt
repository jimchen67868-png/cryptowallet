package com.example.wallet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import com.example.wallet.chain.Chain

/** Fixed official sites. Nothing about the wallet is put in the link: the user pastes the address there. */
private val SELLERS = listOf(
    "MoonPay" to "https://www.moonpay.com/buy",
    "Transak" to "https://global.transak.com",
    "Ramp Network" to "https://ramp.network/buy"
)

@Composable
fun BuyButton(chain: Chain, address: String) {
    var open by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val browser = LocalUriHandler.current
    TextButton(onClick = { open = true; copied = false }) { Text("Buy") }
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Buy ${chain.symbol}") },
        text = {
            Column {
                Text("A third-party company sells you the crypto, charges its own fees and may ask for ID. Choose ${chain.symbol} on the ${chain.label} network there, or your funds may be lost. Never give a seller your recovery phrase.")
                Text(address)
                TextButton(onClick = { clipboard.setText(AnnotatedString(address)); copied = true }) { Text(if (copied) "Copied" else "Copy address") }
                SELLERS.forEach { (name, url) ->
                    OutlinedButton(onClick = { runCatching { browser.openUri(url) } }) { Text("Open $name") }
                }
                Text("After pasting, check that the first and last characters match.")
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
    )
}
