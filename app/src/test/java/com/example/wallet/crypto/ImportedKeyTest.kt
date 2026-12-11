package com.example.wallet.crypto

import com.example.wallet.abandonSeed
import com.example.wallet.chain.BitcoinProvider
import com.example.wallet.chain.EvmKeys
import com.example.wallet.chain.SolanaProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** WIF strings and key bytes are from the same independent Python derivation and published references as PrivateKeyExportTest. */
class ImportedKeyTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private val one = "0".repeat(63) + "1"
    private fun refused(text: String, contains: String) {
        try { ImportedKey.parse(text); fail("should refuse: ${text.take(12)}") } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains(contains)) }
    }

    @Test fun hex_withAndWithoutPrefix() {
        assertEquals(one, hex(ImportedKey.parse(one).key))
        assertEquals(one, hex(ImportedKey.parse("0x$one").key))
        assertEquals(ImportedKey.Curve.SECP256K1, ImportedKey.parse("  0X${one.uppercase()}\n").curve)
    }

    @Test fun wif_bitcoinLitecoinAndTestnet() {
        assertEquals(one, hex(ImportedKey.parse("KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWn").key))
        assertEquals(one, hex(ImportedKey.parse("cMahea7zqjxrtgAbB7LSGbcQUr1uX1ojuat9jZodMN87JcbXMTcA").key))
        assertEquals("4604b4b710fe91f584fff084e1a9159fe4f8408fff380596a604948474ce4fa3", hex(ImportedKey.parse("KyZpNDKnfs94vbrwhJneDi77V6jF64PWPF8x5cdJb8ifgg2DUc9d").key))
        assertEquals("4ab54480cbbaa53d5d3ba43a3e85d221df085490e88346ad11579e17000db7bb", hex(ImportedKey.parse("T5ZCYhLqXu6EJKk2nhjvwsaLH357CisixhLGWpKXEiqWTUtzte6o").key))
    }

    @Test fun refusals() {
        refused("5HpHagT65TZzG1PH3CSu63k8DbpvD8s5ip4nEB3kEsreAnchuDf", "uncompressed")
        refused("KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWo", "typing mistake")
        refused("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about", "no spaces")
        refused("", "Paste")
        refused("0".repeat(64), "not a valid private key")
        refused("f".repeat(64), "not a valid private key")
        refused("0".repeat(63), "cannot read".let { "not a private key this wallet can read" })
        refused("1111", "not a private key this wallet can read")
    }

    @Test fun solana_keypairAndSeed() {
        val seed = abandonSeed()
        val sol = SolanaProvider(explorerSuffix = "")
        val b58 = sol.exportPrivateKey(seed)!!.key
        val parsed = ImportedKey.parse(b58)
        assertEquals(ImportedKey.Curve.ED25519, parsed.curve)
        // the imported wallet shows the same address and exports the same key
        val imported = ImportedKey.seedFor(parsed.curve, parsed.key)
        assertEquals(sol.deriveAddress(seed), sol.deriveAddress(imported))
        assertEquals(b58, sol.exportPrivateKey(imported)!!.key)
        // 32-byte form
        val raw = Base58.decode(b58)!!
        assertEquals(hex(parsed.key), hex(ImportedKey.parse(Base58.encode(raw.copyOfRange(0, 32))).key))
        // a keypair whose two halves do not match is refused
        val bad = raw.copyOf(); bad[40] = (bad[40].toInt() xor 1).toByte()
        refused(Base58.encode(bad), "damaged")
    }

    @Test fun importedSeed_isMarked_andARealSeedIsNot() {
        val k = ByteArray(32) { 7 }
        val s = ImportedKey.seedFor(ImportedKey.Curve.SECP256K1, k)
        assertTrue(ImportedKey.isImported(s)); assertEquals(ImportedKey.Curve.SECP256K1, ImportedKey.curveOf(s)); assertTrue(ImportedKey.keyOf(s).contentEquals(k))
        assertEquals(ImportedKey.Curve.ED25519, ImportedKey.curveOf(ImportedKey.seedFor(ImportedKey.Curve.ED25519, k)))
        assertFalse(ImportedKey.isImported(abandonSeed()))
        assertEquals(null, ImportedKey.curveOf(abandonSeed()))
    }

    @Test fun keyOne_hasTheWellKnownAddresses_onEvmAndBitcoin() {
        val seed = ImportedKey.seedFor(ImportedKey.Curve.SECP256K1, ImportedKey.parse(one).key)
        assertEquals("0x7e5f4552091a69125d5dfcb7b8c2659029395bdf", EvmKeys.credentials(seed).address.lowercase())
        val btc = BitcoinProvider(apiBase = "https://example.test", hrp = "bc", coinType = 0, p2pkhVersion = 0x00, p2shVersion = 0x05, explorerTxUrl = "https://example.test/tx/")
        assertEquals("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", btc.deriveAddress(seed))
        assertEquals("KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWn", btc.exportPrivateKey(seed)!!.key)
    }

    @Test fun aKeyOfTheOtherKind_hasNoAccountOnThatNetwork() {
        val secp = ImportedKey.seedFor(ImportedKey.Curve.SECP256K1, ImportedKey.parse(one).key)
        val ed = ImportedKey.seedFor(ImportedKey.Curve.ED25519, ByteArray(32) { (it + 1).toByte() })
        try { SolanaProvider(explorerSuffix = "").deriveAddress(secp); fail() } catch (e: UnsupportedOperationException) { }
        val btc = BitcoinProvider(apiBase = "https://example.test", hrp = "bc", coinType = 0, p2pkhVersion = 0x00, p2shVersion = 0x05, explorerTxUrl = "https://example.test/tx/")
        try { btc.deriveAddress(ed); fail() } catch (e: UnsupportedOperationException) { }
        assertNotNull(SolanaProvider(explorerSuffix = "").deriveAddress(ed))
    }
}
