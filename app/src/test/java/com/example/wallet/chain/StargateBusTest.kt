package com.example.wallet.chain

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger

class StargateBusTest {
    private val me = "0x" + "11".repeat(20)
    private val amount = BigInteger.TEN
    private val fee = BigInteger.ONE

    @Test fun busCallIsAcceptedOnlyAsBus() {
        val data = Stargate.encodeSend(30101, me, amount, amount, fee, me, bus = true)
        assertNull(Stargate.verifySend(data, 30101, me, amount, amount, bus = true))
        assertNotNull(Stargate.verifySend(data, 30101, me, amount, amount))
    }
}
