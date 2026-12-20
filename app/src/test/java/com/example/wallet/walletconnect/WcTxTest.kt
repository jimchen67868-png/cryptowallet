package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.web3j.crypto.Credentials
import org.web3j.crypto.Sign
import java.math.BigInteger

class WcTxTest {
    private val user = "0xa3a0fccdf214159ce35d4a0066bb32fe10733d67"
    private val other = "0x8e11a4f1033606401a47b786574288597ae82541"
    private val token = "0xae7ab96520DE3A18E5e111B5EaAb095312D7fE84"

    private fun tx(vararg fields: Pair<String, String>): String =
        "[{" + fields.joinToString(",") { "\"${it.first}\":\"${it.second}\"" } + "}]"

    private fun refused(d: WcTx.Decoded): String = (d as? WcTx.Decoded.Refused)?.reason ?: fail("expected a refusal, got $d").let { "" }

    // ---- eth_sendTransaction ----

    @Test fun plainCoinTransferIsDecoded() {
        val d = WcTx.decodeSendTransaction(tx("from" to user, "to" to other, "value" to "0xde0b6b3a7640000"), user, 1)
        d as WcTx.Decoded.Native
        assertEquals(other, d.to)
        assertEquals(BigInteger("1000000000000000000"), d.valueWei)
    }

    @Test fun decimalValueAndDataFieldVariants() {
        val a = WcTx.decodeSendTransaction(tx("from" to user.uppercase().replace("0X", "0x"), "to" to other, "value" to "1000", "data" to "0x"), user, 1)
        assertEquals(BigInteger.valueOf(1000), (a as WcTx.Decoded.Native).valueWei)
        val b = WcTx.decodeSendTransaction(tx("from" to user, "to" to other, "value" to "0x1", "input" to ""), user, 1)
        assertEquals(BigInteger.ONE, (b as WcTx.Decoded.Native).valueWei)
    }

    @Test fun erc20TransferIsDecodedFromCallData() {
        val data = "0xa9059cbb" + "0".repeat(24) + other.removePrefix("0x") + "0".repeat(48) + "0de0b6b3a7640000"
        val d = WcTx.decodeSendTransaction(tx("from" to user, "to" to token, "data" to data, "value" to "0x0"), user, 1)
        d as WcTx.Decoded.Erc20Transfer
        assertEquals(token, d.token)
        assertEquals(other, d.to)
        assertEquals(BigInteger("1000000000000000000"), d.amount)
    }

    @Test fun approvalsAndContractCallsAreRefusedWithAReason() {
        val approve = "0x095ea7b3" + "0".repeat(24) + other.removePrefix("0x") + "f".repeat(64)
        assertTrue(refused(WcTx.decodeSendTransaction(tx("from" to user, "to" to token, "data" to approve), user, 1)).contains("approval"))
        val setAll = "0xa22cb465" + "0".repeat(24) + other.removePrefix("0x") + "0".repeat(63) + "1"
        assertTrue(refused(WcTx.decodeSendTransaction(tx("from" to user, "to" to token, "data" to setAll), user, 1)).contains("NFTs"))
        val permit = "0xd505accf" + "0".repeat(448)
        assertTrue(refused(WcTx.decodeSendTransaction(tx("from" to user, "to" to token, "data" to permit), user, 1)).contains("permit"))
        val swap = "0x38ed1739" + "0".repeat(320)
        assertTrue(refused(WcTx.decodeSendTransaction(tx("from" to user, "to" to token, "data" to swap), user, 1)).contains("0x38ed1739"))
    }

    @Test fun malformedOrDangerousTransactionsAreRefused() {
        val good = "0xa9059cbb" + "0".repeat(24) + other.removePrefix("0x") + "0".repeat(48) + "0de0b6b3a7640000"
        val cases = listOf(
            tx("from" to other, "to" to token, "value" to "0x1"),                                           // not from the user
            tx("to" to other, "value" to "0x1"),                                                          // no from
            tx("from" to user, "value" to "0x1"),                                                         // no recipient: contract creation
            tx("from" to user, "to" to "0x1234", "value" to "0x1"),                                       // bad recipient
            tx("from" to user, "to" to other),                                                            // nothing to send
            tx("from" to user, "to" to other, "value" to "0xzz"),                                         // unreadable amount
            tx("from" to user, "to" to token, "data" to good, "value" to "0x1"),                          // token transfer that also carries coins
            tx("from" to user, "to" to token, "data" to good + "00"),                                     // trailing bytes
            tx("from" to user, "to" to token, "data" to good.dropLast(2)),                                // truncated
            tx("from" to user, "to" to token, "data" to "0xa9059cbb" + "1".repeat(24) + other.removePrefix("0x") + "0".repeat(48) + "0de0b6b3a7640000"), // dirty address word
            tx("from" to user, "to" to token, "data" to "0xa9059cbb" + "0".repeat(24) + "0".repeat(40) + "0".repeat(48) + "0de0b6b3a7640000"),         // burn address
            tx("from" to user, "to" to token, "data" to "0xa9059cbb" + "0".repeat(24) + other.removePrefix("0x") + "0".repeat(64)),                      // zero amount
            tx("from" to user, "to" to other, "value" to "0x1", "chainId" to "0x89"),                     // other network than the request (1)
            tx("from" to user, "to" to other, "value" to "0x1", "data" to "0x12"),                        // too short for a call
            tx("from" to user, "to" to other, "value" to "0x1", "data" to "0xabc"),                       // odd hex
            tx("from" to user, "to" to other, "value" to "0x1", "data" to "0x", "input" to "0x1234abcd"), // two different data fields
            tx("from" to user, "to" to "0x0000000000000000000000000000000000000000", "value" to "0x1"),   // burn
            "[{\"from\":\"$user\",\"to\":\"$other\",\"value\":\"0x1\",\"authorizationList\":[]}]",         // EIP-7702
            "not json", "[]", "{}"
        )
        for (c in cases) {
            val d = WcTx.decodeSendTransaction(c, user, 1)
            assertTrue("accepted: $c", d is WcTx.Decoded.Refused)
        }
    }

    @Test fun matchingChainIdInTheTransactionIsAccepted() {
        val d = WcTx.decodeSendTransaction(tx("from" to user, "to" to other, "value" to "0x1", "chainId" to "0x1"), user, 1)
        assertTrue(d is WcTx.Decoded.Native)
    }

    @Test fun gasAndNonceFieldsAreIgnoredNotTrusted() {
        val d = WcTx.decodeSendTransaction(tx("from" to user, "to" to other, "value" to "0x1", "gas" to "0xffffff", "gasPrice" to "0xffffffffff", "nonce" to "0x99"), user, 1)
        assertTrue(d is WcTx.Decoded.Native)
    }

    // ---- personal_sign ----

    private fun hex(s: String) = "0x" + s.toByteArray().joinToString("") { "%02x".format(it) }

    @Test fun hexTextMessageIsDecoded() {
        val d = WcTx.decodePersonalSign("[\"${hex("Sign in to Example\nNonce: 42")}\",\"$user\"]", user)
        d as WcTx.SignDecoded.Text
        assertEquals("Sign in to Example\nNonce: 42", d.text)
    }

    @Test fun plainTextAndSwappedParameterOrder() {
        val a = WcTx.decodePersonalSign("[\"hello\",\"$user\"]", user) as WcTx.SignDecoded.Text
        assertEquals("hello", a.text)
        val b = WcTx.decodePersonalSign("[\"$user\",\"${hex("hello")}\"]", user) as WcTx.SignDecoded.Text
        assertEquals("hello", b.text)
    }

    @Test fun binaryOrOtherPeoplesMessagesAreRefused() {
        val digest = "0x" + "ab".repeat(32)
        assertTrue(WcTx.decodePersonalSign("[\"$digest\",\"$user\"]", user) is WcTx.SignDecoded.Refused)           // looks like a hash
        assertTrue(WcTx.decodePersonalSign("[\"${hex("hi")}\",\"$other\"]", user) is WcTx.SignDecoded.Refused)      // another address
        assertTrue(WcTx.decodePersonalSign("[\"0x\",\"$user\"]", user) is WcTx.SignDecoded.Refused)                 // empty
        assertTrue(WcTx.decodePersonalSign("[\"${hex("a\u0000b")}\",\"$user\"]", user) is WcTx.SignDecoded.Refused) // control character
        assertTrue(WcTx.decodePersonalSign("[\"${hex("x".repeat(WcTx.MAX_MESSAGE_BYTES + 1))}\",\"$user\"]", user) is WcTx.SignDecoded.Refused)
        assertTrue(WcTx.decodePersonalSign("[\"only one\"]", user) is WcTx.SignDecoded.Refused)
        assertTrue(WcTx.decodePersonalSign("nope", user) is WcTx.SignDecoded.Refused)
    }

    // ---- signing ----

    @Test fun personalSignRecoversTheSigner() {
        val creds = Credentials.create("4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318")
        val msg = "Hello wallet".toByteArray()
        val sig = WcSign.personalSign(creds.ecKeyPair, msg)
        assertEquals(2 + 130, sig.length)
        assertTrue(sig.endsWith("1b") || sig.endsWith("1c"))
        val bytes = org.web3j.utils.Numeric.hexStringToByteArray(sig)
        val data = Sign.SignatureData(byteArrayOf(bytes[64]), bytes.copyOfRange(0, 32), bytes.copyOfRange(32, 64))
        val pub = Sign.signedPrefixedMessageToKey(msg, data)
        assertEquals(creds.address.lowercase(), "0x" + org.web3j.crypto.Keys.getAddress(pub))
    }

    @Test fun quantitiesParse() {
        assertEquals(BigInteger.ZERO, WcTx.parseQuantity(""))
        assertEquals(BigInteger.ZERO, WcTx.parseQuantity("0x"))
        assertEquals(BigInteger.valueOf(255), WcTx.parseQuantity("0xff"))
        assertEquals(BigInteger.valueOf(42), WcTx.parseQuantity("42"))
        assertNull(WcTx.parseQuantity("4x2"))
        assertNull(WcTx.parseQuantity("-1"))
    }
}
