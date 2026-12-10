package com.example.wallet.crypto

import java.math.BigInteger
import java.security.MessageDigest

/** Private-key text formats. */
object Wif {
    /** The key as exactly 32 bytes (big-endian, zero-padded). */
    fun key32(k: BigInteger): ByteArray {
        val raw = k.toByteArray().dropWhile { it.toInt() == 0 }.toByteArray()
        require(raw.size <= 32) { "Not a 32-byte key" }
        return ByteArray(32 - raw.size) + raw
    }

    fun hex64(k: BigInteger): String = key32(k).joinToString("") { "%02x".format(it) }

    /**
     * Wallet Import Format for a COMPRESSED public key: Base58Check(version | key | 0x01).
     * Versions: Bitcoin mainnet 0x80, Litecoin mainnet 0xB0, any testnet 0xEF.
     */
    fun encode(privateKey: BigInteger, version: Int): String {
        val body = key32(privateKey)
        val payload = byteArrayOf(version.toByte()) + body + byteArrayOf(1)
        val sha = MessageDigest.getInstance("SHA-256")
        val checksum = sha.digest(sha.digest(payload)).copyOfRange(0, 4)
        body.fill(0)
        return Base58.encode(payload + checksum)
    }
}
