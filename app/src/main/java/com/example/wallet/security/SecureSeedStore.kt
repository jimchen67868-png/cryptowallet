package com.example.wallet.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.wallet.data.WalletEntry
import com.example.wallet.data.WalletIndex
import com.example.wallet.data.WalletKind
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the mnemonic encrypted with an AES-256-GCM key that lives in the
 * Android Keystore (hardware-backed where available). The key requires user
 * authentication: call BiometricAuthenticator first, then encrypt/decrypt
 * within AUTH_VALIDITY_SECONDS. Requires minSdk 30.
 */
class SecureSeedStore(context: Context) {

    private val prefs = context.getSharedPreferences("wallet_secure", Context.MODE_PRIVATE)
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** The wallets on this device. A device that has only the single wallet of the earlier versions is shown as one wallet named "Wallet 1". */
    fun list(): List<WalletEntry> {
        val idx = prefs.getString(KEY_INDEX, null)
        if (idx != null) return WalletIndex.decode(idx)
        return if (prefs.contains(KEY_CIPHERTEXT)) listOf(WalletEntry(WalletIndex.LEGACY_ID, "Wallet 1", WalletKind.PHRASE)) else emptyList()
    }

    fun hasWallet(): Boolean = list().isNotEmpty()

    private fun ctKey(id: String) = if (id == WalletIndex.LEGACY_ID) KEY_CIPHERTEXT else "ct_$id"
    private fun ivKey(id: String) = if (id == WalletIndex.LEGACY_ID) KEY_IV else "iv_$id"
    private fun saveIndex(list: List<WalletEntry>) = prefs.edit().putString(KEY_INDEX, WalletIndex.encode(list)).apply()

    /** Encrypts [secret] (a recovery phrase, or an imported key, as text) with the Keystore key and adds the wallet. Needs the user to have just authenticated. */
    fun add(entry: WalletEntry, secret: String) {
        val current = list()
        require(current.none { it.id == entry.id }) { "Wallet id already used" }
        val plain = secret.toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ciphertext = cipher.doFinal(plain)
            prefs.edit()
                .putString(ivKey(entry.id), Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putString(ctKey(entry.id), Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .apply()
            saveIndex(current + entry)
        } finally {
            plain.fill(0)
        }
    }

    /** Throws UserNotAuthenticatedException if auth is older than the validity window. */
    fun loadSecret(id: String): String? {
        val iv = prefs.getString(ivKey(id), null) ?: return null
        val ct = prefs.getString(ctKey(id), null) ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateKey(),
            GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))
        )
        val plain = cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP))
        try {
            return String(plain, Charsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    /** Replaces one wallet's secret and entry (used to add a key to a wallet of imported keys). Needs the user to have just authenticated. */
    fun update(entry: WalletEntry, secret: String) {
        val current = list()
        require(current.any { it.id == entry.id }) { "Unknown wallet" }
        val plain = secret.toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ciphertext = cipher.doFinal(plain)
            prefs.edit()
                .putString(ivKey(entry.id), Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .putString(ctKey(entry.id), Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .apply()
            saveIndex(current.map { if (it.id == entry.id) entry else it })
        } finally {
            plain.fill(0)
        }
    }

    fun rename(id: String, name: String) = saveIndex(list().map { if (it.id == id) it.copy(name = name) else it })

    /** Removes one wallet's secret and entry. Removing the last wallet also deletes the Keystore key. */
    fun remove(id: String) {
        val rest = list().filterNot { it.id == id }
        prefs.edit().remove(ctKey(id)).remove(ivKey(id)).apply()
        if (rest.isEmpty()) wipe() else saveIndex(rest)
    }

    /** Removes every wallet from this device. */
    fun wipe() {
        prefs.edit().clear().apply()
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(
                AUTH_VALIDITY_SECONDS,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL
            )
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }
            .generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "wallet_master_key"
        const val KEY_IV = "iv"
        const val KEY_CIPHERTEXT = "ct"
        const val KEY_INDEX = "index"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val AUTH_VALIDITY_SECONDS = 30
    }
}
