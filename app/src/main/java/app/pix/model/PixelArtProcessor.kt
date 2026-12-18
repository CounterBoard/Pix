package app.pix.model

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * PixelArt contains a full-resolution preview whose content is quantized to
 * exactly gridWidth × gridHeight logical pixels. It is enlarged with nearest-
 * neighbour sampling, so every logical pixel becomes a crisp rectangular block.
 */
data class PixelArt(
    val bitmap: Bitmap,
    val gridWidth: Int,
    val gridHeight: Int,
    val drawOrder: IntArray,
    val drawOrderFingerprint: Int
) {
    fun targetPaletteHex(cellX: Int, cellY: Int): String {
        require(cellX in 0 until gridWidth && cellY in 0 until gridHeight)
        return PixelArtProcessor.averageCellColor(bitmap, gridWidth, gridHeight, cellX, cellY)
    }
}

object PixelArtProcessor {
    /**
     * Downsamples the original image to the requested logical grid, maps every
     * grid cell to the nearest supported game color, then enlarges it back to
     * the original dimensions without interpolation. The result retains the
     * original pixel dimensions while visibly showing the requested pixel grid.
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

        val logical = Bitmap.createBitmap(gridWidth, gridHeight, Bitmap.Config.ARGB_8888)
        val paletteHexByCell = Array(gridWidth * gridHeight) { "" }
        try {
            for (row in 0 until gridHeight) {
                for (column in 0 until gridWidth) {
                    val paletteHex = averageSourceCellColor(
                        source, gridWidth, gridHeight, column, row
                    )
                    paletteHexByCell[row * gridWidth + column] = paletteHex
                    logical.setPixel(column, row, Color.parseColor(paletteHex))
                }
            }

            // Filtering=false is essential: bilinear interpolation would create
            // colors outside the 16-color palette and blur cell boundaries.
            val fullResolution = if (
                source.width == gridWidth && source.height == gridHeight
            ) {
                logical.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                Bitmap.createScaledBitmap(logical, source.width, source.height, false)
            }
            // The route is calculated from the quantized grid while the image
            // is being prepared, then saved alongside the bitmap for automation.
            val drawOrder = PixelDrawOrder.create(gridWidth, gridHeight, paletteHexByCell)
            val fingerprint = PixelDrawOrder.fingerprint(gridWidth, gridHeight, paletteHexByCell)
            return PixelArt(fullResolution, gridWidth, gridHeight, drawOrder, fingerprint)
        } finally {
            logical.recycle()
        }
    }

    /**
     * Returns the representative palette color of a logical cell in a bitmap
     * that already has the requested cell dimensions (including the enlarged
     * pixelated bitmap used by the automation service).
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
        return averageSourceCellColor(source, gridWidth, gridHeight, cellX, cellY)
    }

    private fun averageSourceCellColor(
        source: Bitmap,
        gridWidth: Int,
        gridHeight: Int,
        cellX: Int,
        cellY: Int
    ): String {
        val left = (cellX.toLong() * source.width / gridWidth).toInt()
        val right = (((cellX + 1L) * source.width) / gridWidth)
            .toInt().coerceAtMost(source.width)
        val top = (cellY.toLong() * source.height / gridHeight).toInt()
        val bottom = (((cellY + 1L) * source.height) / gridHeight)
            .toInt().coerceAtMost(source.height)

        val cellWidth = max(1, right - left)
        val cellHeight = max(1, bottom - top)
        val stepX = max(1, (cellWidth + MAX_SAMPLES_PER_AXIS - 1) / MAX_SAMPLES_PER_AXIS)
        val stepY = max(1, (cellHeight + MAX_SAMPLES_PER_AXIS - 1) / MAX_SAMPLES_PER_AXIS)

        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0L
        var y = top
        while (y < bottom.coerceAtLeast(top + 1)) {
            var x = left
            while (x < right.coerceAtLeast(left + 1)) {
                val color = source.getPixel(
                    x.coerceIn(0, source.width - 1),
                    y.coerceIn(0, source.height - 1)
                )
                red += Color.red(color)
                green += Color.green(color)
                blue += Color.blue(color)
                count++
                x += stepX
            }
            y += stepY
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
