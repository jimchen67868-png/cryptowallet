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

    // ---- private-keys file: the same format, with a header line inside ----

    private val keysLines = listOf(SeedBackup.KeyLine("Ethereum (ETH)", "0xAbC0000000000000000000000000000000000001", "Hex", "11".repeat(32)))
    private val keysText = SeedBackup.keysFileText("Wallet 1", keysLines)
    private val keysPass = "keys-passphrase-for-test"
    private val keysSalt = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())
    private val opensslKeysFile = hex("53616c7465645f5f112233445566778837cba917381b88343d2d53fb49a7ff9c4306d64464e9d25a473b9d75b78e2c98030cf7b601c6003e16ad49d230480a32553f36719f7a47e46ca48cf4e55d50a673477f3c30244f34d7aaaa1e8241b692ed550ae1be6297d1cb401a059c3438f01cabe83e77bdc52c41ec9ea0aa1fc74610c73d4e26bb85ef2d3b3087c55f481d77a31b5b09832d4eacad1a84487f36d3f6625a8c6696cf30791df31aef86d88d6291822ff2303e562235c461b8e1408b059b4c7b62461f582363882a7f0e3d2a0e6dc3dc16d20aeb5a6241971019705fb4c8a6c6f853cf39a2bffad4e5b2f7d5dd6a966724d8fe85db807dd152e4a519033c5d28c2239d9842b0df83e35eccaeab2c638a9176af287ed3f3ed6d05451758fa3c56c212edeba8d2e5f4abcd11c52775f2540355eb67dbc90a154926dc7265f4003fbd2481915cba81c53e6d0ba9")

    @Test fun keysFile_textHasTheHeaderAndEveryKey() {
        assertTrue(keysText.startsWith(SeedBackup.KEYS_HEADER + "\n"))
        assertTrue(keysText.contains("key: " + "11".repeat(32)) && keysText.contains("Ethereum (ETH)") && keysText.contains("Wallet: Wallet 1"))
        assertEquals("Wallet: a b", SeedBackup.keysFileText("a\nb", keysLines).lines()[1])
    }

    @Test fun keysFile_isByteForByteWhatOpensslWrites_andOpens() {
        assertTrue(SeedBackup.encryptText(keysText, keysPass, keysSalt).contentEquals(opensslKeysFile))
        val o = SeedBackup.decryptAny(opensslKeysFile, keysPass)
        assertTrue(o is SeedBackup.Opened.Keys); assertEquals(keysText, (o as SeedBackup.Opened.Keys).text)
        assertTrue(SeedBackup.openByHand(SeedBackup.KEYS_FILE_NAME).endsWith("-in cryptowallet-private-keys.enc"))
    }

    @Test fun keysFile_andPhraseFile_areToldApart() {
        assertTrue(SeedBackup.decryptAny(opensslFile12, pass12) is SeedBackup.Opened.Phrase)
        try { SeedBackup.decrypt(opensslKeysFile, keysPass); fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("private keys, not a recovery phrase")) }
        try { SeedBackup.decryptAny(opensslKeysFile, "not the passphrase!!"); fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains("Wrong passphrase")) }
        try { SeedBackup.encryptText("just some text", keysPass); fail() } catch (e: IllegalArgumentException) { }
        // a file of the size of nine accounts still fits
        val big = SeedBackup.keysFileText("W", List(9) { SeedBackup.KeyLine("Chain $it (X)", "a".repeat(62), "f".repeat(180), "k".repeat(88)) })
        assertTrue(SeedBackup.encryptText(big, keysPass).size <= SeedBackup.MAX_FILE_BYTES)
        assertTrue((SeedBackup.decryptAny(SeedBackup.encryptText(big, keysPass), keysPass) as SeedBackup.Opened.Keys).text == big)
    }

    @Test fun singleKeyFileNames() {
        assertEquals("cryptowallet-key-bnb-chain.enc", SeedBackup.keyFileName("BNB Chain"))
        assertEquals("cryptowallet-key-ethereum.enc", SeedBackup.keyFileName("Ethereum"))
        assertEquals("cryptowallet-key-bitcoin-testnet.enc", SeedBackup.keyFileName("Bitcoin (testnet)"))
        assertEquals("cryptowallet-key.enc", SeedBackup.keyFileName("***"))
        assertTrue(SeedBackup.keyFileName("x".repeat(200)).length < 50)
        // a one-account file is a private-keys file like any other
        val one = SeedBackup.keysFileText("Wallet 1", listOf(SeedBackup.KeyLine("Solana (SOL)", "Addr", "Base58", "secretkey")))
        val back = SeedBackup.decryptAny(SeedBackup.encryptText(one, "a perfectly fine passphrase"), "a perfectly fine passphrase")
        assertEquals(one, (back as SeedBackup.Opened.Keys).text)
        assertEquals(1, one.lines().count { it.startsWith("  key: ") })
    }

    @Test fun keysFile_canBeReadBackIntoAccounts() {
        val lines = listOf(
            SeedBackup.KeyLine("Ethereum (ETH)", "0xaaa", "Hex", "0".repeat(63) + "1"),
            SeedBackup.KeyLine("Bitcoin (BTC)", "bc1qaaa", "WIF", "KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWn"),   // the same key as the first
            SeedBackup.KeyLine("Litecoin (LTC)", "ltc1qaaa", "WIF", "cMahea7zqjxrtgAbB7LSGbcQUr1uX1ojuat9jZodMN87JcbXMTcA"), // and again (testnet form)
            SeedBackup.KeyLine("Tron (TRX)", "Taaa", "Hex", "KyZpNDKnfs94vbrwhJneDi77V6jF64PWPF8x5cdJb8ifgg2DUc9d"),         // a different key
            SeedBackup.KeyLine("Broken", "x", "Hex", "notakey")
        )
        val text = SeedBackup.keysFileText("Wallet 1", lines)
        val parsed = SeedBackup.parseKeysFile(text)
        assertEquals(5, parsed.size)
        assertEquals(listOf("Ethereum (ETH)", "Bitcoin (BTC)", "Litecoin (LTC)", "Tron (TRX)", "Broken"), parsed.map { it.label })
        assertEquals("bc1qaaa", parsed[1].address); assertEquals("WIF", parsed[1].format)
        // one account per distinct readable key: the repeated key counts once, the broken line is skipped
        assertEquals(listOf("Ethereum (ETH)", "Tron (TRX)"), SeedBackup.distinctKeys(text).map { it.label })
    }

    @Test fun notAKeysFile_givesNothing() {
        assertTrue(SeedBackup.parseKeysFile("abandon abandon about").isEmpty())
        assertTrue(SeedBackup.parseKeysFile("").isEmpty())
        assertTrue(SeedBackup.parseKeysFile("something\n" + SeedBackup.KEYS_HEADER + "\n  key: abc").isEmpty())
        assertTrue(SeedBackup.distinctKeys(SeedBackup.KEYS_HEADER + "\nX\n  key: \n").isEmpty())
    }

    @Test fun aChosenSetOfAccountsMakesOneFile() {
        assertEquals("cryptowallet-key-bitcoin.enc", SeedBackup.keysFileNameFor(listOf("Bitcoin")))
        assertEquals("cryptowallet-keys-3.enc", SeedBackup.keysFileNameFor(listOf("Bitcoin", "Solana", "Tron")))
        val chosen = listOf(
            SeedBackup.KeyLine("Bitcoin (BTC)", "bc1qaaa", "WIF", "KyZpNDKnfs94vbrwhJneDi77V6jF64PWPF8x5cdJb8ifgg2DUc9d"),
            SeedBackup.KeyLine("Tron (TRX)", "Taaa", "Hex", "0".repeat(63) + "2")
        )
        val text = SeedBackup.keysFileText("Wallet 1", chosen)
        val back = SeedBackup.decryptAny(SeedBackup.encryptText(text, "a perfectly fine passphrase"), "a perfectly fine passphrase") as SeedBackup.Opened.Keys
        assertEquals(listOf("Bitcoin (BTC)", "Tron (TRX)"), SeedBackup.parseKeysFile(back.text).map { it.label })
        // importing that subset gives a wallet with exactly those two networks
        assertEquals(setOf(KeySlot.BTC, KeySlot.TRX), SeedBackup.keysBySlot(back.text).keys.keys)
    }
}
