package com.example.wallet.walletconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The transactions below were serialized by an independent Python encoder (legacy and v0 Solana messages, compact lengths, the system, compute-budget, memo and
 * token programs), not by the wallet's own builder. The user is the address the test keys were made for.
 */
class WcSolanaTest {
    private val user = "2GaN26Fy8bdKETdkU9e4R2qrF4cGFHiY8oRBp2mALjqH"
    private val other = "7tark5iZaRrMfGKtKy1aqpGuRgoxbE6ec7Z5Qa4Jc5xr"
    private val third = "CyVjkzsVENyJFj8QSUdaK6CP4kRDFVQuA5NS48m7Erzr"

    private val transfer = "AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXXwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAOVv3J/mqxegJEVkQc/z5yCb0KIBBMcoIm+ujhpQhdJoBAgIAAQwCAAAAQEIPAAAAAAA="
    private val full = "AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAMFEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXXwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAwZGb+UhFzL/7K26csOb57yM5bvF9xJrLEObOkAAAAAFSlNamSkhBk0k6HFg2jh8fDW13bySu4HkH6hAQQVEjTlb9yf5qsXoCRFZEHP8+cgm9CiAQTHKCJvro4aUIXSaBAMABQJQwwAAAwAJA+gDAAAAAAAABAAKaGVsbG8gbWVtbwICAAEMAgAAAKAlJgAAAAAA"
    private val two = "AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEEEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXX7HpkyRQW9MtoOH4Xc9eGaCdsEgeihX2LEHrMgMEqOknAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA5W/cn+arF6AkRWRBz/PnIJvQogEExygib66OGlCF0mgIDAgABDAIAAAAKAAAAAAAAAAMCAAIMAgAAABQAAAAAAAAA"
    private val v0 = "AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAQABAxLZHz4PVg2Yp1ShUJmyXbzn3YcQvG6ilzJ6todUsF6gZl0GmNvI+5Wvwlw6TZzygNh6WFt5mSQ8pgCP0DJYl18AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADlb9yf5qsXoCRFZEHP8+cgm9CiAQTHKCJvro4aUIXSaAQICAAEMAgAAAAcAAAAAAAAAAA=="

    private fun params(tx: String) = "{\"transaction\":\"$tx\"}"
    private fun decode(tx: String, u: String = user) = WcSolana.decodeTransaction(params(tx), u)
    private fun refused(r: WcSolana.TxDecoded) = (r as? WcSolana.TxDecoded.Refused)?.reason ?: ""
    private fun isRefused(r: WcSolana.TxDecoded) = r is WcSolana.TxDecoded.Refused

    @Test fun aPlainSolTransferIsDecoded() {
        val ok = decode(transfer) as WcSolana.TxDecoded.Ok
        assertEquals(1, ok.transfers.size)
        assertEquals(other, ok.transfers[0].to)
        assertEquals(1_000_000L, ok.transfers[0].lamports)
        assertEquals(5_000L, ok.feeLamports)
        assertEquals(null, ok.memo)
    }

    @Test fun computeBudgetMemoAndTransferTogether() {
        val ok = decode(full) as WcSolana.TxDecoded.Ok
        assertEquals(2_500_000L, ok.transfers.single().lamports)
        assertEquals("hello memo", ok.memo)
        assertEquals(5_000L + 50, ok.feeLamports) // 1000 micro-lamports per unit x 50000 units = 50 lamports
    }

    @Test fun severalTransfersAreListedOneByOne() {
        val ok = decode(two) as WcSolana.TxDecoded.Ok
        assertEquals(listOf(10L, 20L), ok.transfers.map { it.lamports })
        assertEquals(listOf(other, third), ok.transfers.map { it.to })
    }

    @Test fun aV0TransactionWithoutLookupTablesIsFine() {
        assertEquals(7L, (decode(v0) as WcSolana.TxDecoded.Ok).transfers.single().lamports)
    }

    @Test fun theSignerAndFeePayerMustBeTheUser() {
        assertTrue(refused(decode(transfer, u = other)).contains("fee payer"))
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDZl0GmNvI+5Wvwlw6TZzygNh6WFt5mSQ8pgCP0DJYl18S2R8+D1YNmKdUoVCZsl28592HELxuopcyeraHVLBeoAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAOVv3J/mqxegJEVkQc/z5yCb0KIBBMcoIm+ujhpQhdJoBAgIAAQwCAAAAAQAAAAAAAAA=")).contains("fee payer"))
        assertTrue(refused(decode("AgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgABAxLZHz4PVg2Yp1ShUJmyXbzn3YcQvG6ilzJ6todUsF6gZl0GmNvI+5Wvwlw6TZzygNh6WFt5mSQ8pgCP0DJYl18AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADlb9yf5qsXoCRFZEHP8+cgm9CiAQTHKCJvro4aUIXSaAQICAAEMAgAAAAEAAAAAAAAA")).contains("signatures from other accounts"))
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXXwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAOVv3J/mqxegJEVkQc/z5yCb0KIBBMcoIm+ujhpQhdJoBAgIBAAwCAAAAAQAAAAAAAAA=")).contains("does not come from your address"))
    }

    @Test fun otherProgramsAndInstructionsAreRefusedWithAReason() {
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEEEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXX7HpkyRQW9MtoOH4Xc9eGaCdsEgeihX2LEHrMgMEqOknBt324ddloZPZy+FGzut5rBy0he1fWzeROoz1hX7/AKk5W/cn+arF6AkRWRBz/PnIJvQogEExygib66OGlCF0mgEDAwECAAkDBQAAAAAAAAA=")).contains("token instruction"))
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAALHpkyRQW9MtoOH4Xc9eGaCdsEgeihX2LEHrMgMEqOknOVv3J/mqxegJEVkQc/z5yCb0KIBBMcoIm+ujhpQhdJoBAQEAJAEAAACx6ZMkUFvTLaDh+F3PXhmgnbBIHooV9ixB6zIDBKjpJw==")).contains("system-program instruction (type 1)"))
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXX7HpkyRQW9MtoOH4Xc9eGaCdsEgeihX2LEHrMgMEqOknOVv3J/mqxegJEVkQc/z5yCb0KIBBMcoIm+ujhpQhdJoBAgIAAQIBAg==")).contains(third))
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAQABAxLZHz4PVg2Yp1ShUJmyXbzn3YcQvG6ilzJ6todUsF6gZl0GmNvI+5Wvwlw6TZzygNh6WFt5mSQ8pgCP0DJYl18AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADlb9yf5qsXoCRFZEHP8+cgm9CiAQTHKCJvro4aUIXSaAQICAAEMAgAAAAEAAAAAAAAAAbHpkyRQW9MtoOH4Xc9eGaCdsEgeihX2LEHrMgMEqOknAQABAQ==")).contains("lookup tables"))
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAIEEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXXwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABUpTWpkpIQZNJOhxYNo4fHw1td28kruB5B+oQEEFRI05W/cn+arF6AkRWRBz/PnIJvQogEExygib66OGlCF0mgIDAQECaGkCAgABDAIAAAABAAAAAAAAAA==")).contains("another account to sign"))
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAIDEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAVKU1qZKSEGTSTocWDaOHx8NbXdvJK7geQfqEBBBUSNOVv3J/mqxegJEVkQc/z5yCb0KIBBMcoIm+ujhpQhdJoCAgAD//4AAQIAAAwCAAAAAQAAAAAAAAA=")).contains("not readable text"))
    }

    @Test fun aHugePriorityFeeIsRefused() {
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAIEEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXXwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAwZGb+UhFzL/7K26csOb57yM5bvF9xJrLEObOkAAAAA5W/cn+arF6AkRWRBz/PnIJvQogEExygib66OGlCF0mgMDAAUCQEIPAAMACQMAEKXU6AAAAAICAAEMAgAAAAEAAAAAAAAA")).contains("priority fee"))
    }

    @Test fun malformedRequestsAreRefused() {
        assertTrue(refused(decode("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAEDEtkfPg9WDZinVKFQmbJdvOfdhxC8bqKXMnq2h1SwXqBmXQaY28j7la/CXDpNnPKA2HpYW3mZJDymAI/QMliXXwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAOVv3J/mqxegJEVkQc/z5yCb0KIBBMcoIm+ujhpQhdJoBAgIAAQwCAAAAQEIPAAAAAAAA")).contains("not readable"))
        assertTrue(isRefused(WcSolana.decodeTransaction("{\"transaction\":\"!!!\"}", user)))
        assertTrue(refused(WcSolana.decodeTransaction("{\"feePayer\":\"$user\",\"instructions\":[]}", user)).contains("old instruction-list format"))
        assertTrue(isRefused(WcSolana.decodeTransaction("nope", user)))
        assertTrue(isRefused(WcSolana.decodeTransaction("{\"transaction\":\"\"}", user)))
        assertTrue(isRefused(WcSolana.decodeTransaction("{\"transaction\":\"AQ==\"}", user)))
    }

    @Test fun theParametersMayBeWrappedInAnArray() {
        val ok = WcSolana.decodeTransaction("[{\"transaction\":\"$transfer\"}]", user)
        assertTrue(ok is WcSolana.TxDecoded.Ok)
    }

    // ---- messages ----

    @Test fun aReadableMessageIsDecoded() {
        val d = WcSolana.decodeSignMessage("{\"message\":\"rm1pQJM4mS4DFwrP5SmT7Gg6YjivmMRkxuqrsT\",\"pubkey\":\"$user\"}", user) as WcTx.SignDecoded.Text
        assertEquals("Sign in to Example\nNonce: 42", d.text)
    }

    @Test fun messagesThatCouldBeTransactionBytesAreRefused() {
        // a legacy message starts with a header byte (1) and a v0 message with 0x80: neither is readable text
        assertTrue(WcSolana.decodeSignMessage("{\"message\":\"6nfaVS8uAtJ5hmYi5JC5E5nFjnfYjt7BSLmEY1p8onR91pT\",\"pubkey\":\"$user\"}", user) is WcTx.SignDecoded.Refused)
        assertTrue(WcSolana.decodeSignMessage("{\"message\":\"yNguPbR9UWjo5wA4Mi3xVTge67Ze5z8heEZR7BXqpL46T8Etf\",\"pubkey\":\"$user\"}", user) is WcTx.SignDecoded.Refused)
    }

    @Test fun messageForAnotherKeyOrBadEncodingIsRefused() {
        assertTrue(WcSolana.decodeSignMessage("{\"message\":\"rm1pQJM4mS4DFwrP5SmT7Gg6YjivmMRkxuqrsT\",\"pubkey\":\"$other\"}", user) is WcTx.SignDecoded.Refused)
        assertTrue(WcSolana.decodeSignMessage("{\"message\":\"0OIl\",\"pubkey\":\"$user\"}", user) is WcTx.SignDecoded.Refused)   // not base58 characters
        assertTrue(WcSolana.decodeSignMessage("{\"pubkey\":\"$user\"}", user) is WcTx.SignDecoded.Refused)
        assertTrue(WcSolana.decodeSignMessage("nope", user) is WcTx.SignDecoded.Refused)
    }

    @Test fun policyConstants() {
        assertEquals("solana:5eykt4UsFv8P8NJdTREpY1vzqKqZKvdp", WcPolicy.solanaChain(false))
        assertEquals("solana:EtWTRABZaYq6iMfeYKouRu166VU2xqa1", WcPolicy.solanaChain(true))
        assertEquals("solana:5eykt4UsFv8P8NJdTREpY1vzqKqZKvdp:$user", WcPolicy.solanaAccount(WcPolicy.SOLANA_MAINNET, user))
        assertTrue(WcPolicy.isQueuedMethod("solana_signMessage") && WcPolicy.isQueuedMethod("solana_signAndSendTransaction") && WcPolicy.isQueuedMethod("eth_sendTransaction"))
        assertTrue(!WcPolicy.isQueuedMethod("solana_signAllTransactions") && !WcPolicy.isQueuedMethod("eth_signTypedData_v4"))
    }
}
