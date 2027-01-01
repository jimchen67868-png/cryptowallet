package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Test

class RoutescanTest {
    // trimmed from a captured response
    private val json = """{"status":"1","message":"OK","result":[{"timeStamp":"1798725696",
        "hash":"0x6656b523c4bbe4f94b654d9bb057663da34b23dcfb803dfc9e0e54496d58515d",
        "from":"0x4b6eb0fbadd19d854b7831f45cc15b3d318e318e","to":"0xd8da6bf26964af9d7eed9e03e53415d37aa96045",
        "value":"5000000000000000","isError":"0"}]}"""

    @Test fun readsACoinTransfer() {
        val row = Routescan.parse(json, "ETH").single()
        assertEquals("0.005", row.amount.toPlainString())
        assertEquals("ETH", row.symbol)
        assertEquals(false, row.failed)
    }
}
