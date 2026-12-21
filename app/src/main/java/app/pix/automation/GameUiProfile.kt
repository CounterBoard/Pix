package app.pix.automation

import android.graphics.Bitmap
import android.graphics.Color
import app.pix.model.PaletteGrid
import app.pix.model.RgbSample
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Resolves Pixel Battle controls from the captured UI instead of assuming that
 * every phone uses the same vertical layout. The horizontal separators above
 * the canvas, above the action bar, and above the app tabs are the primary
 * anchors. Coordinates are expressed in screenshot pixels.
 *
 * The most recently observed layout is cached because the palette temporarily
 * dims the rest of the interface. A palette screenshot still supplies its own
 * dynamically detected 4x4 swatch grid.
 */
object GameUiProfile {
    data class ScreenPoint(val x: Float, val y: Float) {
        fun roundedX() = x.toInt()
        fun roundedY() = y.toInt()
    }

    data class ScreenRect(val left: Int, val top: Int, val width: Int, val height: Int) {
        val rightExclusive: Int get() = left + width
        val bottomExclusive: Int get() = top + height
    }

    data class ScreenSize(val width: Int, val height: Int)

    data class ScreenLayout(
        val size: ScreenSize,
        val boardRect: ScreenRect,
        val coordinateHudRect: ScreenRect,
        val headerDividerY: Int,
        val actionBarTopY: Int,
        val navigationTopY: Int
    ) {
        val actionBarHeight: Int get() = navigationTopY - actionBarTopY
        val actionBarCenterY: Float get() = (actionBarTopY + navigationTopY) / 2f
    }

    private data class HorizontalLine(val y: Int, val coverage: Double)

    internal data class PaletteGridLayout(
        val size: ScreenSize,
        val centers: List<ScreenPoint>,
        val rowStep: Float
    ) {
        fun center(row: Int, column: Int): ScreenPoint? =
            centers.getOrNull(row * 4 + column)
    }

    @Volatile
    private var observedLayout: ScreenLayout? = null

    @Volatile
    private var observedPalette: PaletteGridLayout? = null

    /**
     * Call once for each fresh accessibility screenshot, before inspecting or
     * tapping controls. If a palette overlay dims the separator lines, retain
     * the last valid layout for the same screenshot dimensions.
     */
    fun observe(bitmap: Bitmap) {
        if (bitmap.width <= 0 || bitmap.height <= 0) return
        val detected = detectLayout(bitmap)
        if (detected != null) {
            observedLayout = detected
        } else if (observedLayout?.size != ScreenSize(bitmap.width, bitmap.height)) {
            observedLayout = null
            observedPalette = null
        }
    }

    /**
     * Builds a new layout from the three full-width horizontal rules:
     * canvas/header divider, action-bar top, and app-tab top. The two bottom
     * lines must be a plausible action-bar height apart. HUD border fragments
     * are intentionally ignored because they do not span almost the whole row.
     */
    fun detectLayout(bitmap: Bitmap): ScreenLayout? {
        val width = bitmap.width
        val height = bitmap.height
        if (width < 240 || height < 480) return null

        val lines = findHorizontalLines(bitmap)
        val header = lines.firstOrNull {
            it.y in (height * 0.12f).toInt()..(height * 0.40f).toInt()
        } ?: return null

        val bottomLines = lines.filter {
            it.y > (height * 0.70f).toInt() && it.y < (height * 0.985f).toInt()
        }
        if (bottomLines.size < 2) return null
        return layoutFromSeparators(
            ScreenSize(width, height),
            header.y,
            bottomLines[bottomLines.lastIndex - 1].y,
            bottomLines.last().y,
            findCoordinateHudRect(bitmap, bottomLines[bottomLines.lastIndex - 1].y)
        )
    }

    /** Pure geometry stage, kept separate so JVM tests do not need Android Bitmap. */
    internal fun layoutFromSeparators(
        size: ScreenSize,
        headerDividerY: Int,
        actionBarTopY: Int,
        navigationTopY: Int,
        detectedHudRect: ScreenRect? = null
    ): ScreenLayout? {
        val width = size.width
        val height = size.height
        if (width < 240 || height < 480) return null
        val actionHeight = navigationTopY - actionBarTopY
        if (actionHeight < height * 0.035 || actionHeight > height * 0.15) return null
        if (actionBarTopY <= headerDividerY ||
            actionBarTopY - headerDividerY < height * 0.35
        ) return null

        val left = (width * BOARD_LEFT_FRACTION).roundToInt().coerceIn(0, width - 2)
        val top = (headerDividerY + height * BOARD_TOP_AFTER_HEADER_FRACTION)
            .roundToInt().coerceIn(0, height - 2)
        val right = width - 2
        val bottom = (actionBarTopY - BOARD_BOTTOM_INSET).coerceIn(top + 1, height - 1)
        if (right <= left || bottom <= top) return null

        val hudTop = (actionBarTopY - height * HUD_TOP_OFFSET_FRACTION)
            .roundToInt().coerceIn(0, height - 2)
        val hudBottom = (actionBarTopY - height * HUD_BOTTOM_OFFSET_FRACTION)
            .roundToInt().coerceIn(hudTop + 1, height - 1)
        val hudLeft = (width * HUD_LEFT_FRACTION).roundToInt()
        val hudRight = (width * HUD_RIGHT_FRACTION).roundToInt()
        val fallbackHud = ScreenRect(
            hudLeft, hudTop, (hudRight - hudLeft).coerceAtLeast(1),
            (hudBottom - hudTop).coerceAtLeast(1)
        )
        val hud = detectedHudRect?.takeIf {
            it.left >= 0 && it.top >= 0 && it.width > 0 && it.height > 0 &&
                it.rightExclusive <= width && it.bottomExclusive <= height &&
                it.left < right && it.bottomExclusive <= actionBarTopY
        } ?: fallbackHud
        return ScreenLayout(
            size = size,
            boardRect = ScreenRect(left, top, right - left + 1, bottom - top + 1),
            coordinateHudRect = hud,
            headerDividerY = headerDividerY,
            actionBarTopY = actionBarTopY,
            navigationTopY = navigationTopY
        )
    }

    private fun findHorizontalLines(bitmap: Bitmap): List<HorizontalLine> {
        val width = bitmap.width
        val height = bitmap.height
        val xStep = (width / MAX_LINE_SAMPLES).coerceAtLeast(2)
        val startY = (height * 0.10f).toInt()
        val endY = (height * 0.99f).toInt()
        val matches = mutableListOf<Int>()

        val rowPixels = IntArray(width)
        for (y in startY until endY) {
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
            var bright = 0
            var samples = 0
            var x = 0
            while (x < width) {
                val pixel = rowPixels[x]
                if (Color.red(pixel) >= LINE_BRIGHTNESS &&
                    Color.green(pixel) >= LINE_BRIGHTNESS &&
                    Color.blue(pixel) >= LINE_BRIGHTNESS
                ) bright++
                samples++
                x += xStep
            }
            if (samples > 0 && bright.toDouble() / samples >= FULL_WIDTH_LINE_COVERAGE) {
                matches += y
            }
        }

        if (matches.isEmpty()) return emptyList()
        val groups = mutableListOf<MutableList<Int>>()
        for (y in matches) {
            val last = groups.lastOrNull()
            if (last == null || y - last.last() > LINE_GROUP_GAP) {
                groups += mutableListOf(y)
            } else {
                last += y
            }
        }

        return groups.map { group ->
            HorizontalLine(
                y = group[group.size / 2],
                coverage = 1.0
            )
        }
    }

    /**
     * Locates the lower-left coordinate HUD by its two long horizontal border
     * strokes. Its width changes with the player-name text, so a fixed-width
     * exclusion would unnecessarily block a large part of the canvas.
     */
    private fun findCoordinateHudRect(bitmap: Bitmap, actionBarTopY: Int): ScreenRect? {
        val width = bitmap.width
        val height = bitmap.height
        val minX = (width * HUD_SCAN_LEFT_FRACTION).roundToInt()
        val maxX = (width * HUD_SCAN_RIGHT_FRACTION).roundToInt()
        val yStart = (actionBarTopY - height * HUD_SCAN_TOP_OFFSET).roundToInt()
            .coerceAtLeast(0)
        val yEnd = (actionBarTopY - height * HUD_SCAN_BOTTOM_OFFSET).roundToInt()
            .coerceAtMost(actionBarTopY - 1)

        data class Segment(val y: Int, val left: Int, val right: Int) {
            val width: Int get() = right - left + 1
        }

        val raw = mutableListOf<Segment>()
        val rowPixels = IntArray(width)
        for (y in yStart..yEnd) {
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
            var runStart = -1
            var bestStart = -1
            var bestEnd = -1
            for (x in minX..maxX) {
                val pixel = rowPixels[x]
                val bright = Color.red(pixel) >= LINE_BRIGHTNESS &&
                    Color.green(pixel) >= LINE_BRIGHTNESS &&
                    Color.blue(pixel) >= LINE_BRIGHTNESS
                if (bright) {
                    if (runStart < 0) runStart = x
                } else if (runStart >= 0) {
                    if (bestStart < 0 || x - runStart > bestEnd - bestStart + 1) {
                        bestStart = runStart
                        bestEnd = x - 1
                    }
                    runStart = -1
                }
            }
            if (runStart >= 0 &&
                (bestStart < 0 || maxX + 1 - runStart > bestEnd - bestStart + 1)
            ) {
                bestStart = runStart
                bestEnd = maxX
            }
            if (bestStart >= 0 && bestEnd - bestStart + 1 >= width * HUD_MIN_LINE_WIDTH_FRACTION) {
                raw += Segment(y, bestStart, bestEnd)
            }
        }
        if (raw.size < 2) return null

        val groups = mutableListOf<MutableList<Segment>>()
        for (segment in raw) {
            val last = groups.lastOrNull()
            val previous = last?.lastOrNull()
            if (previous == null || segment.y - previous.y > HUD_LINE_GROUP_GAP ||
                abs(segment.left - previous.left) > HUD_EDGE_TOLERANCE ||
                abs(segment.right - previous.right) > HUD_EDGE_TOLERANCE
            ) {
                groups += mutableListOf(segment)
            } else {
                last += segment
            }
        }
        val lines = groups.map { group ->
            Segment(
                group.map { it.y }.average().roundToInt(),
                group.map { it.left }.average().roundToInt(),
                group.map { it.right }.average().roundToInt()
            )
        }

        var bestPair: Pair<Segment, Segment>? = null
        var bestScore = Double.NEGATIVE_INFINITY
        val expectedHeight = height * HUD_EXPECTED_HEIGHT_FRACTION
        for (topLine in lines) {
            if (topLine.y !in
                (actionBarTopY - height * HUD_TOP_OFFSET_FRACTION).toInt()..
                (actionBarTopY - height * HUD_MID_OFFSET_FRACTION).toInt()
            ) continue
            for (bottomLine in lines) {
                if (bottomLine.y <= topLine.y) continue
                if (bottomLine.y !in
                    (actionBarTopY - height * HUD_MID_OFFSET_FRACTION).toInt()..
                    (actionBarTopY - height * HUD_BOTTOM_OFFSET_FRACTION).toInt()
                ) continue
                val verticalGap = bottomLine.y - topLine.y
                if (verticalGap !in (height * HUD_MIN_HEIGHT_FRACTION).toInt()..
                    (height * HUD_MAX_HEIGHT_FRACTION).toInt()
                ) continue
                val edgeDifference = abs(topLine.left - bottomLine.left) +
                    abs(topLine.right - bottomLine.right)
                if (edgeDifference > width * HUD_EDGE_PAIR_TOLERANCE_FRACTION) continue
                val score = (topLine.width + bottomLine.width) / 2.0 -
                    edgeDifference * HUD_EDGE_PENALTY -
                    abs(verticalGap - expectedHeight) * HUD_HEIGHT_PENALTY
                if (score > bestScore) {
                    bestScore = score
                    bestPair = topLine to bottomLine
                }
            }
        }

        val pair = bestPair ?: return null
        val padX = HUD_RECT_PADDING_X
        val padY = HUD_RECT_PADDING_Y
        val left = (minOf(pair.first.left, pair.second.left) - padX).coerceAtLeast(0)
        val right = (maxOf(pair.first.right, pair.second.right) + padX)
            .coerceAtMost(width - 1)
        val top = (pair.first.y - padY).coerceAtLeast(0)
        val bottom = (pair.second.y + padY).coerceAtMost(height - 1)
        return ScreenRect(left, top, right - left + 1, bottom - top + 1)
    }

    fun currentLayout(size: ScreenSize): ScreenLayout =
        observedLayout?.takeIf { it.size == size } ?: estimatedLayout(size)

    private fun estimatedLayout(size: ScreenSize): ScreenLayout {
        require(size.width > 0 && size.height > 0)
        val header = (size.height * FALLBACK_HEADER_FRACTION).roundToInt()
        val action = (size.height * FALLBACK_ACTION_TOP_FRACTION).roundToInt()
        val navigation = (size.height * FALLBACK_NAVIGATION_TOP_FRACTION).roundToInt()
        val left = (size.width * BOARD_LEFT_FRACTION).roundToInt()
        val top = (header + size.height * BOARD_TOP_AFTER_HEADER_FRACTION).roundToInt()
        val bottom = action - BOARD_BOTTOM_INSET
        val hudTop = (action - size.height * HUD_TOP_OFFSET_FRACTION).roundToInt()
        val hudBottom = (action - size.height * HUD_BOTTOM_OFFSET_FRACTION).roundToInt()
        val hudLeft = (size.width * HUD_LEFT_FRACTION).roundToInt()
        val hudRight = (size.width * HUD_RIGHT_FRACTION).roundToInt()
        return ScreenLayout(
            size,
            ScreenRect(left, top, (size.width - 2 - left).coerceAtLeast(1),
                (bottom - top + 1).coerceAtLeast(1)),
            ScreenRect(hudLeft, hudTop, (hudRight - hudLeft).coerceAtLeast(1),
                (hudBottom - hudTop).coerceAtLeast(1)),
            header, action, navigation
        )
    }

    fun initialGuideRect(
        imageWidth: Int,
        imageHeight: Int,
        size: ScreenSize
    ): ScreenRect {
        require(imageWidth > 0 && imageHeight > 0)
        return initialGuideRect(imageWidth, imageHeight, currentLayout(size))
    }

    internal fun initialGuideRect(
        imageWidth: Int,
        imageHeight: Int,
        layout: ScreenLayout
    ): ScreenRect {
        require(imageWidth > 0 && imageHeight > 0)
        val board = layout.boardRect
        val insetX = (board.width * INITIAL_GUIDE_INSET_FRACTION).roundToInt()
        val insetY = (board.height * INITIAL_GUIDE_INSET_FRACTION).roundToInt()
        val safeLeft = board.left + insetX
        val safeTop = board.top + insetY
        val safeRight = board.rightExclusive - insetX
        val safeBottom = board.bottomExclusive - insetY
        val maxWidth = (safeRight - safeLeft).coerceAtLeast(1).toFloat()
        val maxHeight = (safeBottom - safeTop).coerceAtLeast(1).toFloat()

        var width = maxWidth
        var height = width * imageHeight / imageWidth
        if (height > maxHeight) {
            height = maxHeight
            width = height * imageWidth / imageHeight
        }
        return ScreenRect(
            ((safeLeft + safeRight - width) / 2f).roundToInt(),
            ((safeTop + safeBottom - height) / 2f).roundToInt(),
            width.roundToInt().coerceAtLeast(1),
            height.roundToInt().coerceAtLeast(1)
        )
    }

    fun calibrationSearchRect(size: ScreenSize): ScreenRect =
        currentLayout(size).boardRect

    fun coordinateHudRect(size: ScreenSize): ScreenRect =
        currentLayout(size).coordinateHudRect

    fun colorButton(size: ScreenSize): ScreenPoint =
        colorButton(size, currentLayout(size))

    internal fun colorButton(size: ScreenSize, layout: ScreenLayout): ScreenPoint =
        ScreenPoint(size.width * COLOR_BUTTON_X_FRACTION, layout.actionBarCenterY)

    fun placeButton(size: ScreenSize): ScreenPoint =
        placeButton(size, currentLayout(size))

    internal fun placeButton(size: ScreenSize, layout: ScreenLayout): ScreenPoint =
        ScreenPoint(size.width * PLACE_BUTTON_X_FRACTION, layout.actionBarCenterY)

    fun paletteClose(size: ScreenSize): ScreenPoint {
        val palette = observedPalette?.takeIf { it.size == size }
        return if (palette != null) {
            paletteClosePoint(size, palette.centers.first().y, palette.rowStep)
        } else {
            ScreenPoint(
                size.width * PALETTE_CLOSE_X_FRACTION,
                size.height * FALLBACK_PALETTE_CLOSE_Y_FRACTION
            )
        }
    }

    fun swatch(hex: String, size: ScreenSize): ScreenPoint? {
        val position = PaletteGrid.position(hex) ?: return null
        observedPalette?.takeIf { it.size == size }?.center(position.row, position.column)?.let {
            return it
        }
        return paletteGridCenters(
            size,
            size.height * PALETTE_FIRST_ROW_Y_FRACTION,
            size.height * PALETTE_ROW_STEP_FRACTION
        ).getOrNull(position.row * 4 + position.column)
    }

    fun isSafeBoardTap(point: ScreenPoint, size: ScreenSize): Boolean =
        isSafeBoardTap(point, currentLayout(size))

    internal fun isSafeBoardTap(point: ScreenPoint, layout: ScreenLayout): Boolean {
        val board = layout.boardRect
        val hud = layout.coordinateHudRect
        val inBoard = point.x >= board.left && point.x < board.rightExclusive &&
            point.y >= board.top && point.y < board.bottomExclusive
        val inHud = point.x >= hud.left && point.x < hud.rightExclusive &&
            point.y >= hud.top && point.y < hud.bottomExclusive
        return inBoard && !inHud
    }

    internal fun paletteGridCenters(
        size: ScreenSize,
        firstRowY: Float,
        rowStep: Float
    ): List<ScreenPoint> {
        val centers = ArrayList<ScreenPoint>(16)
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                centers += ScreenPoint(
                    size.width * SWATCH_X_FALLBACK[column],
                    firstRowY + row * rowStep
                )
            }
        }
        return centers
    }

    internal fun paletteClosePoint(
        size: ScreenSize,
        firstRowY: Float,
        rowStep: Float
    ): ScreenPoint = ScreenPoint(
        size.width * PALETTE_CLOSE_X_FRACTION,
        firstRowY - rowStep * PALETTE_CLOSE_Y_OFFSET
    )

    /**
     * Finds the four-by-four palette by matching the known palette colors at
     * regularly spaced swatch centers. The row spacing is derived from the
     * horizontal grid pitch, while the first row is searched over the lower
     * portion of the screen. A small neighborhood average tolerates scaling,
     * compression, and the dimming applied to the underlying interface.
     */
    fun paletteOpen(bitmap: Bitmap): Boolean {
        val grid = detectPaletteGrid(bitmap)
        observedPalette = grid
        return grid != null
    }

    private fun detectPaletteGrid(bitmap: Bitmap): PaletteGridLayout? =
        detectPaletteGrid(ScreenSize(bitmap.width, bitmap.height)) { x, y ->
            if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) {
                null
            } else {
                val pixel = bitmap.getPixel(x, y)
                RgbSample(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            }
        }

    internal fun detectPaletteGrid(
        size: ScreenSize,
        sampleColor: (Int, Int) -> RgbSample?
    ): PaletteGridLayout? {
        val width = size.width
        val height = size.height
        if (width < 240 || height < 480) return null

        val xCenters = SWATCH_X_FALLBACK.map { width * it }
        val horizontalPitch = (xCenters.last() - xCenters.first()) / 3f
        val minRowStep = (horizontalPitch * PALETTE_MIN_ROW_STEP_RATIO).roundToInt()
        val maxRowStep = (horizontalPitch * PALETTE_MAX_ROW_STEP_RATIO).roundToInt()
        val firstYMin = (height * PALETTE_FIRST_ROW_MIN_FRACTION).roundToInt()
        val firstYMax = (height * PALETTE_FIRST_ROW_MAX_FRACTION).roundToInt()
        val expectedFirstY = height * PALETTE_FIRST_ROW_Y_FRACTION
        val expectedStep = height * PALETTE_ROW_STEP_FRACTION

        var best: PaletteGridLayout? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (rowStep in minRowStep..maxRowStep) {
            for (firstY in firstYMin..firstYMax) {
                if (firstY + rowStep * 3 >= height - 8) continue
                var matches = 0
                var totalDistance = 0.0
                val centers = ArrayList<ScreenPoint>(16)
                for (row in 0 until 4) {
                    for (column in 0 until 4) {
                        val x = xCenters[column].roundToInt()
                        val y = firstY + row * rowStep
                        val expected = RgbSample.fromHex(PaletteGrid.colorAt(row, column)!!)
                        val distance = neighborhoodColorDistance(
                            size, x, y, expected, sampleColor
                        )
                        if (distance <= SWATCH_COLOR_TOLERANCE) matches++
                        totalDistance += distance
                        centers += ScreenPoint(x.toFloat(), y.toFloat())
                    }
                }
                if (matches < MIN_SWATCH_MATCHES) continue
                val score = matches * 1000.0 -
                    totalDistance -
                    abs(rowStep - expectedStep) * ROW_STEP_PREFERENCE -
                    abs(firstY - expectedFirstY) * FIRST_ROW_PREFERENCE
                if (score > bestScore) {
                    bestScore = score
                    best = PaletteGridLayout(size, centers, rowStep.toFloat())
                }
            }
        }
        return best
    }

    private fun neighborhoodColorDistance(
        size: ScreenSize,
        centerX: Int,
        centerY: Int,
        expected: RgbSample,
        sampleColor: (Int, Int) -> RgbSample?
    ): Double {
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        var count = 0
        for (dy in -SWATCH_SAMPLE_RADIUS..SWATCH_SAMPLE_RADIUS) {
            val y = centerY + dy
            if (y !in 0 until size.height) continue
            for (dx in -SWATCH_SAMPLE_RADIUS..SWATCH_SAMPLE_RADIUS) {
                val x = centerX + dx
                if (x !in 0 until size.width) continue
                val sample = sampleColor(x, y) ?: continue
                red += sample.red
                green += sample.green
                blue += sample.blue
                count++
            }
        }
        if (count == 0) return Double.POSITIVE_INFINITY
        val sample = RgbSample(
            (red / count).roundToInt(),
            (green / count).roundToInt(),
            (blue / count).roundToInt()
        )
        return colorDistance(sample, expected)
    }

    fun colorButtonVisible(bitmap: Bitmap): Boolean {
        val layout = layoutFor(bitmap) ?: return false
        val width = bitmap.width
        val y = (layout.actionBarTopY +
            layout.actionBarHeight * COLOR_BUTTON_BORDER_Y_FRACTION).roundToInt()
            .coerceIn(0, bitmap.height - 1)
        val left = (width * COLOR_BUTTON_BORDER_LEFT_FRACTION).roundToInt()
        val right = (width * COLOR_BUTTON_BORDER_RIGHT_FRACTION).roundToInt()
        var bright = 0
        var samples = 0
        for (index in 0 until COLOR_BUTTON_BORDER_SAMPLES) {
            val x = left + (right - left) * index / (COLOR_BUTTON_BORDER_SAMPLES - 1)
            if (x !in 0 until width) continue
            val pixel = bitmap.getPixel(x, y)
            if (Color.red(pixel) > 220 && Color.green(pixel) > 220 && Color.blue(pixel) > 220) {
                bright++
            }
            samples++
        }
        return hasColorButtonBorderCoverage(bright, samples)
    }

    /**
     * The active button body is checked over a wide region. Its red left edge
     * is deliberately not used for visibility because Pixel Battle contracts
     * that fill temporarily when a stored pixel is spent.
     */
    fun placeButtonVisible(bitmap: Bitmap): Boolean {
        val layout = layoutFor(bitmap) ?: return false
        val width = bitmap.width
        val top = layout.actionBarTopY
        val barHeight = layout.actionBarHeight
        val xPositions = floatArrayOf(.70f, .735f, .77f, .805f, .84f, .875f, .91f, .945f, .975f)
        val yPositions = floatArrayOf(.20f, .50f, .80f)
        var bodySamples = 0
        var rowsWithBody = 0
        for (relativeY in yPositions) {
            var rowSamples = 0
            val y = (top + barHeight * relativeY).roundToInt().coerceIn(0, bitmap.height - 1)
            for (relativeX in xPositions) {
                val x = (width * relativeX).roundToInt().coerceIn(0, width - 1)
                val pixel = bitmap.getPixel(x, y)
                val color = RgbSample(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
                if (colorDistance(color, BACKGROUND_COLOR) >= BUTTON_BODY_BACKGROUND_DISTANCE) {
                    bodySamples++
                    rowSamples++
                }
            }
            if (rowSamples >= MIN_BUTTON_BODY_SAMPLES_PER_ROW) rowsWithBody++
        }
        return hasPlaceButtonBodyCoverage(bodySamples, rowsWithBody)
    }

    /** True when the active red #E50914 fill remains at the expected left edge. */
    fun placeButtonReady(bitmap: Bitmap): Boolean = placeButtonRedVisible(bitmap)

    fun placeButtonRedVisible(bitmap: Bitmap): Boolean {
        val layout = layoutFor(bitmap) ?: return false
        val y = layout.actionBarCenterY.roundToInt().coerceIn(0, bitmap.height - 1)
        val points = floatArrayOf(.712f, .719f, .726f)
        var redMatches = 0
        for (fraction in points) {
            val x = (bitmap.width * fraction).roundToInt().coerceIn(0, bitmap.width - 1)
            val pixel = bitmap.getPixel(x, y)
            if (isPlaceButtonRed(Color.red(pixel), Color.green(pixel), Color.blue(pixel))) {
                redMatches++
            }
        }
        return hasPlaceButtonRedCoverage(redMatches, points.size)
    }

    fun isPixelBattleScreen(bitmap: Bitmap): Boolean =
        colorButtonVisible(bitmap)

    fun diagnostics(bitmap: Bitmap): String {
        if (bitmap.width <= 0 || bitmap.height <= 0) return "Кадр пустой"
        val size = ScreenSize(bitmap.width, bitmap.height)
        val layout = layoutFor(bitmap)
        val hasDetectedLayout = observedLayout?.size == size
        val placeY = layout?.actionBarCenterY?.roundToInt() ?: -1
        val sampleX = (bitmap.width * .712f).roundToInt().coerceIn(0, bitmap.width - 1)
        val sampleY = placeY.coerceIn(0, bitmap.height - 1)
        val place = bitmap.getPixel(sampleX, sampleY)
        return "Кадр ${bitmap.width}×${bitmap.height}; границы интерфейса найдены=${hasDetectedLayout}; " +
            "линии=${layout?.headerDividerY}/${layout?.actionBarTopY}/${layout?.navigationTopY}; " +
            "кнопка «Поставить» RGB(${Color.red(place)},${Color.green(place)},${Color.blue(place)}); " +
            "палитра=${paletteOpen(bitmap)}; размер=${size.width}×${size.height}"
    }

    private fun layoutFor(bitmap: Bitmap): ScreenLayout? {
        val size = ScreenSize(bitmap.width, bitmap.height)
        observedLayout?.takeIf { it.size == size }?.let { return it }
        val detected = detectLayout(bitmap)
        if (detected != null) {
            observedLayout = detected
            return detected
        }
        // Do not identify an unknown screen from the fallback estimate. The
        // estimate is only for initial overlay placement; automation taps require
        // actual separators from this screenshot or a cached same-size layout.
        return null
    }

    internal fun hasColorButtonBorderCoverage(whiteSamples: Int, sampleCount: Int): Boolean =
        sampleCount > 0 && whiteSamples.toDouble() / sampleCount >= BUTTON_BORDER_COVERAGE

    internal fun isPlaceButtonRed(red: Int, green: Int, blue: Int): Boolean =
        abs(red - 0xE5) <= 28 && abs(green - 0x09) <= 24 && abs(blue - 0x14) <= 24

    internal fun hasPlaceButtonRedCoverage(redSamples: Int, sampleCount: Int): Boolean =
        sampleCount > 0 && redSamples >= 2 && redSamples <= sampleCount

    internal fun hasPlaceButtonBodyCoverage(bodySamples: Int, rowsWithBody: Int): Boolean =
        bodySamples >= MIN_BUTTON_BODY_SAMPLES && rowsWithBody >= MIN_BUTTON_BODY_ROWS

    private fun colorDistance(a: RgbSample, b: RgbSample): Double {
        val dr = a.red - b.red
        val dg = a.green - b.green
        val db = a.blue - b.blue
        return sqrt(0.299 * dr * dr + 0.587 * dg * dg + 0.114 * db * db)
    }

    private val BACKGROUND_COLOR = RgbSample(7, 7, 16)

    private const val MAX_LINE_SAMPLES = 350
    private const val LINE_BRIGHTNESS = 205
    private const val FULL_WIDTH_LINE_COVERAGE = 0.90
    private const val LINE_GROUP_GAP = 3

    private const val BOARD_LEFT_FRACTION = 0.13f
    private const val BOARD_TOP_AFTER_HEADER_FRACTION = 0.055f
    private const val BOARD_BOTTOM_INSET = 8
    private const val HUD_LEFT_FRACTION = 0.02f
    private const val HUD_RIGHT_FRACTION = 0.78f
    private const val HUD_TOP_OFFSET_FRACTION = 0.053f
    private const val HUD_MID_OFFSET_FRACTION = 0.035f
    private const val HUD_BOTTOM_OFFSET_FRACTION = 0.015f
    private const val HUD_SCAN_LEFT_FRACTION = 0.01f
    private const val HUD_SCAN_RIGHT_FRACTION = 0.90f
    private const val HUD_SCAN_TOP_OFFSET = 0.08f
    private const val HUD_SCAN_BOTTOM_OFFSET = 0.005f
    private const val HUD_MIN_LINE_WIDTH_FRACTION = 0.30f
    private const val HUD_MIN_HEIGHT_FRACTION = 0.025f
    private const val HUD_MAX_HEIGHT_FRACTION = 0.06f
    private const val HUD_EXPECTED_HEIGHT_FRACTION = 0.036f
    private const val HUD_EDGE_TOLERANCE = 5
    private const val HUD_EDGE_PAIR_TOLERANCE_FRACTION = 0.025f
    private const val HUD_LINE_GROUP_GAP = 3
    private const val HUD_EDGE_PENALTY = 6.0
    private const val HUD_HEIGHT_PENALTY = 1.0
    private const val HUD_RECT_PADDING_X = 4
    private const val HUD_RECT_PADDING_Y = 3
    private const val INITIAL_GUIDE_INSET_FRACTION = 0.08f

    private const val COLOR_BUTTON_X_FRACTION = 0.14f
    private const val COLOR_BUTTON_BORDER_LEFT_FRACTION = 0.026f
    private const val COLOR_BUTTON_BORDER_RIGHT_FRACTION = 0.185f
    private const val COLOR_BUTTON_BORDER_Y_FRACTION = 0.18f
    private const val COLOR_BUTTON_BORDER_SAMPLES = 17
    private const val PLACE_BUTTON_X_FRACTION = 0.83f
    private const val PALETTE_CLOSE_X_FRACTION = 0.91f
    private const val PALETTE_CLOSE_Y_OFFSET = 1.05f

    private val SWATCH_X_FALLBACK = floatArrayOf(0.148f, 0.383f, 0.617f, 0.852f)
    private const val PALETTE_FIRST_ROW_MIN_FRACTION = 0.70f
    private const val PALETTE_FIRST_ROW_MAX_FRACTION = 0.77f
    private const val PALETTE_FIRST_ROW_Y_FRACTION = 0.736f
    private const val PALETTE_ROW_STEP_FRACTION = 0.0574f
    private const val PALETTE_MIN_ROW_STEP_RATIO = 0.47f
    private const val PALETTE_MAX_ROW_STEP_RATIO = 0.60f
    private const val SWATCH_SAMPLE_RADIUS = 0
    private const val SWATCH_COLOR_TOLERANCE = 62.0
    private const val MIN_SWATCH_MATCHES = 14
    private const val ROW_STEP_PREFERENCE = 2.0
    private const val FIRST_ROW_PREFERENCE = 0.25

    private const val BUTTON_BORDER_COVERAGE = 0.70
    private const val BUTTON_BODY_BACKGROUND_DISTANCE = 32.0
    private const val MIN_BUTTON_BODY_SAMPLES_PER_ROW = 2
    private const val MIN_BUTTON_BODY_SAMPLES = 6
    private const val MIN_BUTTON_BODY_ROWS = 2

    private const val FALLBACK_HEADER_FRACTION = 0.185f
    private const val FALLBACK_ACTION_TOP_FRACTION = 0.805f
    private const val FALLBACK_NAVIGATION_TOP_FRACTION = 0.878f
    private const val FALLBACK_PALETTE_CLOSE_Y_FRACTION = 0.675f
}
