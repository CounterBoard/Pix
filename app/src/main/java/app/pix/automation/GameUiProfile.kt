package app.pix.automation

import android.graphics.Bitmap
import app.pix.model.PaletteGrid
import app.pix.model.RgbSample
import kotlin.math.roundToInt

/**
 * Coordinate profile read from the two supplied 709×1536 Pixel Battle screenshots.
 * Coordinates are scaled to the current display dimensions.
 */
object GameUiProfile {
    const val REFERENCE_WIDTH = 709f
    const val REFERENCE_HEIGHT = 1536f

    // Central game canvas only. The Telegram header, left tools, online counter,
    // coordinate HUD, bottom action controls, app tabs and Android navigation
    // are intentionally not treated as board cells.
    private const val BOARD_LEFT = 90f
    private const val BOARD_TOP = 366f
    private const val BOARD_RIGHT = 708f
    private const val BOARD_BOTTOM = 1233f

    // The x/y/zoom HUD shown at the lower-left of the canvas.
    private const val HUD_LEFT = 22f
    private const val HUD_TOP = 1154f
    private const val HUD_RIGHT = 338f
    private const val HUD_BOTTOM = 1212f

    private const val COLOR_BUTTON_X = 111f
    private const val COLOR_BUTTON_Y = 1294f
    private const val PLACE_BUTTON_X = 591f
    private const val PLACE_BUTTON_Y = 1294f
    private const val PALETTE_CLOSE_X = 646f
    private const val PALETTE_CLOSE_Y = 1037f

    private val swatchCentersX = floatArrayOf(105f, 271f, 437f, 604f)
    private val swatchCentersY = floatArrayOf(1130f, 1218f, 1307f, 1395f)

    data class ScreenPoint(val x: Float, val y: Float) {
        fun roundedX() = x.toInt()
        fun roundedY() = y.toInt()
    }

    data class ScreenRect(val left: Int, val top: Int, val width: Int, val height: Int)
    data class ScreenSize(val width: Int, val height: Int)

    fun initialGuideRect(
        imageWidth: Int,
        imageHeight: Int,
        size: ScreenSize
    ): ScreenRect {
        require(imageWidth > 0 && imageHeight > 0)
        val safeLeft = scaleX(BOARD_LEFT, size)
        val safeTop = scaleY(BOARD_TOP, size)
        val safeRight = scaleX(BOARD_RIGHT, size)
        val safeBottom = scaleY(BOARD_BOTTOM, size)
        val maxWidth = (safeRight - safeLeft) * 0.84f
        val maxHeight = (safeBottom - safeTop) * 0.84f

        var width = maxWidth
        var height = width * imageHeight / imageWidth
        if (height > maxHeight) {
            height = maxHeight
            width = height * imageWidth / imageHeight
        }

        return ScreenRect(
            left = ((safeLeft + safeRight - width) / 2f).toInt(),
            top = ((safeTop + safeBottom - height) / 2f).toInt(),
            width = width.toInt().coerceAtLeast(1),
            height = height.toInt().coerceAtLeast(1)
        )
    }

    /**
     * Screenshot search area for the calibration marker. Kept inside the
     * central Pixel Battle viewport so headers, palette controls and bottom
     * navigation cannot be mistaken for board pixels.
     */
    fun calibrationSearchRect(size: ScreenSize): ScreenRect {
        require(size.width > 0 && size.height > 0)
        val left = scaleX(BOARD_LEFT, size).roundToInt().coerceIn(0, size.width - 1)
        val top = scaleY(BOARD_TOP, size).roundToInt().coerceIn(0, size.height - 1)
        val right = scaleX(BOARD_RIGHT, size).roundToInt().coerceIn(left, size.width - 1)
        val bottom = scaleY(BOARD_BOTTOM, size).roundToInt().coerceIn(top, size.height - 1)
        return ScreenRect(left, top, right - left + 1, bottom - top + 1)
    }

    /**
     * The coordinate HUD covers part of the lower-left canvas. Marker detection
     * ignores it so its text and graphics cannot be mistaken for painted cells.
     */
    fun coordinateHudRect(size: ScreenSize): ScreenRect {
        require(size.width > 0 && size.height > 0)
        val left = scaleX(HUD_LEFT, size).roundToInt().coerceIn(0, size.width - 1)
        val top = scaleY(HUD_TOP, size).roundToInt().coerceIn(0, size.height - 1)
        val right = scaleX(HUD_RIGHT, size).roundToInt().coerceIn(left, size.width - 1)
        val bottom = scaleY(HUD_BOTTOM, size).roundToInt().coerceIn(top, size.height - 1)
        return ScreenRect(left, top, right - left + 1, bottom - top + 1)
    }

    fun colorButton(size: ScreenSize) = point(COLOR_BUTTON_X, COLOR_BUTTON_Y, size)
    fun placeButton(size: ScreenSize) = point(PLACE_BUTTON_X, PLACE_BUTTON_Y, size)
    fun paletteClose(size: ScreenSize) = point(PALETTE_CLOSE_X, PALETTE_CLOSE_Y, size)

    fun swatch(hex: String, size: ScreenSize): ScreenPoint? {
        val position = PaletteGrid.position(hex) ?: return null
        return point(
            swatchCentersX[position.column],
            swatchCentersY[position.row],
            size
        )
    }

    fun isSafeBoardTap(point: ScreenPoint, size: ScreenSize): Boolean {
        if (size.width <= 0 || size.height <= 0) return false
        val refX = point.x / size.width * REFERENCE_WIDTH
        val refY = point.y / size.height * REFERENCE_HEIGHT
        val inBoard = refX in BOARD_LEFT..BOARD_RIGHT &&
            refY in BOARD_TOP..BOARD_BOTTOM
        val inCoordinateHud = refX in HUD_LEFT..HUD_RIGHT &&
            refY in HUD_TOP..HUD_BOTTOM
        return inBoard && !inCoordinateHud
    }

    fun paletteOpen(bitmap: Bitmap): Boolean {
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        var matches = 0
        var samples = 0

        for (row in 0 until 4) {
            for (column in 0 until 4) {
                val point = point(
                    swatchCentersX[column],
                    swatchCentersY[row],
                    ScreenSize(bitmap.width, bitmap.height)
                )
                val sample = sample(bitmap, point) ?: continue
                val expectedHex = PaletteGrid.colorAt(row, column) ?: continue
                val expected = RgbSample.fromHex(expectedHex)
                if (colorDistance(sample, expected) <= SWATCH_COLOR_TOLERANCE) matches++
                samples++
            }
        }

        return samples >= 14 && matches >= MIN_SWATCH_MATCHES
    }

    fun colorButtonVisible(bitmap: Bitmap): Boolean {
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        val white = colorButtonBorderWhiteSamples(bitmap)
        return hasColorButtonBorderCoverage(white, COLOR_BUTTON_BORDER_SAMPLES)
    }

    fun placeButtonVisible(bitmap: Bitmap): Boolean = placeButtonReady(bitmap)

    /**
     * Pixel Battle enables the action button with the red #E50914 fill.
     * Sample several points well inside the button instead of relying on one
     * pixel: text, antialiasing, capture scaling or a tiny layout shift can
     * affect an individual sample. Require most samples to match the red fill.
     */
    fun placeButtonReady(bitmap: Bitmap): Boolean {
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        val size = ScreenSize(bitmap.width, bitmap.height)
        // Sample only the left edge of the enabled button. When Pixel Battle
        // spends stored pixels, the button contracts toward the right and its
        // left side disappears; when it is disabled, this same area loses red.
        // The three adjacent samples tolerate a single antialiased edge pixel.
        val redFillPoints = arrayOf(
            505f to 1294f,
            510f to 1294f,
            515f to 1294f
        )
        var redMatches = 0
        for ((x, y) in redFillPoints) {
            val color = sample(bitmap, point(x, y, size)) ?: continue
            if (isPlaceButtonRed(color.red, color.green, color.blue)) redMatches++
        }
        return hasPlaceButtonRedCoverage(redMatches, redFillPoints.size)
    }

    /**
     * Identify the game by its stable ЦВЕТ control frame only.
     * The selected-color swatch and the ПОСТАВИТЬ button both change color
     * during normal use, so neither is a reliable screen-presence signal.
     * Place-button readiness is checked separately by placeButtonReady().
     */
    fun isPixelBattleScreen(bitmap: Bitmap): Boolean =
        colorButtonVisible(bitmap)

    /**
     * Human-readable values from the actual captured frame. Shown when the
     * fixed screenshot profile does not match, so a coordinate mismatch is
     * diagnosable instead of looking like a dead Start button.
     */
    fun diagnostics(bitmap: Bitmap): String {
        if (bitmap.width <= 0 || bitmap.height <= 0) return "Кадр пустой"
        val size = ScreenSize(bitmap.width, bitmap.height)
        val white = colorButtonBorderWhiteSamples(bitmap)
        val placePoint = point(505f, 1294f, size)
        val place = sample(bitmap, placePoint)
        return "Кадр ${bitmap.width}×${bitmap.height}; рамка «Цвет» $white/$COLOR_BUTTON_BORDER_SAMPLES; " +
            "пиксель кнопки «Поставить» RGB(${place?.red},${place?.green},${place?.blue}); " +
            "палитра=${paletteOpen(bitmap)}"
    }

    /** Count bright pixels along the stable upper border of the ЦВЕТ button. */
    private fun colorButtonBorderWhiteSamples(bitmap: Bitmap): Int {
        val size = ScreenSize(bitmap.width, bitmap.height)
        val y = scaleY(COLOR_BUTTON_BORDER_Y, size).toInt().coerceIn(0, bitmap.height - 1)
        val left = scaleX(COLOR_BUTTON_BORDER_LEFT, size).toInt().coerceIn(0, bitmap.width - 1)
        val right = scaleX(COLOR_BUTTON_BORDER_RIGHT, size).toInt().coerceIn(0, bitmap.width - 1)
        var white = 0
        for (index in 0 until COLOR_BUTTON_BORDER_SAMPLES) {
            val x = left + ((right - left) * index / (COLOR_BUTTON_BORDER_SAMPLES - 1))
            val color = bitmap.getPixel(x, y)
            if (android.graphics.Color.red(color) > 220 &&
                android.graphics.Color.green(color) > 220 &&
                android.graphics.Color.blue(color) > 220
            ) white++
        }
        return white
    }

    internal fun hasColorButtonBorderCoverage(whiteSamples: Int, sampleCount: Int): Boolean =
        sampleCount > 0 && whiteSamples.toDouble() / sampleCount >= BUTTON_BORDER_COVERAGE

    internal fun isPlaceButtonRed(red: Int, green: Int, blue: Int): Boolean =
        kotlin.math.abs(red - 0xE5) <= 28 &&
            kotlin.math.abs(green - 0x09) <= 24 &&
            kotlin.math.abs(blue - 0x14) <= 24

    internal fun hasPlaceButtonRedCoverage(redSamples: Int, sampleCount: Int): Boolean =
        sampleCount > 0 && redSamples >= 2 && redSamples <= sampleCount

    private fun point(x: Float, y: Float, size: ScreenSize) =
        ScreenPoint(scaleX(x, size), scaleY(y, size))

    private fun scaleX(value: Float, size: ScreenSize) =
        value / REFERENCE_WIDTH * size.width

    private fun scaleY(value: Float, size: ScreenSize) =
        value / REFERENCE_HEIGHT * size.height

    private fun sample(bitmap: Bitmap, point: ScreenPoint): RgbSample? {
        val x = point.x.toInt()
        val y = point.y.toInt()
        if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) return null
        val color = bitmap.getPixel(x, y)
        return RgbSample(
            android.graphics.Color.red(color),
            android.graphics.Color.green(color),
            android.graphics.Color.blue(color)
        )
    }

    private fun colorDistance(a: RgbSample, b: RgbSample): Double {
        val dr = a.red - b.red
        val dg = a.green - b.green
        val db = a.blue - b.blue
        return kotlin.math.sqrt(0.299 * dr * dr + 0.587 * dg * dg + 0.114 * db * db)
    }

    // The current mini-app UI draws this border from x≈19 to x≈131.
    // The previous 30..190 sampling span included blank space to the right,
    // making the 17-point check fail at 11/17 on the current interface.
    internal const val COLOR_BUTTON_BORDER_Y = 1257f
    internal const val COLOR_BUTTON_BORDER_LEFT = 20f
    internal const val COLOR_BUTTON_BORDER_RIGHT = 130f
    internal const val COLOR_BUTTON_BORDER_SAMPLES = 17

    private const val SWATCH_COLOR_TOLERANCE = 48.0
    private const val MIN_SWATCH_MATCHES = 12
    private const val BUTTON_BORDER_COVERAGE = 0.75
}
