package com.example.wallet.crypto

/**
 * A wallet made of imported keys holds ONE key per slot, and only for the networks of that slot. Nothing is derived for the others: importing an
 * Ethereum key never produces a Bitcoin or Tron key.
 */
enum class KeySlot(val id: Int, val curve: ImportedKey.Curve, val label: String) {
    EVM(1, ImportedKey.Curve.SECP256K1, "Ethereum and the other EVM networks"),
    BTC(2, ImportedKey.Curve.SECP256K1, "Bitcoin"),
    LTC(3, ImportedKey.Curve.SECP256K1, "Litecoin"),
    TRX(4, ImportedKey.Curve.SECP256K1, "Tron"),
    SOL(5, ImportedKey.Curve.ED25519, "Solana");

    companion object {
        fun byId(id: Int): KeySlot? = values().firstOrNull { it.id == id }
        fun byName(name: String): KeySlot? = values().firstOrNull { it.name == name }

        /** The slots whose key an account may use, by SLIP-44 coin type of its derivation path (testnet Bitcoin and Litecoin both use 1). */
        fun forCoinType(coinType: Int): List<KeySlot> = when (coinType) {
            60 -> listOf(EVM)
            0 -> listOf(BTC)
            2 -> listOf(LTC)
            195 -> listOf(TRX)
            501 -> listOf(SOL)
            1 -> listOf(BTC, LTC)
            else -> emptyList()
        }

        fun parseList(text: String?): List<KeySlot> = text.orEmpty().split(",").mapNotNull { byName(it.trim()) }
    }
}
