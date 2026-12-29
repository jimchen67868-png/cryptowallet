package com.example.wallet.chain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.math.BigInteger

class CowTest {
    private val a = "0x" + "11".repeat(20)
    private fun order(buy: Boolean) = Cow.Order(a, a, a, BigInteger.TEN, BigInteger.ONE, 1_800_000_000, buy)

    @Test fun uidIs56Bytes() = assertEquals(2 + 112, Cow.uid(Cow.digest(42161, order(true)), a, 1_800_000_000).length)

    @Test fun kindAndChainChangeTheDigest() {
        assertFalse(Cow.digest(42161, order(true)).contentEquals(Cow.digest(42161, order(false))))
        assertFalse(Cow.digest(1, order(true)).contentEquals(Cow.digest(42161, order(true))))
    }
}
