package com.example.wallet.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The two files below were written by the real `openssl enc -aes-256-cbc -pbkdf2 -iter 600000 -md sha256` (OpenSSL 3.0.13) with a fixed salt,
 * and the key/IV layout was cross-checked with Python's hashlib.pbkdf2_hmac. So these tests prove the file can be opened outside the app.
 */
class SeedBackupTest {
    private val words12 = List(11) { "abandon" } + "about"
    private val words24 = List(23) { "abandon" } + "art"
    private val pass12 = "correct-horse-battery-staple"
    private val pass24 = "Another-Long-Pass-123"
    private val salt12 = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    private val salt24 = byteArrayOf(0xa1.toByte(), 0xb2.toByte(), 0xc3.toByte(), 0xd4.toByte(), 0xe5.toByte(), 0xf6.toByte(), 0x07, 0x18)
    private val opensslFile12 = hex("53616c7465645f5f01020304050607084b9a4196d837fa250ef1c2e13df9dbb00d9765e8159cb40d7dd931f0fef53ae1b78da6c2a3b6ee4cea98d60bdd22004b00e22126df105b597465cf9105a2c9dbdb3f8c7731ae2afdbefbcf955934973a80c97bed97c90e807706327784041626")
    private val opensslFile24 = hex("53616c7465645f5fa1b2c3d4e5f60718469a16bd945b636492301de7d3676787dfcba7ca5330112076c94d569ae68781bb3ddbd9697c3c50d497cd984313e43dad8958a48806947d482421f212a77452169e38ddd052e508971ce9a0045d4f9d7bd4457672d34c3c25384cd551f1c3a75e92970fa9e3d1fdab9e6783a23a1d4394f66da1059dc3453450b06ba77f4a8856e95fde0d1b154fecb465b9e69fcee6205b78ca1fd6a9c0ea339b90d0de68e1a34d140a1e3716ab58140d419ee2f64655646437bc02c5e3170c53a4e43ac35c")

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test fun opensslWrittenFiles_areOpened() {
        assertEquals(words12, SeedBackup.decrypt(opensslFile12, pass12))
        assertEquals(words24, SeedBackup.decrypt(opensslFile24, pass24))
    }

    @Test fun ourFile_isByteForByteWhatOpensslWrites() {
        assertTrue(SeedBackup.encrypt(words12, pass12, salt12).contentEquals(opensslFile12))
        assertTrue(SeedBackup.encrypt(words24, pass24, salt24).contentEquals(opensslFile24))
    }

    @Test fun roundTrip_withRandomSalt() {
        val a = SeedBackup.encrypt(words24, "some long passphrase")
        val b = SeedBackup.encrypt(words24, "some long passphrase")
        assertFalse("each file has its own salt", a.contentEquals(b))
        assertEquals(words24, SeedBackup.decrypt(a, "some long passphrase"))
        assertEquals("Salted__", String(a.copyOfRange(0, 8), Charsets.US_ASCII))
        assertFalse("the words are not in the file", String(a, Charsets.ISO_8859_1).contains("abandon"))
    }

    @Test fun wrongPassphraseOrDamage_isRefused() {
        try { SeedBackup.decrypt(opensslFile12, "not the passphrase!!"); fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("Wrong passphrase")) }
        val damaged = opensslFile12.copyOf(); damaged[damaged.size - 20] = (damaged[damaged.size - 20].toInt() xor 1).toByte()
        try { SeedBackup.decrypt(damaged, pass12); fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("Wrong passphrase")) }
    }

    @Test fun notABackupFile_isRefused() {
        for (bad in listOf(ByteArray(0), ByteArray(10), "just some text file, not a backup at all".toByteArray(), opensslFile12.copyOf(opensslFile12.size - 3), ByteArray(5000))) {
            try { SeedBackup.decrypt(bad, pass12); fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("not an encrypted backup")) }
        }
    }

    @Test fun onlyAValidPhraseIsEncrypted() {
        try { SeedBackup.encrypt(List(12) { "abandon" }, pass12); fail() } catch (e: IllegalArgumentException) { }
        try { SeedBackup.encrypt(words12, pass12, ByteArray(4)); fail() } catch (e: IllegalArgumentException) { }
    }

    @Test fun passphraseRules() {
        assertNull(SeedBackup.passphraseProblem("correct horse battery", "correct horse battery"))
        assertTrue(SeedBackup.passphraseProblem("short", "short")!!.contains("at least 12"))
        assertTrue(SeedBackup.passphraseProblem("long enough passphrase", "long enough passphrasX")!!.contains("don't match"))
        assertTrue(SeedBackup.passphraseProblem("caf\u00e9 caf\u00e9 caf\u00e9 caf\u00e9", "caf\u00e9 caf\u00e9 caf\u00e9 caf\u00e9")!!.contains("plain letters"))
        assertTrue(SeedBackup.OPEN_BY_HAND.contains("-pbkdf2 -iter ${SeedBackup.ITERATIONS}"))
    }

    @Test fun createdPhrasesAreValid_in12And24Words() {
        assertEquals(12, SeedGenerator.generateMnemonic(12).size)
        val w = SeedGenerator.generateMnemonic(24)
        assertEquals(24, w.size); assertTrue(SeedGenerator.isValid(w))
        assertEquals(w, SeedBackup.decrypt(SeedBackup.encrypt(w, "a perfectly fine passphrase"), "a perfectly fine passphrase"))
    }
}
