package com.example.wallet.data

import com.example.wallet.crypto.ImportedKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WalletIndexTest {
    private val a = WalletEntry("main", "Wallet 1", WalletKind.PHRASE)
    private val b = WalletEntry("ab12cd34ef56", "Savings", WalletKind.KEY, "secp256k1")

    @Test fun roundTrip() {
        assertEquals(listOf(a, b), WalletIndex.decode(WalletIndex.encode(listOf(a, b))))
        assertNull(WalletIndex.decode(WalletIndex.encode(listOf(a))).first().curve)
    }

    @Test fun unreadableIndex_isEmpty_andBadEntriesAreSkipped() {
        assertTrue(WalletIndex.decode(null).isEmpty())
        assertTrue(WalletIndex.decode("not json").isEmpty())
        val mixed = """[{"id":"x","name":"Ok","kind":"PHRASE","curve":null},{"id":"y","name":"Bad","kind":"NOPE"},{"name":"NoId","kind":"KEY"}]"""
        assertEquals(listOf("x"), WalletIndex.decode(mixed).map { it.id })
    }

    @Test fun names() {
        assertEquals("Wallet 1", WalletIndex.nextName(emptyList()))
        assertEquals("Wallet 3", WalletIndex.nextName(listOf(a, b)))
        assertEquals("Wallet 2", WalletIndex.nextName(listOf(WalletEntry("1", "Wallet 1", WalletKind.PHRASE))))
        assertEquals("Wallet 3", WalletIndex.nextName(listOf(WalletEntry("1", "Wallet 2", WalletKind.PHRASE), WalletEntry("2", "x", WalletKind.PHRASE))))
        assertEquals("My savings", WalletIndex.cleanName("  My    savings \n"))
        assertEquals(WalletIndex.MAX_NAME, WalletIndex.cleanName("x".repeat(100)).length)
        assertEquals("", WalletIndex.cleanName("   "))
    }

    @Test fun storedSecrets_roundTrip_andLegacyPhraseStillReads() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val k = WalletSecrets.decode(WalletSecrets.encodeKey(ImportedKey.Curve.ED25519, key)) as WalletSecret.Key
        assertEquals(ImportedKey.Curve.ED25519, k.curve); assertTrue(k.key.contentEquals(key))
        val s = WalletSecrets.decode(WalletSecrets.encodeKey(ImportedKey.Curve.SECP256K1, key)) as WalletSecret.Key
        assertEquals(ImportedKey.Curve.SECP256K1, s.curve)
        // what the earlier single-wallet versions stored: the words, separated by spaces
        val p = WalletSecrets.decode("abandon abandon about") as WalletSecret.Phrase
        assertEquals(listOf("abandon", "abandon", "about"), p.words)
    }

    @Test fun damagedStoredKeys_areRefused() {
        for (bad in listOf("key:secp256k1:abcd", "key:rsa:" + "00".repeat(32), "key:secp256k1:" + "zz".repeat(32), "key:secp256k1")) {
            try { WalletSecrets.decode(bad); fail(bad) } catch (e: IllegalArgumentException) { }
        }
    }
}
