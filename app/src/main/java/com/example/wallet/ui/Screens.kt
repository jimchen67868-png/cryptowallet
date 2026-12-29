package com.example.wallet.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalContext
import com.example.wallet.data.PricingDetails
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.example.wallet.chain.BridgeSwapJob
import com.example.wallet.chain.BridgeSwapLogic
import com.example.wallet.chain.Chain
import com.example.wallet.chain.JobStage
import com.example.wallet.data.Network
import com.example.wallet.chain.SwapAsset
import com.example.wallet.chain.TokenBalance
import com.example.wallet.chain.TxDirection
import com.example.wallet.chain.TxRecord
import com.example.wallet.chain.TxStatus
import com.google.zxing.BarcodeFormat
import kotlinx.coroutines.delay
import com.google.zxing.qrcode.QRCodeWriter

@Composable
fun WalletRoot(vm: WalletViewModel, activity: FragmentActivity) {
    val snackbar = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(vm.message) {
        vm.message?.let {
            // The app blocks screenshots (they could capture a recovery phrase), so every message can be copied and pasted instead.
            val result = snackbar.showSnackbar(it, actionLabel = "Copy", duration = androidx.compose.material3.SnackbarDuration.Long)
            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) clipboard.setText(AnnotatedString(vm.copyPayload ?: it))
            vm.clearMessage()
        }
    }
    BackHandler(enabled = vm.canGoBack) { vm.back() }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().padding(16.dp)) {
            when (val s = vm.screen) {
                Screen.Welcome -> WelcomeScreen(vm)
                Screen.ShowBackup -> BackupScreen(vm, activity)
                Screen.ConfirmBackup -> ConfirmBackupScreen(vm, activity)
                Screen.Import -> ImportScreen(vm, activity)
                Screen.ImportKey -> ImportKeyScreen(vm, activity)
                Screen.Locked -> LockedScreen(vm, activity)
                Screen.Home -> HomeScreen(vm, activity)
                is Screen.Receive -> ReceiveScreen(vm, s.chain)
                is Screen.Send -> SendScreen(vm, activity, s.chain, s.token)
                is Screen.History -> HistoryScreen(vm, s.chain, s.staking)
                is Screen.Swap -> SwapScreen(vm, activity, s.chain, s.from, s.toSymbol)
                is Screen.Bridge -> BridgeScreen(vm, activity, s.chain, s.from)
                is Screen.Stake -> StakeScreen(vm, activity, s.chain)
                Screen.NetworkSettings -> NetworkScreen(vm)
                Screen.Connect -> ConnectScreen(vm, activity)
                Screen.MainnetWarning -> MainnetWarningScreen(vm)
            }
            // a connection request that arrives while the user is on Home opens the WalletConnect page; signing requests are pumped once unlocked
            val wcProposal = com.example.wallet.walletconnect.WalletConnect.proposal
            LaunchedEffect(wcProposal != null, vm.screen) { if (wcProposal != null && vm.screen == Screen.Home) vm.goTo(Screen.Connect) }
            LaunchedEffect(com.example.wallet.walletconnect.WalletConnect.queue.size, vm.screen, vm.wcPrepared) { vm.wcPump() }
            WcRequestDialog(vm, activity)
            WcRefusalDialog(vm)
            WcAlertDialog()
            ArrivalSwapDialog(vm, activity)
            BackupFileDialogs(vm, activity)
            CrashDialog()
        }
    }
}

@Composable
private fun WelcomeScreen(vm: WalletViewModel) {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Crypto Wallet", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Non-custodial: your keys never leave this device.\nStarts on test networks. Mainnet is opt-in from the home screen.",
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = { vm.startCreate(12) }, modifier = Modifier.fillMaxWidth()) { Text("Create new wallet (12 words)") }
        OutlinedButton(onClick = { vm.startCreate(24) }, modifier = Modifier.fillMaxWidth()) { Text("Create new wallet (24 words, stronger)") }
        OutlinedButton(onClick = { vm.goTo(Screen.Import) }, modifier = Modifier.fillMaxWidth()) {
            Text("Import with recovery phrase")
        }
        if (vm.addingWallet) TextButton(onClick = vm::cancelAddWallet) { Text("Cancel") }
    }
}

@Composable
private fun BackupScreen(vm: WalletViewModel, activity: FragmentActivity) {
    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Write down your recovery phrase", style = MaterialTheme.typography.headlineSmall)
        Text("Anyone with these words can take your funds. Store them offline and never share them. Nobody, including us, can recover them for you.")
        vm.pendingWords.chunked(2).forEachIndexed { row, pair ->
            Row(Modifier.fillMaxWidth()) {
                pair.forEachIndexed { col, w ->
                    Text("${row * 2 + col + 1}. $w", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        BackupFileButton(vm, activity, fromSavedWallet = false, modifier = Modifier.fillMaxWidth())
        Button(onClick = vm::goToConfirm, modifier = Modifier.fillMaxWidth()) { Text("I've written it down") }
    }
}

/**
 * Backup actions. [compact] (home screen) is a small "Backup" button that opens a menu: save an encrypted file, show the phrase (fingerprint), or look
 * at the phrase inside a backup file. Otherwise it is the full-width "Save encrypted backup file" button of the new-wallet screen.
 */
@Composable
private fun BackupFileButton(vm: WalletViewModel, activity: FragmentActivity, fromSavedWallet: Boolean, modifier: Modifier = Modifier, compact: Boolean = false) {
    var menu by remember { mutableStateOf(false) }
    var save by remember { mutableStateOf(false) }
    var saveKeys by remember { mutableStateOf(false) }
    if (compact) TextButton(onClick = { menu = true }, modifier = modifier) { Text("Backup") }
    else OutlinedButton(onClick = { save = true }, modifier = modifier) { Text("Save encrypted backup file") }
    if (menu) {
        AlertDialog(
            onDismissRequest = { menu = false },
            title = { Text("Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { menu = false; save = true }, modifier = Modifier.fillMaxWidth()) { Text("Save encrypted backup file") }
                    TextButton(onClick = { menu = false; vm.showSavedPhrase(activity) }, modifier = Modifier.fillMaxWidth()) { Text("Show my recovery phrase (fingerprint)") }
                    TextButton(onClick = { menu = false; vm.showPrivateKeys(activity) }, modifier = Modifier.fillMaxWidth()) { Text("Show private keys (fingerprint)") }
                    TextButton(onClick = { menu = false; saveKeys = true }, modifier = Modifier.fillMaxWidth()) { Text("Save private keys as encrypted file") }
                    TextButton(onClick = {
                        menu = false
                        vm.startOpenBackupFile(OpenPurpose.VIEW)
                        (activity as? com.example.wallet.MainActivity)?.pickBackupFileToOpen()
                    }, modifier = Modifier.fillMaxWidth()) { Text("View a backup file (phrase or keys)") }
                }
            },
            confirmButton = { TextButton(onClick = { menu = false }) { Text("Close") } }
        )
    }
    if (save) BackupSaveDialog(vm, activity, fromSavedWallet) { save = false }
    if (saveKeys) BackupSaveDialog(vm, activity, true, keys = true) { saveKeys = false }
}

/** Asks for a passphrase, encrypts, then opens the file picker (the result is handled by MainActivity, which survives the auto-lock). */
@Composable
private fun BackupSaveDialog(vm: WalletViewModel, activity: FragmentActivity, fromSavedWallet: Boolean, keys: Boolean = false, onDone: () -> Unit) {
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (keys) "Encrypted private-keys file" else "Encrypted backup file") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (keys) Text(
                    "This file holds the private key of every account in this wallet, which is more dangerous than the recovery phrase for anyone who gets it. " +
                        "Use it only for importing a single account somewhere else.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                )
                Text(
                    "The file is encrypted (AES-256) with a passphrase you choose now. Whoever has the file and guesses the passphrase can take your funds: " +
                        "use a long passphrase you do not reuse, keep it apart from the file, and do not put the file anywhere you do not control. " +
                        "The passphrase is not stored; if you lose it the file is useless. Your written words stay the main backup.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it; problem = null }, label = { Text("Passphrase (12+ characters)") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false), modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pass2, onValueChange = { pass2 = it; problem = null }, label = { Text("Repeat passphrase") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false), modifier = Modifier.fillMaxWidth()
                )
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                problem = com.example.wallet.crypto.SeedBackup.passphraseProblem(pass, pass2)
                if (problem == null) {
                    val p = pass; val p2 = pass2
                    onDone()
                    if (keys) vm.prepareKeysBackupFile(activity, p, p2) {
                        (activity as? com.example.wallet.MainActivity)?.pickBackupLocation(com.example.wallet.crypto.SeedBackup.KEYS_FILE_NAME)
                    } else vm.prepareBackupFile(activity, p, p2, fromSavedWallet) { (activity as? com.example.wallet.MainActivity)?.pickBackupLocation() }
                }
            }) { Text("Choose where to save") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } }
    )
}

/**
 * Dialogs that must work on top of any screen, because the app locks itself while a file picker is open: the passphrase for a backup file that was
 * just picked, and the recovery phrase on screen. The window is marked secure (no screenshots), and there is deliberately no Copy button for the
 * phrase: the clipboard is readable by other apps.
 */
@Composable
private fun BackupFileDialogs(vm: WalletViewModel, activity: FragmentActivity) {
    if (vm.pickedBackupUri != null) {
        var pass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { vm.cancelOpenBackup() },
            properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
            title = { Text(if (vm.backupOpenPurpose == OpenPurpose.IMPORT) "Import from backup file" else "View backup file") },
            text = {
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it }, label = { Text("Backup file passphrase") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false), modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = { TextButton(onClick = { val p = pass; pass = ""; vm.openBackupFile(activity, p) }) { Text("Open") } },
            dismissButton = { TextButton(onClick = { pass = ""; vm.cancelOpenBackup() }) { Text("Cancel") } }
        )
    }
    vm.shownKeyFile?.let { text ->
        AlertDialog(
            onDismissRequest = { vm.hideKeyFile() },
            properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
            title = { Text("Private-keys file") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                }
            },
            confirmButton = { TextButton(onClick = { vm.hideKeyFile() }) { Text("Close") } }
        )
    }
    vm.shownKeys?.let { rows ->
        var saving by remember { mutableStateOf<List<WalletViewModel.KeyRow>?>(null) }
        val selected = remember { androidx.compose.runtime.mutableStateListOf<com.example.wallet.chain.Chain>() }
        saving?.let { rs -> KeysSaveDialog(vm, activity, rs) { saving = null } }
        AlertDialog(
            onDismissRequest = { vm.hideKeys() },
            properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
            title = { Text("Private keys") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "A private key gives full control of that one account, with no recovery phrase needed. Anyone who sees it can take its funds. " +
                            "Never type it into a website or send it in a message. Your recovery phrase is the safer backup; keys are for importing one account into another wallet. " +
                            "They hide themselves when you leave the app.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row {
                        TextButton(onClick = { selected.clear(); selected.addAll(rows.map { it.chain }) }) { Text("Select all") }
                        TextButton(onClick = { selected.clear() }) { Text("Clear") }
                    }
                    rows.forEach { r ->
                        androidx.compose.runtime.key(r.chain) {
                            var visible by remember { mutableStateOf(false) }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("${r.chain.label} (${r.chain.symbol})", style = MaterialTheme.typography.titleSmall)
                                Text(r.address, style = MaterialTheme.typography.bodySmall)
                                Text(r.format, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    if (visible) r.key else "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022",
                                    style = MaterialTheme.typography.bodyMedium, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    androidx.compose.material3.Checkbox(
                                        checked = r.chain in selected,
                                        onCheckedChange = { if (it) selected.add(r.chain) else selected.remove(r.chain) }
                                    )
                                    TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") }
                                    TextButton(onClick = { saving = listOf(r) }) { Text("Save as file") }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { vm.hideKeys() }) { Text("Close") } },
            dismissButton = {
                TextButton(enabled = selected.isNotEmpty(), onClick = { saving = rows.filter { it.chain in selected } }) {
                    Text("Save selected as one file (${selected.size})")
                }
            }
        )
    }
    vm.shownPhrase?.let { words ->
        AlertDialog(
            onDismissRequest = { vm.hidePhrase() },
            properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
            title = { Text("Recovery phrase (${words.size} words)") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Anyone who sees these words can take everything. Make sure nobody is watching. It hides itself when you leave the app.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    words.chunked(2).forEachIndexed { row, pair ->
                        Row(Modifier.fillMaxWidth()) {
                            pair.forEachIndexed { col, w -> Text("${row * 2 + col + 1}. $w", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { vm.hidePhrase() }) { Text("Hide") } }
        )
    }
}

@Composable
private fun ConfirmBackupScreen(vm: WalletViewModel, activity: FragmentActivity) {
    val answers = remember { mutableStateListOf("", "", "") }
    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Confirm your backup", style = MaterialTheme.typography.headlineSmall)
        vm.confirmIndices.forEachIndexed { i, wordIndex ->
            OutlinedTextField(
                value = answers[i],
                onValueChange = { answers[i] = it },
                label = { Text("Word #${wordIndex + 1}") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
                modifier = Modifier.fillMaxWidth()
            )
        }
        Button(onClick = { vm.confirmBackup(activity, answers.toList()) }, modifier = Modifier.fillMaxWidth()) {
            Text("Confirm and secure wallet")
        }
    }
}

@Composable
private fun ImportScreen(vm: WalletViewModel, activity: FragmentActivity) {
    var phrase by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Import wallet", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            value = phrase,
            onValueChange = { phrase = it },
            label = { Text("12 or 24 word recovery phrase") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
            modifier = Modifier.fillMaxWidth().height(140.dp)
        )
        Button(onClick = { vm.importWallet(activity, phrase) }, modifier = Modifier.fillMaxWidth()) { Text("Import") }
        OutlinedButton(onClick = {
            vm.startOpenBackupFile(OpenPurpose.IMPORT)
            (activity as? com.example.wallet.MainActivity)?.pickBackupFileToOpen()
        }, modifier = Modifier.fillMaxWidth()) { Text("Import from encrypted backup file (phrase or private key)") }
        OutlinedButton(onClick = {
            vm.startOpenBackupFile(OpenPurpose.VIEW)
            (activity as? com.example.wallet.MainActivity)?.pickBackupFileToOpen()
        }, modifier = Modifier.fillMaxWidth()) { Text("View the phrase in a backup file (no import)") }
        OutlinedButton(onClick = { vm.goTo(Screen.ImportKey) }, modifier = Modifier.fillMaxWidth()) { Text("Import a private key instead") }
        TextButton(onClick = vm::back) { Text("Back") }
    }
}

@Composable
private fun LockedScreen(vm: WalletViewModel, activity: FragmentActivity) {
    var confirmReset by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Wallet locked", style = MaterialTheme.typography.headlineMedium)
        if (com.example.wallet.walletconnect.WalletConnect.queue.isNotEmpty()) {
            Text("An app is waiting for your approval. Unlock to review it.", style = MaterialTheme.typography.bodyMedium)
        }
        Button(onClick = { vm.unlock(activity) }) { Text("Unlock") }
        TextButton(onClick = { confirmReset = true }) { Text("Can't unlock? Reset wallet") }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset wallet?") },
            text = { Text("This removes ALL wallets from this device. You will need each wallet's recovery phrase or private key to restore it.") },
            confirmButton = { TextButton(onClick = { confirmReset = false; vm.resetWallet() }) { Text("Reset") } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun HomeScreen(vm: WalletViewModel, activity: FragmentActivity) {
    var addTokenFor by remember { mutableStateOf<Chain?>(null) }
    var showWallets by remember { mutableStateOf(false) }
    if (showWallets) WalletsDialog(vm, activity) { showWallets = false }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { showWallets = true }) {
                Text((vm.activeWallet?.name ?: "Portfolio") + " \u25BE", style = MaterialTheme.typography.headlineSmall)
            }
            Row {
                TextButton(onClick = vm::refreshBalances) { Text("Refresh") }
                BackupFileButton(vm, activity, fromSavedWallet = true, compact = true)
                TextButton(onClick = { vm.lock() }) { Text("Lock") }
            }
        }
        if (vm.network == Network.MAINNET) {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("MAINNET · real funds", style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = { vm.goTo(Screen.NetworkSettings) }) { Text("Network") }
                }
            }
        } else {
            TextButton(onClick = { vm.goTo(Screen.NetworkSettings) }) { Text("Network: testnet (change)") }
        }
        TextButton(onClick = { vm.goTo(Screen.Connect) }) { Text("WalletConnect (connect only)") }
        if (!vm.isTestnet) PriceAlertsButton(vm)
        if (!vm.isTestnet) CowOrdersButton(vm, activity)
        val hoodiOnly = vm.isTestnet && vm.hoodiView
        if (vm.isTestnet) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hoodiOnly) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("Sepolia") }
                else OutlinedButton(onClick = { vm.showHoodi(false) }, modifier = Modifier.weight(1f)) { Text("Sepolia") }
                if (hoodiOnly) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("Hoodi") }
                else OutlinedButton(onClick = { vm.showHoodi(true) }, modifier = Modifier.weight(1f)) { Text("Hoodi") }
            }
        }
        if (!hoodiOnly) vm.portfolioUsd()?.let {
            Text("≈ ${formatUsd(it)}", style = MaterialTheme.typography.headlineMedium)
        }
        if (vm.isTestnet) {
            Text(
                "Testnet coins have no real value. USD figures are mainnet reference prices from CoinGecko.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        LazyColumn(state = keptListState(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(vm.cctpPending.takeIf { !hoodiOnly }.orEmpty(), key = { it.id }) { p -> CctpCard(vm, activity, p) }
            items(vm.bridgeJobs.takeIf { !hoodiOnly }.orEmpty(), key = { it.id }) { job -> BridgeJobCard(vm, job) }
            if (hoodiOnly) item(key = "hoodi-testnet") { HoodiCard(vm) }
            items(vm.accounts.takeIf { !hoodiOnly }.orEmpty()) { acc ->
                val bal = acc.balance
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${acc.chain.label} · ${vm.providers.first { it.chain == acc.chain }.networkName}",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Row {
                                val prov = vm.providers.first { it.chain == acc.chain }
                                if (prov.supportsSwap) {
                                    TextButton(onClick = { vm.goTo(Screen.Swap(acc.chain)) }) { Text("Swap") }
                                } else if (prov.supportsBridge) {
                                    TextButton(onClick = { vm.goTo(Screen.Bridge(acc.chain, null)) }) { Text("Swap") }
                                }
                                if (prov.supportsStaking && vm.network == Network.MAINNET) {
                                    TextButton(onClick = { vm.goTo(Screen.Stake(acc.chain)) }) { Text("Stake") }
                                }
                                // Liquid staking through a swap (third-party protocols)
                                if (prov.supportsSwap && vm.network == Network.MAINNET) {
                                    val liquid = when (acc.chain) {
                                        Chain.SOL -> "JitoSOL"
                                        Chain.BASE, Chain.ARB -> "wstETH"
                                        else -> null
                                    }
                                    if (liquid != null) {
                                        TextButton(onClick = { vm.goTo(Screen.Swap(acc.chain, null, liquid)) }) { Text("Liquid stake") }
                                    }
                                }
                                if ((acc.chain == Chain.BASE || acc.chain == Chain.ARB) && vm.network == Network.MAINNET) {
                                    TextButton(onClick = { vm.goTo(Screen.Stake(acc.chain)) }) { Text("Earn") }
                                }
                                // Native staking
                                if (acc.chain == Chain.TRX || acc.chain == Chain.SOL || ((acc.chain == Chain.POL || acc.chain == Chain.BNB) && vm.network == Network.MAINNET)) {
                                    TextButton(onClick = { vm.goTo(Screen.Stake(acc.chain)) }) { Text("Stake") }
                                }
                                TextButton(onClick = { vm.openHistory(acc.chain) }) { Text("History") }
                            }
                        }
                        Text(
                            when {
                                acc.error && bal == null -> "Balance unavailable"
                                bal == null -> "Loading…"
                                else -> "${bal.stripTrailingZeros().toPlainString()} ${acc.chain.symbol}" + (if (acc.error) " (not refreshed)" else "")
                            },
                            style = MaterialTheme.typography.headlineSmall
                        )
                        if (acc.error) {
                            Text(
                                "Couldn't refresh: ${acc.errorDetail ?: "network error"}. Tap Refresh to try again.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        val price = vm.priceOf(acc.chain)
                        if (bal != null && price != null) {
                            Text("≈ ${formatUsd(bal.toDouble() * price)}", style = MaterialTheme.typography.bodyMedium)
                        }
                        vm.providers.first { it.chain == acc.chain }.let { sp ->
                            if (sp.supportsStaking && vm.network == Network.MAINNET) {
                                vm.stakedBalance?.takeIf { it.signum() > 0 }?.let {
                                    Text("stETH: ${it.stripTrailingZeros().toPlainString()}", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        Text(shorten(acc.address), style = MaterialTheme.typography.bodySmall)
                        vm.tokens[acc.chain].orEmpty().forEach { t ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val tokenUsd = vm.priceOf(acc.chain, t.id)
                                    ?.let { "  ≈ ${formatUsd(t.balance.toDouble() * it)}" }.orEmpty()
                                Text("${t.symbol}${if (t.discovered) " (unverified)" else ""}  ${t.balance.stripTrailingZeros().toPlainString()}$tokenUsd")
                                Row {
                                    if (t.discovered) {
                                        TextButton(onClick = { vm.addToken(acc.chain, t.id) }, enabled = !vm.sending) { Text("Trust") }
                                        TextButton(onClick = { vm.removeToken(acc.chain, t.id) }) { Text("Hide") }
                                    } else {
                                    if (acc.chain == Chain.SOL && t.symbol in setOf("JitoSOL", "mSOL") && vm.providers.first { it.chain == acc.chain }.supportsSwap) {
                                        TextButton(onClick = { vm.goTo(Screen.Swap(acc.chain, t, "SOL")) }) { Text("Unstake") }
                                    }
                                    if (acc.chain == Chain.BNB && t.symbol == "ETH" && vm.network == Network.MAINNET) {
                                        TextButton(onClick = { vm.goTo(Screen.Swap(acc.chain, t, "wstETH")) }) { Text("Liquid stake") }
                                    }
                                    if ((acc.chain == Chain.BASE || acc.chain == Chain.ARB || acc.chain == Chain.BNB) && t.symbol == "wstETH" && vm.network == Network.MAINNET) {
                                        TextButton(onClick = { vm.goTo(Screen.Swap(acc.chain, t, "ETH")) }) { Text("Unstake") }
                                    }
                                    if (vm.providers.first { it.chain == acc.chain }.supportsSwap) {
                                        TextButton(onClick = { vm.goTo(Screen.Swap(acc.chain, t)) }) { Text("Swap") }
                                    }
                                    if (vm.providers.first { it.chain == acc.chain }.supportsTokenSend) {
                                        TextButton(onClick = { vm.goTo(Screen.Send(acc.chain, t)) }) { Text("Send") }
                                    }
                                    if (t.removable) {
                                        TextButton(onClick = { vm.removeToken(acc.chain, t.id) }) { Text("Remove") }
                                    }
                                    }
                                }
                            }
                        }
                        vm.providers.first { it.chain == acc.chain }.faucetTokenSymbol?.let { symbol ->
                            TextButton(onClick = { vm.getFaucetToken(activity, acc.chain) }, enabled = !vm.sending) { Text("Get test $symbol") }
                        }
                        if (vm.providers.first { it.chain == acc.chain }.supportsCustomTokens) {
                            TextButton(onClick = { addTokenFor = acc.chain }) { Text("Add token") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vm.goTo(Screen.Receive(acc.chain)) }) { Text("Receive") }
                            Button(onClick = { vm.goTo(Screen.Send(acc.chain)) }) { Text("Send") }
                        }
                    }
                }
            }
        }
    }

    addTokenFor?.let { c ->
        AddTokenDialog(
            onAdd = { vm.addToken(c, it); addTokenFor = null },
            onDismiss = { addTokenFor = null }
        )
    }
}

/** A short message about pairing (an unusable QR code or shared text), shown wherever the app is. */
@Composable
private fun WcAlertDialog() {
    val wc = com.example.wallet.walletconnect.WalletConnect
    val text = wc.alert ?: return
    AlertDialog(
        onDismissRequest = wc::clearAlert,
        title = { Text("WalletConnect") },
        text = { Text(text, style = MaterialTheme.typography.bodySmall) },
        confirmButton = { TextButton(onClick = wc::clearAlert) { Text("OK") } }
    )
}

/** Tells the user that a request from a connected app was refused and why, so a refusal is never a silent nothing. */
@Composable
private fun WcRefusalDialog(vm: WalletViewModel) {
    val wc = com.example.wallet.walletconnect.WalletConnect
    val text = wc.refusal ?: return
    val clipboard = LocalClipboardManager.current
    val close = { wc.clearRefusal(); vm.wcClearMissingToken() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Request refused") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text + "\n\nNothing was signed or sent. The app was told why.", style = MaterialTheme.typography.bodySmall)
                vm.wcMissingToken?.let { (chain, address) ->
                    Text(
                        "The rest of the request was checked and is fine. If you recognise this token on ${chain.label} (check the address on a block explorer), you can add it and then ask the app again:\n$address",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = vm::wcAddMissingToken) { Text("Add this token") }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("OK") } },
        dismissButton = {
            // the copy carries the request as the app sent it (public data), so a refusal can be examined
            val full = wc.refusalDetails?.let { "$text\n\n--- request ---\n$it" } ?: text
            TextButton(onClick = { clipboard.setText(AnnotatedString(full)) }) { Text("Copy") }
        }
    )
}

/** The request an app sent, shown in full once it has been decoded and verified; nothing is signed until the user approves with a fingerprint. */
@Composable
private fun WcRequestDialog(vm: WalletViewModel, activity: FragmentActivity) {
    val p = vm.wcPrepared ?: return
    AlertDialog(
        onDismissRequest = { },
        title = { Text(p.title) },
        text = { Text(p.body, modifier = Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
        confirmButton = { Button(onClick = { vm.wcApprove(activity) }, enabled = !vm.sending) { Text("Approve") } },
        dismissButton = { TextButton(onClick = vm::wcReject, enabled = !vm.sending) { Text("Reject") } }
    )
}

@Composable
private fun ConnectScreen(vm: WalletViewModel, activity: FragmentActivity) {
    val wc = com.example.wallet.walletconnect.WalletConnect
    var link by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(Unit) { if (wc.available) wc.refreshSessions() }

    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("WalletConnect", style = MaterialTheme.typography.headlineSmall)
        Text("Status: ${wc.status}", style = MaterialTheme.typography.bodySmall)
        Text("Apps you connect can see this wallet's addresses on ${vm.wcNetworkNames()}. They can ask for two things, and you approve each one with your fingerprint: a plain coin or token transfer (the recipient and amount are read from the request itself) and a readable text message to sign. Everything else is refused with a reason: token approvals, permits, swaps and other contract calls, typed data, raw transactions. On Solana, an app can ask for a readable text message or for a transaction that holds nothing but SOL transfers from you (plus compute-budget settings and memos); token transfers, swaps and every other program call are refused. Requests only reach you while this app is open; it locks when you leave it.")
        if (!wc.available) {
            Text(wc.status, color = MaterialTheme.colorScheme.error)
            Text("To turn it on: create a project at Reown's dashboard, copy its Project ID, add it as the GitHub Variable WALLETCONNECT_PROJECT_ID (Variables tab, not Secrets) and rebuild.", style = MaterialTheme.typography.bodySmall)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = link, onValueChange = { link = it },
                    label = { Text("Pairing link (wc:…)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = { clipboard.getText()?.text?.let { link = it } }) { Text("Paste") }
            }
            Button(onClick = { wc.pair(link); link = "" }, enabled = link.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Connect") }
            // the pickers live in MainActivity: the app locks when the camera or the chooser opens, which removes this page, and a result registered here would be lost
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { (activity as? com.example.wallet.MainActivity)?.scanWalletConnectQr() }, modifier = Modifier.weight(1f)) { Text("Scan QR") }
                OutlinedButton(onClick = { (activity as? com.example.wallet.MainActivity)?.pickWalletConnectQrImage() }, modifier = Modifier.weight(1f)) { Text("QR from photo") }
            }
        }

        wc.proposal?.let { p ->
            Card(Modifier.fillMaxWidth(), colors = if (p.warning) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer) else CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Connection request", style = MaterialTheme.typography.titleMedium)
                    Text("${p.name}\n${p.url}", style = MaterialTheme.typography.bodyMedium)
                    if (p.description.isNotBlank()) Text(p.description, style = MaterialTheme.typography.bodySmall)
                    Text(p.verification, style = MaterialTheme.typography.bodySmall)
                    if (p.requestedChains.isNotEmpty()) Text("Asks for networks: ${p.requestedChains.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (com.example.wallet.walletconnect.WcPolicy.asksForSolana(p.requestedChains)) "This app asks for a Solana account, so it can fill in your Solana address itself."
                        else "This app does not ask for a Solana account, so it cannot fill in your Solana address itself: you paste it where it asks.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("If you connect, the app sees your public addresses on ${vm.wcNetworkNames()}. It can only ask for plain transfers and text signatures, and each one needs your approval.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { wc.approve(vm.wcAccounts(), vm.wcSolanaAccounts()) }) { Text("Connect") }
                        OutlinedButton(onClick = wc::reject) { Text("Reject") }
                    }
                }
            }
        }

        wc.notice?.let { n ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(n, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { clipboard.setText(AnnotatedString(n)) }) { Text("Copy") }
                        TextButton(onClick = wc::clearNotice) { Text("Dismiss") }
                    }
                }
            }
        }

        Text("Activity log", style = MaterialTheme.typography.titleSmall)
        Text("Every event the wallet sees from apps, newest at the bottom. If you tap Swap in an app and nothing appears here, the request never reached the wallet.", style = MaterialTheme.typography.bodySmall)
        if (wc.log.isEmpty()) {
            Text("Nothing yet.", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(wc.log.takeLast(15).joinToString("\n"), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { clipboard.setText(AnnotatedString(wc.log.joinToString("\n"))) }) { Text("Copy log") }
        }
        wc.lastRefusedRequest?.let { last ->
            TextButton(onClick = { clipboard.setText(AnnotatedString(last)) }) { Text("Copy last refused request") }
        }

        Text("Connected apps", style = MaterialTheme.typography.titleSmall)
        if (wc.sessions.isEmpty()) {
            Text("None.", style = MaterialTheme.typography.bodySmall)
        } else {
            wc.sessions.forEach { s ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("${s.name}\n${s.url}\nShares: ${s.shares.ifEmpty { "unknown" }}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Column(horizontalAlignment = Alignment.End) {
                        OutlinedButton(onClick = { wc.disconnect(s.topic) }) { Text("Disconnect") }
                        TextButton(onClick = { wc.extend(s.topic) }) { Text("Extend") }
                    }
                }
            }
        }
        TextButton(onClick = vm::back) { Text("Back") }
    }
}

@Composable
private fun HoodiCard(vm: WalletViewModel) {
    val acc = vm.accounts.firstOrNull { it.chain == Chain.ETH } ?: return
    val prov = vm.providers.firstOrNull { it.chain == Chain.ETH && it.supportsStaking } ?: return
    val clipboard = LocalClipboardManager.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("${prov.stakeNetworkName ?: "Hoodi testnet"} · Lido staking", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { vm.goTo(Screen.Stake(Chain.ETH)) }) { Text("Stake") }
            }
            Text(
                vm.stakeEthBalance?.let { "${it.stripTrailingZeros().toPlainString()} ETH" } ?: "Loading…",
                style = MaterialTheme.typography.headlineSmall
            )
            vm.stakedBalance?.let { Text("stETH: ${it.stripTrailingZeros().toPlainString()}", style = MaterialTheme.typography.bodyMedium) }
            Text(shorten(acc.address), style = MaterialTheme.typography.bodySmall)
            Text(
                "A separate test network from the Ethereum (Sepolia) card: Lido's active testnet is Hoodi. Send free Hoodi ETH from a faucet to this same address. Test coins have no value.",
                style = MaterialTheme.typography.bodySmall
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(acc.address)) }) { Text("Copy address") }
                OutlinedButton(onClick = { vm.loadStaked(Chain.ETH) }) { Text("Refresh") }
                OutlinedButton(onClick = vm::openStakeHistory) { Text("History") }
            }
        }
    }
}

@Composable
private fun AddTokenDialog(onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var contract by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add token") },
        text = {
            OutlinedTextField(
                value = contract,
                onValueChange = { contract = it },
                label = { Text("Token contract address (0x…)") },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onAdd(contract) }, enabled = contract.isNotBlank()) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ReceiveScreen(vm: WalletViewModel, chain: Chain) {
    val address = vm.accounts.firstOrNull { it.chain == chain }?.address ?: return
    val clipboard = LocalClipboardManager.current
    Column(
        Modifier.fillMaxSize().verticalScroll(keptScroll()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Receive ${chain.symbol} on ${chain.label}", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Only send ${chain.label} (${vm.providers.first { it.chain == chain }.networkName}) assets to this address.",
            textAlign = TextAlign.Center
        )
        QrCode(address, 240.dp)
        Text(address, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Button(onClick = { clipboard.setText(AnnotatedString(address)) }) { Text("Copy address") }
        TextButton(onClick = vm::back) { Text("Back") }
    }
}

@Composable
private fun SendScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain, token: TokenBalance?) {
    val provider = vm.providers.first { it.chain == chain }
    val asset = token?.symbol ?: chain.symbol
    val canSend = if (token != null) provider.supportsTokenSend else provider.supportsSend
    var to by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Send $asset on ${chain.label}", style = MaterialTheme.typography.headlineSmall)
        if (token != null) {
            Text("Available: ${token.balance.stripTrailingZeros().toPlainString()} $asset. The network fee is paid in ${chain.symbol}.")
        }
        if (!canSend) {
            Text("Sending $asset isn't implemented in this starter yet. See the README for what's needed.")
        } else {
            OutlinedTextField(
                value = to, onValueChange = { to = it },
                label = { Text("Recipient address") },
                modifier = Modifier.fillMaxWidth()
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = amount, onValueChange = { amount = it },
                    label = { Text("Amount ($asset)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = { vm.fillMaxSend(chain, token, to) { amount = it } }, enabled = !vm.sending) { Text("Max") }
            }
            val unitPrice = vm.priceOf(chain, token?.id)
            val typed = com.example.wallet.data.AmountParser.parse(amount)
            if (unitPrice != null && typed != null && typed.signum() > 0) {
                Text("≈ ${formatUsd(typed.toDouble() * unitPrice)}", style = MaterialTheme.typography.bodySmall)
            }
            if (vm.sending) CircularProgressIndicator()
            Button(
                onClick = { vm.reviewSend(chain, token, to, amount) },
                enabled = !vm.sending && to.isNotBlank() && amount.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Review") }
        }
        TextButton(onClick = vm::back) { Text("Back") }
    }

    vm.pendingSend?.let { p ->
        val fee = p.fee?.stripTrailingZeros()?.toPlainString() ?: "unknown"
        val sym = p.token?.symbol ?: p.chain.symbol
        val usdText = com.example.wallet.data.AmountParser.parse(p.amount)
            ?.let { a -> vm.priceOf(p.chain, p.token?.id)?.let { " (≈ ${formatUsd(a.toDouble() * it)})" } }
            .orEmpty()
        AlertDialog(
            onDismissRequest = vm::cancelSend,
            title = { Text(if (vm.network == Network.MAINNET) "Confirm MAINNET transaction" else "Confirm transaction") },
            text = {
                Text("Send ${p.amount} $sym$usdText on ${p.chain.label} to:\n\n${p.to}\n\nNetwork fee: $fee ${p.chain.symbol}\n\nThis cannot be undone.")
            },
            confirmButton = { TextButton(onClick = { vm.confirmSend(activity) }) { Text("Send") } },
            dismissButton = { TextButton(onClick = vm::cancelSend) { Text("Cancel") } }
        )
    }
}

@Composable
private fun NetworkScreen(vm: WalletViewModel) {
    val mainnet = vm.network == Network.MAINNET
    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Network", style = MaterialTheme.typography.headlineSmall)
        Text(
            if (mainnet) "You are on MAINNET. Balances and sends use real funds."
            else "You are on test networks (Sepolia, Bitcoin/Litecoin testnet, Solana devnet, Tron Nile). Coins here have no real value."
        )
        if (mainnet) {
            Button(onClick = { vm.switchNetwork(Network.TESTNET) }, modifier = Modifier.fillMaxWidth()) {
                Text("Switch to testnet")
            }
        } else {
            Button(onClick = { vm.goTo(Screen.MainnetWarning) }, modifier = Modifier.fillMaxWidth()) {
                Text("Switch to mainnet…")
            }
        }
        TextButton(onClick = vm::back) { Text("Back") }
    }
}

@Composable
private fun MainnetWarningScreen(vm: WalletViewModel) {
    var typed by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Switch to mainnet?", style = MaterialTheme.typography.headlineSmall)
        Text("You are about to use real money. Please read this carefully:")
        Text("• This is a starter project. Its code has not been audited or tested with real funds.")
        Text("• Transactions cannot be reversed. A wrong address or a bug can lose funds permanently.")
        Text("• This build has no spending cap. Each send needs your fingerprint or PIN, so check the amount and the address on the confirmation every time.")
        Text("• Start with an amount you can afford to lose, and make sure your recovery phrase backup is correct.")
        Text("• Anyone with your recovery phrase can take everything. Never share or photograph it.")
        OutlinedTextField(
            value = typed,
            onValueChange = { typed = it },
            label = { Text("Type MAINNET to continue") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = { vm.switchNetwork(Network.MAINNET) },
            enabled = typed.trim() == "MAINNET",
            modifier = Modifier.fillMaxWidth()
        ) { Text("I understand, switch to mainnet") }
        TextButton(onClick = vm::back) { Text("Cancel") }
    }
}

@Composable
private fun SwapScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain, from: TokenBalance?, toSymbol: String? = null) {
    val provider = vm.providers.first { it.chain == chain }
    val fromSymbol = from?.symbol ?: chain.symbol
    val options = provider.swapAssets().filter { it.id?.lowercase() != from?.id?.lowercase() }
    var toIndex by remember(toSymbol) { mutableStateOf(options.indexOfFirst { it.symbol == toSymbol }.coerceAtLeast(0)) }
    var amount by remember { mutableStateOf("") }
    val available = from?.balance ?: vm.accounts.firstOrNull { it.chain == chain }?.balance

    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val liquidPage = ((chain == Chain.BASE || chain == Chain.ARB) && ((from == null && toSymbol == "wstETH") || (from?.symbol == "wstETH" && toSymbol == "ETH"))) ||
            (chain == Chain.BNB && ((from?.symbol == "ETH" && toSymbol == "wstETH") || (from?.symbol == "wstETH" && toSymbol == "ETH"))) ||
            (chain == Chain.SOL && ((from == null && toSymbol in setOf("JitoSOL", "mSOL")) || (from?.symbol in setOf("JitoSOL", "mSOL") && toSymbol == "SOL")))
        if (liquidPage) {
            LiquidStakeForm(vm, chain, from, toSymbol!!, options, available)
        } else {
        val lsts = setOf("JitoSOL", "mSOL")
        val staking = chain == Chain.SOL && from == null && toSymbol in lsts
        val unstaking = chain == Chain.SOL && from != null && from.symbol in lsts && toSymbol == "SOL"
        val l2Stake = (chain == Chain.BASE || chain == Chain.ARB) && ((from == null && toSymbol == "wstETH") || (from?.symbol == "wstETH" && toSymbol == "ETH"))
        if (l2Stake) {
            Text("Staking here means swapping ETH for Lido's wstETH, and unstaking means swapping it back, at the current market price. wstETH gains value against ETH as rewards build up. Each swap has a fee, and you carry the risk of Lido's and the bridge's contracts.", style = MaterialTheme.typography.bodySmall)
        }
        Text(if (staking) "Stake SOL" else if (unstaking) "Unstake ${from?.symbol}" else "Swap on ${chain.label}", style = MaterialTheme.typography.headlineSmall)
        if (staking) {
            Text("Staking SOL here means swapping it for a liquid staking token, JitoSOL or mSOL. The token stays in your wallet and gains value against SOL as the staking rewards build up, and you can swap it back to SOL at any time. This is a market swap on Jupiter at the current price, not a deposit into the staking pool itself: the rate can differ a little from the pool's own rate, each swap has a network fee, and the token carries the smart-contract risk of its protocol (Jito or Marinade).", style = MaterialTheme.typography.bodySmall)
        }
        if (unstaking) {
            Text("Unstaking here swaps the token back to SOL on Jupiter at the current market price. It is immediate, but it is not the staking pool's own redemption rate, and the swap has a network fee.", style = MaterialTheme.typography.bodySmall)
        }
        Text("From: $fromSymbol" + (available?.let { "  (available ${it.plain()})" } ?: ""))
        Text("To:")
        options.forEachIndexed { i, o ->
            if (i == toIndex) {
                Button(onClick = { toIndex = i }, modifier = Modifier.fillMaxWidth()) { Text(o.symbol + if (o.curated) "" else " (custom)") }
            } else {
                OutlinedButton(onClick = { toIndex = i }, modifier = Modifier.fillMaxWidth()) { Text(o.symbol + if (o.curated) "" else " (custom)") }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = amount, onValueChange = { amount = it },
                label = { Text("Amount ($fromSymbol)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { vm.fillMaxSwap(chain, from) { amount = it } }, enabled = !vm.sending) { Text("Max") }
        }
        val unitPrice = vm.priceOf(chain, from?.id)
        val typed = com.example.wallet.data.AmountParser.parse(amount)
        if (unitPrice != null && typed != null && typed.signum() > 0) {
            Text("≈ ${formatUsd(typed.toDouble() * unitPrice)}", style = MaterialTheme.typography.bodySmall)
        }
        // Say why 0x is not being compared (only for token swaps, where it applies) instead of hiding it silently.
        provider.zeroXStatus()?.takeIf { from?.id != null }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (vm.sending) CircularProgressIndicator()
        Button(
            onClick = { options.getOrNull(toIndex)?.let { vm.requestSwapQuote(chain, from, it, amount) } },
            enabled = !vm.sending && amount.isNotBlank() && options.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Get quote") }
        if (provider.supportsBridge) {
            OutlinedButton(onClick = { vm.goTo(Screen.Bridge(chain, from)) }, modifier = Modifier.fillMaxWidth()) {
                Text("Move $fromSymbol to another network…")
            }
        }
        Text(
            "Routed through ${provider.swapProviderName}. Before anything is signed, the app inspects the transaction " +
                "itself and rejects the swap if anything is off.",
            style = MaterialTheme.typography.bodySmall
        )
        TextButton(onClick = vm::back) { Text("Back") }
        }
    }

    vm.pendingSwap?.let { q ->
        AlertDialog(
            onDismissRequest = vm::cancelSwap,
            title = { Text(if (vm.network == Network.MAINNET) "Confirm MAINNET swap" else "Confirm swap") },
            text = { androidx.compose.foundation.layout.Column {
                SwapFeeWarning(vm, q)
                Text(
                    (vm.swapShortfall?.let { "$it\n\n" } ?: "") +
                    "Swap ${q.amountIn.plain()} ${q.from.symbol} for about ${q.expectedOut.plain()} ${q.to.symbol}\n\n" +
                        "PRICING DETAILS\n" +
                        PricingDetails.asText(
                            PricingDetails.rows(
                                amountIn = q.amountIn, fromSymbol = q.from.symbol, fromUsd = vm.priceOf(q.chain, q.from.id),
                                amountOut = q.expectedOut, toSymbol = q.to.symbol, toUsd = vm.priceOf(q.chain, q.to.id),
                                minOut = q.minOut, slippagePercent = q.slippageBps / 100.0
                            )
                        ) + "\n" +
                        (q.venue?.let { "Route: $it\n" } ?: "") +
                        (if (q.to.curated) "" else "\nWarning: ${q.to.symbol} is a token you added yourself, not on the built-in list. Check its contract address first.\n") +
                        (if (q.needsApproval) "\nFirst needs a token approval for exactly this amount, so 2 transactions.\n" else "") +
                        (q.gasUsd?.let { "\nEstimated network fee: about $" + it + "\n" } ?: "") +
                        "\nThis cannot be undone."
                )
            } },
            confirmButton = { TextButton(onClick = { vm.confirmSwap(activity) }, enabled = vm.swapShortfall == null) { Text("Swap") } },
            dismissButton = { TextButton(onClick = vm::cancelSwap) { Text("Cancel") } }
        )
    }
}

private fun java.math.BigDecimal.plain(): String = stripTrailingZeros().toPlainString()

@Composable
private fun BridgeScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain, from: TokenBalance?) {
    val provider = vm.providers.first { it.chain == chain }
    val symbol = from?.symbol ?: chain.symbol
    val destinations = (provider.bridgeDestinations() + provider.nearDestinations() + provider.swapKitDestinations()).distinct()
    var destIndex by remember { mutableStateOf(0) }
    var useNear by remember { mutableStateOf(false) }
    var useZeroX by remember { mutableStateOf(false) }
    var useSwapKit by remember { mutableStateOf(false) }
    var useStargate by remember { mutableStateOf(false) }
    var cctpMode by remember { mutableStateOf(0) } // 0 = off, 1 = Circle CCTP Fast, 2 = Circle CCTP Standard
    var thenIndex by remember { mutableStateOf(-1) }
    var amount by remember { mutableStateOf("") }
    val available = from?.balance ?: vm.accounts.firstOrNull { it.chain == chain }?.balance
    val swapOptions = remember(destIndex, chain, from?.id) {
        destinations.getOrNull(destIndex)?.let { vm.swapTargetsAfterBridge(chain, from, it) }.orEmpty()
    }

    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (provider.bridgeProviderNote != null) "Swap $symbol to another network" else "Move $symbol to another network", style = MaterialTheme.typography.headlineSmall)
        Text("From: ${chain.label}" + (available?.let { "  (available ${it.plain()})" } ?: ""))
        Text("To network:")
        destinations.forEachIndexed { i, d ->
            if (i == destIndex) {
                Button(onClick = { destIndex = i; thenIndex = -1; useNear = false; useZeroX = false; useSwapKit = false; useStargate = false; cctpMode = 0 }, modifier = Modifier.fillMaxWidth()) { Text(d.label) }
            } else {
                OutlinedButton(onClick = { destIndex = i; thenIndex = -1; useNear = false; useZeroX = false; useSwapKit = false; useStargate = false; cctpMode = 0 }, modifier = Modifier.fillMaxWidth()) { Text(d.label) }
            }
        }
        val selectedDest = destinations.getOrNull(destIndex)
        if (selectedDest != null && selectedDest in provider.nearDestinations()) {
            val onlyNear = selectedDest !in provider.bridgeDestinations()
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(checked = (useNear || onlyNear) && !useSwapKit, onCheckedChange = { if (!onlyNear) { useNear = it; if (it) { useZeroX = false; cctpMode = 0 } } }, enabled = !onlyNear)
                Text(
                    (if (onlyNear) "Only available through NEAR Intents: " else "Use NEAR Intents instead: ") +
                        "usually cheaper for small amounts, but it trusts ONE service for the deposit address. Max about \$25 per swap, native coin only.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (selectedDest != null && !useNear) {
            // Say why the 0x option is missing instead of hiding it silently.
            val zeroXNote = when {
                provider.zeroXDestinations().isEmpty() -> provider.zeroXStatus()
                selectedDest !in provider.zeroXDestinations() -> "0x is not available to ${selectedDest.label}."
                from == null -> "0x option: it moves tokens such as USDC, not ${chain.symbol} itself. Choose a token above to use it."
                else -> null
            }
            if (zeroXNote != null) Text(zeroXNote, style = MaterialTheme.typography.bodySmall)
        }
        // Circle CCTP: native USDC only. The wallet builds the call itself; a second step (Claim) follows on the home screen.
        if (selectedDest != null && from != null && !useNear && selectedDest in provider.cctpDestinations() &&
            from.id.equals(com.example.wallet.chain.Cctp.usdc(chain), ignoreCase = true)) {
            for ((mode, label) in listOf(
                1 to "Circle CCTP Fast: about a minute, fee about 0.01%. You claim on ${selectedDest.label} afterwards (needs a little ${selectedDest.symbol} there).",
                2 to "Circle CCTP Standard: no fee, about 10 to 20 minutes. You claim on ${selectedDest.label} afterwards (needs a little ${selectedDest.symbol} there)."
            )) {
                androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(checked = cctpMode == mode, onCheckedChange = { cctpMode = if (it) mode else 0; if (it) useZeroX = false })
                    Text(label, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        // Stargate (LayerZero): USDC, USDT and ETH between Ethereum, Base, Arbitrum, Polygon and BNB Chain. Hidden while another option is active, so there is never a silent conflict.
        val stargateFrom = from?.let { com.example.wallet.chain.SwapAsset(it.id, it.symbol, it.decimals) }
        if (selectedDest != null && !useNear && cctpMode == 0 && !useZeroX && !useSwapKit && selectedDest in provider.stargateDestinations(stargateFrom)) {
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(checked = useStargate, onCheckedChange = { useStargate = it })
                Text(
                    "Use Stargate (LayerZero): the wallet builds the call to Stargate's pool itself, your own address is the recipient, nothing to claim, " +
                        "arrives by itself. The LayerZero fee is paid in ${chain.symbol} on top.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            val evm = provider as? com.example.wallet.chain.EthereumProvider
            if (useStargate && evm != null) {
                var economy by remember { mutableStateOf(evm.stargateEconomy) }
                androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(checked = economy, onCheckedChange = { economy = it; evm.stargateEconomy = it })
                    Text("Economy: batched delivery, usually a lower fee but slower. Get a new quote after changing this.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        // why the CCTP option is missing, when it would be a reasonable thing to expect
        if (selectedDest != null && !useNear) {
            val usdcHere = com.example.wallet.chain.Cctp.usdc(chain)
            val offered = from != null && selectedDest in provider.cctpDestinations() && from.id.equals(usdcHere, ignoreCase = true)
            if (!offered) {
                val onCctpChain = provider.cctpDestinations().isNotEmpty()
                val cctpNote = when {
                    !onCctpChain && from != null && from.symbol.equals("USDC", ignoreCase = true) ->
                        "Circle CCTP option: not available from ${chain.label}. It works between Ethereum, Base, Arbitrum and Polygon mainnet only."
                    onCctpChain && from == null ->
                        "Circle CCTP option: it moves native USDC. Choose the USDC token above (not ${chain.symbol}) to use it."
                    onCctpChain && from != null && !from.id.equals(usdcHere, ignoreCase = true) ->
                        "Circle CCTP option: it moves Circle's native USDC only; ${from.symbol} here is a different token."
                    onCctpChain && selectedDest !in provider.cctpDestinations() ->
                        "Circle CCTP option: it does not reach ${selectedDest.label}. It works between Ethereum, Base, Arbitrum and Polygon only."
                    else -> null
                }
                if (cctpNote != null) Text(cctpNote, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (selectedDest != null && from != null && selectedDest in provider.zeroXDestinations() && !useNear) {
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(checked = useZeroX, onCheckedChange = { useZeroX = it; if (it) cctpMode = 0 })
                Text(
                    "Use 0x instead (routed over Across): the wallet checks every part of the transaction (contract, amount, your own " +
                        "address as recipient, no hidden message) and refuses other 0x providers. 0x keeps about 0.15%. Tokens only.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        val swapKitFrom = from?.let { com.example.wallet.chain.SwapAsset(it.id, it.symbol, it.decimals) }
        if (selectedDest != null && provider.swapKitSupports(swapKitFrom, selectedDest)) {
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(checked = useSwapKit, onCheckedChange = { useSwapKit = it; if (it) { useNear = false; useZeroX = false; cctpMode = 0 } })
                Text(
                    if (from == null)
                        "Use SwapKit instead (NEAR Intents behind it): trusts ONE service for the deposit address, max about \$25 per swap. A plain coin transfer " +
                            "that the wallet checks against SwapKit's signed quote. The direct NEAR option above does the same without the extra hop; use this to compare prices."
                    else
                        "Use SwapKit instead (NEAR Intents behind it): trusts ONE service for the deposit address, max about \$25 per swap. USDC between Ethereum, Base, " +
                            "Arbitrum, Polygon and BNB Chain, or USDT from BNB Chain to Tron (BNB Chain's USDC and USDT are Binance-bridged tokens). The wallet builds the transfer itself " +
                            "and checks SwapKit's reply. The quote shows the service's live figures, which can be lower than its first estimate (Tron has a withdrawal fee). " +
                            "Where CCTP, Stargate or Across offer the same pair they are the safer routes.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (swapOptions.isNotEmpty()) {
            Text("Then swap on arrival (optional):")
            if (thenIndex == -1) {
                Button(onClick = { thenIndex = -1 }, modifier = Modifier.fillMaxWidth()) { Text("No, just move it") }
            } else {
                OutlinedButton(onClick = { thenIndex = -1 }, modifier = Modifier.fillMaxWidth()) { Text("No, just move it") }
            }
            swapOptions.forEachIndexed { i, o ->
                if (i == thenIndex) {
                    Button(onClick = { thenIndex = i }, modifier = Modifier.fillMaxWidth()) { Text("Swap to ${o.symbol}") }
                } else {
                    OutlinedButton(onClick = { thenIndex = i }, modifier = Modifier.fillMaxWidth()) { Text("Swap to ${o.symbol}") }
                }
            }
            if (thenIndex >= 0) {
                Text(
                    "The swap is a second step once your funds arrive: the wallet takes a fresh quote and asks for your " +
                        "fingerprint/PIN again. Nothing is swapped automatically.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        OutlinedTextField(
            value = amount, onValueChange = { amount = it },
            label = { Text("Amount ($symbol)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth()
        )
        val unitPrice = vm.priceOf(chain, from?.id)
        val typed = com.example.wallet.data.AmountParser.parse(amount)
        if (unitPrice != null && typed != null && typed.signum() > 0) {
            Text("≈ ${formatUsd(typed.toDouble() * unitPrice)}", style = MaterialTheme.typography.bodySmall)
        }
        if (vm.sending) CircularProgressIndicator()
        Button(
            onClick = { destinations.getOrNull(destIndex)?.let { vm.requestBridgeQuote(chain, from, it, amount, swapOptions.getOrNull(thenIndex), useNear, useZeroX, cctpMode, useSwapKit, useStargate) } },
            enabled = !vm.sending && amount.isNotBlank() && destinations.isNotEmpty(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Get quote") }
        Text(
            if (vm.network == Network.TESTNET) {
                "TESTNET ONLY. Two routes. (1) Test ETH between Sepolia and Base Sepolia through Relay: the wallet checks the deposit " +
                    "transaction, but Relay's server, not the transaction, decides where the funds go, so it is never offered with real " +
                    "money; Relay limits test transfers to about $1. (2) The free CCIP-BnM test token between Sepolia, BNB, Base and Arbitrum testnets " +
                    "through Chainlink CCIP: the wallet builds the transaction itself and your address is inside it. Get CCIP-BnM with " +
                    "\"Get test CCIP-BnM\" on the home screen, and keep some ETH/BNB for the CCIP fee. Not every pair of networks has a CCIP lane: the wallet checks before quoting."
            } else if (provider.bridgeProviderNote != null) {
                provider.bridgeProviderNote!!
            } else {
                "Your funds move between blockchains through LI.FI, routed over Across: both are third parties. It takes minutes and " +
                    "cannot be undone. The transaction comes from LI.FI, so the wallet decodes it and refuses to sign unless the " +
                    "receiver, token, amounts and fees match what you asked for. Fees include LI.FI's 0.25% service fee. " +
                    "Start with a small amount. Supported: USDC/WETH-type tokens between Ethereum, Base, Arbitrum, Polygon and BNB Chain, and native ETH between Ethereum, Base and Arbitrum."
            },
            style = MaterialTheme.typography.bodySmall
        )
        TextButton(onClick = vm::back) { Text("Back") }
    }

    vm.pendingBridge?.let { q ->
        AlertDialog(
            onDismissRequest = vm::cancelBridge,
            title = { Text("Confirm bridge") },
            text = { androidx.compose.foundation.layout.Column {
                BridgeFeeWarning(vm, q)
                Text(
                    (vm.bridgeShortfall?.let { "$it\n\n" } ?: "") +
                    "Send ${q.amountIn.plain()} $symbol on ${q.chain.label} to ${q.destChain.label}\n\n" +
                        "You receive about ${q.amountOut.plain()} ${q.outSymbol} on ${q.destChain.label}\n" +
                        (q.destAddress?.let { "Arrives at your own address: $it\n" } ?: "") +
                        "\nPRICING DETAILS\n" +
                        PricingDetails.asText(
                            PricingDetails.rows(
                                amountIn = q.amountIn, fromSymbol = symbol,
                                // a SwapKit USDC route is dollars for dollars: if the price list has no entry for that token, count it as $1 (an estimate)
                                fromUsd = vm.priceOf(q.chain, q.from.id) ?: if (q.payload is com.example.wallet.chain.SwapKitPlan && q.from.id != null) 1.0 else null,
                                amountOut = q.amountOut, toSymbol = q.outSymbol,
                                toUsd = if (q.from.id != null) (vm.priceOf(q.chain, q.from.id) ?: if (q.payload is com.example.wallet.chain.SwapKitPlan) 1.0 else null)
                                else vm.priceOf(q.destChain),
                                minOut = q.minOut, providerFee = q.fee, providerFeePercent = q.feePercent,
                                networkFee = q.networkFee, networkFeeSymbol = q.networkFeeSymbol, networkFeeUsd = vm.priceOf(q.chain)
                            )
                        ) + "\n" +
                        (if (q.note != null && q.feePercent > 5.0) "\nWARNING: the fee is ${q.feePercent}% of this swap. It is mostly a roughly fixed cost for paying out on the destination network, so a larger amount costs less in percent. Continue only if you accept it.\n" else "") +
                        "\nEstimated time: ${etaText(q.etaSeconds)}\n" +
                        (if (q.needsApproval) "\nFirst needs a token approval for exactly this amount, so 2 transactions.\n" else "") +
                        (vm.pendingCombo?.let { c ->
                            "\nThen, once your funds arrive on ${q.destChain.label}: swap them to ${c.to.symbol} " +
                                "(preview about ${c.preview.expectedOut.plain()} ${c.to.symbol}, not guaranteed). " +
                                "That is a second step with a fresh quote and its own fingerprint/PIN prompt. " +
                                "Arrival is only watched while the app is open and unlocked; if the funds land first they simply wait on ${q.destChain.label}.\n"
                        } ?: "") +
                        (if (vm.network == Network.TESTNET) {
                            if (q.networkFeeRaw.signum() > 0) "\nTestnet only. Sent through Chainlink CCIP: your address is inside the transaction itself.\n"
                            else "\nTestnet only: Relay decides the recipient, not the transaction.\n"
                        } else "") +
                        (if (q.note != null) "\n${q.note}"
                        else if (q.networkFeeRaw.signum() > 0) "\nCCIP delivery can take many minutes. This cannot be undone."
                        else "\nIf the transfer is not filled in time, it is refunded to you on ${q.chain.label}. This cannot be undone.")
                )
            } },
            confirmButton = { TextButton(onClick = { vm.confirmBridge(activity) }, enabled = vm.bridgeShortfall == null) { Text("Bridge") } },
            dismissButton = {
                Row {
                    if (q.payload != null) TextButton(onClick = vm::dryRunBridge, enabled = !vm.sending) { Text("Dry run") }
                    TextButton(onClick = vm::cancelBridge) { Text("Cancel") }
                }
            }
        )
    }

    vm.dryRunReport?.let { report ->
        AlertDialog(
            onDismissRequest = vm::closeDryRun,
            title = { Text("Dry run") },
            text = { Text(report, modifier = Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = vm::closeDryRun) { Text("OK") } },
            dismissButton = { val cb = LocalClipboardManager.current; TextButton(onClick = { cb.setText(AnnotatedString(report)) }) { Text("Copy") } }
        )
    }
}

/** Staking: BNB goes to Lista; Ethereum has a choice of protocol. */
@Composable
private fun StakeScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain) {
    WithEarn(vm, activity, chain) {
        if (chain == Chain.BASE || chain == Chain.ARB) AaveEarnScreen(vm, activity, chain) else if (chain == Chain.BNB) BnbStakeChoice(vm, activity, chain) else if (chain == Chain.SOL) SolStakeScreen(vm, activity) else if (chain == Chain.POL) PolStakeScreen(vm, activity) else if (chain == Chain.TRX) TronStakeScreen(vm, activity) else if (chain == Chain.BNB) ListaScreen(vm, activity, chain) else EthereumStakeScreen(vm, activity, chain)
    }
}

/** On Ethereum, Polygon and BNB mainnet the Stake page also offers lending USDT and USDC through Aave. */
@Composable
private fun WithEarn(vm: WalletViewModel, activity: FragmentActivity, chain: Chain, staking: @Composable () -> Unit) {
    if (vm.isTestnet || (chain != Chain.ETH && chain != Chain.POL && chain != Chain.BNB)) {
        staking()
        return
    }
    var tab by remember { mutableStateOf(0) } // 0 stake, 1 Aave, 2 Curve
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp)) {
            TextButton(enabled = tab != 0, onClick = { tab = 0 }) { Text("Stake") }
            TextButton(enabled = tab != 1, onClick = { tab = 1 }) { Text("Aave") }
            if (chain == Chain.ETH) TextButton(enabled = tab != 2, onClick = { tab = 2 }) { Text("Curve") }
        }
        Box(Modifier.weight(1f)) {
            if (tab == 1) AaveEarnScreen(vm, activity, chain) else if (tab == 2) CurveScreen(vm, activity) else staking()
        }
    }
}

/** BNB has two ways to stake: the chain's own delegation, or Lista's liquid staking. */
@Composable
private fun BnbStakeChoice(vm: WalletViewModel, activity: FragmentActivity, chain: Chain) {
    var lista by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp)) {
            TextButton(enabled = lista, onClick = { lista = false }) { Text("Native delegation") }
            TextButton(enabled = !lista, onClick = { lista = true }) { Text("Lista (third party)") }
        }
        Box(Modifier.weight(1f)) {
            if (lista) ListaScreen(vm, activity, chain) else BnbStakeScreen(vm, activity)
        }
    }
}

@Composable
private fun ListaScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain) {
    var amount by remember { mutableStateOf("") }
    var unstakeAmount by remember { mutableStateOf("") }
    val bnb = vm.accounts.firstOrNull { it.chain == chain }?.balance
    LaunchedEffect(chain) { vm.loadLista(chain) }
    val lb = vm.listaBalances

    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Stake BNB with Lista", style = MaterialTheme.typography.headlineSmall)
        Text("You deposit BNB into Lista's stake manager and get slisBNB at your own address. One slisBNB is worth more than one BNB and grows as staking rewards build up, so you hold the same stake as a token.")
        Text("Before you stake:", style = MaterialTheme.typography.titleSmall)
        Text("• slisBNB is not BNB. It can trade a little below its redemption value on exchanges, and a bug in Lista's contracts could lose funds.")
        Text("• Lista can pause staking, and a minimum deposit applies. The wallet checks this with the contract before showing a review.")
        Text("• To get BNB back you queue a withdrawal and claim the BNB after an unbonding period of about seven days. In between you hold neither the slisBNB nor the BNB. You can also sell slisBNB on an exchange at the market price.")
        Text("Your BNB: ${bnb?.stripTrailingZeros()?.toPlainString() ?: "…"}   Your slisBNB: ${lb?.slis?.stripTrailingZeros()?.toPlainString() ?: "…"}")
        lb?.bnbPerSlis?.let { Text("1 slisBNB is worth ${it.stripTrailingZeros().toPlainString()} BNB at the contract's rate.", style = MaterialTheme.typography.bodySmall) }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = amount, onValueChange = { amount = it },
                label = { Text("Amount (BNB)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { vm.fillMaxListaStake(chain) { amount = it } }, enabled = !vm.sending) { Text("Max") }
        }
        if (vm.sending) CircularProgressIndicator()
        Button(onClick = { vm.requestListaStakeQuote(chain, amount) }, enabled = !vm.sending && amount.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Review") }

        vm.pendingListaStake?.let { q ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Confirm staking with Lista (BNB Chain)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Deposit ${q.amount.stripTrailingZeros().toPlainString()} BNB with Lista.\n\n" +
                            "Stake manager: ${q.contract}\n(pinned in this wallet, from Lista's developer documentation)\n\n" +
                            "You receive: about ${java.math.BigDecimal(q.expectedOutWei).movePointLeft(18).stripTrailingZeros().toPlainString()} ${q.outSymbol}, at your own address ${q.user}\n\n" +
                            "Network fee: about ${q.feeEth?.stripTrailingZeros()?.toPlainString() ?: "unknown"} BNB${if (q.feeRough) " (rough estimate, your balance is below the amount)" else ""}\n\n" +
                            "This cannot be undone. Getting BNB back takes a withdrawal request and about seven days.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    q.shortfall?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmListaStake(activity) }, enabled = !vm.sending && q.shortfall == null) { Text("Stake") }
                        OutlinedButton(onClick = vm::dryRunListaStake, enabled = !vm.sending) { Text("Dry run") }
                        TextButton(onClick = vm::cancelListaStake) { Text("Cancel") }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("Leave Lista: get BNB back", style = MaterialTheme.typography.titleMedium)
        Text("Your slisBNB goes into a withdrawal request. After about seven days you claim the BNB here, at the contract's rate when the request is processed.")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = unstakeAmount, onValueChange = { unstakeAmount = it },
                label = { Text("Amount (slisBNB)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = { lb?.let { unstakeAmount = it.slis.stripTrailingZeros().toPlainString() } },
                enabled = !vm.sending && lb != null && lb.slis.signum() > 0
            ) { Text("Max") }
        }
        Button(onClick = { vm.requestListaUnstakeQuote(chain, unstakeAmount) }, enabled = !vm.sending && unstakeAmount.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Review withdrawal") }

        vm.pendingListaUnstake?.let { q ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Confirm leaving Lista", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Give up ${q.amount.stripTrailingZeros().toPlainString()} slisBNB and ask Lista for the BNB.\n\n" +
                            "Stake manager: ${q.queue}\n(pinned in this wallet)\n\n" +
                            (if (q.steps == 2) "Step 1: approve exactly this amount of slisBNB to the stake manager.\nStep 2: request the withdrawal. The wallet waits for step 1 to be confirmed first.\n\n" else "One transaction: request the withdrawal (the stake manager is already approved).\n\n") +
                            "The BNB is claimed later, to your own address ${q.user}, after about seven days.\n\n" +
                            "Network fee: about ${q.feeEth?.stripTrailingZeros()?.toPlainString() ?: "unknown"} BNB${if (q.steps == 2) " for step 1; step 2 costs a similar amount" else ""}.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    q.shortfall?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmListaUnstake(activity) }, enabled = !vm.sending && q.shortfall == null) { Text("Request") }
                        OutlinedButton(onClick = vm::dryRunListaUnstake, enabled = !vm.sending) { Text("Dry run") }
                        TextButton(onClick = vm::cancelListaUnstake) { Text("Cancel") }
                    }
                }
            }
        }

        Text("Your withdrawals", style = MaterialTheme.typography.titleSmall)
        if (vm.listaWithdrawals.isEmpty()) {
            Text("None open.", style = MaterialTheme.typography.bodySmall)
        } else {
            vm.listaWithdrawals.forEach { w ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${java.math.BigDecimal(w.amountWei).movePointLeft(18).stripTrailingZeros().toPlainString()} BNB · request ${w.id} · " +
                            if (w.finalized) "ready to claim" else "unbonding",
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall
                    )
                    if (w.finalized) Button(onClick = { vm.requestListaClaim(w) }, enabled = !vm.sending) { Text("Claim") }
                }
            }
        }
        OutlinedButton(onClick = { vm.loadLista(chain) }) { Text("Refresh") }

        vm.pendingListaClaim?.let { w ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Confirm claim", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Claim ${java.math.BigDecimal(w.amountWei).movePointLeft(18).stripTrailingZeros().toPlainString()} BNB from withdrawal request ${w.id}.\n\n" +
                            "To: ${com.example.wallet.chain.Lista.MANAGER}\n(Lista stake manager, pinned in this wallet)\n\n" +
                            "Call: claimWithdraw(${w.id}), sends no BNB. The stake manager pays the BNB to the address that sends the transaction (yours). The wallet reads the request again first and refuses if it is not claimable or its amount changed.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmListaClaim(activity, chain) }, enabled = !vm.sending) { Text("Claim") }
                        TextButton(onClick = vm::cancelListaClaim) { Text("Cancel") }
                    }
                }
            }
        }
        TextButton(onClick = { vm.cancelListaStake(); vm.cancelListaUnstake(); vm.cancelListaClaim(); vm.back() }) { Text("Back") }
    }

    vm.dryRunReport?.let { report ->
        AlertDialog(
            onDismissRequest = vm::closeDryRun,
            title = { Text("Dry run") },
            text = { Text(report, modifier = Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = vm::closeDryRun) { Text("OK") } },
            dismissButton = { val cb = LocalClipboardManager.current; TextButton(onClick = { cb.setText(AnnotatedString(report)) }) { Text("Copy") } }
        )
    }
}

/** Ethereum staking: a choice of protocol, then that protocol's own page. */
@Composable
private fun EthereumStakeScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain) {
    var rocket by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!rocket) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("Lido (stETH)") }
            else OutlinedButton(onClick = { rocket = false }, modifier = Modifier.weight(1f)) { Text("Lido (stETH)") }
            if (rocket) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text("Rocket Pool (rETH)") }
            else OutlinedButton(onClick = { rocket = true }, modifier = Modifier.weight(1f)) { Text("Rocket Pool (rETH)") }
        }
        val lido by produceState<Double?>(null) { value = vm.lidoApr() }
        val pool by produceState<Double?>(null) { value = vm.rocketApr() }
        Text(
            if (rocket) pool?.let { "Rocket Pool APR: %.2f%% (from Rocket Pool, mainnet)".format(it) } ?: "Rocket Pool APR: not available right now." else lido?.let { "Lido APR: %.2f%% (7-day average, mainnet)".format(it) } ?: "Lido APR: not available right now.",
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        Box(Modifier.weight(1f)) {
            if (rocket) RocketPoolScreen(vm, activity, chain) else LidoStakeScreen(vm, activity, chain)
        }
    }
}

@Composable
private fun RocketPoolScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain) {
    var amount by remember { mutableStateOf("") }
    var burnAmount by remember { mutableStateOf("") }
    val mainnet = vm.network == Network.MAINNET
    val netName = vm.providers.first { it.chain == chain }.stakeNetworkName ?: chain.label
    LaunchedEffect(chain) { vm.loadRocket(chain) }
    val rb = vm.rocketBalances

    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Stake ETH with Rocket Pool ($netName)", style = MaterialTheme.typography.headlineSmall)
        if (!mainnet) Text("TEST NETWORK: Rocket Pool's testnet is Hoodi, so this page uses your Hoodi balance, not your Sepolia one. Test coins have no value.")
        Text("You deposit ETH into Rocket Pool and get rETH at your own address. One rETH is worth more than one ETH and grows slowly as staking rewards build up, so you hold the same stake as a token.")
        Text("Before you stake:", style = MaterialTheme.typography.titleSmall)
        Text("• rETH is not ETH. It can trade a little below or above its redemption value on exchanges, and a bug in Rocket Pool's contracts could lose funds.")
        Text("• Rocket Pool can cap or pause deposits, and a minimum deposit applies. The wallet checks this with the contract before showing a review.")
        Text("• To get ETH back, this wallet burns your rETH in the rETH contract. That works at once while the contract holds enough ETH; if it doesn't, you can redeem less, wait, or sell the rETH on an exchange.")
        Text("Your ETH on $netName: ${vm.stakeEthBalance?.stripTrailingZeros()?.toPlainString() ?: "…"}   Your rETH: ${rb?.reth?.stripTrailingZeros()?.toPlainString() ?: "…"}")
        rb?.ethPerReth?.let { Text("1 rETH is worth ${it.stripTrailingZeros().toPlainString()} ETH at the contract's rate.", style = MaterialTheme.typography.bodySmall) }
        rb?.collateralEth?.let { Text("The rETH contract can pay out up to ${it.stripTrailingZeros().toPlainString()} ETH right now.", style = MaterialTheme.typography.bodySmall) }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = amount, onValueChange = { amount = it },
                label = { Text("Amount (ETH)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { vm.fillMaxRocketStake(chain) { amount = it } }, enabled = !vm.sending) { Text("Max") }
        }
        if (vm.sending) CircularProgressIndicator()
        Button(onClick = { vm.requestRocketStakeQuote(chain, amount) }, enabled = !vm.sending && amount.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Review") }

        vm.pendingRocketStake?.let { q ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (mainnet) "Confirm MAINNET staking with Rocket Pool" else "Confirm TESTNET staking with Rocket Pool (${q.networkName})", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Deposit ${q.amount.stripTrailingZeros().toPlainString()} ETH with Rocket Pool.\n\n" +
                            "Deposit contract: ${q.contract}\n(read from Rocket Pool's RocketStorage, which is pinned in this wallet)\n\n" +
                            "You receive: about ${java.math.BigDecimal(q.expectedOutWei).movePointLeft(18).stripTrailingZeros().toPlainString()} ${q.outSymbol}, at your own address ${q.user}\n\n" +
                            "Network fee: about ${q.feeEth?.stripTrailingZeros()?.toPlainString() ?: "unknown"} ETH${if (q.feeRough) " (rough estimate, your balance is below the amount)" else ""}\n\n" +
                            "This cannot be undone. You can redeem rETH for ETH here while the rETH contract holds enough ETH.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    q.shortfall?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmRocketStake(activity) }, enabled = !vm.sending && q.shortfall == null) { Text("Stake") }
                        OutlinedButton(onClick = vm::dryRunRocketStake, enabled = !vm.sending) { Text("Dry run") }
                        TextButton(onClick = vm::cancelRocketStake) { Text("Cancel") }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("Redeem rETH for ETH", style = MaterialTheme.typography.titleMedium)
        Text("Burns your rETH in the rETH contract, which pays the ETH to your address at its current rate. No waiting, but only while the contract holds enough ETH.")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = burnAmount, onValueChange = { burnAmount = it },
                label = { Text("Amount (rETH)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = { rb?.let { burnAmount = it.reth.stripTrailingZeros().toPlainString() } },
                enabled = !vm.sending && rb != null && rb.reth.signum() > 0
            ) { Text("Max") }
        }
        Button(onClick = { vm.requestRocketUnstakeQuote(chain, burnAmount) }, enabled = !vm.sending && burnAmount.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Review redemption") }

        vm.pendingRocketBurn?.let { q ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (mainnet) "Confirm MAINNET redemption" else "Confirm TESTNET redemption (${q.networkName})", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Burn ${q.amount.stripTrailingZeros().toPlainString()} rETH for about ${java.math.BigDecimal(q.expectedEthWei).movePointLeft(18).stripTrailingZeros().toPlainString()} ETH.\n\n" +
                            "To: ${q.reth}\n(the rETH token contract, pinned in this wallet)\n\n" +
                            "The ETH is paid to your own address ${q.user}; the call has no recipient field.\n\n" +
                            "Network fee: about ${q.feeEth?.stripTrailingZeros()?.toPlainString() ?: "unknown"} ETH\n\n" +
                            "This cannot be undone.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    q.shortfall?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmRocketUnstake(activity) }, enabled = !vm.sending && q.shortfall == null) { Text("Redeem") }
                        OutlinedButton(onClick = vm::dryRunRocketUnstake, enabled = !vm.sending) { Text("Dry run") }
                        TextButton(onClick = vm::cancelRocketUnstake) { Text("Cancel") }
                    }
                }
            }
        }
        TextButton(onClick = { vm.cancelRocketStake(); vm.cancelRocketUnstake(); vm.back() }) { Text("Back") }
    }

    vm.dryRunReport?.let { report ->
        AlertDialog(
            onDismissRequest = vm::closeDryRun,
            title = { Text("Dry run") },
            text = { Text(report, modifier = Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = vm::closeDryRun) { Text("OK") } },
            dismissButton = { val cb = LocalClipboardManager.current; TextButton(onClick = { cb.setText(AnnotatedString(report)) }) { Text("Copy") } }
        )
    }
}

@Composable
private fun LidoStakeScreen(vm: WalletViewModel, activity: FragmentActivity, chain: Chain) {
    var amount by remember { mutableStateOf("") }
    val mainnet = vm.network == Network.MAINNET
    val netName = vm.providers.first { it.chain == chain }.stakeNetworkName ?: chain.label
    LaunchedEffect(chain) { vm.loadStaked(chain) }

    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Stake ETH with Lido ($netName)", style = MaterialTheme.typography.headlineSmall)
        if (!mainnet) Text("TEST NETWORK: Lido's active testnet is Hoodi, so this screen uses your Hoodi balance, not your Sepolia one. Get free Hoodi ETH from a Hoodi faucet (ethereum.org lists some), sent to your Ethereum address. Test ETH has no value.")
        Text("You send ETH to Lido's contract and get stETH back at your own address. One stETH is worth about one ETH, and your stETH balance grows a little every day.")
        Text("Before you stake:", style = MaterialTheme.typography.titleSmall)
        Text("• stETH is not ETH. It can trade slightly below ETH, and a smart-contract bug at Lido could lose funds.")
        if (mainnet) Text("• This wallet does not do Lido withdrawals. To get ETH back, add the stETH token (contract ${com.example.wallet.chain.Lido.STETH}) and swap it, or use Lido's own withdrawal page. Swapping stETH has not been tested in this wallet.")
        else Text("• Test stETH (contract ${com.example.wallet.chain.Lido.HOODI_STETH}) has no value and this wallet cannot swap or withdraw it. The point of the test is to see the stake go through.")
        if (mainnet) Text("• No spending cap: fingerprint required for each transaction. Try a dry run first.")
        Text("Your ETH on $netName: ${vm.stakeEthBalance?.stripTrailingZeros()?.toPlainString() ?: "…"}   Your stETH: ${vm.stakedBalance?.stripTrailingZeros()?.toPlainString() ?: "…"}")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = amount, onValueChange = { amount = it },
                label = { Text("Amount (ETH)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { vm.fillMaxStake(chain) { amount = it } }, enabled = !vm.sending) { Text("Max") }
        }
        val unitPrice = if (mainnet) vm.priceOf(chain, null) else null
        val typed = com.example.wallet.data.AmountParser.parse(amount)
        if (unitPrice != null && typed != null && typed.signum() > 0) {
            Text("≈ ${formatUsd(typed.toDouble() * unitPrice)}", style = MaterialTheme.typography.bodySmall)
        }
        if (vm.sending) CircularProgressIndicator()
        Button(
            onClick = { vm.requestStakeQuote(chain, amount) },
            enabled = !vm.sending && amount.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Review") }

        vm.pendingStake?.let { q ->
            val usd = (if (mainnet) vm.priceOf(q.chain, null) else null)?.let { " (≈ ${formatUsd(q.amount.toDouble() * it)})" }.orEmpty()
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (mainnet) "Confirm MAINNET staking" else "Confirm TESTNET staking (${q.networkName})", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Stake ${q.amount.stripTrailingZeros().toPlainString()} ETH$usd with Lido.\n\n" +
                            "To: ${q.contract}\n(Lido and stETH contract, pinned in this wallet)\n\n" +
                            "You receive: about ${java.math.BigDecimal(q.expectedOutWei).movePointLeft(18).stripTrailingZeros().toPlainString()} ${q.outSymbol}, at your own address ${q.user}\n\n" +
                            "Network fee: about ${q.feeEth?.stripTrailingZeros()?.toPlainString() ?: "unknown"} ETH${if (q.feeRough) " (rough estimate, your balance is below the amount)" else ""}\n\n" +
                            "This cannot be undone. Getting ETH back is not part of this wallet.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    q.shortfall?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmStake(activity) }, enabled = !vm.sending && q.shortfall == null) { Text("Stake") }
                        OutlinedButton(onClick = vm::dryRunStake, enabled = !vm.sending) { Text("Dry run") }
                        TextButton(onClick = vm::cancelStake) { Text("Cancel") }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("Unstake: get ETH back", style = MaterialTheme.typography.titleMedium)
        Text("Your stETH goes into Lido's withdrawal queue. Once Lido finalizes the request (it can take days, longer when the queue is busy) you claim the ETH here, one for one. No rewards are earned while you wait. Each step costs a network fee.")
        var unstakeAmount by remember { mutableStateOf("") }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = unstakeAmount, onValueChange = { unstakeAmount = it },
                label = { Text("Amount (stETH)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            // two wei less than the balance: stETH can move one or two wei less than it shows because of share rounding
            val stBal = vm.stakedBalance
            OutlinedButton(
                onClick = { stBal?.let { b -> unstakeAmount = b.subtract(java.math.BigDecimal(2).movePointLeft(18)).stripTrailingZeros().toPlainString() } },
                enabled = !vm.sending && stBal != null && stBal.signum() > 0
            ) { Text("Max") }
        }
        Button(
            onClick = { vm.requestUnstakeQuote(chain, unstakeAmount) },
            enabled = !vm.sending && unstakeAmount.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Review unstake") }

        vm.pendingUnstake?.let { q ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (mainnet) "Confirm MAINNET unstaking" else "Confirm TESTNET unstaking (${q.networkName})", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Give up ${q.amount.stripTrailingZeros().toPlainString()} ${com.example.wallet.chain.Lido.SYMBOL} and ask Lido for the same amount of ETH.\n\n" +
                            "Queue: ${q.queue}\n(Lido withdrawal queue, pinned in this wallet)\n\n" +
                            (if (q.steps == 2) "Step 1: approve exactly this amount of stETH to the queue.\nStep 2: request the withdrawal. The wallet waits for step 1 to be confirmed first.\n\n" else "One transaction: request the withdrawal (the queue is already approved).\n\n") +
                            "The ETH is claimed later, to your own address ${q.user}, after Lido finalizes the request.\n\n" +
                            "Network fee: about ${q.feeEth?.stripTrailingZeros()?.toPlainString() ?: "unknown"} ETH${if (q.steps == 2) " for step 1; step 2 costs a similar amount" else ""}.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    q.shortfall?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmUnstake(activity) }, enabled = !vm.sending && q.shortfall == null) { Text("Unstake") }
                        OutlinedButton(onClick = vm::dryRunUnstake, enabled = !vm.sending) { Text("Dry run") }
                        TextButton(onClick = vm::cancelUnstake) { Text("Cancel") }
                    }
                }
            }
        }

        Text("Your withdrawals", style = MaterialTheme.typography.titleSmall)
        if (vm.withdrawals.isEmpty()) {
            Text("None open.", style = MaterialTheme.typography.bodySmall)
        } else {
            vm.withdrawals.forEach { w ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${java.math.BigDecimal(w.amountWei).movePointLeft(18).stripTrailingZeros().toPlainString()} ETH · request #${w.id} · " +
                            if (w.finalized) "ready to claim" else "waiting for Lido",
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall
                    )
                    if (w.finalized) Button(onClick = { vm.requestClaim(w) }, enabled = !vm.sending) { Text("Claim") }
                }
            }
        }
        OutlinedButton(onClick = { vm.loadStaked(chain) }) { Text("Refresh") }

        vm.pendingClaim?.let { w ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Confirm claim", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Claim ${java.math.BigDecimal(w.amountWei).movePointLeft(18).stripTrailingZeros().toPlainString()} ETH from withdrawal request #${w.id}.\n\n" +
                            "To: ${if (mainnet) com.example.wallet.chain.Lido.QUEUE else com.example.wallet.chain.Lido.HOODI_QUEUE}\n(Lido withdrawal queue, pinned in this wallet)\n\n" +
                            "Call: claimWithdrawal(${w.id}), sends no ETH. The queue pays the ETH to the address that sends the transaction (yours); the wallet first checks that the request is yours, finalized and unclaimed.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.confirmClaim(activity, chain) }, enabled = !vm.sending) { Text("Claim") }
                        TextButton(onClick = vm::cancelClaim) { Text("Cancel") }
                    }
                }
            }
        }
        TextButton(onClick = { vm.cancelStake(); vm.back() }) { Text("Back") }
    }

    vm.dryRunReport?.let { report ->
        AlertDialog(
            onDismissRequest = vm::closeDryRun,
            title = { Text("Dry run") },
            text = { Text(report, modifier = Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = vm::closeDryRun) { Text("OK") } },
            dismissButton = { val cb = LocalClipboardManager.current; TextButton(onClick = { cb.setText(AnnotatedString(report)) }) { Text("Copy") } }
        )
    }
}

private fun etaText(seconds: Long): String = when {
    seconds <= 0 -> "a few minutes"
    seconds < 90 -> "about $seconds seconds"
    else -> "about ${(seconds + 30) / 60} minutes"
}

@Composable
private fun HistoryScreen(vm: WalletViewModel, chain: Chain, staking: Boolean = false) {
    val uriHandler = LocalUriHandler.current
    var keyDialog by remember { mutableStateOf(false) }
    if (keyDialog) HistoryKeyDialog(vm, chain) { keyDialog = false }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(if (staking) "Hoodi testnet history" else "${chain.label} history", style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = { vm.loadHistory(chain) }) { Text("Refresh") }
        }
        when (val h = vm.history) {
            HistoryUi.Loading -> CircularProgressIndicator()
            is HistoryUi.Failed -> {
                Text(h.message)
                if (vm.usesHistoryKey(chain)) {
                    Button(onClick = { keyDialog = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (h.needsKey) "Enter NodeReal key" else "Change NodeReal key")
                    }
                }
                vm.addressUrl(chain, staking)?.let { url ->
                    Button(onClick = { uriHandler.openUri(url) }, modifier = Modifier.fillMaxWidth()) { Text("Open my address in the block explorer") }
                }
                OutlinedButton(onClick = { vm.loadHistory(chain) }, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
            }
            is HistoryUi.Loaded -> {
                if (h.items.isEmpty()) {
                    Text("No transactions yet.")
                } else {
                    Text("Tap a transaction to open it in the block explorer.", style = MaterialTheme.typography.bodySmall)
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(h.items) { tx ->
                            TxRow(tx) { uriHandler.openUri(vm.explorerUrl(chain, tx.id, staking)) }
                        }
                    }
                }
            }
        }
        if (vm.usesHistoryKey(chain) && vm.history is HistoryUi.Loaded) {
            TextButton(onClick = { keyDialog = true }) { Text("NodeReal key…") }
        }
        TextButton(onClick = vm::back) { Text("Back") }
    }
}

@Composable
private fun HistoryKeyDialog(vm: WalletViewModel, chain: Chain, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    val saved = vm.hasHistoryKey()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("NodeReal API key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "BNB Chain has no keyless history service. Create a free account at nodereal.io, make a BNB Smart Chain mainnet API key and paste it here. " +
                        "It is stored encrypted on this phone only (not in the app's code or repo) and can only read public chain data, never move funds. " +
                        "The key is sent to NodeReal with each history request, so use a key made just for this wallet."
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; bad = false },
                    label = { Text(if (saved) "New key (a key is saved)" else "API key") },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    isError = bad,
                    supportingText = { if (bad) Text("That doesn't look like a NodeReal key (letters and digits only).") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { if (vm.saveHistoryKey(chain, text)) onDismiss() else bad = true }) { Text("Save") }
        },
        dismissButton = {
            Row {
                if (saved) TextButton(onClick = { vm.removeHistoryKey(chain); onDismiss() }) { Text("Remove key") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

@Composable
private fun TxRow(tx: TxRecord, onClick: () -> Unit) {
    val label = when (tx.direction) {
        TxDirection.IN -> "Received"
        TxDirection.OUT -> "Sent"
        TxDirection.SELF -> "To yourself"
    }
    val suffix = when (tx.status) {
        TxStatus.PENDING -> " (pending)"
        TxStatus.FAILED -> " (failed)"
        TxStatus.CONFIRMED -> ""
    }
    val sign = when (tx.direction) {
        TxDirection.IN -> "+"
        TxDirection.OUT -> "-"
        TxDirection.SELF -> ""
    }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            Modifier.padding(12.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(label + suffix, style = MaterialTheme.typography.titleSmall)
                tx.counterparty?.let { Text(shorten(it), style = MaterialTheme.typography.bodySmall) }
                Text(formatTime(tx.timeSec), style = MaterialTheme.typography.bodySmall)
            }
            Text("$sign${tx.amount.stripTrailingZeros().toPlainString()} ${tx.symbol}")
        }
    }
}

private fun formatUsd(v: Double): String =
    if (v > 0 && v < 0.01) "<$0.01"
    else java.text.NumberFormat.getCurrencyInstance(java.util.Locale.US).format(v)

private fun formatTime(sec: Long?): String =
    if (sec == null) "Pending"
    else java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
        .format(java.util.Date(sec * 1000))

@Composable
private fun QrCode(text: String, size: Dp) {
    val bitmap = remember(text) {
        val w = 512
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, w, w)
        val pixels = IntArray(w * w) { i ->
            if (matrix.get(i % w, i / w)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        Bitmap.createBitmap(pixels, w, w, Bitmap.Config.ARGB_8888)
    }
    Image(bitmap.asImageBitmap(), contentDescription = "Address QR code", modifier = Modifier.size(size))
}

private fun shorten(a: String) = if (a.length > 18) a.take(9) + "…" + a.takeLast(7) else a

/** A Circle CCTP burn waiting to be claimed on the destination network. */
@Composable
private fun CctpCard(vm: WalletViewModel, activity: FragmentActivity, p: com.example.wallet.chain.CctpPending) {
    val uri = LocalUriHandler.current
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "Claim ${java.math.BigDecimal(p.amountRaw).movePointLeft(6).toPlainString()} USDC: ${p.origin.label} → ${p.dest.label}",
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                "The USDC was burned on ${p.origin.label}. Tap Claim once Circle has signed it (${if (p.fast) "about a minute" else "10 to 20 minutes"}). " +
                    "You need a little ${p.dest.symbol} on ${p.dest.label} for gas.",
                style = MaterialTheme.typography.bodyMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(onClick = { vm.claimCctp(activity, p.id) }, enabled = !vm.sending) { Text("Claim") }
                TextButton(onClick = { uri.openUri(vm.explorerUrl(p.origin, p.id)) }) { Text("View burn") }
                TextButton(onClick = { vm.dismissCctp(p.id) }) { Text("Remove") }
            }
        }
    }
}

@Composable
private fun BridgeJobCard(vm: WalletViewModel, job: BridgeSwapJob) {
    val uri = LocalUriHandler.current
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(job.id) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis() / 1000
        }
    }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "${job.originChain.label} → ${job.destChain.label}, then swap to ${job.target.symbol}",
                style = MaterialTheme.typography.titleSmall
            )
            Text(BridgeSwapLogic.statusText(job, now), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                when (job.stage) {
                    JobStage.ARRIVED -> {
                        Button(onClick = { vm.reviewArrivalSwap(job.id) }, enabled = !vm.sending) { Text("Review swap") }
                        TextButton(onClick = { vm.dismissBridgeJob(job.id) }) { Text("Keep as is") }
                    }
                    JobStage.WAITING_FILL -> {
                        TextButton(onClick = { uri.openUri(vm.explorerUrl(job.originChain, job.depositTxId)) }) { Text("View deposit") }
                        TextButton(onClick = { vm.dismissBridgeJob(job.id) }) { Text("Stop tracking") }
                    }
                    JobStage.TIMED_OUT -> {
                        TextButton(onClick = { vm.recheckBridgeJob(job.id) }) { Text("Check again") }
                        TextButton(onClick = { uri.openUri(vm.explorerUrl(job.originChain, job.depositTxId)) }) { Text("View deposit") }
                        TextButton(onClick = { vm.dismissBridgeJob(job.id) }) { Text("Dismiss") }
                    }
                    JobStage.DONE -> {
                        job.swapTxId?.let { tx ->
                            TextButton(onClick = { uri.openUri(vm.explorerUrl(job.destChain, tx)) }) { Text("View swap") }
                        }
                        TextButton(onClick = { vm.dismissBridgeJob(job.id) }) { Text("Dismiss") }
                    }
                    JobStage.BRIDGE_FAILED -> {
                        TextButton(onClick = { uri.openUri(vm.explorerUrl(job.originChain, job.depositTxId)) }) { Text("View deposit") }
                        TextButton(onClick = { vm.dismissBridgeJob(job.id) }) { Text("Dismiss") }
                    }
                    JobStage.SWAPPING -> CircularProgressIndicator(Modifier.size(24.dp))
                }
            }
        }
    }
}

@Composable
private fun ArrivalSwapDialog(vm: WalletViewModel, activity: FragmentActivity) {
    val p = vm.pendingArrival ?: return
    val q = p.quote
    AlertDialog(
        onDismissRequest = vm::cancelArrivalSwap,
        title = { Text("Swap your bridged funds") },
        text = {
            Text(
                "Your funds arrived on ${q.chain.label}.\n\n" +
                    "Swap ${q.amountIn.plain()} ${q.from.symbol} for about ${q.expectedOut.plain()} ${q.to.symbol}\n" +
                    "Minimum you receive: ${q.minOut.plain()} ${q.to.symbol} (${q.slippageBps / 100.0}% slippage)\n" +
                    (if (p.reservedRaw.signum() > 0) "\nA small amount of ${q.from.symbol} is kept back to pay the network fee.\n" else "") +
                    (p.driftWarning?.let { "\nWarning: " + it + "\n" } ?: "") +
                    (if (q.needsApproval) "\nFirst needs a token approval for exactly this amount, so 2 transactions.\n" else "") +
                    (q.gasUsd?.let { "\nEstimated network fee: about $" + it + "\n" } ?: "") +
                    "\nThis is a fresh quote taken just now. It cannot be undone."
            )
        },
        confirmButton = { TextButton(onClick = { vm.confirmArrivalSwap(activity) }) { Text("Swap") } },
        dismissButton = { TextButton(onClick = vm::cancelArrivalSwap) { Text("Cancel") } }
    )
}

/** Shows the saved crash trace after a crash, so it can be copied and sent for diagnosis. Never uploaded automatically. */
@Composable
private fun CrashDialog() {
    val context = LocalContext.current
    var trace by remember { mutableStateOf(com.example.wallet.data.CrashReporter.log?.pending()) }
    val text = trace ?: return
    AlertDialog(
        onDismissRequest = { },
        title = { Text("The app had a problem") },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "This is a technical error report saved on your phone. It contains no keys or seed phrase, but it can " +
                        "include wallet addresses or amounts, so only share it with someone you trust.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("crash report", text))
            }) { Text("Copy") }
        },
        dismissButton = {
            TextButton(onClick = {
                com.example.wallet.data.CrashReporter.log?.clear()
                trace = null
            }) { Text("Dismiss") }
        }
    )
}

/** All wallets on this device: tap one to open it (fingerprint), rename, remove one that is not open, or add another. */
@Composable
private fun WalletsDialog(vm: WalletViewModel, activity: FragmentActivity, onDismiss: () -> Unit) {
    var renaming by remember { mutableStateOf<com.example.wallet.data.WalletEntry?>(null) }
    var removing by remember { mutableStateOf<com.example.wallet.data.WalletEntry?>(null) }
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wallets") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                vm.wallets.forEach { w ->
                    val open = w.id == vm.activeWalletId
                    Column(Modifier.fillMaxWidth()) {
                        TextButton(onClick = { onDismiss(); vm.switchWallet(activity, w.id) }, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) {
                                Text((if (open) "\u2713 " else "") + w.name)
                                Text(
                                    when {
                                        w.kind != com.example.wallet.data.WalletKind.KEY -> "Recovery phrase"
                                        w.slots != null -> "Imported keys: " + com.example.wallet.crypto.KeySlot.parseList(w.slots).joinToString(", ") { it.label }
                                        else -> "Imported private key (every network of its type)"
                                    },
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                        Row {
                            TextButton(onClick = { newName = w.name; renaming = w }) { Text("Rename") }
                            if (w.kind == com.example.wallet.data.WalletKind.KEY && w.slots != null) {
                                TextButton(onClick = { onDismiss(); vm.startAddKey(w.id) }) { Text("Add key") }
                            }
                            if (!open) TextButton(onClick = { removing = w }) { Text("Remove") }
                        }
                    }
                }
                Text(
                    "Opening another wallet asks for your fingerprint. A wallet imported from a private key has no recovery phrase and only some networks.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = { TextButton(onClick = { onDismiss(); vm.startAddWallet() }) { Text("Add wallet") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
    renaming?.let { w ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename wallet") },
            text = { OutlinedTextField(value = newName, onValueChange = { newName = it.take(com.example.wallet.data.WalletIndex.MAX_NAME) }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { vm.renameWallet(w.id, newName); renaming = null }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } }
        )
    }
    removing?.let { w ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove \"${w.name}\"?") },
            text = {
                Text(
                    "This removes the wallet from this device. Its funds are not touched, but you can only open it again with its " +
                        (if (w.kind == com.example.wallet.data.WalletKind.KEY) "private key" else "recovery phrase") +
                        ". Only remove it if you have that written down."
                )
            },
            confirmButton = { TextButton(onClick = { removing = null; onDismiss(); vm.removeWallet(activity, w.id) }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } }
        )
    }
}

/**
 * Import one private key, for ONE network (nothing is made for the others), as a new wallet or added to a wallet of imported keys. The key is hidden
 * while typing and never shown again except through "Show private keys".
 */
@Composable
private fun ImportKeyScreen(vm: WalletViewModel, activity: FragmentActivity) {
    var key by remember { mutableStateOf("") }
    var slot by remember { mutableStateOf<com.example.wallet.crypto.KeySlot?>(null) }
    var target by remember { mutableStateOf(vm.addKeyTarget) } // null = a new wallet
    val info = remember(key) {
        runCatching { com.example.wallet.crypto.ImportedKey.parse(key).let { p -> val r = p.description to p.slots; p.key.fill(0); r } }.getOrNull()
    }
    val keyWallets = vm.wallets.filter { it.kind == com.example.wallet.data.WalletKind.KEY && it.slots != null }
    val chosen = slot?.takeIf { s -> info?.second?.contains(s) == true } ?: info?.second?.singleOrNull()
    Column(Modifier.fillMaxSize().verticalScroll(keptScroll()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Import a private key", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Accepted: 64 hex characters (Ethereum-style or Tron), a Bitcoin or Litecoin key in WIF form, or a Solana key (Base58). " +
                "Only the network of the key is added: importing an Ethereum key never makes a Bitcoin, Tron or other key. The wallet has no recovery phrase. " +
                "Never import a key someone else sent you or typed into a website.",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedTextField(
            value = key, onValueChange = { key = it; slot = null }, label = { Text("Private key") }, singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false), modifier = Modifier.fillMaxWidth()
        )
        if (key.isNotBlank()) Text(if (info == null) "Not recognised yet." else "Recognised: ${info.first}.", style = MaterialTheme.typography.bodySmall)
        if (info != null && info.second.size > 1) {
            Text("This key is for:", style = MaterialTheme.typography.titleSmall)
            info.second.forEach { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.RadioButton(selected = chosen == s, onClick = { slot = s })
                    Text(s.label)
                }
            }
        } else if (info != null && chosen != null) {
            Text("Network: ${chosen.label}", style = MaterialTheme.typography.bodySmall)
        }
        if (chosen == com.example.wallet.crypto.KeySlot.BTC || chosen == com.example.wallet.crypto.KeySlot.LTC) {
            Text(
                "Bitcoin and Litecoin use this key's native SegWit address (bc1... / ltc1...): coins held at its older 1... or 3... address are not shown or spendable here.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        Text("Put it in:", style = MaterialTheme.typography.titleSmall)
        if (vm.addKeyTarget == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.RadioButton(selected = target == null, onClick = { target = null })
                Text("A new wallet")
            }
        }
        keyWallets.filter { vm.addKeyTarget == null || it.id == vm.addKeyTarget }.forEach { w ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.RadioButton(selected = target == w.id, onClick = { target = w.id })
                Text("${w.name} (" + com.example.wallet.crypto.KeySlot.parseList(w.slots).joinToString(", ") { it.name } + ")")
            }
        }
        Button(
            onClick = { val k = key; key = ""; vm.importPrivateKey(activity, k, chosen, target) },
            enabled = info != null && chosen != null,
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (target == null) "Import as a new wallet" else "Add to this wallet") }
        TextButton(onClick = vm::back) { Text("Back") }
    }
}

/** Passphrase for a file holding the private keys of the chosen accounts; then the file picker opens (its result is handled by MainActivity). */
@Composable
private fun KeysSaveDialog(vm: WalletViewModel, activity: FragmentActivity, rows: List<WalletViewModel.KeyRow>, onDone: () -> Unit) {
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDone,
        properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        title = { Text(if (rows.size == 1) "Save ${rows[0].chain.label} key as file" else "Save ${rows.size} keys as one file") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(rows.joinToString(", ") { it.chain.label }, style = MaterialTheme.typography.bodySmall)
                Text(
                    "The file holds only the private key" + (if (rows.size == 1) " of this account" else "s of these accounts") +
                        ", encrypted (AES-256) with a passphrase you choose now. Anyone who has the file and guesses the passphrase can take those accounts' funds: " +
                        "use a long passphrase you do not reuse, keep it apart from the file, and keep the file somewhere only you can reach. The passphrase is not stored.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it; problem = null }, label = { Text("Passphrase (12+ characters)") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false), modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pass2, onValueChange = { pass2 = it; problem = null }, label = { Text("Repeat passphrase") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false), modifier = Modifier.fillMaxWidth()
                )
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                problem = com.example.wallet.crypto.SeedBackup.passphraseProblem(pass, pass2)
                if (problem == null) {
                    val p = pass; val p2 = pass2
                    onDone()
                    vm.prepareKeyRowsFile(rows, p, p2) { name -> (activity as? com.example.wallet.MainActivity)?.pickBackupLocation(name) }
                }
            }) { Text("Choose where to save") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } }
    )
}
