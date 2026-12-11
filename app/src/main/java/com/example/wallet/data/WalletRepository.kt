package com.example.wallet.data

import androidx.fragment.app.FragmentActivity
import com.example.wallet.crypto.ImportedKey
import com.example.wallet.crypto.SeedGenerator
import com.example.wallet.security.BiometricAuthenticator
import com.example.wallet.security.SecureSeedStore
import java.security.SecureRandom

class WalletRepository(
    private val store: SecureSeedStore,
    private val auth: BiometricAuthenticator
) {
    fun hasWallet() = store.hasWallet()
    fun wallets(): List<WalletEntry> = store.list()

    /** Step 1: generate and show to the user. Nothing is saved yet. */
    fun generateNewMnemonic(wordCount: Int = 12): List<String> = SeedGenerator.generateMnemonic(wordCount)

    private fun newId(): String = ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Step 2: call only after the user confirmed their backup. Adds a wallet; the first one on the device is just "Wallet 1". Null if the phrase is invalid or authentication fails. */
    suspend fun addPhraseWallet(activity: FragmentActivity, words: List<String>): WalletEntry? {
        if (!SeedGenerator.isValid(words)) return null
        if (!auth.authenticate(activity, "Secure your wallet")) return null
        val entry = WalletEntry(newId(), WalletIndex.nextName(store.list()), WalletKind.PHRASE)
        store.add(entry, words.joinToString(" "))
        return entry
    }

    /** A wallet from one imported private key. */
    suspend fun addKeyWallet(activity: FragmentActivity, parsed: ImportedKey.Parsed): WalletEntry? {
        if (!auth.authenticate(activity, "Secure your wallet")) return null
        val entry = WalletEntry(newId(), WalletIndex.nextName(store.list()), WalletKind.KEY, WalletSecrets.curveName(parsed.curve))
        store.add(entry, WalletSecrets.encodeKey(parsed.curve, parsed.key))
        return entry
    }

    /** A wallet from a typed-in recovery phrase: the words (for the session) and the stored wallet, or null. */
    suspend fun importPhrase(activity: FragmentActivity, phrase: String): Pair<WalletEntry, List<String>>? {
        val words = phrase.trim().lowercase().split(Regex("\\s+"))
        val entry = addPhraseWallet(activity, words) ?: return null
        return entry to words
    }

    /** Asks for the fingerprint, then opens the wallet's secret. */
    suspend fun unlock(activity: FragmentActivity, id: String): WalletSecret? {
        if (!auth.authenticate(activity, "Unlock wallet")) return null
        val text = store.loadSecret(id) ?: return null
        return WalletSecrets.decode(text)
    }

    fun rename(id: String, name: String) = store.rename(id, name)

    /** Removes one wallet after the fingerprint. */
    suspend fun remove(activity: FragmentActivity, id: String): Boolean {
        if (!auth.authenticate(activity, "Remove wallet")) return false
        store.remove(id)
        return true
    }

    /** Extra biometric/PIN check, e.g. before signing a mainnet transaction. */
    suspend fun confirmIdentity(activity: FragmentActivity, title: String): Boolean =
        auth.authenticate(activity, title)

    /** Removes every wallet from this device. */
    fun wipe() = store.wipe()
}
