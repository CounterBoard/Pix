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

/** Optional color diffusion for reducing visible banding in gradients. */
enum class PaletteDithering {
    NONE,
    FLOYD_STEINBERG
}

object PixelArtProcessor {
    /**
     * Downsamples the original image to the requested logical grid, maps every
     * grid cell to the nearest supported game color, then enlarges it back to
     * the original dimensions without interpolation.
     */
    fun convert(
        source: Bitmap,
        gridWidth: Int,
        metric: PaletteMetric = PaletteMetric.DELTA_E_76,
        dithering: PaletteDithering = PaletteDithering.NONE
    ): PixelArt {
        val gridHeight = checkedGridHeight(source, gridWidth)
        checkWorkingMemory(source, gridWidth, gridHeight)

        val quantized = createLogicalGrid(source, gridWidth, gridHeight, metric, dithering)
        val logical = quantized.bitmap
        try {
            // Filtering=false is essential: bilinear interpolation would create
            // colors outside the 16-color palette and blur cell boundaries.
            val fullResolution = if (
                source.width == gridWidth && source.height == gridHeight
            ) {
                logical.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                Bitmap.createScaledBitmap(logical, source.width, source.height, false)
            }
            val drawOrder = PixelDrawOrder.create(gridWidth, gridHeight, quantized.paletteHexByCell)
            val fingerprint = PixelDrawOrder.fingerprint(gridWidth, gridHeight, quantized.paletteHexByCell)
            return PixelArt(fullResolution, gridWidth, gridHeight, drawOrder, fingerprint)
        } finally {
            logical.recycle()
        }
    }

    /**
     * Creates a small logical-grid image for comparing color-matching settings.
     * The caller owns the returned bitmap and must recycle it when no longer used.
     */
    fun createLogicalPreview(
        source: Bitmap,
        gridWidth: Int,
        metric: PaletteMetric,
        dithering: PaletteDithering
    ): Bitmap {
        val gridHeight = checkedGridHeight(source, gridWidth)
        checkWorkingMemory(source, gridWidth, gridHeight, includeFullResolution = false)
        return createLogicalGrid(source, gridWidth, gridHeight, metric, dithering).bitmap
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
        return PixelPalette.nearest(averageSourceCellColor(source, gridWidth, gridHeight, cellX, cellY)).hex
    }

    private data class QuantizedGrid(
        val bitmap: Bitmap,
        val paletteHexByCell: Array<String>
    )

    private fun createLogicalGrid(
        source: Bitmap,
        gridWidth: Int,
        gridHeight: Int,
        metric: PaletteMetric,
        dithering: PaletteDithering
    ): QuantizedGrid {
        val averageColors = sampleSourceCells(source, gridWidth, gridHeight)
        val paletteHexByCell = quantizeGrid(
            averageColors, gridWidth, gridHeight, metric, dithering
        )
        val paletteByHex = PixelPalette.colors.associateBy { it.hex }
        val outputPixels = IntArray(paletteHexByCell.size) { index ->
            paletteByHex.getValue(paletteHexByCell[index]).color
        }
        val logical = Bitmap.createBitmap(
            outputPixels, gridWidth, gridHeight, Bitmap.Config.ARGB_8888
        )
        return QuantizedGrid(logical, paletteHexByCell)
    }

    /**
     * Read each sampled source scanline once, then distribute those RGB values
     * across all cells in that logical row. This avoids millions of Bitmap.getPixel
     * JNI calls and uses only one reusable source-width row buffer.
     */
    private fun sampleSourceCells(
        source: Bitmap,
        gridWidth: Int,
        gridHeight: Int
    ): IntArray {
        val averages = IntArray(gridWidth * gridHeight)
        val rowPixels = IntArray(source.width)

        for (cellY in 0 until gridHeight) {
            val top = (cellY.toLong() * source.height / gridHeight).toInt()
            val bottom = (((cellY + 1L) * source.height) / gridHeight)
                .toInt().coerceAtMost(source.height)
            val cellHeight = max(1, bottom - top)
            val stepY = max(1, (cellHeight + MAX_SAMPLES_PER_AXIS - 1) / MAX_SAMPLES_PER_AXIS)
            val red = LongArray(gridWidth)
            val green = LongArray(gridWidth)
            val blue = LongArray(gridWidth)
            val count = LongArray(gridWidth)

            var y = top
            while (y < bottom.coerceAtLeast(top + 1)) {
                val sampleY = y.coerceIn(0, source.height - 1)
                source.getPixels(rowPixels, 0, source.width, 0, sampleY, source.width, 1)

                for (cellX in 0 until gridWidth) {
                    val left = (cellX.toLong() * source.width / gridWidth).toInt()
                    val right = (((cellX + 1L) * source.width) / gridWidth)
                        .toInt().coerceAtMost(source.width)
                    val cellWidth = max(1, right - left)
                    val stepX = max(1, (cellWidth + MAX_SAMPLES_PER_AXIS - 1) / MAX_SAMPLES_PER_AXIS)

                    var x = left
                    while (x < right.coerceAtLeast(left + 1)) {
                        val color = rowPixels[x.coerceIn(0, source.width - 1)]
                        red[cellX] += Color.red(color)
                        green[cellX] += Color.green(color)
                        blue[cellX] += Color.blue(color)
                        count[cellX]++
                        x += stepX
                    }
                }
                y += stepY
            }

            for (cellX in 0 until gridWidth) {
                val samples = count[cellX].coerceAtLeast(1L)
                averages[cellY * gridWidth + cellX] = Color.rgb(
                    (red[cellX] / samples).toInt(),
                    (green[cellX] / samples).toInt(),
                    (blue[cellX] / samples).toInt()
                )
            }
        }
        return averages
    }

    private fun quantizeGrid(
        averageColors: IntArray,
        gridWidth: Int,
        gridHeight: Int,
        metric: PaletteMetric,
        dithering: PaletteDithering
    ): Array<String> {
        val result = Array(averageColors.size) { "" }
        if (dithering == PaletteDithering.NONE) {
            for (index in averageColors.indices) {
                result[index] = PixelPalette.nearest(averageColors[index], metric).hex
            }
            return result
        }

        // Floyd-Steinberg error diffusion. Two scanline buffers keep the memory
        // cost independent of the total image dimensions.
        var currentRed = FloatArray(gridWidth + 2)
        var currentGreen = FloatArray(gridWidth + 2)
        var currentBlue = FloatArray(gridWidth + 2)
        var nextRed = FloatArray(gridWidth + 2)
        var nextGreen = FloatArray(gridWidth + 2)
        var nextBlue = FloatArray(gridWidth + 2)

        for (y in 0 until gridHeight) {
            for (x in 0 until gridWidth) {
                val index = y * gridWidth + x
                val errorIndex = x + 1
                val sourceColor = averageColors[index]
                val adjusted = Color.rgb(
                    (Color.red(sourceColor) + currentRed[errorIndex]).roundToInt().coerceIn(0, 255),
                    (Color.green(sourceColor) + currentGreen[errorIndex]).roundToInt().coerceIn(0, 255),
                    (Color.blue(sourceColor) + currentBlue[errorIndex]).roundToInt().coerceIn(0, 255)
                )
                val selected = PixelPalette.nearest(adjusted, metric)
                result[index] = selected.hex

                val redError = Color.red(adjusted) - Color.red(selected.color)
                val greenError = Color.green(adjusted) - Color.green(selected.color)
                val blueError = Color.blue(adjusted) - Color.blue(selected.color)

                currentRed[errorIndex + 1] += redError * (7f / 16f)
                currentGreen[errorIndex + 1] += greenError * (7f / 16f)
                currentBlue[errorIndex + 1] += blueError * (7f / 16f)

                nextRed[errorIndex - 1] += redError * (3f / 16f)
                nextGreen[errorIndex - 1] += greenError * (3f / 16f)
                nextBlue[errorIndex - 1] += blueError * (3f / 16f)
                nextRed[errorIndex] += redError * (5f / 16f)
                nextGreen[errorIndex] += greenError * (5f / 16f)
                nextBlue[errorIndex] += blueError * (5f / 16f)
                nextRed[errorIndex + 1] += redError * (1f / 16f)
                nextGreen[errorIndex + 1] += greenError * (1f / 16f)
                nextBlue[errorIndex + 1] += blueError * (1f / 16f)
            }
            currentRed = nextRed
            currentGreen = nextGreen
            currentBlue = nextBlue
            nextRed = FloatArray(gridWidth + 2)
            nextGreen = FloatArray(gridWidth + 2)
            nextBlue = FloatArray(gridWidth + 2)
        }
        return result
    }

    private fun averageSourceCellColor(
        source: Bitmap,
        gridWidth: Int,
        gridHeight: Int,
        cellX: Int,
        cellY: Int
    ): Int {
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
        val rowPixels = IntArray(source.width)
        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0L
        var y = top
        while (y < bottom.coerceAtLeast(top + 1)) {
            source.getPixels(rowPixels, 0, source.width, 0, y.coerceIn(0, source.height - 1), source.width, 1)
            var x = left
            while (x < right.coerceAtLeast(left + 1)) {
                val color = rowPixels[x.coerceIn(0, source.width - 1)]
                red += Color.red(color)
                green += Color.green(color)
                blue += Color.blue(color)
                count++
                x += stepX
            }
            y += stepY
        }
        return Color.rgb(
            (red / count.coerceAtLeast(1L)).toInt(),
            (green / count.coerceAtLeast(1L)).toInt(),
            (blue / count.coerceAtLeast(1L)).toInt()
        )
    }

    private fun checkedGridHeight(source: Bitmap, gridWidth: Int): Int {
        require(gridWidth in 1..512) { "Ширина сетки должна быть от 1 до 512 клеток" }
        require(source.width > 0 && source.height > 0) { "Исходное изображение пустое" }
        val ratio = source.height.toDouble() / source.width.toDouble()
        val gridHeight = (gridWidth * ratio).roundToInt().coerceAtLeast(1)
        require(gridHeight <= 512) { "Высота сетки превышает 512 клеток" }
        require(gridWidth.toLong() * gridHeight <= MAX_GRID_CELLS) {
            "Слишком большая сетка"
        }
        return gridHeight
    }

    /**
     * Reject inputs whose full-resolution copy is unlikely to fit safely.
     * The source bitmap is already allocated by the caller; this estimate
     * reserves an additional ARGB output bitmap, the logical grid, scanline
     * workspace and an emergency heap margin before starting conversion.
     */
    private fun checkWorkingMemory(
        source: Bitmap,
        gridWidth: Int,
        gridHeight: Int,
        includeFullResolution: Boolean = true
    ) {
        val sourcePixels = source.width.toLong() * source.height
        require(sourcePixels <= MAX_SOURCE_PIXELS) {
            "Изображение слишком большое (\${source.width} × \${source.height}). Уменьшите его размер перед подготовкой шаблона."
        }
        val logicalBytes = gridWidth.toLong() * gridHeight * 4L
        val outputBytes = if (includeFullResolution) sourcePixels * 4L else 0L
        val scanlineBytes = source.width.toLong() * 4L
        val requiredBytes = outputBytes + logicalBytes + scanlineBytes + MEMORY_RESERVE_BYTES

        val runtime = Runtime.getRuntime()
        val usedHeap = runtime.totalMemory() - runtime.freeMemory()
        val availableHeap = (runtime.maxMemory() - usedHeap).coerceAtLeast(0L)
        require(requiredBytes <= availableHeap) {
            "Для такого изображения Pix не хватает свободной памяти. Уменьшите размер изображения или ширину сетки."
        }
    }

    private const val MAX_SAMPLES_PER_AXIS = 24
    private const val MAX_GRID_CELLS = 262_144L
    private const val MAX_SOURCE_PIXELS = 50_000_000L
    private const val MEMORY_RESERVE_BYTES = 16L * 1024L * 1024L
}
