package com.waveshare.app.pairing

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.math.max

/**
 * Draws a pairing link as a plain black-on-white QR bitmap with a real white quiet zone.
 *
 * The bitmap paints its own white background and 4-module quiet zone (not transparent), so
 * it scans just as well from the app's dark theme as from the light one — a QR pasted onto a
 * dark card without its quiet zone is one of the usual reasons scanners fail.
 */
object QrCodeBitmap {

    /** Quiet zone width in modules (the QR spec's minimum is 4). */
    const val QUIET_ZONE_MODULES = 4

    /**
     * Encodes [text] to a square ARGB_8888 bitmap about [targetSizePx] wide, snapped to whole
     * pixels per module so every module is crisp. Returns null for empty text or on failure.
     */
    fun encode(
        text: String,
        targetSizePx: Int = 720,
        errorCorrection: ErrorCorrectionLevel = ErrorCorrectionLevel.M
    ): Bitmap? {
        if (text.isEmpty()) return null
        return runCatching {
            val hints = HashMap<EncodeHintType, Any>().apply {
                put(EncodeHintType.CHARACTER_SET, "UTF-8")
                put(EncodeHintType.ERROR_CORRECTION, errorCorrection)
                // Ask zxing for the bare module matrix (no scaling); we add the quiet zone ourselves.
                put(EncodeHintType.MARGIN, 0)
            }
            // width/height 0 + MARGIN 0 → a BitMatrix of one pixel per module.
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
            val modules = matrix.width
            if (modules <= 0 || matrix.height != modules) return null

            val totalModules = modules + QUIET_ZONE_MODULES * 2
            val modulePx = max(1, targetSizePx / totalModules)
            val size = totalModules * modulePx
            val pixels = IntArray(size * size) { Color.WHITE }
            val black = Color.BLACK
            for (my in 0 until modules) {
                val top = (my + QUIET_ZONE_MODULES) * modulePx
                for (mx in 0 until modules) {
                    if (!matrix.get(mx, my)) continue
                    val left = (mx + QUIET_ZONE_MODULES) * modulePx
                    for (y in top until top + modulePx) {
                        val rowOffset = y * size
                        for (x in left until left + modulePx) {
                            pixels[rowOffset + x] = black
                        }
                    }
                }
            }
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, size, 0, 0, size, size)
            }
        }.getOrNull()
    }
}
