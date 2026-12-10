package com.example.wallet.crypto

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted recovery-phrase file. The format is exactly what `openssl enc -aes-256-cbc -pbkdf2 -iter 600000 -md sha256` writes, so the file can be
 * opened without this app (checked against real openssl output in the unit tests):
 *
 *   "Salted__" | 8-byte salt | AES-256-CBC(PKCS#7) of "word1 word2 ... wordN\n"
 *   key (32 bytes) and IV (16 bytes) = PBKDF2-HMAC-SHA256(passphrase as UTF-8, salt, 600000 iterations, 48 bytes)
 *
 * Open it by hand:  openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 -in cryptowallet-seed-backup.enc
 *
 * CBC has no authentication of its own; a wrong passphrase or a damaged file is caught by the padding and, above all, by the BIP-39 checksum of
 * the decrypted words. The file is only as strong as the passphrase: anyone holding the file can try passphrases offline.
 */
object SeedBackup {
    const val ITERATIONS = 600_000
    const val MIN_PASSPHRASE = 12
    const val FILE_NAME = "cryptowallet-seed-backup.enc"
    const val OPEN_BY_HAND = "openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 -in $FILE_NAME"
    /** A backup file is tiny; anything bigger is not one and is not even read. */
    const val MAX_FILE_BYTES = 4096

    private val MAGIC = "Salted__".toByteArray(Charsets.US_ASCII)
    private const val SALT_LEN = 8
    private const val WRONG = "Wrong passphrase or damaged file."

    /** Why this passphrase may not be used, or null. Plain printable ASCII only, so the file opens the same everywhere, including on a shell. */
    fun passphraseProblem(passphrase: String, confirm: String): String? = when {
        passphrase.length < MIN_PASSPHRASE -> "Use at least $MIN_PASSPHRASE characters."
        passphrase.any { it.code !in 32..126 } -> "Use only plain letters, digits and symbols (no accents or emoji), so the file opens anywhere."
        passphrase != confirm -> "The two passphrases don't match."
        else -> null
    }

    private fun keyAndIv(passphrase: String, salt: ByteArray): Pair<ByteArray, ByteArray> {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, 48 * 8)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {
                return raw.copyOfRange(0, 32) to raw.copyOfRange(32, 48)
            } finally {
                raw.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    fun encrypt(words: List<String>, passphrase: String, salt: ByteArray = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }): ByteArray {
        require(SeedGenerator.isValid(words)) { "Not a valid recovery phrase" }
        require(salt.size == SALT_LEN) { "Salt must be $SALT_LEN bytes" }
        val (key, iv) = keyAndIv(passphrase, salt)
        val plain = (words.joinToString(" ") + "\n").toByteArray(Charsets.UTF_8)
        try {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return MAGIC + salt + c.doFinal(plain)
        } finally {
            key.fill(0); iv.fill(0); plain.fill(0)
        }
    }

    /** The words, or an IllegalArgumentException whose message is safe to show. */
    fun decrypt(file: ByteArray, passphrase: String): List<String> {
        require(file.size in (MAGIC.size + SALT_LEN + 16)..MAX_FILE_BYTES && (file.size - MAGIC.size - SALT_LEN) % 16 == 0 &&
            file.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "This is not an encrypted backup file from this wallet." }
        val salt = file.copyOfRange(MAGIC.size, MAGIC.size + SALT_LEN)
        val body = file.copyOfRange(MAGIC.size + SALT_LEN, file.size)
        val (key, iv) = keyAndIv(passphrase, salt)
        var plain: ByteArray? = null
        try {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val decrypted: ByteArray = try { c.doFinal(body) } catch (e: GeneralSecurityException) { throw IllegalArgumentException(WRONG) }
            plain = decrypted
            val words = String(decrypted, Charsets.UTF_8).trim().lowercase().split(Regex("\\s+"))
            require(SeedGenerator.isValid(words)) { WRONG }
            return words
        } finally {
            key.fill(0); iv.fill(0); plain?.fill(0)
        }
    }
}
