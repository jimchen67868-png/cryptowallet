package com.example.wallet.crypto

import com.example.wallet.abandonSeed
import com.example.wallet.chain.BitcoinProvider
import com.example.wallet.chain.Chain
import com.example.wallet.chain.SolanaProvider
import com.example.wallet.chain.TronProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Private-key export. The vectors come from an independent pure-Python BIP-32 implementation (checked against the published Ethereum key and
 * address of the "abandon ... about" mnemonic, the BIP-84 test vector, and the well-known WIF of the key 1) and from the BIP-84 / WIF reference data.
 */
class PrivateKeyExportTest {
    private val seed = abandonSeed()

    @Test fun wif_ofKeyOne_matchesTheKnownStrings() {
        assertEquals("KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWn", Wif.encode(BigInteger.ONE, 0x80))
        assertEquals("cMahea7zqjxrtgAbB7LSGbcQUr1uX1ojuat9jZodMN87JcbXMTcA", Wif.encode(BigInteger.ONE, 0xEF))
    }

    @Test fun key32_padsShortKeys_andRejectsLongOnes() {
        assertEquals(64, Wif.hex64(BigInteger.ONE).length)
        assertTrue(Wif.hex64(BigInteger.ONE).endsWith("01") && Wif.hex64(BigInteger.ONE).startsWith("0000"))
        try { Wif.key32(BigInteger.ONE.shiftLeft(256)); throw AssertionError("should refuse") } catch (e: IllegalArgumentException) { }
    }

    @Test fun ethereum_key_isThePublishedOneForTheAbandonPhrase() {
        // EthereumProvider.exportPrivateKey formats exactly this key (EvmKeys is what it signs with)
        assertEquals(
            "1ab42cc412b618bdea3a599e3c9bae199ebf030895b039e9db1e30dafb12b727",
            Wif.hex64(com.example.wallet.chain.EvmKeys.credentials(seed).ecKeyPair.privateKey)
        )
        // web3j gives the address in lower case (no checksum capitals)
        assertEquals("0x9858effd232b4033e47d90003d41ec34ecaeda94", com.example.wallet.chain.EvmKeys.credentials(seed).address.lowercase())
    }

    @Test fun bitcoin_wif_isTheBip84VectorKey() {
        val btc = BitcoinProvider(apiBase = "https://example.test", hrp = "bc", coinType = 0, p2pkhVersion = 0x00, p2shVersion = 0x05, explorerTxUrl = "https://example.test/tx/")
        assertEquals("KyZpNDKnfs94vbrwhJneDi77V6jF64PWPF8x5cdJb8ifgg2DUc9d", btc.exportPrivateKey(seed)!!.key)
    }

    @Test fun bitcoinTestnet_and_litecoin_useTheirOwnVersionBytes() {
        val tbtc = BitcoinProvider(apiBase = "https://example.test", hrp = "tb", coinType = 1, explorerTxUrl = "https://example.test/tx/")
        assertEquals("cTGhosGriPpuGA586jemcuH9pE9spwUmneMBmYYzrQEbY92DJrbo", tbtc.exportPrivateKey(seed)!!.key)
        // the app's own Litecoin mainnet provider (a hand-built one with hrp "ltc" would count as a testnet unless isTestnet = false is given)
        val ltc = BitcoinProvider.litecoin()
        assertEquals("T5ZCYhLqXu6EJKk2nhjvwsaLH357CisixhLGWpKXEiqWTUtzte6o", ltc.exportPrivateKey(seed)!!.key)
    }

    @Test fun tron_key_isThePublishedOneForTheAbandonPhrase() {
        val t = TronProvider().exportPrivateKey(seed)
        assertEquals("b5a4cea271ff424d7c31dc12a3e43e401df7a40d7412a15750f3f0b6b5449a28", t.key)
    }

    @Test fun solana_secretKey_is64Bytes_andItsPublicHalfIsTheAddress() {
        val sol = SolanaProvider(explorerSuffix = "")
        val raw = Base58.decode(sol.exportPrivateKey(seed)!!.key)!!
        assertEquals(64, raw.size)
        assertEquals(sol.deriveAddress(seed), Base58.encode(raw.copyOfRange(32, 64)))
    }
}
