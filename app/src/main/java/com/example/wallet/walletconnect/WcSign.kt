package com.example.wallet.walletconnect

import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.Sign
import org.web3j.utils.Numeric

/** personal_sign (EIP-191): signs "\u0019Ethereum Signed Message:\n<length>" + message. Returns 0x + r + s + v (65 bytes, v = 27 or 28). */
object WcSign {
    fun personalSign(keyPair: ECKeyPair, message: ByteArray): String {
        val sig = Sign.signPrefixedMessage(message, keyPair)
        return "0x" + Numeric.toHexStringNoPrefix(sig.r) + Numeric.toHexStringNoPrefix(sig.s) + Numeric.toHexStringNoPrefix(sig.v)
    }
}
