package com.example.wallet.chain

import org.junit.Assert.assertTrue
import org.junit.Test

class TronStakeTest {
    private val owner = byteArrayOf(0x41) + ByteArray(20) { 1 }
    private fun hex(a: TronStakeAction) = TronTx.toHex(TronTx.stakeRaw(ByteArray(2), ByteArray(8), 2, 1, owner, a))
    private val ownerField = "0a1541" + "01".repeat(20)

    @Test fun freezeEnergy() =
        assertTrue(hex(TronStakeAction.Freeze(1_000_000, true)).contains(ownerField + "10c0843d1801"))

    @Test fun unfreezeBandwidthOmitsDefaultResource() =
        assertTrue(hex(TronStakeAction.Unfreeze(1_000_000, false)).contains("121b" + ownerField + "10c0843d"))

    @Test fun withdrawAndClaimCarryOnlyTheOwner() {
        assertTrue(hex(TronStakeAction.Withdraw).contains("0838"))
        assertTrue(hex(TronStakeAction.Claim).contains("080d"))
    }
}
