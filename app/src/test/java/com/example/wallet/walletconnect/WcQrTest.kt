package com.example.wallet.walletconnect

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** QR codes made with zxing's own encoder, drawn into pixels, then read back by [WcQr] the way a picture from the phone would be. */
class WcQrTest {
    private val link = "wc:7f6e504bfad60b485450578e05678ed3e8e8c4751d3c6160be17160d63ec90f9@2?expiryTimestamp=1797990000&relay-protocol=irn&symKey=587d5484ce2a2a6ee3ba1962fdd7e8588e06200c46823bd18fbd67def96ad303"

    /** The code as ARGB pixels, [scale] pixels per module, [dark] and [light] colors. */
    private fun pixels(text: String, scale: Int, dark: Int, light: Int, level: ErrorCorrectionLevel = ErrorCorrectionLevel.M): Triple<Int, Int, IntArray> {
        val modules = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to level, EncodeHintType.MARGIN to 4))
        val w = modules.width * scale
        val h = modules.height * scale
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) px[y * w + x] = if (modules.get(x / scale, y / scale)) dark else light
        return Triple(w, h, px)
    }

    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    @Test fun aPairingCodeIsReadBack() {
        val (w, h, px) = pixels(link, 6, black, white)
        assertEquals(link, WcQr.decodePixels(w, h, px))
    }

    @Test fun smallAndLargePicturesAreRead() {
        for (scale in listOf(3, 4, 10)) {
            val (w, h, px) = pixels(link, scale, black, white)
            assertEquals("scale $scale", link, WcQr.decodePixels(w, h, px))
        }
    }

    @Test fun lightOnDarkCodesAreReadToo() {
        val (w, h, px) = pixels(link, 6, white, black) // white modules on a black background, as in a dark-mode page
        assertEquals(link, WcQr.decodePixels(w, h, px))
    }

    @Test fun lowContrastCodesAreRead() {
        val (w, h, px) = pixels(link, 6, 0xFF3A3A5C.toInt(), 0xFFD8D8E8.toInt())
        assertEquals(link, WcQr.decodePixels(w, h, px))
    }

    @Test fun theLinkIsAcceptedOnlyIfItIsAWalletConnectLink() {
        assertTrue(WcPolicy.looksLikePairingLink(link))
        // an ordinary web address in a QR code reads fine but is not a pairing link, so it is never passed on
        val (w, h, px) = pixels("https://example.com/pay?to=abc", 6, black, white)
        val text = WcQr.decodePixels(w, h, px)
        assertEquals("https://example.com/pay?to=abc", text)
        assertFalse(WcPolicy.looksLikePairingLink(text!!))
    }

    @Test fun picturesWithoutACodeGiveNothing() {
        assertNull(WcQr.decodePixels(200, 200, IntArray(200 * 200) { white }))
        assertNull(WcQr.decodePixels(200, 200, IntArray(200 * 200) { if ((it / 7) % 2 == 0) black else white }))
        assertNull(WcQr.decodePixels(0, 0, IntArray(0)))
        assertNull(WcQr.decodePixels(10, 10, IntArray(5))) // fewer pixels than the size says
    }
}
