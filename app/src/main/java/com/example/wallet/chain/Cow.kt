package com.example.wallet.chain

import org.web3j.crypto.Hash
import org.web3j.utils.Numeric
import java.math.BigInteger

/** CoW Protocol limit orders. Domain, fields and addresses: docs.cow.fi. The wallet builds every signed byte itself. */
object Cow {
    const val SETTLEMENT = "0x9008D19f58AAbD9eD0D60971565AA8510560ab41"
    const val RELAYER = "0xC92E8bdf79f0507f65a392b0ab4667716BFE0110"
    fun api(chain: Chain): String? = when (chain) {
        Chain.ETH -> "https://api.cow.fi/mainnet/api/v1"
        Chain.ARB -> "https://api.cow.fi/arbitrum_one/api/v1"
        else -> null
    }
    const val APP_DATA = "{}"

    class Order(val sellToken: String, val buyToken: String, val receiver: String, val sellAmount: BigInteger,
                val buyAmount: BigInteger, val validTo: Long, val buy: Boolean) {
        val kind get() = if (buy) "buy" else "sell"
    }

    private fun hash(s: String): ByteArray = Hash.sha3(s.toByteArray())
    private fun word(v: BigInteger): ByteArray = Numeric.toBytesPadded(v, 32)
    private fun word(address: String): ByteArray = word(Numeric.toBigInt(address))

    fun domainSeparator(chainId: Long): ByteArray = Hash.sha3(
        hash("EIP712Domain(string name,string version,uint256 chainId,address verifyingContract)") +
            hash("Gnosis Protocol") + hash("v2") + word(BigInteger.valueOf(chainId)) + word(SETTLEMENT))

    private fun typed(chainId: Long, structHash: ByteArray) = Hash.sha3(byteArrayOf(0x19, 0x01) + domainSeparator(chainId) + structHash)

    fun digest(chainId: Long, o: Order): ByteArray = typed(chainId, Hash.sha3(
        hash("Order(address sellToken,address buyToken,address receiver,uint256 sellAmount,uint256 buyAmount,uint32 validTo," +
            "bytes32 appData,uint256 feeAmount,string kind,bool partiallyFillable,string sellTokenBalance,string buyTokenBalance)") +
            word(o.sellToken) + word(o.buyToken) + word(o.receiver) + word(o.sellAmount) + word(o.buyAmount) +
            word(BigInteger.valueOf(o.validTo)) + hash(APP_DATA) + word(BigInteger.ZERO) + hash(o.kind) + word(BigInteger.ZERO) +
            hash("erc20") + hash("erc20")))

    /** Order id: digest, owner, expiry. */
    fun uid(digest: ByteArray, owner: String, validTo: Long): String =
        Numeric.toHexString(digest) + Numeric.cleanHexPrefix(owner).lowercase() + "%08x".format(validTo)

    fun cancelDigest(chainId: Long, uid: String): ByteArray = typed(chainId,
        Hash.sha3(hash("OrderCancellations(bytes[] orderUids)") + Hash.sha3(Hash.sha3(Numeric.hexStringToByteArray(uid)))))
}
