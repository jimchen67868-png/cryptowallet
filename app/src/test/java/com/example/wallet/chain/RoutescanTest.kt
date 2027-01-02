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

    // Trimmed from a captured Sepolia tokentx response
    @org.junit.Test
    fun coinCopyInTokenListIsCoinAndNotRepeated() {
        val json = """{"status":"1","result":[{"hash":"0x4b1a","timeStamp":"1798867404","from":"0xa3a0","to":"0xf145",
            "contractAddress":"0xfffffffffffffffffffffffffffffffffffffffe","value":"1000000000000000","tokenSymbol":"","tokenDecimal":"0"}]}"""
        val copy = Routescan.parse(json, "ETH")
        org.junit.Assert.assertEquals("0.001", copy.single().amount.toPlainString())
        org.junit.Assert.assertEquals("ETH", copy.single().symbol)
        val coin = Routescan.parse(json.replace("\"tokenDecimal\":\"0\"", "\"isError\":\"0\"").replace("0xfffffffffffffffffffffffffffffffffffffffe", ""), "ETH")
        org.junit.Assert.assertEquals(1, Routescan.merge(coin, copy).size)
        org.junit.Assert.assertEquals(1, Routescan.merge(emptyList(), copy).size)
    }

    // Trimmed from a captured Sepolia txlistinternal response
    @org.junit.Test
    fun internalTransferIsCoin() {
        val json = """{"status":"1","result":[{"hash":"0x0809","timeStamp":"1795021740","from":"0xee56","to":"0xa3a0",
            "value":"29759463678392","contractAddress":"","isError":"0"}]}"""
        val row = Routescan.parse(json, "ETH").single()
        org.junit.Assert.assertEquals("0.000029759463678392", row.amount.toPlainString())
        org.junit.Assert.assertEquals("ETH", row.symbol)
    }

    @org.junit.Test
    fun wrapAndUnwrapGetWethRow() {
        val weth = "0xfff9976782d46cc05630d1f6ebab18b2324d6b14"
        fun row(from: String, to: String) = Routescan.Row("0x2bc0", 1, from, to, java.math.BigDecimal("0.0000001"), "ETH", false)
        val wrap = Routescan.withWrapped(listOf(row("0xme", weth)), 11155111, "0xme")
        org.junit.Assert.assertEquals(listOf("ETH", "WETH"), wrap.map { it.symbol })
        org.junit.Assert.assertEquals("0xme", wrap[1].to)
        val unwrap = Routescan.withWrapped(listOf(row(weth, "0xme")), 11155111, "0xme")
        org.junit.Assert.assertEquals("0xme", unwrap[1].from)
    }

    @org.junit.Test
    fun polygonWrapGetsWpolRow() {
        val row = Routescan.Row("0x1", 1, "0xme", "0x0d500b1d8e8ef31e21c99d1db9a6444d3adf1270", java.math.BigDecimal.ONE, "POL", false)
        org.junit.Assert.assertEquals(listOf("POL", "WPOL"), Routescan.withWrapped(listOf(row), 137, "0xme").map { it.symbol })
    }
}
