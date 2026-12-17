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
    const val MAX_FILE_BYTES = 16384
    const val KEYS_FILE_NAME = "cryptowallet-private-keys.enc"
    /** First line of the text inside a private-keys file; it tells such a file from a recovery-phrase file after decrypting. */
    const val KEYS_HEADER = "CryptoWallet private keys v1"

    /** A file name for one account's key, from its network name: "BNB Chain" gives cryptowallet-key-bnb-chain.enc. */
    fun keyFileName(label: String): String {
        val slug = label.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24)
        return if (slug.isEmpty()) "cryptowallet-key.enc" else "cryptowallet-key-$slug.enc"
    }

    /** A file name for a chosen set of accounts: one account names it after its network, several say how many. */
    fun keysFileNameFor(labels: List<String>): String =
        if (labels.size == 1) keyFileName(labels[0]) else "cryptowallet-keys-${labels.size}.enc"

    fun openByHand(fileName: String) = "openssl enc -d -aes-256-cbc -pbkdf2 -iter $ITERATIONS -md sha256 -in $fileName"

    /** One account's key for the text file. */
    class KeyLine(val label: String, val address: String, val format: String, val key: String)

    /** What is decrypted from a file: a recovery phrase, or the text of a private-keys file. */
    sealed interface Opened {
        class Phrase(val words: List<String>) : Opened
        class Keys(val text: String) : Opened
    }

    /** The readable text that goes inside a private-keys file (it is encrypted before it is written anywhere). */
    fun keysFileText(walletName: String, lines: List<KeyLine>): String = buildString {
        appendLine(KEYS_HEADER)
        appendLine("Wallet: " + walletName.replace('\n', ' ').take(40))
        appendLine()
        appendLine("Anyone who reads a key below can take everything in that account. Keep this file and its passphrase apart.")
        appendLine()
        for (l in lines) {
            appendLine(l.label)
            appendLine("  address: ${l.address}")
            appendLine("  format: ${l.format}")
            appendLine("  key: ${l.key}")
            appendLine()
        }
    }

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

    /** The accounts in the text of a private-keys file (empty if it is not one). Reads only the lines this wallet wrote. */
    fun parseKeysFile(text: String): List<KeyLine> {
        val lines = text.lines()
        if (lines.firstOrNull() != KEYS_HEADER) return emptyList()
        val out = ArrayList<KeyLine>()
        var label = ""; var address = ""; var format = ""
        for (l in lines.drop(1)) {
            when {
                l.startsWith("  address: ") -> address = l.removePrefix("  address: ").trim()
                l.startsWith("  format: ") -> format = l.removePrefix("  format: ").trim()
                l.startsWith("  key: ") -> {
                    val key = l.removePrefix("  key: ").trim()
                    if (key.isNotEmpty()) out += KeyLine(label, address, format, key)
                }
                l.isNotBlank() && !l.startsWith(" ") -> label = l.trim()
            }
        }
        return out
    }

    /**
     * One account per distinct key whose text can be read as a private key. Hex and WIF lines of one secp256k1 key (a wallet imported from a key lists
     * it on every network) count once; an account that came from a recovery phrase has a different key on each network, so each counts.
     */
    fun distinctKeys(text: String): List<KeyLine> {
        val seen = HashSet<String>()
        val out = ArrayList<KeyLine>()
        for (l in parseKeysFile(text)) {
            val p = runCatching { ImportedKey.parse(l.key) }.getOrNull() ?: continue
            val id = p.curve.name + ":" + p.key.joinToString("") { "%02x".format(it) }
            p.key.fill(0)
            if (seen.add(id)) out += l
        }
        return out
    }

    class KeysImport(val keys: Map<KeySlot, ByteArray>, val skipped: Int)

    private fun slotForLabel(label: String): KeySlot? {
        val l = label.lowercase()
        return when {
            "bitcoin" in l -> KeySlot.BTC
            "litecoin" in l -> KeySlot.LTC
            "tron" in l -> KeySlot.TRX
            "solana" in l -> KeySlot.SOL
            else -> null // Ethereum, Base, Arbitrum, Polygon, BNB Chain: the EVM slot
        }
    }

    /**
     * The keys of a private-keys file, one per network slot, ready to become ONE wallet. The slot of a line comes from its network name and must suit the
     * key's format. Networks that share a slot (all the EVM ones) list the same key: the first is used and a different one counts as skipped. Lines whose
     * key cannot be read are ignored; lines whose key does not suit their network are skipped.
     */
    fun keysBySlot(text: String): KeysImport {
        val out = LinkedHashMap<KeySlot, ByteArray>()
        var skipped = 0
        for (l in parseKeysFile(text)) {
            val p = runCatching { ImportedKey.parse(l.key) }.getOrNull() ?: continue
            val wanted = slotForLabel(l.label) ?: if (KeySlot.EVM in p.slots) KeySlot.EVM else p.slots.singleOrNull()
            if (wanted == null || wanted !in p.slots) { skipped++; p.key.fill(0); continue }
            val have = out[wanted]
            when {
                have == null -> out[wanted] = p.key
                have.contentEquals(p.key) -> p.key.fill(0)
                else -> { skipped++; p.key.fill(0) }
            }
        }
        return KeysImport(out, skipped)
    }

    /** Encrypts the text of a private-keys file exactly like a phrase file (same openssl-compatible format). */
    fun encryptText(text: String, passphrase: String, salt: ByteArray = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }): ByteArray {
        require(text.startsWith(KEYS_HEADER)) { "Not a private-keys text" }
        require(salt.size == SALT_LEN) { "Salt must be $SALT_LEN bytes" }
        val (key, iv) = keyAndIv(passphrase, salt)
        val plain = text.toByteArray(Charsets.UTF_8)
        try {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return MAGIC + salt + c.doFinal(plain)
        } finally {
            key.fill(0); iv.fill(0); plain.fill(0)
        }
    }

    /** The words of a phrase file. A private-keys file is refused here (use [decryptAny]). */
    fun decrypt(file: ByteArray, passphrase: String): List<String> = when (val o = decryptAny(file, passphrase)) {
        is Opened.Phrase -> o.words
        is Opened.Keys -> throw IllegalArgumentException("This backup holds private keys, not a recovery phrase.")
    }

    /** A phrase file or a private-keys file, or an IllegalArgumentException whose message is safe to show. */
    fun decryptAny(file: ByteArray, passphrase: String): Opened {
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
            val text = String(decrypted, Charsets.UTF_8)
            if (text.startsWith(KEYS_HEADER)) return Opened.Keys(text)
            val words = text.trim().lowercase().split(Regex("\\s+"))
            require(SeedGenerator.isValid(words)) { WRONG }
            return Opened.Phrase(words)
        } finally {
            key.fill(0); iv.fill(0); plain?.fill(0)
        }
    }
}
