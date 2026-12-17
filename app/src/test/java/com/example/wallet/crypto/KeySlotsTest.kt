package com.example.wallet.crypto

import com.example.wallet.abandonSeed
import com.example.wallet.chain.BitcoinProvider
import com.example.wallet.chain.Chain
import com.example.wallet.chain.EvmKeys
import com.example.wallet.chain.SolanaProvider
import com.example.wallet.chain.TronProvider
import com.example.wallet.data.WalletEntry
import com.example.wallet.data.WalletIndex
import com.example.wallet.data.WalletKind
import com.example.wallet.data.WalletSecret
import com.example.wallet.data.WalletSecrets
import com.example.wallet.data.WalletSlots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A wallet of imported keys: one key per network slot, nothing derived for the other networks. Known keys and addresses as in ImportedKeyTest. */
class KeySlotsTest {
    private val one = "0".repeat(63) + "1"
    private val two = "0".repeat(63) + "2"
    private val bipWif = "KyZpNDKnfs94vbrwhJneDi77V6jF64PWPF8x5cdJb8ifgg2DUc9d"
    private val key1 = ImportedKey.parse(one).key
    private val bipKey = ImportedKey.parse(bipWif).key
    private val edKey = ByteArray(32) { (it + 1).toByte() }
    private val btc = BitcoinProvider(apiBase = "https://example.test", hrp = "bc", coinType = 0, p2pkhVersion = 0x00, p2shVersion = 0x05, explorerTxUrl = "https://example.test/tx/")
    private val multi get() = ImportedKey.seedForSlots(mapOf(KeySlot.EVM to key1, KeySlot.BTC to bipKey, KeySlot.SOL to edKey))

    @Test fun coinTypesPickTheirSlot() {
        assertEquals(listOf(KeySlot.EVM), KeySlot.forCoinType(60)); assertEquals(listOf(KeySlot.BTC), KeySlot.forCoinType(0)); assertEquals(listOf(KeySlot.LTC), KeySlot.forCoinType(2))
        assertEquals(listOf(KeySlot.TRX), KeySlot.forCoinType(195)); assertEquals(listOf(KeySlot.SOL), KeySlot.forCoinType(501))
        assertEquals(listOf(KeySlot.BTC, KeySlot.LTC), KeySlot.forCoinType(1)); assertTrue(KeySlot.forCoinType(999).isEmpty())
        assertEquals(listOf(KeySlot.EVM, KeySlot.SOL), KeySlot.parseList("EVM, SOL,nonsense")); assertTrue(KeySlot.parseList(null).isEmpty())
        for (c in listOf(Chain.ETH, Chain.BASE, Chain.ARB, Chain.POL, Chain.BNB)) assertEquals(KeySlot.EVM, WalletSlots.slotOf(c))
        assertEquals(KeySlot.BTC, WalletSlots.slotOf(Chain.BTC)); assertEquals(KeySlot.LTC, WalletSlots.slotOf(Chain.LTC))
        assertEquals(KeySlot.TRX, WalletSlots.slotOf(Chain.TRX)); assertEquals(KeySlot.SOL, WalletSlots.slotOf(Chain.SOL))
    }

    @Test fun theBlobHoldsExactlyTheKeysGiven() {
        val s = multi
        assertTrue(ImportedKey.isMulti(s) && ImportedKey.isImported(s)); assertFalse(ImportedKey.isSingle(s)); assertNull(ImportedKey.curveOf(s))
        assertEquals(9 + 3 * 33, s.size)
        assertTrue(ImportedKey.slotKey(s, KeySlot.EVM)!!.contentEquals(key1)); assertTrue(ImportedKey.slotKey(s, KeySlot.SOL)!!.contentEquals(edKey))
        assertNull(ImportedKey.slotKey(s, KeySlot.TRX)); assertNull(ImportedKey.slotKey(s, KeySlot.LTC))
        assertFalse(ImportedKey.isMulti(abandonSeed())); assertNull(ImportedKey.slotKey(abandonSeed(), KeySlot.EVM))
        try { ImportedKey.seedForSlots(emptyMap()); fail() } catch (e: IllegalArgumentException) { }
    }

    @Test fun eachNetworkUsesItsOwnKey() {
        val s = multi
        assertEquals("0x7e5f4552091a69125d5dfcb7b8c2659029395bdf", EvmKeys.credentials(s).address.lowercase())
        val bipAddress = btc.deriveAddress(ImportedKey.seedFor(ImportedKey.Curve.SECP256K1, bipKey))
        assertEquals(bipAddress, btc.deriveAddress(s))
        assertNotEquals("the Bitcoin account must not use the Ethereum key", "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", btc.deriveAddress(s))
        assertEquals(bipWif, btc.exportPrivateKey(s)!!.key)
        val sol = SolanaProvider(explorerSuffix = "")
        assertEquals(sol.deriveAddress(ImportedKey.seedFor(ImportedKey.Curve.ED25519, edKey)), sol.deriveAddress(s))
        // testnet Bitcoin and Litecoin share coin type 1: the Bitcoin key serves it here
        val tbtc = BitcoinProvider(apiBase = "https://example.test", hrp = "tb", coinType = 1, explorerTxUrl = "https://example.test/tx/")
        assertEquals(tbtc.deriveAddress(ImportedKey.seedFor(ImportedKey.Curve.SECP256K1, bipKey)), tbtc.deriveAddress(s))
    }

    @Test fun aNetworkWithoutAKeyHasNoAccount() {
        val s = multi
        try { TronProvider().deriveAddress(s); fail("no Tron key") } catch (e: UnsupportedOperationException) { }
        try { BitcoinProvider.litecoin().deriveAddress(s); fail("no Litecoin key") } catch (e: UnsupportedOperationException) { }
        val onlyEvm = ImportedKey.seedForSlots(mapOf(KeySlot.EVM to key1))
        try { btc.deriveAddress(onlyEvm); fail("no Bitcoin key") } catch (e: UnsupportedOperationException) { }
        try { SolanaProvider(explorerSuffix = "").deriveAddress(onlyEvm); fail("no Solana key") } catch (e: UnsupportedOperationException) { }
    }

    @Test fun aKeyKnowsWhichNetworksItCanBelongTo() {
        assertEquals(listOf(KeySlot.EVM, KeySlot.TRX), ImportedKey.parse(one).slots)
        assertEquals(listOf(KeySlot.BTC), ImportedKey.parse("KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWn").slots)
        assertEquals(listOf(KeySlot.LTC), ImportedKey.parse("T5ZCYhLqXu6EJKk2nhjvwsaLH357CisixhLGWpKXEiqWTUtzte6o").slots)
        assertEquals(listOf(KeySlot.BTC, KeySlot.LTC), ImportedKey.parse("cMahea7zqjxrtgAbB7LSGbcQUr1uX1ojuat9jZodMN87JcbXMTcA").slots)
        assertEquals(listOf(KeySlot.SOL), ImportedKey.parse(SolanaProvider(explorerSuffix = "").exportPrivateKey(abandonSeed())!!.key).slots)
    }

    @Test fun storedKeysAndTheIndexRoundTrip() {
        val text = WalletSecrets.encodeKeys(linkedMapOf(KeySlot.EVM to key1, KeySlot.SOL to edKey))
        assertTrue(text.startsWith("keys:{"))
        val k = WalletSecrets.decode(text) as WalletSecret.Keys
        assertEquals(setOf(KeySlot.EVM, KeySlot.SOL), k.keys.keys); assertTrue(k.keys[KeySlot.EVM]!!.contentEquals(key1)); assertTrue(k.keys[KeySlot.SOL]!!.contentEquals(edKey))
        for (bad in listOf("keys:{}", "keys:{\"XYZ\":\"" + "00".repeat(32) + "\"}", "keys:{\"EVM\":\"abcd\"}", "keys:not json")) {
            try { WalletSecrets.decode(bad); fail(bad) } catch (e: Exception) { }
        }
        val entry = WalletEntry("x", "Keys", WalletKind.KEY, null, "EVM,BTC")
        assertEquals(listOf(entry), WalletIndex.decode(WalletIndex.encode(listOf(entry))))
        // an index written before slots existed reads back with no slots
        val old = WalletIndex.decode("""[{"id":"a","name":"Old","kind":"KEY","curve":"secp256k1"}]""")
        assertNull(old.single().slots); assertEquals("secp256k1", old.single().curve)
    }

    // ---- a private-keys file becomes ONE wallet with one key per network ----

    private fun file(vararg lines: SeedBackup.KeyLine) = SeedBackup.keysFileText("W", lines.toList())
    private fun l(label: String, key: String) = SeedBackup.KeyLine(label, "addr", "fmt", key)

    @Test fun aFullWalletFileRestoresEveryNetworkWithItsOwnKey() {
        val sol = SolanaProvider(explorerSuffix = "").exportPrivateKey(abandonSeed())!!.key
        val r = SeedBackup.keysBySlot(file(
            l("Ethereum (ETH)", one), l("Base (ETH)", one), l("Arbitrum One (ETH)", one), l("Bitcoin (BTC)", bipWif),
            l("Litecoin (LTC)", "T5ZCYhLqXu6EJKk2nhjvwsaLH357CisixhLGWpKXEiqWTUtzte6o"), l("Tron (TRX)", two), l("Solana (SOL)", sol)
        ))
        assertEquals(setOf(KeySlot.EVM, KeySlot.BTC, KeySlot.LTC, KeySlot.TRX, KeySlot.SOL), r.keys.keys); assertEquals(0, r.skipped)
        assertTrue(r.keys[KeySlot.EVM]!!.contentEquals(key1)); assertTrue(r.keys[KeySlot.BTC]!!.contentEquals(bipKey))
        assertEquals(two, r.keys[KeySlot.TRX]!!.joinToString("") { "%02x".format(it) })
    }

    @Test fun aFileFromAnOneKeyWalletRestoresTheSameKeyOnEachNetworkItListed() {
        val r = SeedBackup.keysBySlot(file(
            l("Ethereum (ETH)", one), l("Bitcoin (BTC)", "KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWn"),
            l("Litecoin (LTC)", "cMahea7zqjxrtgAbB7LSGbcQUr1uX1ojuat9jZodMN87JcbXMTcA"), l("Tron (TRX)", one)
        ))
        assertEquals(setOf(KeySlot.EVM, KeySlot.BTC, KeySlot.LTC, KeySlot.TRX), r.keys.keys); assertEquals(0, r.skipped)
        assertTrue(r.keys.values.all { it.contentEquals(key1) })
    }

    @Test fun conflictsAndMismatchesAreSkippedNotGuessed() {
        // a second, different key for the EVM slot; a hex key under a Bitcoin label; a line that is not a key at all
        val r = SeedBackup.keysBySlot(file(l("Ethereum (ETH)", one), l("Base (ETH)", two), l("Bitcoin (BTC)", two), l("Broken", "notakey")))
        assertEquals(setOf(KeySlot.EVM), r.keys.keys); assertTrue(r.keys[KeySlot.EVM]!!.contentEquals(key1)); assertEquals(2, r.skipped)
        assertTrue(SeedBackup.keysBySlot("abandon abandon about").keys.isEmpty())
    }
}
