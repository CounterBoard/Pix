package app.pix.model

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect

data class PixelArt(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int
)

object PixelArtProcessor {
    /**
     * Converts an image to a fixed pixel grid. Only targetWidth is user-editable;
     * targetHeight is calculated from the source aspect ratio.
     */
    fun convert(source: Bitmap, targetWidth: Int): PixelArt {
        require(targetWidth in 1..512) { "Width must be between 1 and 512 pixels" }
        val ratio = source.height.toDouble() / source.width.toDouble()
        val targetHeight = (targetWidth * ratio).toInt().coerceAtLeast(1)
        require(targetHeight <= 512) { "Calculated height exceeds 512 pixels" }

        val tiny = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(tiny)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG.not()).apply {
            isAntiAlias = false
            isFilterBitmap = false
            isDither = false
        }
        canvas.drawBitmap(
            source,
            null,
            Rect(0, 0, targetWidth, targetHeight),
            paint
        )

        val pixels = IntArray(targetWidth * targetHeight)
        tiny.getPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
        for (i in pixels.indices) pixels[i] = PixelPalette.nearest(pixels[i]).color
        tiny.setPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)

        return PixelArt(tiny, targetWidth, targetHeight)
    }
}
