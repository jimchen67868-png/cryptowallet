package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoinSelectionEstimateTest {
    @Test fun previewFeeIsTheFeeOfAOneInputTransactionWithChange() {
        // 11 overhead + 68 per input + (9 + 22 script) + 31 change = 141 virtual bytes
        assertEquals(282L, CoinSelection.estimateFee(1, 22, 2.0))
        // an OP_RETURN memo adds its output bytes
        assertEquals(Math.ceil(1.5 * (141 + 52)).toLong(), CoinSelection.estimateFee(1, 22, 1.5, 52))
        assertEquals(Math.ceil(3.0 * (11 + 68 * 2 + 31 + 31)).toLong(), CoinSelection.estimateFee(2, 22, 3.0))
    }

    @Test fun selectionStillRefusesWhenThereAreNotEnoughCoins() {
        // the preview fee is only for showing: the real coin selection still fails closed
        val utxos = listOf(Utxo("a".repeat(64), 0, 10_000L))
        val failed = try { CoinSelection.select(utxos, 1_000_000L, 22, 2.0); false } catch (e: IllegalStateException) { true }
        assertTrue(failed)
    }
}
