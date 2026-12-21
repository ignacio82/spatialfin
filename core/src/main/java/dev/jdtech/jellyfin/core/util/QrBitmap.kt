package dev.jdtech.jellyfin.core.util

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Shared QR encoder across `:setup`, `:modes:music`, `:shell:tv`, `:player:beam`, and `:app:unified`.
 * Returns null on failure.
 */
@Composable
fun rememberQrBitmap(
    content: String,
    size: Int = 720,
    backgroundColor: Int = AndroidColor.WHITE,
    margin: Int = 1,
    errorCorrection: ErrorCorrectionLevel = ErrorCorrectionLevel.M,
): ImageBitmap? =
    remember(content, size, backgroundColor, margin, errorCorrection) {
        generateQrBitmap(content, size, backgroundColor, margin, errorCorrection)?.asImageBitmap()
    }

fun generateQrBitmap(
    content: String,
    size: Int = 720,
    backgroundColor: Int = AndroidColor.WHITE,
    margin: Int = 1,
    errorCorrection: ErrorCorrectionLevel = ErrorCorrectionLevel.M,
): Bitmap? =
    runCatching {
        MultiFormatWriter()
            .encode(
                content,
                BarcodeFormat.QR_CODE,
                size,
                size,
                mapOf(
                    EncodeHintType.MARGIN to margin,
                    EncodeHintType.ERROR_CORRECTION to errorCorrection,
                ),
            )
            .toBitmap(backgroundColor)
    }.getOrNull()

private fun BitMatrix.toBitmap(backgroundColor: Int): Bitmap {
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        val offset = y * width
        for (x in 0 until width) {
            pixels[offset + x] = if (get(x, y)) AndroidColor.BLACK else backgroundColor
        }
    }
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, width, 0, 0, width, height)
    }
}
