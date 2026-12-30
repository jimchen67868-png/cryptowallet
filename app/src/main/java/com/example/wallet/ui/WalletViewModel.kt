package com.example.wallet.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wallet.AppContainer
import com.example.wallet.chain.AcrossRoutes
import com.example.wallet.chain.ArrivalCandidate
import com.example.wallet.chain.BridgeSwapCoordinator
import com.example.wallet.chain.BridgeSwapJob
import com.example.wallet.chain.BridgeSwapLogic
import com.example.wallet.chain.BridgeSwapStore
import com.example.wallet.chain.Chain
import com.example.wallet.chain.JobStage
import com.example.wallet.chain.RelayTestnet
import com.example.wallet.chain.TestnetRoutes
import com.example.wallet.chain.ChainProvider
import com.example.wallet.chain.BridgeQuote
import com.example.wallet.chain.ListaBalances
import com.example.wallet.chain.RocketBalances
import com.example.wallet.chain.RocketBurnQuote
import com.example.wallet.chain.StakeQuote
import com.example.wallet.chain.UnstakeQuote
import com.example.wallet.walletconnect.WalletConnect
import com.example.wallet.walletconnect.WcAction
import com.example.wallet.walletconnect.WcPolicy
import com.example.wallet.walletconnect.WcSolana
import com.example.wallet.walletconnect.WcPrepared
import com.example.wallet.walletconnect.WcTx
import com.example.wallet.walletconnect.WcUniswap
import com.example.wallet.walletconnect.WcWeth
import com.example.wallet.chain.WithdrawalInfo
import com.example.wallet.chain.SwapAsset
import com.example.wallet.chain.SwapGuard
import com.example.wallet.chain.SwapQuote
import com.example.wallet.chain.TokenBalance
import com.example.wallet.chain.TxRecord
import com.example.wallet.crypto.SeedGenerator
import com.example.wallet.data.AppConfig
import com.example.wallet.data.AppSettings
import com.example.wallet.data.CoinIds
import com.example.wallet.data.Network
import com.example.wallet.data.PriceService
import com.example.wallet.data.WalletRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withPermit
import com.example.wallet.data.Retry
import java.math.BigDecimal
import java.math.BigInteger
import java.util.UUID

data class Account(
    val chain: Chain,
    val address: String,
    val balance: BigDecimal? = null,
    val error: Boolean = false,
    /** Why the last refresh failed (shown to the user), or null. */
    val errorDetail: String? = null
) {
    /**
     * The account after a refresh. A failed refresh keeps the last known balance (it is only marked as not refreshed): a temporary
     * network problem must not wipe a number the user was already shown.
     */
    fun afterRefresh(fresh: BigDecimal?, failure: Throwable?): Account =
        if (failure == null && fresh != null) copy(balance = fresh, error = false, errorDetail = null)
        else copy(error = true, errorDetail = (failure?.message ?: failure?.javaClass?.simpleName ?: "no answer").take(120))
}

data class PendingSend(
    val chain: Chain,
    val token: TokenBalance?,
    val to: String,
    val amount: String,
    val fee: BigDecimal?
)

/** "Then swap on arrival" chosen together with a bridge: the swap target and an indicative quote taken up front. */
class ComboPlan(val to: SwapAsset, val preview: SwapQuote, val previewAsset: SwapAsset)

/** The swap leg of a bridge job, quoted fresh on the destination chain and waiting for the user's confirmation. */
class ArrivalSwap(val job: BridgeSwapJob, val quote: SwapQuote, val driftWarning: String?, val reservedRaw: BigInteger)

sealed interface HistoryUi {
    object Loading : HistoryUi
    class Loaded(val items: List<TxRecord>) : HistoryUi
    class Failed(val message: String, val needsKey: Boolean = false) : HistoryUi
}

sealed interface Screen {
    object Welcome : Screen
    object ShowBackup : Screen
    object ConfirmBackup : Screen
    object Import : Screen
    object ImportKey : Screen
    object Locked : Screen
    object Home : Screen
    data class Receive(val chain: Chain) : Screen
    data class Send(val chain: Chain, val token: TokenBalance? = null) : Screen
    /** [staking]: the history of the network staking happens on (Hoodi on testnet) instead of the wallet's own network. */
    data class History(val chain: Chain, val staking: Boolean = false) : Screen
    /** [toSymbol]: preselects the token to swap into (used by Stake and Unstake on Solana). */
    data class Swap(val chain: Chain, val from: TokenBalance? = null, val toSymbol: String? = null) : Screen
    data class Bridge(val chain: Chain, val from: TokenBalance? = null) : Screen
    data class Stake(val chain: Chain) : Screen
    object NetworkSettings : Screen
    /** WalletConnect (connect only). */
    object Connect : Screen
    object MainnetWarning : Screen
}

private const val NO_PHRASE = "This wallet was imported from a private key, so it has no recovery phrase. Use \"Show private keys\" instead."

/** Why an encrypted backup file is being opened: just look at the phrase, or restore a wallet from it. */
enum class OpenPurpose { VIEW, IMPORT }

class WalletViewModel(
    private val repo: WalletRepository,
    private val providersFor: (Network) -> List<ChainProvider>,
    private val settings: AppSettings,
    private val priceService: PriceService,
    bridgeStore: BridgeSwapStore,
    private val explorerKeys: com.example.wallet.security.ExplorerKeyStore,
    private val cctpStore: com.example.wallet.data.CctpStore
) : ViewModel() {

    var screen by mutableStateOf<Screen>(if (repo.hasWallet()) Screen.Locked else Screen.Welcome)
        private set

    /** The wallets on this device (public facts only: name, kind) and which one is open. */
    var wallets by mutableStateOf(repo.wallets())
        private set
    var activeWalletId by mutableStateOf(
        settings.activeWalletId?.takeIf { id -> repo.wallets().any { it.id == id } } ?: repo.wallets().firstOrNull()?.id ?: ""
    )
        private set
    /** True while the welcome/create/import pages are used to ADD a wallet to a device that already has one. */
    var addingWallet by mutableStateOf(false)
        private set
    val activeWallet: com.example.wallet.data.WalletEntry? get() = wallets.firstOrNull { it.id == activeWalletId }

    /** Circle CCTP burns that still have to be claimed on the destination network (mainnet only). */
    var cctpPending by mutableStateOf<List<com.example.wallet.chain.CctpPending>>(emptyList())
        private set

    private fun reloadCctp() {
        // only this wallet's: a claim is paid to one wallet's address and must not be offered to another
        cctpPending = if (isTestnet) emptyList() else cctpStore.all().filter { p -> p.claimTx == null && accounts.any { it.address.equals(p.recipient, ignoreCase = true) } }
    }

    /** What the snackbar's Copy button copies instead of the message itself, when there is more to hand over (see requestBridgeQuote). */
    var copyPayload by mutableStateOf<String?>(null)
        private set

    /** The page (with any selected token) the user was on when the app locked, so unlocking returns to it instead of to Home. */
    private var returnScreen: Screen? = null
    var pendingWords by mutableStateOf<List<String>>(emptyList())
        private set
    var confirmIndices by mutableStateOf<List<Int>>(emptyList())
        private set
    var accounts by mutableStateOf<List<Account>>(emptyList())
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var sending by mutableStateOf(false)
        private set
    var pendingSend by mutableStateOf<PendingSend?>(null)
        private set
    var tokens by mutableStateOf<Map<Chain, List<TokenBalance>>>(emptyMap())
        private set
    var pendingSwap by mutableStateOf<SwapQuote?>(null)
        private set
    var dryRunReport by mutableStateOf<String?>(null)
        private set
    var pendingBridge by mutableStateOf<BridgeQuote?>(null)
        private set
    /** Set when a quote was fetched for more than the balance: the quote is shown as a preview and nothing can be confirmed. */
    var bridgeShortfall by mutableStateOf<String?>(null)
        private set
    var swapShortfall by mutableStateOf<String?>(null)
        private set
    var pendingCombo by mutableStateOf<ComboPlan?>(null)
        private set
    var bridgeJobs by mutableStateOf<List<BridgeSwapJob>>(emptyList())
        private set
    var pendingArrival by mutableStateOf<ArrivalSwap?>(null)
        private set
    var history by mutableStateOf<HistoryUi>(HistoryUi.Loading)
        private set
    /** CoinGecko coin id -> USD price. */
    var prices by mutableStateOf<Map<String, Double>>(emptyMap())
        private set

    var network by mutableStateOf(settings.network)
        private set

    /**
     * Safety net for every background job: an unexpected exception becomes a message (and a saved trace) instead of
     * closing the app. Cancellation is not an error and never reaches this.
     */
    private val guard = CoroutineExceptionHandler { _, e ->
        sending = false
        com.example.wallet.data.CrashReporter.recordHandled(e)
        message = "Something went wrong (${e::class.java.simpleName}): ${e.message.orEmpty().take(160)}"
    }

    /** The networks the open wallet has an account on: all of them for a recovery phrase; for an imported key only the networks of its curve. */
    val providers: List<ChainProvider> get() = providersFor(network).filter { chainAllowed(it.chain) }

    private fun chainAllowed(chain: Chain): Boolean {
        val w = activeWallet ?: return true
        if (w.kind != com.example.wallet.data.WalletKind.KEY) return true
        // a wallet of imported keys has accounts only on the networks of the keys it holds
        if (w.slots != null) return com.example.wallet.data.WalletSlots.slotOf(chain) in com.example.wallet.crypto.KeySlot.parseList(w.slots)
        return when (w.curve) {
            "ed25519" -> chain == Chain.SOL
            "secp256k1" -> chain != Chain.SOL
            else -> true
        }
    }

    val isTestnet: Boolean get() = providers.any { it.isTestnet }

    /** The seed lives only in memory while unlocked and is wiped on lock(). */
    private var seed: ByteArray? = null

    val canGoBack: Boolean
        get() = screen is Screen.Receive || screen is Screen.Send || screen is Screen.History || screen is Screen.Swap || screen is Screen.Bridge || screen is Screen.Stake || screen == Screen.Connect ||
            screen == Screen.NetworkSettings || screen == Screen.MainnetWarning ||
            screen == Screen.ConfirmBackup || screen == Screen.ShowBackup || screen == Screen.Import || screen == Screen.ImportKey

    /** Testnet home screen: false shows the Sepolia test networks, true shows only the Hoodi (Lido staking) test network. */
    var hoodiView by mutableStateOf(settings.hoodiView)
        private set

    fun showHoodi(on: Boolean) {
        hoodiView = on
        settings.hoodiView = on
        if (on) loadStaked(Chain.ETH)
    }

    fun clearMessage() { message = null; copyPayload = null }
    fun goTo(s: Screen) { screen = s }

    fun back() {
        if (screen is Screen.Stake) { pendingStake = null; pendingUnstake = null; pendingClaim = null; pendingRocketStake = null; pendingRocketBurn = null; pendingListaStake = null; pendingListaUnstake = null; pendingListaClaim = null; pendingTron = null; pendingPol = null; polInfo = null; pendingSol = null; pendingBnb = null; bnbInfo = null; pendingAave = null; aaveInfo = null }
        screen = when (screen) {
            is Screen.Receive, is Screen.Send, is Screen.History, is Screen.Swap, is Screen.Bridge, is Screen.Stake, Screen.Connect -> Screen.Home
            Screen.ConfirmBackup -> Screen.ShowBackup
            Screen.NetworkSettings -> Screen.Home
            Screen.MainnetWarning -> Screen.NetworkSettings
            Screen.ImportKey -> if (addKeyTarget != null) { addKeyTarget = null; if (seed != null) Screen.Home else Screen.Locked } else Screen.Import
            else -> { pendingWords = emptyList(); Screen.Welcome }
        }
    }

    // ---- create / backup ----
    /** 12 words = 128 bits of entropy, 24 words = 256 bits. */
    fun startCreate(wordCount: Int = 12) {
        pendingWords = repo.generateNewMnemonic(wordCount)
        screen = Screen.ShowBackup
    }

    /** The encrypted backup, waiting for the user to pick where to save it. It is encrypted, so keeping it in memory briefly is safe. */
    private var preparedBackup: ByteArray? = null
    private var preparedIsKeys = false
    private var preparedFileName = com.example.wallet.crypto.SeedBackup.FILE_NAME

    /**
     * Saves the private keys of the chosen accounts (rows already on screen, so the fingerprint was given) as ONE encrypted file. Encrypted before the
     * picker opens, like the other backup files, because the app locks itself while the picker is open.
     */
    fun prepareKeyRowsFile(rows: List<KeyRow>, passphrase: String, confirm: String, onReady: (String) -> Unit) {
        if (rows.isEmpty()) { message = "Choose at least one account."; return }
        com.example.wallet.crypto.SeedBackup.passphraseProblem(passphrase, confirm)?.let { message = it; return }
        val text = com.example.wallet.crypto.SeedBackup.keysFileText(
            activeWallet?.name ?: "Wallet",
            rows.map { com.example.wallet.crypto.SeedBackup.KeyLine("${it.chain.label} (${it.chain.symbol})", it.address, it.format, it.key) }
        )
        val name = com.example.wallet.crypto.SeedBackup.keysFileNameFor(rows.map { it.chain.label })
        viewModelScope.launch(guard) {
            val bytes = runCatching { withContext(kotlinx.coroutines.Dispatchers.Default) { com.example.wallet.crypto.SeedBackup.encryptText(text, passphrase) } }
                .getOrElse { message = "Could not encrypt the file: ${it.message}"; return@launch }
            preparedBackup?.fill(0)
            preparedBackup = bytes
            preparedIsKeys = true
            preparedFileName = name
            onReady(name)
        }
    }

    fun prepareSingleKeyFile(row: KeyRow, passphrase: String, confirm: String, onReady: (String) -> Unit) = prepareKeyRowsFile(listOf(row), passphrase, confirm, onReady)

    /** The wallet of imported keys that a key is being added to (null while a new wallet is made from the key). */
    var addKeyTarget by mutableStateOf<String?>(null)
        private set
    fun startAddKey(walletId: String) { addKeyTarget = walletId; screen = Screen.ImportKey }

    /** The text of an opened private-keys file, on screen. Cleared whenever the app leaves the foreground. */
    var shownKeyFile by mutableStateOf<String?>(null)
        private set
    fun hideKeyFile() { shownKeyFile = null }

    /**
     * Like [prepareBackupFile], but the file holds the private key of every account of the open wallet (works for a wallet imported from a key too).
     * Fingerprint first; encrypted here; then [onReady] opens the picker.
     */
    fun prepareKeysBackupFile(activity: FragmentActivity, passphrase: String, confirm: String, onReady: () -> Unit) {
        com.example.wallet.crypto.SeedBackup.passphraseProblem(passphrase, confirm)?.let { message = it; return }
        viewModelScope.launch(guard) {
            val secret = runCatching { repo.unlock(activity, activeWalletId) }.getOrNull() ?: run { message = "Authentication cancelled. No file was written."; return@launch }
            val s = seedOf(secret)
            val lines = try {
                providers.mapNotNull { p ->
                    p.exportPrivateKey(s)?.let { e ->
                        com.example.wallet.crypto.SeedBackup.KeyLine("${p.chain.label} (${p.chain.symbol})", p.deriveAddress(s), e.format, e.key)
                    }
                }
            } finally {
                s.fill(0)
            }
            if (lines.isEmpty()) { message = "This wallet has no private keys to save."; return@launch }
            val text = com.example.wallet.crypto.SeedBackup.keysFileText(activeWallet?.name ?: "Wallet", lines)
            val bytes = runCatching { withContext(kotlinx.coroutines.Dispatchers.Default) { com.example.wallet.crypto.SeedBackup.encryptText(text, passphrase) } }
                .getOrElse { message = "Could not encrypt the file: ${it.message}"; return@launch }
            preparedBackup?.fill(0)
            preparedBackup = bytes
            preparedIsKeys = true
            preparedFileName = com.example.wallet.crypto.SeedBackup.KEYS_FILE_NAME
            onReady()
        }
    }

    /**
     * Step 1 of saving a backup file: checks the passphrase, asks for the fingerprint when the phrase comes from the saved wallet, and ENCRYPTS now,
     * before the file picker opens. The app locks itself whenever it leaves the foreground (the picker counts), so nothing may depend on the
     * unlocked session afterwards. [onReady] then opens the picker. The plain words are never written anywhere.
     */
    fun prepareBackupFile(activity: FragmentActivity, passphrase: String, confirm: String, fromSavedWallet: Boolean, onReady: () -> Unit) {
        com.example.wallet.crypto.SeedBackup.passphraseProblem(passphrase, confirm)?.let { message = it; return }
        viewModelScope.launch(guard) {
            val words: List<String> = if (fromSavedWallet) {
                when (val secret = runCatching { repo.unlock(activity, activeWalletId) }.getOrNull()) {
                    null -> { message = "Authentication cancelled. No file was written."; return@launch }
                    is com.example.wallet.data.WalletSecret.Key -> { secret.key.fill(0); message = NO_PHRASE; return@launch }
                    is com.example.wallet.data.WalletSecret.Keys -> { secret.keys.values.forEach { it.fill(0) }; message = NO_PHRASE; return@launch }
                    is com.example.wallet.data.WalletSecret.Phrase -> secret.words
                }
            } else pendingWords
            if (words.isEmpty()) { message = "No recovery phrase to save."; return@launch }
            val bytes = runCatching { withContext(kotlinx.coroutines.Dispatchers.Default) { com.example.wallet.crypto.SeedBackup.encrypt(words, passphrase) } }
                .getOrElse { message = "Could not encrypt the backup: ${it.message}"; return@launch }
            preparedBackup?.fill(0)
            preparedBackup = bytes
            preparedIsKeys = false
            preparedFileName = com.example.wallet.crypto.SeedBackup.FILE_NAME
            onReady()
        }
    }

    /** Step 2: the user picked a place (or cancelled). Writes the already-encrypted bytes; works even if the app locked in the meantime. */
    fun writePreparedBackup(activity: FragmentActivity, uri: android.net.Uri?) {
        val bytes = preparedBackup
        preparedBackup = null
        if (uri == null) { bytes?.fill(0); message = "No file was saved."; return }
        if (bytes == null) { message = "The backup was no longer in memory (the app was restarted). The empty file that was created can be deleted. Please try again."; return }
        viewModelScope.launch(guard) {
            val result = runCatching {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val out = activity.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("Could not open the file")
                    out.use { it.write(bytes) }
                }
            }
            bytes.fill(0)
            val keys = preparedIsKeys
            val savedName = preparedFileName
            message = result.fold(
                {
                    if (keys) "Encrypted private-keys file saved. The passphrase is NOT stored anywhere: keep it apart from the file, and never keep the file where others can reach it.\n\n" +
                        "To open the file without this app: ${com.example.wallet.crypto.SeedBackup.openByHand(savedName)}"
                    else "Encrypted backup file saved. The passphrase is NOT stored anywhere: keep it apart from the file. Your written words remain the main backup.\n\n" +
                        "To open the file without this app: ${com.example.wallet.crypto.SeedBackup.openByHand(savedName)}"
                },
                { "Could not save the file: ${it.message}" }
            )
        }
    }

    /** The recovery phrase being shown on screen (from the saved wallet after the fingerprint, or from a backup file). Cleared whenever the app leaves the foreground. */
    var shownPhrase by mutableStateOf<List<String>?>(null)
        private set
    fun hidePhrase() { shownPhrase = null }

    /** One account's private key for the screen. */
    class KeyRow(val chain: Chain, val address: String, val format: String, val key: String)

    /** Private keys on screen (after the fingerprint). Cleared whenever the app leaves the foreground. */
    var shownKeys by mutableStateOf<List<KeyRow>?>(null)
        private set
    fun hideKeys() { shownKeys = null }

    /** Shows the private key of every account on the current networks, after the fingerprint. */
    fun showPrivateKeys(activity: FragmentActivity) {
        viewModelScope.launch(guard) {
            val secret = runCatching { repo.unlock(activity, activeWalletId) }.getOrNull() ?: run { message = "Authentication cancelled."; return@launch }
            val s = seedOf(secret)
            try {
                shownKeys = providers.mapNotNull { p -> p.exportPrivateKey(s)?.let { KeyRow(p.chain, p.deriveAddress(s), it.format, it.key) } }
            } finally {
                s.fill(0)
            }
        }
    }

    /** Shows the saved wallet's phrase after the fingerprint. */
    fun showSavedPhrase(activity: FragmentActivity) {
        viewModelScope.launch(guard) {
            when (val secret = runCatching { repo.unlock(activity, activeWalletId) }.getOrNull()) {
                null -> message = "Authentication cancelled."
                is com.example.wallet.data.WalletSecret.Key -> { secret.key.fill(0); message = NO_PHRASE }
                is com.example.wallet.data.WalletSecret.Keys -> { secret.keys.values.forEach { it.fill(0) }; message = NO_PHRASE }
                is com.example.wallet.data.WalletSecret.Phrase -> shownPhrase = secret.words
            }
        }
    }

    /** An encrypted backup file the user picked; the passphrase is asked for next (at the top level, so a lock while the picker was open cannot lose it). */
    var pickedBackupUri by mutableStateOf<android.net.Uri?>(null)
        private set
    var backupOpenPurpose by mutableStateOf(OpenPurpose.VIEW)
        private set
    fun startOpenBackupFile(purpose: OpenPurpose) { backupOpenPurpose = purpose; pickedBackupUri = null }
    fun onBackupFilePicked(uri: android.net.Uri?) { pickedBackupUri = uri }
    fun cancelOpenBackup() { pickedBackupUri = null }

    /** Decrypts the picked backup file, then shows the phrase or restores the wallet from it. */
    fun openBackupFile(activity: FragmentActivity, passphrase: String) {
        val uri = pickedBackupUri ?: return
        val purpose = backupOpenPurpose
        pickedBackupUri = null
        viewModelScope.launch(guard) {
            val words = runCatching {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val input = activity.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Could not open the file")
                    // read at most one byte more than the largest valid file (readNBytes needs API 33; minSdk is 30)
                    val bytes = input.use { st ->
                        val buf = ByteArray(com.example.wallet.crypto.SeedBackup.MAX_FILE_BYTES + 1)
                        var n = 0
                        while (n < buf.size) { val r = st.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                        buf.copyOf(n)
                    }
                    com.example.wallet.crypto.SeedBackup.decryptAny(bytes, passphrase)
                }
            }.getOrElse { message = it.message ?: "Could not read the file."; return@launch }
            when (words) {
                is com.example.wallet.crypto.SeedBackup.Opened.Keys -> {
                    if (purpose == OpenPurpose.VIEW) {
                        shownKeyFile = words.text
                    } else {
                        val imp = com.example.wallet.crypto.SeedBackup.keysBySlot(words.text)
                        if (imp.keys.isEmpty()) message = "No usable private key was found in this file."
                        else importKeysWallet(activity, imp.keys, imp.skipped)
                    }
                }
                is com.example.wallet.crypto.SeedBackup.Opened.Phrase -> {
                    if (purpose == OpenPurpose.VIEW) {
                        shownPhrase = words.words
                    } else {
                        val entry = runCatching { repo.addPhraseWallet(activity, words.words) }.getOrNull()
                        if (entry == null) message = "Authentication cancelled." else activate(entry, com.example.wallet.data.WalletSecret.Phrase(words.words))
                    }
                }
            }
        }
    }

    fun goToConfirm() {
        confirmIndices = (0 until pendingWords.size).shuffled().take(3).sorted()
        screen = Screen.ConfirmBackup
    }

    fun confirmBackup(activity: FragmentActivity, answers: List<String>) {
        val ok = confirmIndices.zip(answers).all { (i, a) -> pendingWords[i] == a.trim().lowercase() }
        if (!ok) { message = "Those words don't match. Check your backup."; return }
        viewModelScope.launch(guard) {
            val words = pendingWords
            val entry = runCatching { repo.addPhraseWallet(activity, words) }.getOrNull()
            if (entry != null) {
                pendingWords = emptyList()
                activate(entry, com.example.wallet.data.WalletSecret.Phrase(words))
            } else {
                message = "Could not save the wallet securely."
            }
        }
    }

    // ---- import / unlock / reset ----
    fun importWallet(activity: FragmentActivity, phrase: String) {
        viewModelScope.launch(guard) {
            val imported = runCatching { repo.importPhrase(activity, phrase) }.getOrNull()
            if (imported == null) message = "Invalid phrase or authentication cancelled."
            else activate(imported.first, com.example.wallet.data.WalletSecret.Phrase(imported.second))
        }
    }

    /**
     * Imports one private key for ONE network slot (nothing is made for the other networks). With [targetWalletId] null it becomes a new wallet; otherwise it
     * is added to that wallet of imported keys. Nothing about the key is kept in the message or the log.
     */
    fun importPrivateKey(activity: FragmentActivity, text: String, slot: com.example.wallet.crypto.KeySlot? = null, targetWalletId: String? = null) {
        val parsed = try { com.example.wallet.crypto.ImportedKey.parse(text) } catch (e: IllegalArgumentException) { message = e.message ?: "Not a valid private key."; return }
        val chosen = slot ?: parsed.slots.singleOrNull()
        if (chosen == null) { parsed.key.fill(0); message = "Choose which network this key is for."; return }
        if (chosen !in parsed.slots) { parsed.key.fill(0); message = "That key cannot be used for ${chosen.label}."; return }
        viewModelScope.launch(guard) {
            if (targetWalletId == null) {
                val keys = mapOf(chosen to parsed.key)
                val entry = runCatching { repo.addKeysWallet(activity, keys) }.getOrNull()
                if (entry == null) { parsed.key.fill(0); message = "Could not save the wallet. Authentication cancelled?"; return@launch }
                activate(entry, com.example.wallet.data.WalletSecret.Keys(keys))
                message = "Wallet imported with a ${chosen.label} key. Only that network was added; nothing was made for any other network. " +
                    "It has no recovery phrase: keep the private key safe. Add more keys from Wallets." +
                    if (chosen == com.example.wallet.crypto.KeySlot.BTC || chosen == com.example.wallet.crypto.KeySlot.LTC)
                        " Bitcoin and Litecoin use this key's native SegWit address (bc1... / ltc1...); coins at its older 1... or 3... address are not shown or spendable here."
                    else ""
            } else {
                val result = runCatching { repo.addKeyToWallet(activity, targetWalletId, chosen, parsed.key) }
                parsed.key.fill(0)
                val pair = result.getOrElse { message = it.message ?: "Could not add the key."; return@launch }
                if (pair == null) { message = "Authentication cancelled. No key was added."; return@launch }
                wallets = repo.wallets()
                addKeyTarget = null
                if (targetWalletId == activeWalletId && seed != null) {
                    startSession(pair.second)
                } else {
                    screen = if (seed != null) Screen.Home else Screen.Locked
                }
                message = "Added a ${chosen.label} key to ${pair.first.name}." + if (targetWalletId != activeWalletId) " Open that wallet to use it." else ""
            }
        }
    }

    /** One new wallet from the keys of a private-keys file, one key per network. */
    private fun importKeysWallet(activity: FragmentActivity, keys: Map<com.example.wallet.crypto.KeySlot, ByteArray>, skipped: Int) {
        viewModelScope.launch(guard) {
            val entry = runCatching { repo.addKeysWallet(activity, keys) }.getOrNull()
            if (entry == null) { keys.values.forEach { it.fill(0) }; message = "Could not save the wallet. Authentication cancelled?"; return@launch }
            val names = keys.keys.joinToString(", ") { it.label }
            activate(entry, com.example.wallet.data.WalletSecret.Keys(keys))
            message = "Wallet imported with keys for: $names. Nothing was made for other networks." +
                if (skipped > 0) " $skipped line(s) in the file did not fit their network and were skipped." else ""
        }
    }

    fun unlock(activity: FragmentActivity) {
        viewModelScope.launch(guard) {
            val secret = runCatching { repo.unlock(activity, activeWalletId) }.getOrElse {
                message = "Could not unlock. If your device security changed, reset and restore with your phrase."
                return@launch
            }
            if (secret == null) message = "Authentication cancelled." else startSession(secret)
        }
    }

    // ---- several wallets ----

    /** Opens another wallet on this device: asks for the fingerprint first, then replaces the open session. */
    fun switchWallet(activity: FragmentActivity, id: String) {
        if (id == activeWalletId || wallets.none { it.id == id }) return
        viewModelScope.launch(guard) {
            val secret = runCatching { repo.unlock(activity, id) }.getOrNull() ?: run { message = "Authentication cancelled."; return@launch }
            endSessionForSwitch()
            activeWalletId = id
            settings.activeWalletId = id
            startSession(secret)
        }
    }

    /** The welcome / create / import pages, to add one more wallet. The open wallet is locked first. */
    fun startAddWallet() {
        endSessionForSwitch()
        addingWallet = true
        pendingWords = emptyList()
        screen = Screen.Welcome
    }

    fun cancelAddWallet() {
        addingWallet = false
        pendingWords = emptyList()
        screen = if (repo.hasWallet()) Screen.Locked else Screen.Welcome
    }

    fun renameWallet(id: String, name: String) {
        val clean = com.example.wallet.data.WalletIndex.cleanName(name)
        if (clean.isEmpty()) { message = "Give the wallet a name."; return }
        repo.rename(id, clean)
        wallets = repo.wallets()
    }

    /** Removes a wallet that is NOT open, after the fingerprint. Its funds are untouched, but it can only be opened again from its phrase or key. */
    fun removeWallet(activity: FragmentActivity, id: String) {
        if (id == activeWalletId) { message = "Open another wallet first, then remove this one."; return }
        viewModelScope.launch(guard) {
            val ok = runCatching { repo.remove(activity, id) }.getOrDefault(false)
            wallets = repo.wallets()
            message = if (ok) "Wallet removed from this device." else "Authentication cancelled. Nothing was removed."
        }
    }

    private fun endSessionForSwitch() {
        lock(force = true)
        returnScreen = null
        settings.rememberScreen(null)
    }

    /** A wallet was just created or imported: it becomes the open one. */
    private fun activate(entry: com.example.wallet.data.WalletEntry, secret: com.example.wallet.data.WalletSecret) {
        wallets = repo.wallets()
        activeWalletId = entry.id
        settings.activeWalletId = entry.id
        addingWallet = false
        addKeyTarget = null
        startSession(secret)
    }

    fun resetWallet() {
        lock(force = true)
        returnScreen = null
        settings.rememberScreen(null)
        repo.wipe()
        wallets = emptyList()
        activeWalletId = ""
        settings.activeWalletId = null
        addingWallet = false
        screen = Screen.Welcome
    }

    // ---- session ----
    private fun seedOf(secret: com.example.wallet.data.WalletSecret): ByteArray = when (secret) {
        is com.example.wallet.data.WalletSecret.Phrase -> SeedGenerator.toSeed(secret.words)
        is com.example.wallet.data.WalletSecret.Key -> com.example.wallet.crypto.ImportedKey.seedFor(secret.curve, secret.key).also { secret.key.fill(0) }
        is com.example.wallet.data.WalletSecret.Keys -> com.example.wallet.crypto.ImportedKey.seedForSlots(secret.keys).also { secret.keys.values.forEach { k -> k.fill(0) } }
    }

    private fun startSession(secret: com.example.wallet.data.WalletSecret) {
        val s = seedOf(secret)
        seed = s
        runCatching {
            accounts = providers.map { Account(it.chain, it.deriveAddress(s)) }
        }.onFailure {
            message = "Key derivation failed: ${it.message}"
            lock(force = true)
            return
        }
        // Return to the page the user was on (in memory if the app stayed alive, else the remembered page if recent), not always to Home.
        val back = returnScreen ?: ScreenMemory.decode(settings.rememberedScreen, settings.rememberedScreenAt, System.currentTimeMillis())
        returnScreen = null
        settings.rememberScreen(null)
        reloadCctp()
        screen = back?.takeIf { s -> ScreenMemory.chainOf(s)?.let { c -> providers.any { it.chain == c } } ?: true } ?: Screen.Home
        refreshBalances()
        resumeBridgeJobs()
    }

    /** Wipes the seed from memory. Called when the app goes to the background. */
    fun lock(force: Boolean = false) {
        shownPhrase = null // a phrase or key on screen never survives the app leaving the foreground
        shownKeys = null
        shownKeyFile = null
        if (seed == null && !force) return
        if (seed != null) {
            // A real session is ending: remember the page so the user comes back to it. Pages with secrets or half-done setup are never remembered.
            val code = ScreenMemory.encode(screen)
            returnScreen = if (code != null) screen else null
            settings.rememberScreen(code)
        }
        seed?.fill(0)
        seed = null
        accounts = emptyList()
        pendingSend = null
        pendingSwap = null
        pendingBridge = null
        pendingStake = null
        pendingUnstake = null
        pendingClaim = null
        wcPrepared = null // the request stays queued and comes back after the next unlock
        pendingRocketStake = null
        pendingRocketBurn = null
        rocketBalances = null
        pendingListaStake = null
        pendingListaUnstake = null
        pendingListaClaim = null
        listaBalances = null
        tronStake = null
        polInfo = null
        pendingPol = null
        solStakes = null
        pendingSol = null
        bnbInfo = null
        pendingBnb = null
        aaveInfo = null
        pendingAave = null
        pendingTron = null
        listaWithdrawals = emptyList()
        withdrawals = emptyList()
        stakedBalance = null
        stakeEthBalance = null
        bridgeShortfall = null
        swapShortfall = null
        pendingCombo = null
        pendingArrival = null
        stopWatching()
        bridgeJobs = emptyList()
        tokens = emptyMap()
        history = HistoryUi.Loading
        if (repo.hasWallet()) screen = Screen.Locked
    }

    /** At most a few lookups at once: the free public servers refuse (429) or time out when 13 networks are asked together. */
    private val lookupGate = kotlinx.coroutines.sync.Semaphore(4)

    fun refreshBalances() {
        refreshPrices()
        accounts.forEach { acc ->
            val provider = providers.first { it.chain == acc.chain }
            if (provider.supportsStaking) loadStaked(acc.chain)
            viewModelScope.launch(guard) {
                val result = lookupGate.withPermit { runCatching { Retry.times { provider.getBalance(acc.address) } } }
                accounts = accounts.map {
                    if (it.chain == acc.chain) it.afterRefresh(result.getOrNull(), result.exceptionOrNull()) else it
                }
            }
            viewModelScope.launch(guard) {
                lookupGate.withPermit { runCatching { Retry.times { provider.getTokenBalances(acc.address) } } }.onSuccess { list ->
                    if (accounts.any { it.chain == acc.chain }) tokens = tokens + (acc.chain to list)
                }
            }
        }
    }

    // ---- network ----
    /** Re-derives all accounts for [target] from the in-memory seed. Requires the wallet to be unlocked. */
    fun switchNetwork(target: Network) {
        val s = seed ?: return
        if (target == network) { screen = Screen.Home; return }
        network = target
        settings.network = target
        pendingSend = null
        pendingStake = null
        pendingUnstake = null
        pendingClaim = null
        wcPrepared = null // the request stays queued and comes back after the next unlock
        pendingRocketStake = null
        pendingRocketBurn = null
        rocketBalances = null
        pendingListaStake = null
        pendingListaUnstake = null
        pendingListaClaim = null
        listaBalances = null
        tronStake = null
        polInfo = null
        pendingPol = null
        solStakes = null
        pendingSol = null
        bnbInfo = null
        pendingBnb = null
        aaveInfo = null
        pendingAave = null
        pendingTron = null
        listaWithdrawals = emptyList()
        withdrawals = emptyList()
        stakedBalance = null
        stakeEthBalance = null
        pendingCombo = null
        pendingArrival = null
        tokens = emptyMap()
        history = HistoryUi.Loading
        runCatching {
            accounts = providers.map { Account(it.chain, it.deriveAddress(s)) }
        }.onFailure {
            message = "Key derivation failed: ${it.message}"
            lock(force = true)
            return
        }
        screen = Screen.Home
        message = if (target == Network.MAINNET) "Mainnet enabled. These are real funds." else "Switched to testnet."
        refreshBalances()
        resumeBridgeJobs()
    }

    /** Mainnet safety limit. Returns an error message, or null if the amount is allowed. */
    private fun limitError(chain: Chain, tokenId: String?, amount: BigDecimal): String? {
        if (network != Network.MAINNET || AppConfig.MAINNET_TX_LIMIT_USD.isInfinite()) return null
        val unit = priceOf(chain, tokenId)
            ?: return "The USD value of this asset can't be verified right now, so the mainnet safety " +
                "limit can't be applied. Try again shortly. Unpriced or custom tokens can't be sent on mainnet in this build."
        val usd = amount.toDouble() * unit
        if (usd > AppConfig.MAINNET_TX_LIMIT_USD) {
            return String.format(
                java.util.Locale.US,
                "Over the mainnet safety limit of $%.0f per transaction (this one is about $%.2f).",
                AppConfig.MAINNET_TX_LIMIT_USD, usd
            )
        }
        return null
    }

    /** Mainnet limit for a quoted swap: valued by what is sent, or by what is received when the sent token has no price. */
    private fun limitErrorSwap(q: SwapQuote): String? {
        if (network != Network.MAINNET) return null
        val inUsd = priceOf(q.chain, q.from.id)?.let { q.amountIn.toDouble() * it }
        val outUsd = (priceOf(q.chain, q.to.id) ?: if (q.to.id != null) com.example.wallet.data.UsdLimit.stablePrice(q.to.symbol) else null)?.let { q.expectedOut.toDouble() * it }
        return com.example.wallet.data.UsdLimit.error(inUsd, outUsd, AppConfig.MAINNET_TX_LIMIT_USD)
    }

    /** The same for a quoted bridge. The received side is priced when it is the destination's own coin or a dollar stablecoin. */
    private fun limitErrorBridge(q: BridgeQuote): String? {
        if (network != Network.MAINNET) return null
        val inUsd = priceOf(q.chain, q.from.id)?.let { q.amountIn.toDouble() * it }
        val outPrice = if (q.outSymbol.equals(q.destChain.symbol, ignoreCase = true)) priceOf(q.destChain, null) else com.example.wallet.data.UsdLimit.stablePrice(q.outSymbol)
        val outUsd = outPrice?.let { q.amountOut.toDouble() * it }
        return com.example.wallet.data.UsdLimit.error(inUsd, outUsd, AppConfig.MAINNET_TX_LIMIT_USD)
    }

    // ---- prices ----
    private fun refreshPrices() {
        viewModelScope.launch(guard) {
            runCatching { priceService.fetchUsd() }.onSuccess { if (it.isNotEmpty()) prices = it }
        }
    }

    /** USD price of one unit of the native coin ([tokenId] = null) or of a token; null if unknown. */
    fun priceOf(chain: Chain, tokenId: String? = null): Double? =
        CoinIds.forAsset(chain, tokenId)?.let { prices[it] }

    /** Sum of all holdings that have a known price, or null if none do. */
    fun portfolioUsd(): Double? {
        var sum = 0.0
        var any = false
        for (acc in accounts) {
            val p = priceOf(acc.chain)
            val b = acc.balance
            if (p != null && b != null) { sum += b.toDouble() * p; any = true }
            for (t in tokens[acc.chain].orEmpty()) {
                val tp = priceOf(acc.chain, t.id) ?: continue
                sum += t.balance.toDouble() * tp
                any = true
            }
        }
        return if (any) sum else null
    }

    // ---- swaps (EVM mainnet, via ParaSwap) ----
    fun requestSwapQuote(chain: Chain, from: TokenBalance?, to: SwapAsset, amountText: String) {
        val provider = providers.first { it.chain == chain }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        if (!provider.supportsSwap) {
            message = "Swaps are not available on this network."; return
        }
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        val fromAsset = SwapAsset(from?.id, from?.symbol ?: chain.symbol, from?.decimals ?: provider.nativeDecimals)
        val balance = from?.balance ?: acc.balance
        // Not enough balance: still fetch the quote so it can be looked at, but it is a preview only and cannot be confirmed.
        val shortfall = if (balance != null && amount > balance)
            "NOT ENOUGH BALANCE: you have ${balance.stripTrailingZeros().toPlainString()} ${fromAsset.symbol} and this needs ${amount.stripTrailingZeros().toPlainString()}. This is a preview only; nothing can be sent."
        else null
        // An unpriced token is checked on the quote instead (valued by what it would be swapped for).
        if (priceOf(chain, from?.id) != null) limitError(chain, from?.id, amount)?.let { message = it; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.quoteSwap(acc.address, fromAsset, to, amount) }
                .onSuccess { q ->
                    val over = limitErrorSwap(q)
                    if (over != null) message = over else { pendingSwap = q; swapShortfall = shortfall }
                }
                .onFailure { message = it.message ?: "Could not get a quote" }
            sending = false
        }
    }

    fun cancelSwap() { pendingSwap = null; swapShortfall = null }

    fun confirmSwap(activity: FragmentActivity) {
        val q = pendingSwap ?: return
        swapShortfall?.let { message = "$it Nothing was sent."; return }
        pendingSwap = null
        val provider = providers.first { it.chain == q.chain }
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (network == Network.MAINNET && !repo.confirmIdentity(activity, "Confirm mainnet swap")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            // Re-apply the USD cap right before signing.
            limitErrorSwap(q)?.let { message = it; s.fill(0); return@launch }
            sending = true
            val r = runCatching { provider.executeSwap(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Swap submitted. Tx: ${it.swapTxId}"
                screen = Screen.Home
                refreshBalances()
            }.onFailure { message = "Swap failed: ${it.message}" }
        }
    }

    // ---- moving funds to another network (Across, EVM mainnets), optionally swapping on arrival ----

    /** The provider for [chain] on the network the app is on now (bridge jobs are only handled on their own network). */
    private fun netProvider(chain: Chain): ChainProvider = providers.first { it.chain == chain }

    /** Assets the bridged funds can arrive as: ETH on the Relay test networks, LI.FI/Across routes on mainnet. */
    private fun bridgeCandidates(from: SwapAsset, chain: Chain, dest: Chain): List<SwapAsset> =
        if (isTestnet) TestnetRoutes.candidateAssets(from, chain, dest)
        else BridgeSwapLogic.candidateAssets(from, routeOf(chain), routeOf(dest))

    private fun visibleJobs(): List<BridgeSwapJob> = coordinator.jobs().filter {
        it.testnet == isTestnet && it.walletId.ifEmpty { com.example.wallet.data.WalletIndex.LEGACY_ID } == activeWalletId
    }

    private fun routeOf(chain: Chain) = AcrossRoutes.MAINNET.first { it.chain == chain }

    private fun toRaw(amount: BigDecimal, decimals: Int): BigInteger = amount.movePointRight(decimals).toBigInteger()

    /** Balances of [assets] on [chain], in raw units. An entry is null if it could not be read. */
    private suspend fun destBalances(chain: Chain, assets: List<SwapAsset>): List<BigInteger?> {
        val address = accounts.firstOrNull { it.chain == chain }?.address ?: return assets.map { null }
        val p = netProvider(chain)
        val native = runCatching { p.getBalance(address) }.getOrNull()
        val tokenList = runCatching { p.getTokenBalances(address) }.getOrNull()
        return assets.map { a ->
            if (a.id == null) native?.let { toRaw(it, a.decimals) }
            else tokenList?.let { list ->
                toRaw(list.firstOrNull { it.id.equals(a.id, ignoreCase = true) }?.balance ?: BigDecimal.ZERO, a.decimals)
            }
        }
    }

    private val coordinator = BridgeSwapCoordinator(
        store = bridgeStore,
        fillStatus = { job -> netProvider(job.originChain).bridgeFillStatus(job.trackingId ?: job.depositTxId) },
        balances = { job -> destBalances(job.destChain, job.candidates.map { it.asset }) }
    )

    private val watchers = HashMap<String, Job>()

    private fun stopWatching() {
        watchers.values.forEach { it.cancel() }
        watchers.clear()
    }

    /** Reloads saved jobs and resumes watching the ones still waiting. Mainnet only, and only while unlocked. */
    private fun resumeBridgeJobs() {
        stopWatching()
        if (seed == null) { bridgeJobs = emptyList(); return }
        coordinator.recoverInterrupted()
        bridgeJobs = visibleJobs()
        bridgeJobs.filter { it.stage == JobStage.WAITING_FILL }.forEach { startWatching(it.id) }
    }

    private fun startWatching(jobId: String) {
        if (watchers[jobId]?.isActive == true) return
        watchers[jobId] = viewModelScope.launch(guard) {
            while (true) {
                if (seed == null) return@launch
                val job = bridgeJobs.firstOrNull { it.id == jobId } ?: return@launch
                if (job.testnet != isTestnet || job.stage != JobStage.WAITING_FILL) return@launch
                val updated = coordinator.poll(job)
                bridgeJobs = visibleJobs()
                when (updated.stage) {
                    JobStage.ARRIVED -> { message = "Funds arrived on ${updated.destChain.label}. Review the swap on the home screen."; return@launch }
                    JobStage.BRIDGE_FAILED -> { message = "A bridge did not complete. See the home screen."; return@launch }
                    JobStage.TIMED_OUT -> return@launch
                    else -> {}
                }
                val elapsed = System.currentTimeMillis() / 1000 - job.startedAtSec
                delay(if (elapsed > 600) 30_000L else 15_000L)
            }
        }
    }

    /** Curated assets on [dest] that the bridged funds can be swapped into (never the bridged asset itself). */
    fun swapTargetsAfterBridge(chain: Chain, from: TokenBalance?, dest: Chain): List<SwapAsset> = try {
        val fromAsset = SwapAsset(from?.id, from?.symbol ?: chain.symbol, from?.decimals ?: 18)
        // THORChain routes (Litecoin, Tron) deliver the native coin straight to your address: no swap-on-arrival step.
        val cands = if (netProvider(chain).bridgeProviderNote != null || !dest.isEvm || from == null || chain == Chain.BNB || dest == Chain.BNB) emptyList()
        else bridgeCandidates(fromAsset, chain, dest)
        if (cands.isEmpty()) emptyList()
        else {
            val keys = cands.map { SwapGuard.tokenKey(it) }.toSet()
            netProvider(dest).swapAssets().filter { it.curated && SwapGuard.tokenKey(it) !in keys }
        }
    } catch (e: Exception) {
        // Called while the screen is drawn: an unknown route must give "no options", never a crash.
        com.example.wallet.data.CrashReporter.recordHandled(e)
        emptyList()
    }

    fun requestBridgeQuote(
        chain: Chain, from: TokenBalance?, dest: Chain, amountText: String,
        thenSwapTo: SwapAsset? = null, useNear: Boolean = false, useZeroX: Boolean = false, cctpMode: Int = 0, useSwapKit: Boolean = false, useStargate: Boolean = false
    ) {
        val provider = providers.first { it.chain == chain }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        if (!provider.supportsBridge) { message = "Moving funds to another network is not available here."; return }
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        val fromAsset = SwapAsset(from?.id, from?.symbol ?: chain.symbol, from?.decimals ?: provider.nativeDecimals)
        val balance = from?.balance ?: acc.balance
        // Not enough balance: still fetch the quote so it can be looked at, but it is a preview only and cannot be confirmed.
        val shortfall = if (balance != null && amount > balance)
            "NOT ENOUGH BALANCE: you have ${balance.stripTrailingZeros().toPlainString()} ${fromAsset.symbol} and this needs ${amount.stripTrailingZeros().toPlainString()}. This is a preview only; nothing can be sent. The network fee shown may be a typical figure."
        else null
        // An unpriced token is checked on the quote instead (valued by what it would be bridged to).
        if (priceOf(chain, from?.id) != null) limitError(chain, from?.id, amount)?.let { message = it; return }
        val destAddress = accounts.firstOrNull { it.chain == dest }?.address
        if (destAddress == null) { message = "No ${dest.label} address in this wallet"; return }
        // The optional NEAR Intents route: chosen by the user, or the only route to that network. Native coin only, capped.
        // SwapKit, when ticked and possible for this pair, takes precedence over the NEAR route that is otherwise forced for a network only NEAR reaches.
        // Stargate (LayerZero) is used only when it is ticked and no other option is: the screen hides its box while another option is active.
        val viaStargate = useStargate && !useNear && cctpMode == 0 && !useZeroX && !useSwapKit && dest in provider.stargateDestinations(fromAsset)
        val viaSwapKit = !viaStargate && useSwapKit && provider.swapKitSupports(fromAsset, dest)
        val viaNear = !viaStargate && !viaSwapKit && dest in provider.nearDestinations() && (useNear || dest !in provider.bridgeDestinations())
        if (viaNear) {
            if (from != null) { message = "Only ${chain.symbol} itself can be sent through NEAR Intents, not tokens."; return }
            val price = priceOf(chain)
            if (price == null) { message = "No price available, so the \$${com.example.wallet.chain.NearGuard.MAX_USD.toInt()} limit for this route can't be checked."; return }
            if (amount.toDouble() * price > com.example.wallet.chain.NearGuard.MAX_USD) {
                message = "The NEAR Intents route is limited to about \$${com.example.wallet.chain.NearGuard.MAX_USD.toInt()} per swap."; return
            }
        }
        // cctpMode: 0 = not used, 1 = Circle CCTP Fast, 2 = Circle CCTP Standard (native USDC only)
        // The optional SwapKit route (NEAR-only: USDC between five networks, or ETH/BNB coin to ETH/BNB/BTC; capped).
        if (viaSwapKit) {
            // a USDC amount is dollars; a coin needs a real price, otherwise the cap can't be checked
            val price = priceOf(chain, from?.id) ?: if (from != null) 1.0 else null
            if (price == null) { message = "No price available, so the \$${com.example.wallet.chain.SwapKitGuard.MAX_USD.toInt()} limit for this route can't be checked."; return }
            if (amount.toDouble() * price > com.example.wallet.chain.SwapKitGuard.MAX_USD) {
                message = "The SwapKit route is limited to about \$${com.example.wallet.chain.SwapKitGuard.MAX_USD.toInt()} per swap."; return
            }
        }
        val viaCctp = !viaNear && !viaSwapKit && cctpMode != 0 && dest in provider.cctpDestinations() && from?.id.equals(com.example.wallet.chain.Cctp.usdc(chain), ignoreCase = true)
        val viaZeroX = !viaNear && !viaSwapKit && !viaCctp && useZeroX && dest in provider.zeroXDestinations()
        if (viaZeroX && from == null) { message = "The 0x route moves tokens such as USDC, not ${chain.symbol} itself."; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching {
                val q = if (viaNear) provider.quoteNearIntents(acc.address, fromAsset, dest, destAddress, amount)
                else if (viaSwapKit) provider.quoteSwapKit(acc.address, fromAsset, dest, destAddress, amount)
                else if (viaStargate) provider.quoteStargate(acc.address, fromAsset, dest, amount)
                else if (viaCctp) provider.quoteCctp(acc.address, dest, amount, fast = cctpMode == 1)
                else if (viaZeroX) provider.quoteZeroXBridge(acc.address, fromAsset, dest, destAddress, amount)
                else provider.quoteBridgeTo(acc.address, fromAsset, dest, destAddress, amount)
                if (viaNear || (viaSwapKit && from == null)) nearLossCheck(q) // coin to coin: compare the payout with the amount sent at the app's own prices
                q to (if (viaNear || viaSwapKit || viaStargate) null else thenSwapTo?.let { buildCombo(q, it, acc.address) })
            }
                .onSuccess { (q, combo) ->
                    val over = limitErrorBridge(q)
                    if (over != null) message = over else { pendingBridge = q; pendingCombo = combo; bridgeShortfall = shortfall }
                }
                .onFailure { e ->
                    // For a 0x route the wallet cannot sign yet, Copy hands over 0x's raw reply (public data) so the route can be examined.
                    copyPayload = (e as? com.example.wallet.chain.ZeroXNoAcrossRoute)?.let { (it.message ?: "") + "\n\n" + it.raw }
                    message = e.message ?: "Could not get a bridge quote"
                }
            sending = false
        }
    }

    /** The payout must stay within [com.example.wallet.chain.NearGuard.MAX_LOSS_PERCENT] of the sent value at the app's own prices. */
    private fun nearLossCheck(q: BridgeQuote) {
        val inUsd = priceOf(q.chain)?.let { q.amountIn.toDouble() * it } ?: return
        val outUsd = priceOf(q.destChain)?.let { q.amountOut.toDouble() * it } ?: return
        com.example.wallet.chain.NearGuard.lossCheck(q.amountIn, q.chain.symbol, inUsd, outUsd)?.let { throw IllegalStateException(it) }
    }

    /**
     * Checks that "swap on arrival" can actually work before anything is sent, and takes an indicative quote.
     * Throws with a user-facing message if not.
     */
    private suspend fun buildCombo(q: BridgeQuote, to: SwapAsset, user: String): ComboPlan {
        val cands = bridgeCandidates(q.from, q.chain, q.destChain)
        require(cands.isNotEmpty()) { "Can't plan a swap for ${q.from.symbol} on ${q.destChain.label}. Bridge it first, then swap." }
        val toKey = SwapGuard.tokenKey(to)
        require(cands.none { SwapGuard.tokenKey(it) == toKey }) { "Choose a different asset to swap into." }
        require(to.curated) { "Only built-in tokens can be used for swap on arrival." }

        val dest = netProvider(q.destChain)
        // The swap on arrival needs native coin for fees. Native ETH bridged to an ETH-gas chain brings its own.
        val bringsOwnGas = q.from.id == null && (isTestnet || routeOf(q.destChain).nativeIsEth)
        if (!bringsOwnGas) {
            val reserve = BigDecimal(BridgeSwapLogic.gasReserveRaw(q.destChain, isTestnet)).movePointLeft(dest.nativeDecimals)
            val have = dest.getBalance(user)
            require(have >= reserve) {
                "You have no ${q.destChain.symbol} on ${q.destChain.label} to pay for the swap there. " +
                    "Bridge without the swap, or add a little ${q.destChain.symbol} on ${q.destChain.label} first."
            }
        }
        val previewAsset = cands.first()
        val reserveRaw = if (previewAsset.id == null) BridgeSwapLogic.gasReserveRaw(q.destChain, isTestnet) else BigInteger.ZERO
        val previewRaw = q.amountOutRaw.subtract(reserveRaw)
        require(previewRaw.signum() > 0) { "This amount is too small to cover the swap on ${q.destChain.label}." }
        val preview = dest.quoteSwap(user, previewAsset, to, BigDecimal(previewRaw).movePointLeft(previewAsset.decimals))
        return ComboPlan(to, preview, previewAsset)
    }

    fun cancelBridge() { pendingBridge = null; pendingCombo = null; bridgeShortfall = null }

    /** Stops showing a CCTP transfer (for example one that was already claimed elsewhere). Does not touch any funds. */
    fun dismissCctp(id: String) {
        cctpStore.remove(id)
        reloadCctp()
    }

    /**
     * Asks Circle whether the burn is signed; if so, checks the message names you and the burned amount, asks for your fingerprint and claims
     * the USDC on the destination network. The destination contract verifies Circle's signature itself.
     */
    fun claimCctp(activity: FragmentActivity, id: String) {
        val p = cctpPending.firstOrNull { it.id == id } ?: return
        val domain = com.example.wallet.chain.Cctp.domain(p.origin) ?: return
        val dest = providers.firstOrNull { it.chain == p.dest } ?: return
        val s = seed?.copyOf() ?: return
        sending = true
        viewModelScope.launch(guard) {
            fun stop(text: String) { message = text; sending = false; s.fill(0) }
            val att = runCatching { withContext(kotlinx.coroutines.Dispatchers.IO) { com.example.wallet.chain.Cctp.fetchAttestation(domain, p.id) } }
                .getOrElse { return@launch stop("Could not ask Circle: ${it.message}") }
            if (att == null) {
                return@launch stop("Circle has not signed this transfer yet. Fast usually takes about a minute, Standard 10 to 20 minutes. Try again shortly.")
            }
            if (!com.example.wallet.chain.Cctp.messageMatches(att.message, p.recipient, p.amountRaw)) {
                return@launch stop("Circle's message does not match this transfer, so nothing was sent.")
            }
            val haveGas = runCatching { dest.getBalance(p.recipient).signum() > 0 }.getOrDefault(true)
            if (!haveGas) {
                return@launch stop("You need a little ${p.dest.symbol} on ${p.dest.label} to pay for the claim. Add some there, then tap Claim again.")
            }
            if (!repo.confirmIdentity(activity, "Claim USDC on ${p.dest.label}")) {
                return@launch stop("Authentication cancelled. Nothing was sent.")
            }
            val r = runCatching { dest.cctpClaim(s, att.message, att.attestation) }
            s.fill(0)
            sending = false
            r.onSuccess {
                cctpStore.markClaimed(p.id, it)
                reloadCctp()
                message = "Claimed. Tx: $it. Your USDC shows on ${p.dest.label} once it confirms: tap Refresh."
                refreshBalances()
            }.onFailure {
                message = "Claim failed: ${it.message}. If it says the message was already received, it was claimed before: tap Remove on the card."
            }
        }
    }

    /** Re-checks the pending quote and shows what would be sent, without signing or sending anything. */
    fun dryRunBridge() {
        val q = pendingBridge ?: return
        val addr = accounts.firstOrNull { it.chain == q.chain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            dryRunReport = runCatching { netProvider(q.chain).dryRunBridge(addr, q) }
                .getOrElse { "DRY RUN FAILED. Nothing was sent.\n\n${it.message ?: it.javaClass.simpleName}" }
            sending = false
        }
    }

    fun closeDryRun() { dryRunReport = null }

    /** Mints the network's free test token (testnets), e.g. CCIP-BnM, so the CCIP bridge can be tried. */
    fun getFaucetToken(activity: FragmentActivity, chain: Chain) {
        val provider = providers.first { it.chain == chain }
        val symbol = provider.faucetTokenSymbol ?: return
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Get free test $symbol")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.requestFaucetToken(s) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Requested free test $symbol on ${chain.label}. Tx: $it. It shows up after the transaction confirms: tap refresh in a minute."
                refreshBalances()
            }.onFailure { message = "Could not get test $symbol: ${it.message}" }
        }
    }

    fun confirmBridge(activity: FragmentActivity) {
        val q = pendingBridge ?: return
        bridgeShortfall?.let { message = "$it Nothing was sent."; return }
        val combo = pendingCombo
        pendingBridge = null
        pendingCombo = null
        val provider = providers.first { it.chain == q.chain }
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm bridge")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            limitErrorBridge(q)?.let { message = it; s.fill(0); return@launch }

            // Snapshot the destination balances BEFORE sending: arrival is detected as a rise above this baseline.
            val baseline: List<ArrivalCandidate>? = if (combo == null) null else {
                val cands = bridgeCandidates(q.from, q.chain, q.destChain)
                val raw = destBalances(q.destChain, cands)
                if (cands.isEmpty() || raw.any { it == null }) {
                    message = "Could not read your balance on ${q.destChain.label}. Nothing was sent."
                    s.fill(0)
                    return@launch
                }
                cands.zip(raw.map { it!! }) { a, b -> ArrivalCandidate(a, b) }
            }

            sending = true
            val r = runCatching { provider.executeBridge(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                if (q.payload is com.example.wallet.chain.CctpPlan) {
                    // The USDC is burned; it still has to be claimed on the destination network. Remember it so it survives closing the app.
                    cctpStore.add(
                        com.example.wallet.chain.CctpPending(
                            id = it.swapTxId, origin = q.chain, dest = q.destChain, amountRaw = q.amountInRaw,
                            recipient = q.destAddress ?: "", fast = (q.payload as com.example.wallet.chain.CctpPlan).fast,
                            createdAtSec = System.currentTimeMillis() / 1000
                        )
                    )
                    reloadCctp()
                    message = "Burn submitted. Tx: ${it.swapTxId}. Next step: on the home screen tap Claim on the new card " +
                        "(${if ((q.payload as com.example.wallet.chain.CctpPlan).fast) "about a minute" else "10 to 20 minutes"}) and make sure you have a little ${q.destChain.symbol} on ${q.destChain.label}."
                } else if (combo != null && baseline != null) {
                    val job = BridgeSwapJob(
                        id = UUID.randomUUID().toString(),
                        originChain = q.chain, destChain = q.destChain,
                        depositTxId = it.swapTxId,
                        startedAtSec = System.currentTimeMillis() / 1000,
                        expectedOutRaw = q.amountOutRaw,
                        candidates = baseline,
                        target = combo.to,
                        previewInRaw = combo.preview.amountInRaw,
                        previewOutRaw = combo.preview.expectedOutRaw,
                        testnet = isTestnet,
                        trackingId = it.trackingId,
                        walletId = activeWalletId
                    )
                    coordinator.start(job)
                    bridgeJobs = visibleJobs()
                    startWatching(job.id)
                    message = "Bridge submitted. Tx: ${it.swapTxId}. I'll watch for your funds on ${q.destChain.label} and ask you to confirm the swap."
                } else {
                    message = "Bridge submitted. Tx: ${it.swapTxId}. Funds arrive on ${q.destChain.label} in a few minutes: open that card and tap Refresh."
                }
                screen = Screen.Home
                refreshBalances()
            }.onFailure { message = "Bridge failed: ${it.message}" }
        }
    }

    // ---- WalletConnect (connect only) ----

    /** The EVM networks of the active network set with this wallet's address on each: what a connected app gets to see. Public data only. */
    fun wcAccounts(): List<Pair<Long, String>> = providers.mapNotNull { p ->
        val id = p.evmChainId ?: return@mapNotNull null
        val addr = accounts.firstOrNull { it.chain == p.chain }?.address ?: return@mapNotNull null
        id to addr
    }

    /** A token an app's request needs that is not in the wallet yet: the refusal pop-up offers to add it. Only set for a request that was otherwise verified. */
    var wcMissingToken by mutableStateOf<Pair<Chain, String>?>(null)
        private set

    fun wcClearMissingToken() { wcMissingToken = null }

    /** Adds the token the last refused request needed (the wallet looks up its name and decimals on the network). The user asks for this by tapping the button. */
    fun wcAddMissingToken() {
        val m = wcMissingToken ?: return
        wcMissingToken = null
        WalletConnect.clearRefusal()
        addToken(m.first, m.second)
    }

    /** The request the user is being asked about: decoded and verified, waiting for Approve or Reject. */
    var wcPrepared by mutableStateOf<WcPrepared?>(null)
        private set
    private var wcBusy = false

    /**
     * Takes the oldest queued app request, decodes it against this wallet's own address and either refuses it (with the reason, to the app and the user)
     * or shows it for approval. Runs when the wallet is unlocked; requests that arrive while it is locked wait.
     */
    fun wcPump() {
        if (seed == null || wcPrepared != null || wcBusy) return
        WalletConnect.dropStale()
        val raw = WalletConnect.queue.firstOrNull() ?: return
        wcBusy = true
        viewModelScope.launch(guard) {
            val (prepared, refusal) = try { wcPrepare(raw) } catch (t: Throwable) { null to (t.message ?: "The request could not be read") } finally { wcBusy = false }
            if (prepared != null) wcPrepared = prepared
            else { WalletConnect.refuse(raw, refusal ?: "The request could not be verified"); wcPump() }
        }
    }

    private fun fmt(v: BigDecimal): String = v.stripTrailingZeros().toPlainString()

    private suspend fun wcPrepare(raw: WalletConnect.Raw): Pair<WcPrepared?, String?> {
        wcMissingToken = null // only a refusal for this very request may offer to add a token
        if (raw.method.startsWith("solana_")) return wcPrepareSolana(raw)
        val caip = raw.chain ?: return null to "The request does not say which network it is for."
        val chainId = (if (caip.startsWith("eip155:")) caip.removePrefix("eip155:").toLongOrNull() else null)
            ?: return null to "The request is for a network this wallet does not know ($caip)."
        val provider = providers.firstOrNull { it.evmChainId == chainId }
            ?: return null to "Network $caip is not available in the network set you are using now (${if (isTestnet) "testnet" else "mainnet"})."
        val acc = accounts.firstOrNull { it.chain == provider.chain } ?: return null to "This wallet has no account on ${provider.chain.label}."
        val net = provider.chain.label
        val head = "From: ${raw.app}${if (raw.url.isNotBlank()) "\n${raw.url}" else ""}\n${raw.verification}\nNetwork: $net\nYour address: ${acc.address}\n\n"

        when (raw.method) {
            "personal_sign" -> when (val d = WcTx.decodePersonalSign(raw.params, acc.address)) {
                is WcTx.SignDecoded.Refused -> return null to d.reason
                is WcTx.SignDecoded.Text -> return WcPrepared(
                    raw, provider.chain, "Sign a message",
                    head + "The app asks you to sign this text. No funds move, but a signature can prove you agreed to something, so only sign what you understand and expect.\n\n--- message ---\n${d.text}\n--- end ---",
                    WcAction.SignText(d.bytes)
                ) to null
            }
            "eth_sendTransaction" -> {
                val call = WcTx.parseCall(raw.params, acc.address, chainId).first
                if (call != null) {
                    val weth = WcWeth.decode(chainId, call.to, call.valueWei, call.dataHex)
                    if (weth != null) return wcPrepareWeth(raw, provider, acc.address, call.to, call.valueWei, weth, head)
                    if (call.dataHex.startsWith(WcUniswap.SELECTOR)) return wcPrepareSwap(raw, provider, acc.address, chainId, head)
                }
            }
        }
        when (raw.method) {
            "eth_sendTransaction" -> when (val d = WcTx.decodeSendTransaction(raw.params, acc.address, chainId)) {
                is WcTx.Decoded.Refused -> return null to d.reason
                is WcTx.Decoded.Native -> {
                    val amount = BigDecimal(d.valueWei).movePointLeft(18)
                    val fee = runCatching { provider.estimateFee(acc.address, d.to, amount) }.getOrNull()
                    return WcPrepared(
                        raw, provider.chain, "Send ${fmt(amount)} ${provider.chain.symbol}",
                        head + "Send ${fmt(amount)} ${provider.chain.symbol} to:\n${d.to}\n\nNetwork fee: ${fee?.let { "about ${fmt(it)} ${provider.chain.symbol}" } ?: "unknown until sent"}\n\nThe recipient and the amount were read from the request itself; the wallet builds the transaction from them.\n\nThis is a plain transfer. The wallet cannot check anything the app promises in return (for example a swap to another network): compare the address with the one the app shows you.",
                        WcAction.SendNative(d.to, amount)
                    ) to null
                }
                is WcTx.Decoded.Erc20Transfer -> {
                    val info = provider.tokenInfo(d.token)
                    if (info == null) {
                        wcMissingToken = provider.chain to d.token
                        return null to "The token contract ${d.token} is not in your wallet. Add the token first (Add token on the $net card), then ask again."
                    }
                    val amount = BigDecimal(d.amount).movePointLeft(info.decimals)
                    val token = com.example.wallet.chain.TokenBalance(id = info.address, symbol = info.symbol, balance = BigDecimal.ZERO, decimals = info.decimals)
                    val fee = runCatching { provider.estimateTokenFee(acc.address, token, d.to, amount) }.getOrNull()
                    return WcPrepared(
                        raw, provider.chain, "Send ${fmt(amount)} ${info.symbol}",
                        head + "Send ${fmt(amount)} ${info.symbol} to:\n${d.to}\n\nToken contract: ${info.address}\nNetwork fee: ${fee?.let { "about ${fmt(it)} ${provider.chain.symbol}" } ?: "unknown until sent"}\n\nThe recipient and the amount were read from the token call itself; the wallet builds the transfer from them.\n\nThis is a plain transfer. The wallet cannot check anything the app promises in return (for example a swap to another network): compare the address with the one the app shows you.",
                        WcAction.SendToken(token, d.to, amount)
                    ) to null
                }
            }
        }
        return null to "This wallet does not support the method ${raw.method}."
    }

    /** A Solana request: a readable message, or a transaction made only of SOL transfers from the user, compute-budget settings and readable memos. */
    private suspend fun wcPrepareSolana(raw: WalletConnect.Raw): Pair<WcPrepared?, String?> {
        val provider = providers.firstOrNull { it.chain == Chain.SOL } ?: return null to "This wallet has no Solana account in the network set you are using now."
        val acc = accounts.firstOrNull { it.chain == Chain.SOL } ?: return null to "This wallet has no Solana account yet."
        val expected = WcPolicy.solanaChain(isTestnet)
        if (raw.chain != expected) {
            return null to "The request is for ${raw.chain ?: "an unknown network"}; this wallet is on ${if (isTestnet) "Solana devnet" else "Solana mainnet"} ($expected) in the network set you are using now."
        }
        val net = if (isTestnet) "Solana devnet" else "Solana mainnet"
        val head = "From: ${raw.app}${if (raw.url.isNotBlank()) "\n${raw.url}" else ""}\n${raw.verification}\nNetwork: $net\nYour address: ${acc.address}\n\n"
        when (raw.method) {
            "solana_signMessage" -> when (val d = WcSolana.decodeSignMessage(raw.params, acc.address)) {
                is WcTx.SignDecoded.Refused -> return null to d.reason
                is WcTx.SignDecoded.Text -> return WcPrepared(
                    raw, Chain.SOL, "Sign a message",
                    head + "The app asks you to sign this text. No funds move, but a signature can prove you agreed to something, so only sign what you understand and expect.\n\n--- message ---\n${d.text}\n--- end ---",
                    WcAction.SolSignText(d.bytes)
                ) to null
            }
            "solana_signTransaction", "solana_signAndSendTransaction" -> when (val d = WcSolana.decodeTransaction(raw.params, acc.address)) {
                is WcSolana.TxDecoded.Refused -> return null to d.reason
                is WcSolana.TxDecoded.Ok -> {
                    val send = raw.method == "solana_signAndSendTransaction"
                    val lines = d.transfers.joinToString("\n\n") { "Send ${sol(it.lamports)} SOL to:\n${it.to}" }
                    val total = d.transfers.sumOf { it.lamports }
                    return WcPrepared(
                        raw, Chain.SOL, if (d.transfers.size == 1) "Send ${sol(total)} SOL" else "Send ${sol(total)} SOL in ${d.transfers.size} transfers",
                        head + lines + (d.memo?.let { "\n\nMemo: $it" } ?: "") +
                            "\n\nNetwork fee: about ${sol(d.feeLamports)} SOL\n\n" +
                            (if (send) "The wallet signs and sends this transaction." else "The wallet signs this transaction and hands it back; the app sends it.") +
                            " The recipients and amounts were read from the transaction itself, which has nothing else in it.",
                        WcAction.SolTransaction(d.tx, send)
                    ) to null
                }
            }
        }
        return null to "This wallet does not support the method ${raw.method}."
    }

    private fun sol(lamports: Long): String = BigDecimal.valueOf(lamports).movePointLeft(9).stripTrailingZeros().toPlainString()

    /** Wrapping or unwrapping the network's coin: a plain, fully readable call to the pinned wrapped-coin contract. */
    private suspend fun wcPrepareWeth(
        raw: WalletConnect.Raw, provider: ChainProvider, user: String, to: String, valueWei: BigInteger, decoded: WcWeth.Decoded, head: String
    ): Pair<WcPrepared?, String?> {
        val sym = provider.chain.symbol
        val wsym = "W$sym"
        return when (decoded) {
            is WcWeth.Decoded.Refused -> null to decoded.reason
            is WcWeth.Decoded.Wrap -> {
                val amount = BigDecimal(decoded.amountWei).movePointLeft(18)
                val fee = runCatching { provider.estimateVerifiedCallFee(user, to, decoded.data, valueWei) }.getOrNull()
                WcPrepared(
                    raw, provider.chain, "Wrap ${fmt(amount)} $sym",
                    head + "Wrap ${fmt(amount)} $sym into $wsym.\n\n" +
                        "You send: ${fmt(amount)} $sym\n" +
                        "You receive: ${fmt(amount)} $wsym, minted to your own address (one for one; $wsym is a token, and you can unwrap it again)\n" +
                        "Contract: ${decoded.wrappedNative} (the wrapped-coin contract of ${provider.chain.label}, pinned in this wallet)\n" +
                        "Network fee: ${fee?.let { "about ${fmt(it)} $sym" } ?: "unknown until sent"}\n\n" +
                        "The call has no recipient field: the contract mints to whoever sends it.",
                    WcAction.WethCall(to, decoded.data, valueWei)
                ) to null
            }
            is WcWeth.Decoded.Unwrap -> {
                val amount = BigDecimal(decoded.amountWei).movePointLeft(18)
                val fee = runCatching { provider.estimateVerifiedCallFee(user, to, decoded.data, valueWei) }.getOrNull()
                WcPrepared(
                    raw, provider.chain, "Unwrap ${fmt(amount)} $wsym",
                    head + "Unwrap ${fmt(amount)} $wsym into $sym.\n\n" +
                        "You give up: ${fmt(amount)} $wsym from your address\n" +
                        "You receive: ${fmt(amount)} $sym, sent back to your own address\n" +
                        "Contract: ${decoded.wrappedNative} (the wrapped-coin contract of ${provider.chain.label}, pinned in this wallet)\n" +
                        "Network fee: ${fee?.let { "about ${fmt(it)} $sym" } ?: "unknown until sent"}\n\n" +
                        "The call has no recipient field: the contract pays whoever sends it.",
                    WcAction.WethCall(to, decoded.data, valueWei)
                ) to null
            }
        }
    }

    /** A Uniswap swap request: verified byte for byte by [WcUniswap], then checked against market prices where they exist, then shown for approval. */
    private suspend fun wcPrepareSwap(
        raw: WalletConnect.Raw, provider: ChainProvider, user: String, chainId: Long, head: String
    ): Pair<WcPrepared?, String?> {
        val call = WcTx.parseCall(raw.params, user, chainId).first ?: return null to "The request is not a readable transaction."
        val swap = when (val r = WcUniswap.verify(chainId, user, call.to, call.valueWei, call.dataHex, System.currentTimeMillis() / 1000)) {
            is WcUniswap.Result.Refused -> return null to r.reason
            is WcUniswap.Result.Ok -> r.swap
        }
        val info = provider.tokenInfo(swap.tokenOut)
        if (info == null) {
            wcMissingToken = provider.chain to swap.tokenOut
            return null to "The token you would receive (${swap.tokenOut}) is not in your wallet. Add it first (Add token on the ${provider.chain.label} card), then ask again."
        }
        val sym = provider.chain.symbol
        val amountIn = BigDecimal(swap.amountInWei).movePointLeft(18)
        val minOut = BigDecimal(swap.amountOutMin).movePointLeft(info.decimals)
        val priceLine: String
        if (!isTestnet) {
            val pIn = priceOf(provider.chain, null)
            val pOut = priceOf(provider.chain, info.address)
            if (pIn != null && pOut != null && pIn > 0.0) {
                val inUsd = amountIn.toDouble() * pIn
                val pct = if (inUsd > 0.0) minOut.toDouble() * pOut / inUsd * 100.0 else 0.0
                if (pct < 90.0) {
                    return null to "The swap would accept as little as ${"%.0f".format(pct)}% of the value you send at current prices (at least ${fmt(minOut)} ${info.symbol} for ${fmt(amountIn)} $sym). That slippage setting is too loose to approve."
                }
                priceLine = "The minimum is about ${"%.1f".format(pct)}% of the value you send at current prices; the difference is the price you accept to lose to slippage and fees."
            } else priceLine = "The minimum could not be checked against market prices (no price for one of the two)."
        } else priceLine = "Test network: no price check."
        val fee = runCatching { provider.estimateVerifiedCallFee(user, swap.router, swap.canonicalData, swap.amountInWei) }.getOrNull()
        val via = swap.path.drop(1).dropLast(1)
        val route = "$sym → ${info.symbol} through Uniswap v${swap.poolVersion}" + (if (via.isNotEmpty()) " via ${via.joinToString(", ")}" else "") +
            ", pool fee ${swap.fees.joinToString(" then ") { "%.2f%%".format(it / 10000.0) }}"
        val minutes = ((swap.deadlineSec - System.currentTimeMillis() / 1000) / 60).coerceAtLeast(0)
        return WcPrepared(
            raw, provider.chain, "Swap ${fmt(amountIn)} $sym for ${info.symbol}",
            head + "Swap ${fmt(amountIn)} $sym for ${info.symbol} on Uniswap.\n\n" +
                "You send: ${fmt(amountIn)} $sym" + (if (swap.poolVersion == 3) " (the router wraps it in the same transaction)" else "") + "\n" +
                "You receive at least: ${fmt(minOut)} ${info.symbol}, sent to your own address\n" +
                "Token: ${info.address}\n" +
                "Route: $route\n" +
                "Router: ${swap.router} (Uniswap Universal Router 2.1.2, pinned in this wallet)\n" +
                "Deadline: in about $minutes min\n" +
                "Network fee: ${fee?.let { "about ${fmt(it)} $sym" } ?: "unknown until sent"}\n\n" +
                "$priceLine\n\n" +
                "The wallet read the call, rebuilt it byte for byte and found nothing else in it. The minimum is the app's own slippage setting: compare it with the rate the app showed you.",
            WcAction.UniswapSwap(swap.router, swap.canonicalData, swap.amountInWei)
        ) to null
    }

    fun wcApprove(activity: FragmentActivity) {
        val p = wcPrepared ?: return
        val provider = providers.firstOrNull { it.chain == p.chain } ?: return
        val s = seed?.copyOf() ?: return
        wcPrepared = null
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Approve: ${p.title}")) {
                s.fill(0)
                message = "Authentication cancelled. Nothing was signed or sent."
                wcPrepared = p // still waiting: the user can retry or reject
                return@launch
            }
            sending = true
            val r = runCatching {
                when (val a = p.action) {
                    is WcAction.SendNative -> provider.send(s, a.to, a.amount)
                    is WcAction.SendToken -> provider.sendToken(s, a.token, a.to, a.amount)
                    is WcAction.SignText -> provider.signPersonalMessage(s, a.bytes)
                    is WcAction.UniswapSwap -> provider.sendVerifiedSwap(s, a.router, a.dataHex, a.valueWei)
                    is WcAction.WethCall -> provider.sendVerifiedWethCall(s, a.to, a.dataHex, a.valueWei)
                    is WcAction.SolSignText -> org.json.JSONObject().put("signature", provider.signSolanaMessage(s, a.bytes)).toString()
                    is WcAction.SolTransaction -> {
                        val x = provider.signSolanaTransaction(s, a.tx, a.send)
                        val o = org.json.JSONObject().put("signature", x.signature)
                        if (!a.send) o.put("transaction", x.signedTxBase64)
                        o.toString()
                    }
                }
            }
            s.fill(0)
            sending = false
            r.onSuccess { result ->
                WalletConnect.respondResult(p.raw, result)
                message = when (val a = p.action) {
                    is WcAction.SignText, is WcAction.SolSignText -> "Message signed for ${p.raw.app}."
                    is WcAction.SolTransaction ->
                        if (a.send) "Sent for ${p.raw.app}. Tx: ${org.json.JSONObject(result).optString("signature")}"
                        else "Transaction signed for ${p.raw.app}; the app sends it."
                    else -> "Sent for ${p.raw.app}. Tx: $result"
                }
                refreshBalances()
            }.onFailure { e ->
                WalletConnect.respondFailure(p.raw, e.message ?: "The request failed")
                message = "The request from ${p.raw.app} failed: ${e.message}"
            }
        }
    }

    fun wcReject() {
        val p = wcPrepared ?: return
        wcPrepared = null
        WalletConnect.rejectRequest(p.raw)
    }

    /** The Solana account an app may see: the CAIP-2 chain of the active network set (mainnet or devnet) and this wallet's address on it. */
    fun wcSolanaAccounts(): List<Pair<String, String>> {
        val addr = accounts.firstOrNull { it.chain == Chain.SOL }?.address ?: return emptyList()
        if (providers.none { it.chain == Chain.SOL }) return emptyList()
        return listOf(WcPolicy.solanaChain(isTestnet) to addr)
    }

    /** Reads the QR code in a picture the user chose and starts pairing with it. The picture is decoded off the main thread and not kept. */
    fun wcPairFromImage(context: android.content.Context, uri: android.net.Uri) {
        viewModelScope.launch(guard) {
            val text = withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { com.example.wallet.walletconnect.WcQr.decodeUri(context, uri) }.getOrNull() }
            WalletConnect.pairFromQr(text, "picture")
        }
    }

    fun wcNetworkNames(): String =
        (providers.filter { it.evmChainId != null }.map { it.chain.label } + if (wcSolanaAccounts().isNotEmpty()) listOf("Solana (${if (isTestnet) "devnet" else "mainnet"})") else emptyList())
            .joinToString(", ")

    // ---- staking (Ethereum mainnet, Lido) ----

    var pendingStake by mutableStateOf<StakeQuote?>(null)
        private set

    /** The staked token balance (stETH) shown on the staking screen; null while unknown. */
    var stakedBalance by mutableStateOf<BigDecimal?>(null)
        private set

    /** The ETH balance on the network staking happens on (Hoodi on testnet, which is not the wallet's Sepolia balance); null while unknown. */
    var stakeEthBalance by mutableStateOf<BigDecimal?>(null)
        private set

    fun loadStaked(chain: Chain) {
        val prov = netProvider(chain)
        if (!prov.supportsStaking) return
        val addr = accounts.firstOrNull { it.chain == chain }?.address ?: return
        viewModelScope.launch(guard) {
            stakedBalance = runCatching { prov.stakedBalance(addr) }.getOrNull()
            stakeEthBalance = runCatching { prov.stakeEthBalance(addr) }.getOrNull()
            withdrawals = runCatching { prov.withdrawals(addr) }.getOrElse { withdrawals }
        }
    }

    fun requestStakeQuote(chain: Chain, amountText: String) {
        val provider = netProvider(chain)
        if (!provider.supportsStaking) { message = "Staking is not available on this network"; return }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        limitError(chain, null, amount)?.let { message = it; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.quoteStake(acc.address, amount) }
                .onSuccess { pendingStake = it }
                .onFailure { message = it.message ?: "Could not get a staking quote" }
            sending = false
        }
    }

    fun cancelStake() { pendingStake = null }

    /** Fills the stake amount with what is left after the network fee: the balance on the staking network, minus the fee, up to Lido's current limit. */
    fun fillMaxStake(chain: Chain, onResult: (String) -> Unit) {
        val provider = netProvider(chain)
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        if (!provider.supportsStaking) return
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.maxStakeAmount(acc.address) }
                .onSuccess { v ->
                    if (v == null || v.signum() <= 0) message = "Not enough ETH to stake after the network fee"
                    else onResult(v.stripTrailingZeros().toPlainString())
                }
                .onFailure { message = it.message ?: "Could not read your balance" }
            sending = false
        }
    }

    // ---- Lista DAO (BNB to slisBNB; leave by request and claim) ----

    var listaBalances by mutableStateOf<ListaBalances?>(null)
        private set
    var listaWithdrawals by mutableStateOf<List<WithdrawalInfo>>(emptyList())
        private set
    var pendingListaStake by mutableStateOf<StakeQuote?>(null)
        private set
    var pendingListaUnstake by mutableStateOf<UnstakeQuote?>(null)
        private set
    var pendingListaClaim by mutableStateOf<WithdrawalInfo?>(null)
        private set

    fun loadLista(chain: Chain) {
        val prov = netProvider(chain)
        if (!prov.supportsLista) return
        val addr = accounts.firstOrNull { it.chain == chain }?.address ?: return
        viewModelScope.launch(guard) {
            listaBalances = runCatching { prov.listaBalances(addr) }.getOrNull()
            listaWithdrawals = runCatching { prov.listaWithdrawals(addr) }.getOrElse { listaWithdrawals }
        }
    }

    fun requestListaStakeQuote(chain: Chain, amountText: String) {
        val provider = netProvider(chain)
        if (!provider.supportsLista) { message = "Lista is not available here"; return }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        limitError(chain, null, amount)?.let { message = it; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.quoteListaStake(acc.address, amount) }
                .onSuccess { pendingListaStake = it }
                .onFailure { message = it.message ?: "Could not get a Lista quote" }
            sending = false
        }
    }

    fun cancelListaStake() { pendingListaStake = null }

    fun dryRunListaStake() {
        val q = pendingListaStake ?: return
        val addr = accounts.firstOrNull { it.chain == q.chain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            dryRunReport = runCatching { netProvider(q.chain).dryRunListaStake(addr, q) }
                .getOrElse { "DRY RUN FAILED. Nothing was sent.\n\n${it.message ?: it.javaClass.simpleName}" }
            sending = false
        }
    }

    fun confirmListaStake(activity: FragmentActivity) {
        val q = pendingListaStake ?: return
        q.shortfall?.let { message = "$it Nothing was sent."; return }
        pendingListaStake = null
        val provider = netProvider(q.chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm staking with Lista")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            limitError(q.chain, null, q.amount)?.let { message = it; s.fill(0); return@launch }
            sending = true
            val r = runCatching { provider.executeListaStake(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Stake submitted on ${q.networkName}. Tx: $it\n${q.explorerTxUrl}$it\nYour ${q.outSymbol} shows on the Lista page once the transaction is confirmed."
                loadLista(q.chain)
                refreshBalances()
            }.onFailure { message = "Staking failed: ${it.message}" }
        }
    }

    fun fillMaxListaStake(chain: Chain, onResult: (String) -> Unit) {
        val provider = netProvider(chain)
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        if (!provider.supportsLista) return
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.maxListaStakeAmount(acc.address) }
                .onSuccess { v ->
                    if (v == null || v.signum() <= 0) message = "Not enough BNB to stake after the network fee"
                    else onResult(v.stripTrailingZeros().toPlainString())
                }
                .onFailure { message = it.message ?: "Could not work out the maximum" }
            sending = false
        }
    }

    fun requestListaUnstakeQuote(chain: Chain, amountText: String) {
        val provider = netProvider(chain)
        if (!provider.supportsLista) { message = "Lista is not available here"; return }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.quoteListaUnstake(acc.address, amount) }
                .onSuccess { pendingListaUnstake = it }
                .onFailure { message = it.message ?: "Could not get a withdrawal quote" }
            sending = false
        }
    }

    fun cancelListaUnstake() { pendingListaUnstake = null }

    fun dryRunListaUnstake() {
        val q = pendingListaUnstake ?: return
        val addr = accounts.firstOrNull { it.chain == q.chain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            dryRunReport = runCatching { netProvider(q.chain).dryRunListaUnstake(addr, q) }
                .getOrElse { "DRY RUN FAILED. Nothing was sent.\n\n${it.message ?: it.javaClass.simpleName}" }
            sending = false
        }
    }

    fun confirmListaUnstake(activity: FragmentActivity) {
        val q = pendingListaUnstake ?: return
        q.shortfall?.let { message = "$it Nothing was sent."; return }
        pendingListaUnstake = null
        val provider = netProvider(q.chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm leaving Lista")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.executeListaUnstake(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                val approval = it.approvalTxIds.firstOrNull()?.let { a -> "Approval: $a\n" }.orEmpty()
                message = "Withdrawal requested on ${q.networkName}.\n${approval}Request: ${it.swapTxId}\n${q.explorerTxUrl}${it.swapTxId}\n" +
                    "After the unbonding period (about seven days) a Claim button appears on the Lista page."
                loadLista(q.chain)
            }.onFailure { message = "Leaving Lista failed: ${it.message}" }
        }
    }

    fun requestListaClaim(w: WithdrawalInfo) { pendingListaClaim = w }
    fun cancelListaClaim() { pendingListaClaim = null }

    fun confirmListaClaim(activity: FragmentActivity, chain: Chain) {
        val w = pendingListaClaim ?: return
        pendingListaClaim = null
        val provider = netProvider(chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm claiming your BNB")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.claimListaWithdrawal(s, w.id, w.amountWei) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Claim submitted. Tx: $it\n${provider.explorerUrl(it)}\nThe BNB arrives at your address once the transaction is confirmed."
                loadLista(chain)
                refreshBalances()
            }.onFailure { message = "Claim failed: ${it.message}" }
        }
    }

    suspend fun validators(chain: Chain): List<com.example.wallet.chain.ValidatorChoice> =
        if (chain == Chain.POL) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.example.wallet.chain.PolStaking.parseValidators(com.example.wallet.chain.Http.get(com.example.wallet.chain.PolStaking.VALIDATORS_URL))
        } else when (val p = netProvider(chain)) {
            is com.example.wallet.chain.SolanaProvider -> p.validators()
            is com.example.wallet.chain.TronProvider -> p.validators()
            is com.example.wallet.chain.EthereumProvider -> p.bnbValidators()
            else -> emptyList()
        }

    suspend fun lidoApr(): Double? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { com.example.wallet.chain.LidoApr.parse(com.example.wallet.chain.Http.get(com.example.wallet.chain.LidoApr.URL)) }.getOrNull()
    }

    suspend fun solApy(symbol: String): Double? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val rates = com.example.wallet.chain.SolRates
        runCatching {
            if (symbol == "mSOL") rates.parseMarinade(com.example.wallet.chain.Http.get(rates.MARINADE_URL))
            else rates.parseJito(com.example.wallet.chain.Http.postJson(rates.JITO_URL, "{}"))
        }.getOrNull()
    }

    suspend fun solNetworkApy(): Double? = (netProvider(Chain.SOL) as? com.example.wallet.chain.SolanaProvider)?.networkApy()

    suspend fun rocketApr(): Double? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { com.example.wallet.chain.LidoApr.parseRocket(com.example.wallet.chain.Http.get(com.example.wallet.chain.LidoApr.ROCKET_URL)) }.getOrNull()
    }

    suspend fun tronSrApr(sr: String): Result<Double> = runCatching {
        (netProvider(Chain.TRX) as com.example.wallet.chain.TronProvider).srApr(sr)
    }

    // ---- CoW limit orders ----

    private fun evm(chain: Chain) = netProvider(chain) as com.example.wallet.chain.EthereumProvider

    fun cowStatus(chain: Chain, uid: String, show: (String) -> Unit) {
        viewModelScope.launch(guard) {
            show(runCatching { "Status: " + evm(chain).cowStatus(uid) }.getOrElse { "Could not read status: ${it.message}" })
        }
    }

    private fun cowSigned(activity: FragmentActivity, title: String, work: suspend (ByteArray) -> Unit) {
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, title)) {
                message = "Authentication cancelled. Nothing was signed."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { work(s) }
            s.fill(0)
            sending = false
            r.onFailure { message = "CoW failed: ${it.message}" }
        }
    }

    fun cowPlace(activity: FragmentActivity, chain: Chain, sellToken: String, buyToken: String, sell: java.math.BigInteger,
                 buyAmount: java.math.BigInteger, validTo: Long, buy: Boolean, held: java.math.BigInteger, placed: (String) -> Unit) =
        cowSigned(activity, "Sign CoW order") { s ->
            placed(evm(chain).cowPlace(s, sellToken, buyToken, sell, buyAmount, validTo, buy, held))
            message = "CoW order placed."
        }

    fun cowCancel(activity: FragmentActivity, chain: Chain, uid: String, done: () -> Unit) =
        cowSigned(activity, "Cancel CoW order") { s -> evm(chain).cowCancel(s, uid); done() }

    /** Bridge alerts cannot prefill the route, so say what to pick. */
    fun openAlertBridge(from: Chain, hint: String) {
        goTo(Screen.Bridge(from))
        message = hint
    }

    // ---- Curve ----

    suspend fun curveInfo(coin: Int): Result<com.example.wallet.chain.CurveInfo> = runCatching {
        val address = accounts.first { it.chain == Chain.ETH }.address
        (netProvider(Chain.ETH) as com.example.wallet.chain.EthereumProvider).curveInfo(address, coin)
    }

    fun confirmCurve(activity: FragmentActivity, coin: Int, amount: java.math.BigInteger, deposit: Boolean) {
        val provider = netProvider(Chain.ETH) as? com.example.wallet.chain.EthereumProvider ?: return
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm Curve")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.curveExecute(s, coin, amount, deposit) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Submitted. Tx: $it\n${provider.explorerUrl(it)}\nTap Refresh after it is confirmed."
                refreshBalances()
            }.onFailure { message = "Curve failed: ${it.message}" }
        }
    }

    // ---- Aave Earn ----

    var aaveInfo by mutableStateOf<com.example.wallet.chain.AaveInfo?>(null)
    /** (amount, true to deposit or false to withdraw) */
    var pendingAave by mutableStateOf<Pair<java.math.BigInteger, Boolean>?>(null)

    private fun aaveToken(chain: Chain, symbol: String) = when (chain) {
        Chain.BASE -> com.example.wallet.data.EvmTokens.BASE
        Chain.ARB -> com.example.wallet.data.EvmTokens.ARBITRUM
        Chain.BNB -> com.example.wallet.data.EvmTokens.BNB
        Chain.POL -> com.example.wallet.data.EvmTokens.POLYGON
        Chain.ETH -> com.example.wallet.chain.EthereumProvider.MAINNET_TOKENS
        else -> emptyList()
    }.firstOrNull { it.symbol == symbol }

    fun loadAave(chain: Chain, symbol: String) {
        aaveInfo = null
        pendingAave = null
        val prov = netProvider(chain) as? com.example.wallet.chain.EthereumProvider ?: return
        val addr = accounts.firstOrNull { it.chain == chain }?.address ?: return
        val token = aaveToken(chain, symbol) ?: run { message = "$symbol is not set up on this chain"; return }
        viewModelScope.launch(guard) {
            runCatching { prov.aaveInfo(addr, symbol, token.address, token.decimals) }.onSuccess { aaveInfo = it }
                .onFailure { message = "Could not load Aave: ${it.message}" }
        }
    }

    fun confirmAave(activity: FragmentActivity, chain: Chain) {
        val (amount, supply) = pendingAave ?: return
        pendingAave = null
        val symbol = aaveInfo?.symbol ?: return
        val token = aaveToken(chain, symbol)?.address ?: return
        val provider = netProvider(chain) as? com.example.wallet.chain.EthereumProvider ?: return
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm Aave Earn")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.aaveExecute(s, token, amount, supply) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Submitted. Tx: $it\n${provider.explorerUrl(it)}\nLoad again after it is confirmed."
                aaveInfo = null
                refreshBalances()
            }.onFailure { message = "Aave failed: ${it.message}" }
        }
    }

    // ---- BNB native delegation ----

    var bnbInfo by mutableStateOf<com.example.wallet.chain.BnbInfo?>(null)
    var pendingBnb by mutableStateOf<Pair<com.example.wallet.chain.BnbAction, String>?>(null)

    fun loadBnb(operator: String) {
        bnbInfo = null
        val prov = netProvider(Chain.BNB) as? com.example.wallet.chain.EthereumProvider ?: return
        val addr = accounts.firstOrNull { it.chain == Chain.BNB }?.address ?: return
        viewModelScope.launch(guard) {
            runCatching { prov.bnbInfo(addr, operator) }.onSuccess { bnbInfo = it }
                .onFailure { message = "Could not load validator: ${it.message}" }
        }
    }

    fun confirmBnb(activity: FragmentActivity) {
        val action = pendingBnb?.first ?: return
        pendingBnb = null
        val operator = bnbInfo?.operator ?: return
        val provider = netProvider(Chain.BNB) as? com.example.wallet.chain.EthereumProvider ?: return
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm BNB staking")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.bnbExecute(s, operator, action) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Submitted. Tx: $it\n${provider.explorerUrl(it)}\nLoad again after it is confirmed."
                bnbInfo = null
                refreshBalances()
            }.onFailure { message = "Staking failed: ${it.message}" }
        }
    }

    // ---- Solana native staking ----

    var solStakes by mutableStateOf<List<com.example.wallet.chain.SolStakeAccount>?>(null)
    var pendingSol by mutableStateOf<Pair<com.example.wallet.chain.SolStakeAction, String>?>(null)

    /** SOL balance in lamports, for the over-balance preview. */
    var solLiquid by mutableStateOf<Long?>(null)

    fun loadSolStakes() {
        val prov = netProvider(Chain.SOL) as? com.example.wallet.chain.SolanaProvider ?: return
        val addr = accounts.firstOrNull { it.chain == Chain.SOL }?.address ?: return
        solStakes = null
        solLiquid = null
        viewModelScope.launch(guard) {
            runCatching { prov.getBalance(addr).movePointRight(9).toLong() }.onSuccess { solLiquid = it }
            runCatching { prov.stakeAccounts(addr) }.onSuccess { solStakes = it }
                .onFailure { message = "Could not load stakes: ${it.message}" }
        }
    }

    fun confirmSol(activity: FragmentActivity) {
        val action = pendingSol?.first ?: return
        pendingSol = null
        val provider = netProvider(Chain.SOL) as? com.example.wallet.chain.SolanaProvider ?: return
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm Solana staking")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.stakeSol(s, action) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Submitted. Tx: $it\n${provider.explorerUrl(it)}\nTap Refresh once it is confirmed."
                refreshBalances()
            }.onFailure { message = "Staking failed: ${it.message}" }
        }
    }

    // ---- POL delegation ----

    var polInfo by mutableStateOf<com.example.wallet.chain.PolInfo?>(null)
    var pendingPol by mutableStateOf<Pair<com.example.wallet.chain.PolAction, String>?>(null)

    fun loadPol(validator: java.math.BigInteger) {
        polInfo = null
        val prov = netProvider(Chain.ETH) as? com.example.wallet.chain.EthereumProvider ?: return
        val addr = accounts.firstOrNull { it.chain == Chain.ETH }?.address ?: return
        viewModelScope.launch(guard) {
            runCatching { prov.polInfo(addr, validator) }.onSuccess { polInfo = it }
                .onFailure { message = "Could not load validator: ${it.message}" }
        }
    }

    fun confirmPol(activity: FragmentActivity) {
        val action = pendingPol?.first ?: return
        pendingPol = null
        val validator = polInfo?.validator ?: return
        val provider = netProvider(Chain.ETH) as? com.example.wallet.chain.EthereumProvider ?: return
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm POL staking")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.polExecute(s, validator, action) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Submitted. Tx: $it\n${provider.explorerUrl(it)}\nReload after it is confirmed."
                polInfo = null
            }.onFailure { message = "Staking failed: ${it.message}" }
        }
    }

    // ---- Tron native staking ----

    var tronStake by mutableStateOf<com.example.wallet.chain.TronStakeInfo?>(null)
        private set
    var pendingTron by mutableStateOf<com.example.wallet.chain.TronStakeAction?>(null)

    fun loadTronStake() {
        val prov = netProvider(Chain.TRX) as? com.example.wallet.chain.TronProvider ?: return
        val addr = accounts.firstOrNull { it.chain == Chain.TRX }?.address ?: return
        viewModelScope.launch(guard) {
            runCatching { prov.stakeInfo(addr) }.onSuccess { tronStake = it }
                .onFailure { message = "Could not load staking: ${it.message}" }
        }
    }

    fun confirmTron(activity: FragmentActivity) {
        val action = pendingTron ?: return
        pendingTron = null
        val provider = netProvider(Chain.TRX) as? com.example.wallet.chain.TronProvider ?: return
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm Tron staking")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.stake(s, action) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Submitted. Tx: $it\n${provider.explorerUrl(it)}\nCheck it succeeded, then reopen this screen."
                loadTronStake()
                refreshBalances()
            }.onFailure { message = "Staking failed: ${it.message}" }
        }
    }

    // ---- Rocket Pool (ETH to rETH, rETH to ETH) ----

    var rocketBalances by mutableStateOf<RocketBalances?>(null)
        private set
    var pendingRocketStake by mutableStateOf<StakeQuote?>(null)
        private set
    var pendingRocketBurn by mutableStateOf<RocketBurnQuote?>(null)
        private set

    fun loadRocket(chain: Chain) {
        val prov = netProvider(chain)
        if (!prov.supportsStaking) return
        val addr = accounts.firstOrNull { it.chain == chain }?.address ?: return
        viewModelScope.launch(guard) {
            rocketBalances = runCatching { prov.rocketBalances(addr) }.getOrNull()
            stakeEthBalance = runCatching { prov.stakeEthBalance(addr) }.getOrNull()
        }
    }

    fun requestRocketStakeQuote(chain: Chain, amountText: String) {
        val provider = netProvider(chain)
        if (!provider.supportsStaking) { message = "Rocket Pool is not available on this network"; return }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        limitError(chain, null, amount)?.let { message = it; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.quoteRocketStake(acc.address, amount) }
                .onSuccess { pendingRocketStake = it }
                .onFailure { message = it.message ?: "Could not get a Rocket Pool quote" }
            sending = false
        }
    }

    fun cancelRocketStake() { pendingRocketStake = null }

    fun dryRunRocketStake() {
        val q = pendingRocketStake ?: return
        val addr = accounts.firstOrNull { it.chain == q.chain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            dryRunReport = runCatching { netProvider(q.chain).dryRunRocketStake(addr, q) }
                .getOrElse { "DRY RUN FAILED. Nothing was sent.\n\n${it.message ?: it.javaClass.simpleName}" }
            sending = false
        }
    }

    fun confirmRocketStake(activity: FragmentActivity) {
        val q = pendingRocketStake ?: return
        q.shortfall?.let { message = "$it Nothing was sent."; return }
        pendingRocketStake = null
        val provider = netProvider(q.chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm staking with Rocket Pool")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            limitError(q.chain, null, q.amount)?.let { message = it; s.fill(0); return@launch }
            sending = true
            val r = runCatching { provider.executeRocketStake(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Stake submitted on ${q.networkName}. Tx: $it\n${q.explorerTxUrl}$it\nYour ${q.outSymbol} shows on the Rocket Pool page once the transaction is confirmed (about a minute)."
                loadRocket(q.chain)
                refreshBalances()
            }.onFailure { message = "Staking failed: ${it.message}" }
        }
    }

    fun fillMaxRocketStake(chain: Chain, onResult: (String) -> Unit) {
        val provider = netProvider(chain)
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        if (!provider.supportsStaking) return
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.maxRocketStakeAmount(acc.address) }
                .onSuccess { v ->
                    if (v == null || v.signum() <= 0) message = "Not enough ETH to deposit after the network fee"
                    else onResult(v.stripTrailingZeros().toPlainString())
                }
                .onFailure { message = it.message ?: "Could not work out the maximum" }
            sending = false
        }
    }

    fun requestRocketUnstakeQuote(chain: Chain, amountText: String) {
        val provider = netProvider(chain)
        if (!provider.supportsStaking) { message = "Rocket Pool is not available on this network"; return }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.quoteRocketUnstake(acc.address, amount) }
                .onSuccess { pendingRocketBurn = it }
                .onFailure { message = it.message ?: "Could not get a redemption quote" }
            sending = false
        }
    }

    fun cancelRocketUnstake() { pendingRocketBurn = null }

    fun dryRunRocketUnstake() {
        val q = pendingRocketBurn ?: return
        val addr = accounts.firstOrNull { it.chain == q.chain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            dryRunReport = runCatching { netProvider(q.chain).dryRunRocketUnstake(addr, q) }
                .getOrElse { "DRY RUN FAILED. Nothing was sent.\n\n${it.message ?: it.javaClass.simpleName}" }
            sending = false
        }
    }

    fun confirmRocketUnstake(activity: FragmentActivity) {
        val q = pendingRocketBurn ?: return
        q.shortfall?.let { message = "$it Nothing was sent."; return }
        pendingRocketBurn = null
        val provider = netProvider(q.chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm redeeming rETH")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.executeRocketUnstake(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Redemption submitted on ${q.networkName}. Tx: $it\n${q.explorerTxUrl}$it\nThe ETH arrives at your address once the transaction is confirmed."
                loadRocket(q.chain)
                refreshBalances()
            }.onFailure { message = "Redemption failed: ${it.message}" }
        }
    }

    // ---- unstaking (Lido withdrawal queue) ----

    var withdrawals by mutableStateOf<List<WithdrawalInfo>>(emptyList())
        private set
    var pendingUnstake by mutableStateOf<UnstakeQuote?>(null)
        private set
    var pendingClaim by mutableStateOf<WithdrawalInfo?>(null)
        private set

    fun requestUnstakeQuote(chain: Chain, amountText: String) {
        val provider = netProvider(chain)
        if (!provider.supportsStaking) { message = "Unstaking is not available on this network"; return }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        limitError(chain, null, amount)?.let { message = it; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching { provider.quoteUnstake(acc.address, amount) }
                .onSuccess { pendingUnstake = it }
                .onFailure { message = it.message ?: "Could not get an unstaking quote" }
            sending = false
        }
    }

    fun cancelUnstake() { pendingUnstake = null }

    fun dryRunUnstake() {
        val q = pendingUnstake ?: return
        val addr = accounts.firstOrNull { it.chain == q.chain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            dryRunReport = runCatching { netProvider(q.chain).dryRunUnstake(addr, q) }
                .getOrElse { "DRY RUN FAILED. Nothing was sent.\n\n${it.message ?: it.javaClass.simpleName}" }
            sending = false
        }
    }

    fun confirmUnstake(activity: FragmentActivity) {
        val q = pendingUnstake ?: return
        q.shortfall?.let { message = "$it Nothing was sent."; return }
        pendingUnstake = null
        val provider = netProvider(q.chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm unstaking")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            limitError(q.chain, null, q.amount)?.let { message = it; s.fill(0); return@launch }
            sending = true
            val r = runCatching { provider.executeUnstake(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                val approval = it.approvalTxIds.firstOrNull()?.let { a -> "Approval: $a\n" }.orEmpty()
                message = "Withdrawal requested on ${q.networkName}.\n${approval}Request: ${it.swapTxId}\n${q.explorerTxUrl}${it.swapTxId}\n" +
                    "Lido finalizes requests in batches, which can take days. When yours is ready, a Claim button appears on the staking screen."
                loadStaked(q.chain)
            }.onFailure { message = "Unstaking failed: ${it.message}" }
        }
    }

    fun requestClaim(w: WithdrawalInfo) { pendingClaim = w }
    fun cancelClaim() { pendingClaim = null }

    fun confirmClaim(activity: FragmentActivity, chain: Chain) {
        val w = pendingClaim ?: return
        pendingClaim = null
        val provider = netProvider(chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm claiming your ETH")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            sending = true
            val r = runCatching { provider.claimWithdrawal(s, w.id) }
            s.fill(0)
            sending = false
            r.onSuccess {
                val q = provider.stakeExplorerUrl(it).orEmpty()
                message = "Claim submitted. Tx: $it\n$q\nThe ETH arrives at your address once the transaction is confirmed."
                loadStaked(chain)
                refreshBalances()
            }.onFailure { message = "Claim failed: ${it.message}" }
        }
    }

    /** Re-checks the pending stake and shows what would be sent, without signing or sending anything. */
    fun dryRunStake() {
        val q = pendingStake ?: return
        val addr = accounts.firstOrNull { it.chain == q.chain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            dryRunReport = runCatching { netProvider(q.chain).dryRunStake(addr, q) }
                .getOrElse { "DRY RUN FAILED. Nothing was sent.\n\n${it.message ?: it.javaClass.simpleName}" }
            sending = false
        }
    }

    fun confirmStake(activity: FragmentActivity) {
        val q = pendingStake ?: return
        q.shortfall?.let { message = "$it Nothing was sent."; return }
        pendingStake = null
        val provider = netProvider(q.chain)
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm staking")) {
                message = "Authentication cancelled. Nothing was sent."
                s.fill(0)
                return@launch
            }
            limitError(q.chain, null, q.amount)?.let { message = it; s.fill(0); return@launch }
            sending = true
            val r = runCatching { provider.executeStake(s, q) }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Stake submitted on ${q.networkName}. Tx: $it\n${q.explorerTxUrl}$it\nYour ${q.outSymbol} shows on the staking screen once the transaction is confirmed (about a minute)."
                screen = Screen.Home
                refreshBalances()
            }.onFailure { message = "Staking failed: ${it.message}" }
        }
    }

    // ---- swap leg of a bridge job ----

    /** Quotes the swap on the destination chain from the real arrived amount, then asks the user to confirm. */
    fun reviewArrivalSwap(jobId: String) {
        val job = bridgeJobs.firstOrNull { it.id == jobId } ?: return
        val asset = job.arrivedAsset
        if (job.stage != JobStage.ARRIVED || asset == null || job.testnet != isTestnet) return
        val addr = accounts.firstOrNull { it.chain == job.destChain }?.address ?: return
        sending = true
        viewModelScope.launch(guard) {
            runCatching {
                val current = destBalances(job.destChain, listOf(asset)).firstOrNull()
                    ?: error("Could not read your balance on ${job.destChain.label}. Try again.")
                val reserve = if (asset.id == null) BridgeSwapLogic.gasReserveRaw(job.destChain, job.testnet) else BigInteger.ZERO
                val amountRaw = BridgeSwapLogic.swapAmountRaw(job, asset, current, reserve)
                    ?: error("The bridged funds are not on ${job.destChain.label} any more (they may already have been swapped). Check History.")
                val amount = BigDecimal(amountRaw).movePointLeft(asset.decimals)
                limitError(job.destChain, asset.id, amount)?.let { error(it) }
                val q = netProvider(job.destChain).quoteSwap(addr, asset, job.target, amount)
                val drift = BridgeSwapLogic.priceDriftBps(job.previewInRaw, job.previewOutRaw, q.amountInRaw, q.expectedOutRaw)
                ArrivalSwap(job, q, BridgeSwapLogic.driftWarning(drift), reserve)
            }
                .onSuccess { pendingArrival = it }
                .onFailure { message = it.message ?: "Could not quote the swap" }
            sending = false
        }
    }

    fun cancelArrivalSwap() { pendingArrival = null }

    fun confirmArrivalSwap(activity: FragmentActivity) {
        val p = pendingArrival ?: return
        pendingArrival = null
        val s = seed?.copyOf() ?: return
        viewModelScope.launch(guard) {
            // A fresh fingerprint/PIN for this leg, separate from the one that approved the bridge.
            if (!repo.confirmIdentity(activity, "Confirm swap of bridged funds")) {
                message = "Authentication cancelled. Nothing was swapped. Your funds are still on ${p.job.destChain.label}."
                s.fill(0)
                return@launch
            }
            limitError(p.job.destChain, p.quote.from.id, p.quote.amountIn)?.let { message = it; s.fill(0); return@launch }
            coordinator.markSwapping(p.job)
            bridgeJobs = visibleJobs()
            sending = true
            val r = runCatching { netProvider(p.job.destChain).executeSwap(s, p.quote) }
            s.fill(0)
            sending = false
            r.onSuccess {
                coordinator.markDone(p.job, it.swapTxId)
                bridgeJobs = visibleJobs()
                message = "Swap submitted. Tx: ${it.swapTxId}"
                refreshBalances()
            }.onFailure {
                coordinator.backToArrived(p.job)
                bridgeJobs = visibleJobs()
                message = "Swap failed: ${it.message}. Your funds are still on ${p.job.destChain.label}; tap Review swap to try again."
            }
        }
    }

    fun recheckBridgeJob(jobId: String) {
        val job = bridgeJobs.firstOrNull { it.id == jobId } ?: return
        viewModelScope.launch(guard) {
            coordinator.poll(job)
            bridgeJobs = visibleJobs()
        }
    }

    /** Stops tracking and forgets the job. Funds already on the destination chain stay where they are. */
    fun dismissBridgeJob(jobId: String) {
        val job = bridgeJobs.firstOrNull { it.id == jobId } ?: return
        if (job.stage == JobStage.SWAPPING) return
        watchers.remove(jobId)?.cancel()
        coordinator.dismiss(job)
        bridgeJobs = visibleJobs()
    }

    // ---- history ----
    fun openHistory(chain: Chain) {
        screen = Screen.History(chain)
        loadHistory(chain)
    }

    /** The Hoodi card's history (the staking network's own transactions). */
    fun openStakeHistory() {
        screen = Screen.History(Chain.ETH, staking = true)
        loadHistory(Chain.ETH)
    }

    fun loadHistory(chain: Chain) {
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val provider = providers.first { it.chain == chain }
        history = HistoryUi.Loading
        viewModelScope.launch(guard) {
            val staking = (screen as? Screen.History)?.staking == true
            val r = runCatching { if (staking) provider.stakeHistory(acc.address) else provider.getHistory(acc.address) }
            if ((screen as? Screen.History)?.chain != chain) return@launch // user navigated away
            history = r.fold(
                onSuccess = { list -> HistoryUi.Loaded(list.sortedByDescending { it.timeSec ?: Long.MAX_VALUE }) },
                onFailure = { HistoryUi.Failed(it.message ?: "Could not load history", needsKey = it is com.example.wallet.chain.HistoryKeyException) }
            )
        }
    }

    /** True if [chain]'s history can use an optional free NodeReal key entered in the app (BNB Chain mainnet). */
    fun usesHistoryKey(chain: Chain): Boolean =
        chain == Chain.BNB && network == Network.MAINNET && com.example.wallet.chain.NodeRealHistory.proxyEndpoint() == null // with the build's proxy no key is typed in

    fun hasHistoryKey(): Boolean = explorerKeys.get(com.example.wallet.chain.NodeRealHistory.KEY_NAME) != null

    /** Saves the key (encrypted on this device) and reloads the history. Returns false if it doesn't look like a NodeReal key. */
    fun saveHistoryKey(chain: Chain, raw: String): Boolean {
        val key = com.example.wallet.chain.NodeRealHistory.cleanKey(raw) ?: return false
        explorerKeys.set(com.example.wallet.chain.NodeRealHistory.KEY_NAME, key)
        loadHistory(chain)
        return true
    }

    fun removeHistoryKey(chain: Chain) {
        explorerKeys.remove(com.example.wallet.chain.NodeRealHistory.KEY_NAME)
        loadHistory(chain)
    }

    /** The explorer page of this wallet's own address on [chain], or null. */
    fun addressUrl(chain: Chain, staking: Boolean = false): String? {
        val acc = accounts.firstOrNull { it.chain == chain } ?: return null
        val p = providers.first { it.chain == chain }
        return if (staking) p.stakeAddressUrl(acc.address) else p.addressUrl(acc.address)
    }

    fun explorerUrl(chain: Chain, txId: String, staking: Boolean = false): String =
        providers.first { it.chain == chain }.let { p -> if (staking) p.stakeExplorerUrl(txId) ?: p.explorerUrl(txId) else p.explorerUrl(txId) }

    // ---- tokens ----
    fun addToken(chain: Chain, contract: String) {
        val provider = providers.first { it.chain == chain }
        viewModelScope.launch(guard) {
            runCatching { provider.addToken(contract.trim()) }
                .onSuccess { message = "Token added"; refreshBalances() }
                .onFailure { message = it.message ?: "Could not add token" }
        }
    }

    fun removeToken(chain: Chain, id: String) {
        providers.first { it.chain == chain }.removeToken(id)
        tokens = tokens + (chain to tokens[chain].orEmpty().filterNot { it.id == id })
    }

    // ---- send ----
    /** The fee of a plain native transfer, probed with half the balance (the full balance leaves nothing for the fee, so it cannot be estimated). Null if unknown. */
    private suspend fun probeNativeFee(provider: ChainProvider, from: String, to: String, balance: BigDecimal): BigDecimal? {
        val half = balance.divide(BigDecimal(2), balance.scale(), java.math.RoundingMode.DOWN).let { if (it.signum() > 0) it else balance }
        return runCatching { provider.estimateFee(from, to, half) }.getOrNull()
    }

    /** Fills the Send amount with everything that can be sent: a token's whole balance, or the coin balance minus the network fee. */
    fun fillMaxSend(chain: Chain, token: TokenBalance?, to: String, onResult: (String) -> Unit) {
        if (token != null) { onResult(token.balance.stripTrailingZeros().toPlainString()); return }
        val provider = providers.first { it.chain == chain }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val balance = acc.balance
        if (balance == null || balance.signum() <= 0) { message = "No ${chain.symbol} to send"; return }
        val target = to.trim().takeIf { provider.isValidAddress(it) } ?: acc.address
        sending = true
        viewModelScope.launch(guard) {
            var result: BigDecimal? = null
            var fee = probeNativeFee(provider, acc.address, target, balance)
            // the fee is known for a probe amount; check it against the amount it leaves and widen once or twice if the real fee came out higher
            var tries = 0
            while (fee != null && tries < 3 && result == null) {
                tries++
                val candidate = balance.subtract(fee.add(fee.divide(BigDecimal(20), fee.scale(), java.math.RoundingMode.UP)))
                if (candidate.signum() <= 0) break
                val real = runCatching { provider.estimateFee(acc.address, target, candidate) }.getOrNull()
                if (real != null && candidate.add(real) <= balance) result = candidate
                else {
                    val base = real ?: fee
                    fee = base.multiply(BigDecimal("1.5")).setScale(base.scale(), java.math.RoundingMode.UP)
                }
            }
            sending = false
            val r = result
            if (r == null || r.signum() <= 0) message = "Could not work out the maximum after the network fee. Enter the amount by hand."
            else onResult(r.stripTrailingZeros().toPlainString())
        }
    }

    /**
     * Fills the Swap amount: a token's whole balance, or for the coin the balance minus a reserve of twenty times the fee of a plain transfer, because a swap
     * costs far more than a transfer. The reserve is a rule of thumb; the quote shows the exact fee and a shortfall if it was too small.
     */
    fun fillMaxSwap(chain: Chain, from: TokenBalance?, onResult: (String) -> Unit) {
        if (from != null) { onResult(from.balance.stripTrailingZeros().toPlainString()); return }
        val provider = providers.first { it.chain == chain }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val balance = acc.balance
        if (balance == null || balance.signum() <= 0) { message = "No ${chain.symbol} to swap"; return }
        sending = true
        viewModelScope.launch(guard) {
            val reserve = probeNativeFee(provider, acc.address, acc.address, balance)?.multiply(BigDecimal(20))
            sending = false
            val max = reserve?.let { balance.subtract(it) }
            if (reserve == null || max == null || max.signum() <= 0) message = "Could not work out a maximum that leaves enough for the network fee. Enter the amount by hand."
            else {
                onResult(max.stripTrailingZeros().toPlainString())
                message = "Max leaves about ${reserve.stripTrailingZeros().toPlainString()} ${chain.symbol} for network fees. The quote shows the exact fee."
            }
        }
    }

    /** Validates, estimates the fee, then shows the confirmation dialog. */
    fun reviewSend(chain: Chain, token: TokenBalance?, to: String, amountText: String) {
        val provider = providers.first { it.chain == chain }
        val acc = accounts.firstOrNull { it.chain == chain } ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        val target = to.trim()
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; return }
        if (!provider.isValidAddress(target)) { message = "Invalid ${chain.symbol} address"; return }
        if (token != null && amount > token.balance) {
            message = "Amount exceeds your ${token.symbol} balance"; return
        }
        limitError(chain, token?.id, amount)?.let { message = it; return }
        sending = true
        viewModelScope.launch(guard) {
            runCatching {
                if (token != null) provider.estimateTokenFee(acc.address, token, target, amount)
                else provider.estimateFee(acc.address, target, amount)
            }
                .onSuccess { pendingSend = PendingSend(chain, token, target, amountText.trim(), it) }
                .onFailure { message = it.message ?: "Could not estimate fee" }
            sending = false
        }
    }

    fun cancelSend() { pendingSend = null }

    fun confirmSend(activity: FragmentActivity) {
        val p = pendingSend ?: return
        pendingSend = null
        if (network != Network.MAINNET) {
            send(p.chain, p.token, p.to, p.amount)
            return
        }
        // Mainnet: require fingerprint/PIN again right before signing.
        viewModelScope.launch(guard) {
            if (!repo.confirmIdentity(activity, "Confirm mainnet transaction")) {
                message = "Authentication cancelled. Nothing was sent."
                return@launch
            }
            send(p.chain, p.token, p.to, p.amount)
        }
    }

    private fun send(chain: Chain, token: TokenBalance?, to: String, amountText: String) {
        val provider = providers.first { it.chain == chain }
        val s = seed?.copyOf() ?: return
        val amount = com.example.wallet.data.AmountParser.parse(amountText)
        val target = to.trim()
        if (amount == null || amount.signum() <= 0) { message = "Enter a valid amount"; s.fill(0); return }
        if (!provider.isValidAddress(target)) { message = "Invalid ${chain.symbol} address"; s.fill(0); return }
        limitError(chain, token?.id, amount)?.let { message = it; s.fill(0); return }
        sending = true
        viewModelScope.launch(guard) {
            val r = runCatching {
                if (token != null) provider.sendToken(s, token, target, amount)
                else provider.send(s, target, amount)
            }
            s.fill(0)
            sending = false
            r.onSuccess {
                message = "Sent. Tx: $it"
                screen = Screen.Home
                refreshBalances()
            }.onFailure { message = "Send failed: ${it.message}" }
        }
    }
}

class WalletViewModelFactory(private val c: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        WalletViewModel(c.repository, c::providersFor, c.settings, c.priceService, c.bridgeJobs, c.explorerKeys, c.cctpStore) as T
}
