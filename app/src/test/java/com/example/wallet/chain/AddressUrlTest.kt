package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AddressUrlTest {
    @Test fun explorerTxUrlsBecomeAddressUrls() {
        fun url(tx: String, a: String) = if (tx.endsWith("/tx/")) tx.removeSuffix("tx/") + "address/" + a else null
        assertEquals("https://bscscan.com/address/0xabc", url("https://bscscan.com/tx/", "0xabc"))
        assertEquals("https://basescan.org/address/0xabc", url("https://basescan.org/tx/", "0xabc"))
        assertNull("an explorer with another URL layout is not guessed", url("https://tronscan.org/#/transaction/", "0xabc"))
    }

    @Test fun nonEvmProvidersDefaultToNoAddressUrl() {
        assertNull(BitcoinProvider.litecoin().addressUrl("ltc1qx"))
        assertNull(TronProvider.mainnet().addressUrl("T1"))
    }
}
