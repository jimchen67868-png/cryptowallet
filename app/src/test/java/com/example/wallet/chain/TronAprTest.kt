package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TronAprTest {
    // made-up round numbers: 1,000,000 sun per block by votes, all votes on one representative outside the block reward
    @Test fun sharesByVotesAfterBrokerage() =
        assertEquals(0.84096, tronApr(27, 1_000_000_000, 1_000_000_000, 0, 1_000_000, 20)!!, 0.00001)

    @Test fun nothingBeyondTheTop127() = assertNull(tronApr(127, 1, 1, 1, 1, 0))
}
