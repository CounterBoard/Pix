package app.pix.model

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PixelArt keeps the original-resolution bitmap for the transparent overlay.
 * The selected grid dimensions describe game-cell correspondence only; they
 * are never used to downscale or quantize the displayed source image.
 */
data class PixelArt(
    val bitmap: Bitmap,
    val gridWidth: Int,
    val gridHeight: Int
) {
    fun targetPaletteHex(cellX: Int, cellY: Int): String {
        require(cellX in 0 until gridWidth && cellY in 0 until gridHeight)
        return PixelArtProcessor.averageCellColor(bitmap, gridWidth, gridHeight, cellX, cellY)
    }
}

object PixelArtProcessor {
    /**
     * User edits gridWidth; gridHeight is derived from the source aspect ratio.
     * The bitmap returned is the full original image, not a pixelated thumbnail.
     */
    fun convert(source: Bitmap, gridWidth: Int): PixelArt {
        require(gridWidth in 1..512) { "Ширина сетки должна быть от 1 до 512 клеток" }
        require(source.width > 0 && source.height > 0) { "Исходное изображение пустое" }

        val ratio = source.height.toDouble() / source.width.toDouble()
        val gridHeight = (gridWidth * ratio).roundToInt().coerceAtLeast(1)
        require(gridHeight <= 512) { "Высота сетки превышает 512 клеток" }
        require(gridWidth.toLong() * gridHeight <= MAX_GRID_CELLS) {
            "Слишком большая сетка"
        }

        return PixelArt(
            bitmap = source,
            gridWidth = gridWidth,
            gridHeight = gridHeight
        )
    }

    /**
     * Computes a representative color for one logical game cell by averaging
     * an evenly-spaced sample of the original-resolution image region. Only
     * this analysis color is quantized to the game's palette; the overlay image
     * remains untouched and high-resolution.
     */
    fun averageCellColor(
        source: Bitmap,
        gridWidth: Int,
        gridHeight: Int,
        cellX: Int,
        cellY: Int
    ): String {
        require(gridWidth > 0 && gridHeight > 0)
        require(cellX in 0 until gridWidth && cellY in 0 until gridHeight)

        val left = (cellX.toLong() * source.width / gridWidth).toInt()
        val right = (((cellX + 1L) * source.width) / gridWidth).toInt().coerceAtMost(source.width)
        val top = (cellY.toLong() * source.height / gridHeight).toInt()
        val bottom = (((cellY + 1L) * source.height) / gridHeight).toInt().coerceAtMost(source.height)

        val cellWidth = max(1, right - left)
        val cellHeight = max(1, bottom - top)
        val sampleStepX = max(1, cellWidth / MAX_SAMPLES_PER_AXIS)
        val sampleStepY = max(1, cellHeight / MAX_SAMPLES_PER_AXIS)

        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0L
        var y = top
        while (y < bottom.coerceAtLeast(top + 1)) {
            var x = left
            while (x < right.coerceAtLeast(left + 1)) {
                val color = source.getPixel(x.coerceIn(0, source.width - 1), y.coerceIn(0, source.height - 1))
                red += Color.red(color)
                green += Color.green(color)
                blue += Color.blue(color)
                count++
                x += sampleStepX
            }
            y += sampleStepY
        }

        val average = Color.rgb(
            (red / count).toInt(),
            (green / count).toInt(),
            (blue / count).toInt()
        )
        return PixelPalette.nearest(average).hex
    }

    private const val MAX_SAMPLES_PER_AXIS = 24
    private const val MAX_GRID_CELLS = 262_144L
}
