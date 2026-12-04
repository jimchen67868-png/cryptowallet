package com.example.wallet.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps optional third-party API keys (for example a free NodeReal key for BNB Chain history) encrypted on this device
 * with an AES-256-GCM key from the Android Keystore. Unlike the seed key it does not ask for a fingerprint, because
 * reading a history list must not need one. These keys can only read public chain data; they cannot move funds.
 * Nothing here is ever written to the repo or built into the APK.
 */
class ExplorerKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences("explorer_keys", Context.MODE_PRIVATE)
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun get(name: String): String? {
        val iv = prefs.getString("$name.iv", null) ?: return null
        val ct = prefs.getString("$name.ct", null) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            remove(name) // unreadable (for example the Keystore key was lost): treat as not set
            null
        }
    }

    fun set(name: String, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString("$name.iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("$name.ct", Base64.encodeToString(ct, Base64.NO_WRAP))
            .apply()
    }

    fun remove(name: String) {
        prefs.edit().remove("$name.iv").remove("$name.ct").apply()
    }

    private fun key(): SecretKey {
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }
            .generateKey()
    }

    private companion object {
        const val ALIAS = "explorer_keys_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
