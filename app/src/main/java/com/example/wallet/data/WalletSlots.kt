package com.example.wallet.data

import com.example.wallet.chain.Chain
import com.example.wallet.crypto.KeySlot

object WalletSlots {
    /** The key slot a network uses: every EVM network shares the EVM slot; the others have their own. */
    fun slotOf(chain: Chain): KeySlot = when (chain) {
        Chain.BTC -> KeySlot.BTC
        Chain.LTC -> KeySlot.LTC
        Chain.TRX -> KeySlot.TRX
        Chain.SOL -> KeySlot.SOL
        else -> KeySlot.EVM
    }
}
