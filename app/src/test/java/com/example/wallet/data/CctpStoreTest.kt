package com.example.wallet.data

import com.example.wallet.chain.CctpPending
import com.example.wallet.chain.Chain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger

class CctpStoreTest {
    private val a = CctpPending("0x" + "ab".repeat(32), Chain.BASE, Chain.ARB, BigInteger("10000000"), "0x" + "11".repeat(20), true, 1_700_000_000L)
    private val b = CctpPending("0x" + "cd".repeat(32), Chain.ETH, Chain.POL, BigInteger("5"), "0x" + "22".repeat(20), false, 1L, "0x" + "ef".repeat(32))

    @Test fun roundTrips() {
        val back = PrefsCctpStore.decode(PrefsCctpStore.encode(listOf(a, b)))
        assertEquals(2, back.size)
        assertEquals(a.id, back[0].id); assertEquals(Chain.BASE, back[0].origin); assertEquals(Chain.ARB, back[0].dest)
        assertEquals(BigInteger("10000000"), back[0].amountRaw); assertEquals(true, back[0].fast); assertNull(back[0].claimTx)
        assertEquals(b.claimTx, back[1].claimTx); assertEquals(false, back[1].fast)
    }

    @Test fun skipsBrokenEntriesAndKeepsTheRest() {
        val json = """[{"id":"x"},{"id":"0xaa","origin":"NOPE","dest":"BASE","amount":"1","recipient":"0x1"}, ${PrefsCctpStore.encode(listOf(a)).trim('[', ']')}, 5, null]"""
        val back = PrefsCctpStore.decode(json)
        assertEquals(listOf(a.id), back.map { it.id })
    }

    @Test fun emptyAndGarbage() {
        assertEquals(0, PrefsCctpStore.decode("[]").size)
        try { PrefsCctpStore.decode("garbage"); throw AssertionError("should throw") } catch (e: org.json.JSONException) { /* the store catches this and returns an empty list */ }
    }
}
