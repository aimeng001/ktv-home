package com.homektv.tv.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory

internal enum class ArtworkProfile(
    val maxDimension: Int,
    val maxPixels: Long,
    val preferredConfig: Bitmap.Config = Bitmap.Config.ARGB_8888,
) {
    COVER(maxDimension = 1_024, maxPixels = 4L * 1024L * 1024L, preferredConfig = Bitmap.Config.RGB_565),
    LOGO(maxDimension = 1_024, maxPixels = 4L * 1024L * 1024L),
    QR(maxDimension = 1_080, maxPixels = 4L * 1024L * 1024L),
    AVATAR(maxDimension = 256, maxPixels = 256L * 256L, preferredConfig = Bitmap.Config.RGB_565),
    PLAYLIST(maxDimension = 320, maxPixels = 1_000_000L, preferredConfig = Bitmap.Config.RGB_565),
}

/** Single bounded entry point for all server-provided artwork. */
internal object ArtworkDecoder {
    fun decode(
        bytes: ByteArray,
        profile: ArtworkProfile,
        decodeByteArray: (ByteArray, Int, Int, BitmapFactory.Options?) -> Bitmap? =
            { value, offset, length, options -> BitmapFactory.decodeByteArray(value, offset, length, options) },
    ): Bitmap? {
        val decoded = BitmapSafety.decode(
            bytes = bytes,
            maxDimension = profile.maxDimension,
            maxPixels = profile.maxPixels,
            preferredConfig = profile.preferredConfig,
            decodeByteArray = decodeByteArray,
        ) ?: return null
        if (profile != ArtworkProfile.AVATAR) {
            return decoded
        }
        return cropAvatarTopBiasedSquare(decoded)
    }

    internal fun avatarSquareCropRect(width: Int, height: Int): IntArray? {
        if (width <= 0 || height <= 0 || width == height) {
            return null
        }
        val side = minOf(width, height)
        val x = if (width > height) (width - side) / 2 else 0
        val y = if (height > width) ((height - side) * 0.18f).toInt().coerceIn(0, height - side) else 0
        return intArrayOf(x, y, side, side)
    }

    private fun cropAvatarTopBiasedSquare(bitmap: Bitmap): Bitmap {
        val rect = avatarSquareCropRect(bitmap.width, bitmap.height) ?: return bitmap
        val cropped = Bitmap.createBitmap(bitmap, rect[0], rect[1], rect[2], rect[3])
        if (cropped != bitmap) {
            bitmap.recycle()
        }
        return cropped
    }
}
