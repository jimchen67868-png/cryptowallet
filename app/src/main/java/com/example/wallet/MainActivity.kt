package com.example.wallet

import android.content.Intent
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

    // A wc: link opened from a browser or another app starts pairing; the app's connection request then shows on the WalletConnect page after unlocking.
    private fun handleWalletConnectLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "wc") {
            com.example.wallet.walletconnect.WalletConnect.pair(uri.toString())
            intent?.data = null // handle each link once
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
