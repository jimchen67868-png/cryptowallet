package com.example.wallet

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import com.example.wallet.ui.WalletRoot
import com.example.wallet.ui.WalletViewModel
import com.example.wallet.ui.WalletViewModelFactory

// FragmentActivity (not plain ComponentActivity) is required by BiometricPrompt.
class MainActivity : FragmentActivity() {

    private val vm: WalletViewModel by viewModels {
        WalletViewModelFactory((application as WalletApplication).container)
    }

    // Registered here, not inside a screen: the app locks itself when the file picker opens, which removes the screen, and a picker result
    // registered by a screen would be lost (leaving an empty file).
    private val backupPicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> vm.writePreparedBackup(this, uri) }

    fun pickBackupLocation(fileName: String = com.example.wallet.crypto.SeedBackup.FILE_NAME) = backupPicker.launch(fileName)

    private val backupOpener = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> vm.onBackupFilePicked(uri) }

    fun pickBackupFileToOpen() = backupOpener.launch(arrayOf("*/*"))

    // WalletConnect QR: registered here for the same reason as the backup pickers (the app locks while the camera or the chooser is open).
    private val qrScanner = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
        result.contents?.let { com.example.wallet.walletconnect.WalletConnect.pairFromQr(it, "camera") }
    }

    fun scanWalletConnectQr() = qrScanner.launch(
        com.journeyapps.barcodescanner.ScanOptions()
            .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
            .setPrompt("Scan the WalletConnect QR code")
            .setBeepEnabled(false)
            .setOrientationLocked(false)
    )

    private val qrImagePicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { vm.wcPairFromImage(this, it) } }

    fun pickWalletConnectQrImage() = qrImagePicker.launch("image/*")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Block screenshots, screen recording and the recents thumbnail.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (savedInstanceState == null) handleWalletConnectLink(intent)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { WalletRoot(vm, this) }
            }
        }
    }

    // Things other apps hand to this one, all of which only START a WalletConnect pairing (the connection request still has to be approved on the WalletConnect
    // page): a wc: link opened from a browser, a picture shared to this app (a screenshot or photo of the QR code), or text that contains a wc: link.
    private fun handleWalletConnectLink(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                if (uri.scheme == "wc") {
                    com.example.wallet.walletconnect.WalletConnect.pair(uri.toString())
                    intent.data = null // handle each link once
                }
            }
            Intent.ACTION_SEND -> {
                val type = intent.type ?: return
                if (type.startsWith("image/")) {
                    val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    if (uri != null) vm.wcPairFromImage(this, uri)
                    intent.removeExtra(Intent.EXTRA_STREAM)
                } else if (type == "text/plain") {
                    com.example.wallet.walletconnect.WalletConnect.pairFromSharedText(intent.getStringExtra(Intent.EXTRA_TEXT))
                    intent.removeExtra(Intent.EXTRA_TEXT)
                }
                intent.action = null // handle each share once
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWalletConnectLink(intent)
    }

    override fun onStop() {
        super.onStop()
        vm.lock() // wipe the seed from memory whenever the app leaves the foreground
    }
}
