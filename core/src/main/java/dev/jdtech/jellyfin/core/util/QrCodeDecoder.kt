package dev.jdtech.jellyfin.core.util

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import timber.log.Timber

/**
 * Pure Kotlin/Java QR code decoder backed by ZXing.
 *
 * Provides an offline, zero-external-dependency scanning engine for CameraX frames without
 * requiring Google Play Services or ML Kit Dynamite modules.
 *
 * QR codes are rotation-invariant in ZXing, so the decoder scans the compacted Y-plane directly
 * across full-frame and center-cropped regions (which dramatically improves detection when
 * scanning a bright phone screen inside a dim room) before falling back to explicit sensor
 * rotation if needed.
 */
object QrCodeDecoder {
    private val qrReader = QRCodeReader()
    private val hints =
        mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8",
        )

    /**
     * Attempts to decode a QR code from raw YUV (Y-plane) luminance bytes.
     *
     * @param yData The luminance byte array (from YUV_420_888 plane 0).
     * @param width Frame width in pixels.
     * @param height Frame height in pixels.
     * @param rowStride Row stride of the Y plane (in bytes).
     * @param rotationDegrees Sensor rotation degrees (0, 90, 180, 270).
     * @return Decoded text content or null if no valid QR code was detected.
     */
    @Synchronized
    fun decodeYuv(
        yData: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int = width,
        rotationDegrees: Int = 0,
    ): String? {
        if (yData.isEmpty() || width <= 0 || height <= 0) return null

        val compact = if (rowStride == width && yData.size >= width * height) {
            yData
        } else {
            compactYuv(yData, width, height, rowStride)
        }

        // Fast path: QR finder patterns are rotation-invariant. Try center crops first (matches
        // viewfinder aim and avoids dark-room binarizer washout), then full frame.
        decodeMultiCrop(compact, width, height)?.let { return it }

        // Only run CPU byte rotation fallback on small frames (e.g. unit tests / low-res sensors);
        // on 1080p live camera frames, rotating 2MB on CPU drops too many live frames while QR
        // finder detection is already rotation-invariant.
        if (width * height > 360 * 360) return null
        val (rotatedData, finalWidth, finalHeight) =
            when (rotationDegrees) {
                90 -> Triple(rotateYuv90(yData, width, height, rowStride), height, width)
                180 -> Triple(rotateYuv180(yData, width, height, rowStride), width, height)
                270 -> Triple(rotateYuv270(yData, width, height, rowStride), height, width)
                else -> return null
            }
        return decodeMultiCrop(rotatedData, finalWidth, finalHeight)
    }

    private fun decodeMultiCrop(
        compactData: ByteArray,
        width: Int,
        height: Int,
    ): String? {
        // 1. Center 65% crop first (fastest & highest hit rate for aimed phone-screen QRs)
        if (width >= 240 && height >= 240) {
            val cropW = (width * 0.65f).toInt().coerceAtLeast(160)
            val cropH = (height * 0.65f).toInt().coerceAtLeast(160)
            val left = (width - cropW) / 2
            val top = (height - cropH) / 2
            tryDecodeRegion(compactData, width, height, left, top, cropW, cropH)?.let { return it }
        }

        // 2. Full frame
        tryDecodeRegion(compactData, width, height, 0, 0, width, height)?.let { return it }

        // 3. Tighter center 45% crop (helps when QR is smaller in a 1080p frame)
        if (width >= 480 && height >= 480) {
            val cropW = (width * 0.45f).toInt().coerceAtLeast(180)
            val cropH = (height * 0.45f).toInt().coerceAtLeast(180)
            val left = (width - cropW) / 2
            val top = (height - cropH) / 2
            tryDecodeRegion(compactData, width, height, left, top, cropW, cropH)?.let { return it }
        }

        return null
    }

    private fun tryDecodeRegion(
        data: ByteArray,
        dataWidth: Int,
        dataHeight: Int,
        left: Int,
        top: Int,
        cropWidth: Int,
        cropHeight: Int,
    ): String? {
        val source = try {
            PlanarYUVLuminanceSource(
                data,
                dataWidth,
                dataHeight,
                left,
                top,
                cropWidth,
                cropHeight,
                false,
            )
        } catch (e: Exception) {
            Timber.w(e, "QR: Failed to construct PlanarYUVLuminanceSource")
            return null
        }

        decodeSource(source)?.let { return it }
        return null
    }

    private fun decodeSource(source: LuminanceSource): String? {
        // Primary: HybridBinarizer (best for sharp, modern high-res frames)
        try {
            return qrReader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (_: NotFoundException) {
            // Expected when no QR is present in region
        } catch (e: Exception) {
            Timber.v(e, "QR: HybridBinarizer decode failed")
        } finally {
            qrReader.reset()
        }

        // Fallback: GlobalHistogramBinarizer (better for low contrast or backlit phone screens)
        try {
            return qrReader.decode(BinaryBitmap(GlobalHistogramBinarizer(source)), hints).text
        } catch (_: NotFoundException) {
            // Expected when no QR is present in region
        } catch (e: Exception) {
            Timber.v(e, "QR: GlobalHistogramBinarizer decode failed")
        } finally {
            qrReader.reset()
        }

        return null
    }

    private fun compactYuv(data: ByteArray, width: Int, height: Int, rowStride: Int): ByteArray {
        val output = ByteArray(width * height)
        val copyLength = minOf(width, rowStride)
        for (y in 0 until height) {
            val srcOffset = y * rowStride
            if (srcOffset + copyLength <= data.size) {
                System.arraycopy(data, srcOffset, output, y * width, copyLength)
            }
        }
        return output
    }

    private fun rotateYuv90(data: ByteArray, width: Int, height: Int, rowStride: Int): ByteArray {
        val output = ByteArray(width * height)
        for (y in 0 until height) {
            val srcRow = y * rowStride
            for (x in 0 until width) {
                if (srcRow + x < data.size) {
                    output[x * height + (height - 1 - y)] = data[srcRow + x]
                }
            }
        }
        return output
    }

    private fun rotateYuv180(data: ByteArray, width: Int, height: Int, rowStride: Int): ByteArray {
        val output = ByteArray(width * height)
        for (y in 0 until height) {
            val srcRow = y * rowStride
            val dstRow = (height - 1 - y) * width
            for (x in 0 until width) {
                if (srcRow + x < data.size) {
                    output[dstRow + (width - 1 - x)] = data[srcRow + x]
                }
            }
        }
        return output
    }

    private fun rotateYuv270(data: ByteArray, width: Int, height: Int, rowStride: Int): ByteArray {
        val output = ByteArray(width * height)
        for (y in 0 until height) {
            val srcRow = y * rowStride
            for (x in 0 until width) {
                if (srcRow + x < data.size) {
                    output[(width - 1 - x) * height + y] = data[srcRow + x]
                }
            }
        }
        return output
    }
}
