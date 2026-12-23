package com.example.wallet.walletconnect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/**
 * Reads a QR code out of a picture (a photo, or a screenshot saved from a page), so a WalletConnect pairing link can be taken from it. It only reads: the
 * text it finds is checked by [WcPolicy.looksLikePairingLink] before anything is done with it, and nothing from the picture is kept.
 */
object WcQr {
    private val HINTS = mapOf<DecodeHintType, Any>(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
    )

    private fun tryDecode(source: LuminanceSource): String? {
        for (make in listOf<(LuminanceSource) -> com.google.zxing.Binarizer>({ HybridBinarizer(it) }, { GlobalHistogramBinarizer(it) })) {
            try { return QRCodeReader().decode(BinaryBitmap(make(source)), HINTS).text } catch (e: ReaderException) { /* try the next way */ }
        }
        return null
    }

    /** Decodes a QR code from ARGB pixels: dark on light, or light on dark. Null if there is none that can be read. */
    fun decodePixels(width: Int, height: Int, pixels: IntArray): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val source = RGBLuminanceSource(width, height, pixels)
        return tryDecode(source) ?: tryDecode(source.invert())
    }

    private fun decodeBitmap(bitmap: Bitmap): String? {
        // a big photo is tried at its own size and then smaller, because a QR code decodes more reliably when its modules are not tiny or blurred
        var size = maxOf(bitmap.width, bitmap.height)
        while (size >= 400) {
            val scale = size.toFloat() / maxOf(bitmap.width, bitmap.height)
            val w = maxOf(1, (bitmap.width * scale).toInt())
            val h = maxOf(1, (bitmap.height * scale).toInt())
            val scaled = if (scale >= 1f) bitmap else Bitmap.createScaledBitmap(bitmap, w, h, true)
            val pixels = IntArray(scaled.width * scaled.height)
            scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
            val text = decodePixels(scaled.width, scaled.height, pixels)
            if (scaled !== bitmap) scaled.recycle()
            if (text != null) return text
            size /= 2
        }
        return null
    }

    /** Decodes the QR code in the picture at [uri] (a content address from the system picture chooser). Null if it cannot be read or has no QR code. */
    fun decodeUri(context: Context, uri: Uri): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2000) sample *= 2 // at most about 2000 pixels on the long side
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        return try { decodeBitmap(bitmap) } finally { bitmap.recycle() }
    }
}
