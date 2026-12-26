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
        fun offsetX(offset: Int) = copy(left = left + offset)
        fun offsetY(offset: Int) = copy(top = top + offset)
    }

    data class ScreenSize(val width: Int, val height: Int)

    data class ScreenLayout(
        val size: ScreenSize,
        val boardRect: ScreenRect,
        val coordinateHudRect: ScreenRect,
        val onlineCounterRect: ScreenRect,
        val headerDividerY: Int,
        val actionBarTopY: Int,
        val navigationTopY: Int
    ) {
        val actionBarHeight: Int get() = navigationTopY - actionBarTopY
        val actionBarCenterY: Float get() = (actionBarTopY + navigationTopY) / 2f,
        val viewportRect: ScreenRect = ScreenRect(0, 0, size.width, size.height)
    )

    internal data class HorizontalLine(
        val y: Int,
        val coverage: Double,
        val left: Int,
        val right: Int
    ) {
        val width: Int get() = right - left + 1
    }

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

    @Volatile
    private var detectedProfile: InterfaceLayoutProfile? = null

    fun setDetectedProfile(profile: InterfaceLayoutProfile?) {
        detectedProfile = profile
    }

    fun resetDetectedInterface() {
        detectedProfile = null
        observedLayout = null
        observedPalette = null
    }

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

        // Pixel Battle may be displayed in a Samsung DeX/freeform window. Its
        // horizontal rules then span the app window, not the whole display.
        val viewport = detectAppViewport(bitmap) ?: return null
        val cropped = if (viewport.left == 0 && viewport.top == 0 &&
            viewport.width == width && viewport.height == height
        ) {
            bitmap
        } else {
            Bitmap.createBitmap(bitmap, viewport.left, viewport.top, viewport.width, viewport.height)
        }
        try {
            val viewportHeight = cropped.height
            val lines = findHorizontalLines(cropped)
            val header = lines.firstOrNull {
                it.y in (viewportHeight * 0.08f).toInt()..(viewportHeight * 0.45f).toInt()
            } ?: return null

            val bottomLines = lines.filter {
                it.y > (viewportHeight * 0.45f).toInt() &&
                    it.y < (viewportHeight * 0.99f).toInt()
            }
            if (bottomLines.size < 2) return null
            val actionBarTop = bottomLines[bottomLines.lastIndex - 1].y
            val online = findOnlineCounterRect(cropped, header.y) ?: return null
            val local = layoutFromSeparators(
                ScreenSize(cropped.width, cropped.height),
                header.y,
                actionBarTop,
                bottomLines.last().y,
                findCoordinateHudRect(cropped, actionBarTop),
                online
            ) ?: return null
            return local.copy(
                size = ScreenSize(width, height),
                boardRect = local.boardRect.offsetX(viewport.left).offsetY(viewport.top),
                coordinateHudRect = local.coordinateHudRect.offsetX(viewport.left).offsetY(viewport.top),
                onlineCounterRect = local.onlineCounterRect.offsetX(viewport.left).offsetY(viewport.top),
                headerDividerY = local.headerDividerY + viewport.top,
                actionBarTopY = local.actionBarTopY + viewport.top,
                navigationTopY = local.navigationTopY + viewport.top,
                viewportRect = viewport
            )
        } finally {
            if (cropped !== bitmap) cropped.recycle()
        }
    }

    /** Finds the app's own viewport from three aligned horizontal UI separators. */
    internal fun detectAppViewport(bitmap: Bitmap): ScreenRect? {
        val size = ScreenSize(bitmap.width, bitmap.height)
        val lines = findHorizontalLines(bitmap)
        return selectAppViewport(size, lines)
    }

    internal fun selectAppViewport(
        size: ScreenSize,
        lines: List<HorizontalLine>
    ): ScreenRect? {
        val width = size.width
        val height = size.height
        val headers = lines.filter {
            it.y in (height * 0.08f).toInt()..(height * 0.45f).toInt()
        }
        val bottoms = lines.filter {
            it.y > (height * 0.45f).toInt() && it.y < (height * 0.99f).toInt()
        }
        var best: ScreenRect? = null
        var bestScore = Double.NEGATIVE_INFINITY
        val tolerance = (width * VIEWPORT_EDGE_TOLERANCE_FRACTION).roundToInt().coerceAtLeast(8)
        for (header in headers) {
            for (action in bottoms) {
                if (action.y <= header.y) continue
                for (navigation in bottoms) {
                    if (navigation.y <= action.y) continue
                    val edges = listOf(header, action, navigation)
                    val left = edges.map { it.left }.average().roundToInt()
                    val right = edges.map { it.right }.average().roundToInt()
                    if (edges.any {
                        abs(it.left - left) > tolerance || abs(it.right - right) > tolerance
                    }) continue
                    val viewportWidth = right - left + 1
                    if (viewportWidth < width * MIN_VIEWPORT_WIDTH_FRACTION) continue
                    val actionGap = action.y - header.y
                    val navGap = navigation.y - action.y
                    if (actionGap < height * MIN_HEADER_TO_ACTION_GAP ||
                        navGap !in (height * MIN_ACTION_TO_NAV_GAP).toInt()..
                            (height * MAX_ACTION_TO_NAV_GAP).toInt()
                    ) continue
                    val score = viewportWidth -
                        abs(actionGap - height * EXPECTED_HEADER_TO_ACTION_GAP) * 0.15 -
                        abs(navGap - height * EXPECTED_ACTION_TO_NAV_GAP) * 0.25
                    if (score > bestScore) {
                        bestScore = score
                        val estimatedHeight = ((navigation.y - header.y) /
                        (EXPECTED_NAVIGATION_FRACTION - EXPECTED_HEADER_FRACTION))
                        .roundToInt().coerceIn((height * MIN_VIEWPORT_HEIGHT_FRACTION).roundToInt(), height)
                    val estimatedTop = (header.y - estimatedHeight * EXPECTED_HEADER_FRACTION)
                        .roundToInt()
                        val top = if (abs(estimatedTop) <= estimatedHeight * VIEWPORT_TOP_TOLERANCE) {
                            0
                        } else {
                            estimatedTop.coerceIn(0, height - 1)
                        }
                        val bottom = (top + estimatedHeight).coerceAtMost(height)
                        best = ScreenRect(left.coerceAtLeast(0), top,
                            (right - left + 1).coerceAtMost(width - left), (bottom - top).coerceAtLeast(1))
                    }
                }
            }
        }
        return best
    }

    /** Pure geometry stage, kept separate so JVM tests do not need Android Bitmap. */
    internal fun layoutFromSeparators(
        size: ScreenSize,
        headerDividerY: Int,
        actionBarTopY: Int,
        navigationTopY: Int,
        detectedHudRect: ScreenRect? = null,
        onlineCounterRect: ScreenRect? = null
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
        val detectedBoardTop = onlineCounterRect?.bottomExclusive?.plus(2)
        val top = (detectedBoardTop
            ?: (headerDividerY + height * BOARD_TOP_AFTER_HEADER_FRACTION).roundToInt())
            .coerceIn(0, height - 2)
        val right = width - 2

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

        // The drawable canvas stops at the coordinate / zoom HUD's top edge.
        val bottom = (hud.top - 1).coerceIn(top + 1, height - 1)
        if (right <= left || bottom <= top) return null
        return ScreenLayout(
            size = size,
            boardRect = ScreenRect(left, top, right - left + 1, bottom - top + 1),
            coordinateHudRect = hud,
            onlineCounterRect = onlineCounterRect ?: ScreenRect(
                0, headerDividerY, width, (top - headerDividerY).coerceAtLeast(1)
            ),
            headerDividerY = headerDividerY,
            actionBarTopY = actionBarTopY,
            navigationTopY = navigationTopY
        )
    }

    /**
     * Finds the framed «Онлайн N» counter on the upper-right side of the game.
     * Its bottom edge, not the divider below the MILTIPUNK header, defines the
     * top edge of the safe drawing canvas.
     */
    private fun findOnlineCounterRect(bitmap: Bitmap, headerDividerY: Int): ScreenRect? {
        val width = bitmap.width
        val rowPixels = IntArray(width)
        return detectOnlineCounterRect(
            ScreenSize(width, bitmap.height),
            headerDividerY,
            readRow = { y, destination ->
                bitmap.getPixels(destination, 0, width, 0, y, width, 1)
            },
            readPixel = { x, y -> bitmap.getPixel(x, y) }
        )
    }

    /** Pure detector core; row and point readers are injected for deterministic JVM tests. */
    internal fun detectOnlineCounterRect(
        size: ScreenSize,
        headerDividerY: Int,
        readRow: (y: Int, destination: IntArray) -> Unit,
        readPixel: (x: Int, y: Int) -> Int
    ): ScreenRect? {
        val width = size.width
        val height = size.height
        if (width <= 0 || height <= 0) return null
        val xStart = (width * ONLINE_SCAN_LEFT_FRACTION).roundToInt().coerceIn(0, width - 1)
        val xEnd = (width * ONLINE_SCAN_RIGHT_FRACTION).roundToInt().coerceIn(xStart, width - 1)
        val yStart = (headerDividerY + height * ONLINE_SCAN_TOP_OFFSET).roundToInt()
            .coerceIn(0, height - 1)
        val yEnd = (headerDividerY + height * ONLINE_SCAN_BOTTOM_OFFSET).roundToInt()
            .coerceIn(yStart, height - 1)

        data class Edge(val y: Int, val left: Int, val right: Int) {
            val width: Int get() = right - left + 1
        }

        val rows = mutableListOf<Edge>()
        val pixels = IntArray(width)
        for (y in yStart..yEnd) {
            readRow(y, pixels)
            var runStart = -1
            var longestStart = -1
            var longestEnd = -1
            for (x in xStart..xEnd) {
                val pixel = pixels[x]
                val bright = isBrightPixel(pixel)
                if (bright && runStart < 0) runStart = x
                if (!bright && runStart >= 0) {
                    if (longestStart < 0 || x - runStart > longestEnd - longestStart + 1) {
                        longestStart = runStart
                        longestEnd = x - 1
                    }
                    runStart = -1
                }
            }
            if (runStart >= 0 &&
                (longestStart < 0 || xEnd + 1 - runStart > longestEnd - longestStart + 1)
            ) {
                longestStart = runStart
                longestEnd = xEnd
            }
            val runWidth = longestEnd - longestStart + 1
            if (longestStart >= 0 &&
                runWidth in (width * ONLINE_MIN_WIDTH_FRACTION).toInt()..
                    (width * ONLINE_MAX_WIDTH_FRACTION).toInt()
            ) {
                rows += Edge(y, longestStart, longestEnd)
            }
        }
        if (rows.size < 2) return null

        val groups = mutableListOf<MutableList<Edge>>()
        for (edge in rows) {
            val previous = groups.lastOrNull()?.lastOrNull()
            if (previous == null || edge.y - previous.y > ONLINE_EDGE_GROUP_GAP ||
                abs(edge.left - previous.left) > width * ONLINE_EDGE_POSITION_TOLERANCE ||
                abs(edge.right - previous.right) > width * ONLINE_EDGE_POSITION_TOLERANCE
            ) {
                groups += mutableListOf(edge)
            } else {
                groups.last() += edge
            }
        }
        val lines = groups.map { group ->
            Edge(
                group.map { it.y }.average().roundToInt(),
                group.map { it.left }.average().roundToInt(),
                group.map { it.right }.average().roundToInt()
            )
        }

        var best: Pair<Edge, Edge>? = null
        var bestScore = Double.NEGATIVE_INFINITY
        val expectedHeight = height * ONLINE_EXPECTED_HEIGHT_FRACTION
        for (top in lines) {
            for (bottom in lines) {
                if (bottom.y <= top.y) continue
                val gap = bottom.y - top.y
                if (gap !in (height * ONLINE_MIN_HEIGHT_FRACTION).toInt()..
                    (height * ONLINE_MAX_HEIGHT_FRACTION).toInt()
                ) continue
                val edgeDelta = abs(top.left - bottom.left) + abs(top.right - bottom.right)
                if (edgeDelta > width * ONLINE_EDGE_PAIR_TOLERANCE) continue
                val middleX = (top.left + top.right) / 2
                if (middleX < width * 0.72f) continue

                // Verify both vertical sides, not only the two horizontal strokes.
                var verticalMatches = 0
                val sampleStep = maxOf(1, gap / 9)
                for (offset in 0..gap step sampleStep) {
                    val y = (top.y + offset).coerceAtMost(bottom.y)
                    val leftPixel = readPixel(top.left.coerceIn(0, width - 1), y)
                    val rightPixel = readPixel(top.right.coerceIn(0, width - 1), y)
                    if (isBrightPixel(leftPixel)) verticalMatches++
                    if (isBrightPixel(rightPixel)) verticalMatches++
                }
                if (verticalMatches < 4) continue
                val score = top.width + bottom.width -
                    edgeDelta * ONLINE_EDGE_PENALTY -
                    abs(gap - expectedHeight) * ONLINE_HEIGHT_PENALTY
                if (score > bestScore) {
                    bestScore = score
                    best = top to bottom
                }
            }
        }

        val pair = best ?: return null
        val left = (minOf(pair.first.left, pair.second.left) - ONLINE_RECT_PADDING).coerceAtLeast(0)
        val right = (maxOf(pair.first.right, pair.second.right) + ONLINE_RECT_PADDING)
            .coerceAtMost(width - 1)
        val top = (pair.first.y - ONLINE_RECT_PADDING).coerceAtLeast(0)
        val bottom = (pair.second.y + ONLINE_RECT_PADDING).coerceAtMost(height - 1)
        return ScreenRect(left, top, right - left + 1, bottom - top + 1)
    }

    private fun isBrightPixel(pixel: Int): Boolean {
        val red = (pixel ushr 16) and 0xFF
        val green = (pixel ushr 8) and 0xFF
        val blue = pixel and 0xFF
        return red >= LINE_BRIGHTNESS &&
            green >= LINE_BRIGHTNESS &&
            blue >= LINE_BRIGHTNESS
    }

    private fun findHorizontalLines(bitmap: Bitmap): List<HorizontalLine> {
        val width = bitmap.width
        val height = bitmap.height
        val startY = (height * 0.10f).toInt()
        val endY = (height * 0.99f).toInt()
        val minimumRun = (width * MIN_HORIZONTAL_RUN_FRACTION).roundToInt()
        val raw = mutableListOf<HorizontalLine>()
        val rowPixels = IntArray(width)
        for (y in startY until endY) {
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
            var runStart = -1
            var bestStart = -1
            var bestEnd = -1
            for (x in 0 until width) {
                if (isBrightPixel(rowPixels[x])) {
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
                (bestStart < 0 || width - runStart > bestEnd - bestStart + 1)
            ) {
                bestStart = runStart
                bestEnd = width - 1
            }
            if (bestStart >= 0 && bestEnd - bestStart + 1 >= minimumRun) {
                raw += HorizontalLine(y, (bestEnd - bestStart + 1).toDouble() / width,
                    bestStart, bestEnd)
            }
        }
        if (raw.isEmpty()) return emptyList()

        val groups = mutableListOf<MutableList<HorizontalLine>>()
        val edgeTolerance = (width * VIEWPORT_EDGE_TOLERANCE_FRACTION)
            .roundToInt().coerceAtLeast(8)
        for (line in raw) {
            val previous = groups.lastOrNull()?.lastOrNull()
            if (previous == null || line.y - previous.y > LINE_GROUP_GAP ||
                abs(line.left - previous.left) > edgeTolerance ||
                abs(line.right - previous.right) > edgeTolerance
            ) {
                groups += mutableListOf(line)
            } else {
                groups.last() += line
            }
        }
        return groups.map { group ->
            HorizontalLine(
                group[group.size / 2].y,
                group.map { it.coverage }.average(),
                group.map { it.left }.average().roundToInt(),
                group.map { it.right }.average().roundToInt()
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

    private fun detectedProfileFor(size: ScreenSize): InterfaceLayoutProfile? =
        detectedProfile?.takeIf { it.isCompatibleWith(size) }

    fun currentLayout(size: ScreenSize): ScreenLayout {
        val base = observedLayout?.takeIf { it.size == size } ?: estimatedLayout(size)
        val profile = detectedProfileFor(size) ?: return base
        val left = (profile.canvasLeft * size.width).roundToInt().coerceIn(0, size.width - 2)
        val top = (profile.canvasTop * size.height).roundToInt().coerceIn(0, size.height - 2)
        val bottom = (profile.canvasBottom * size.height).roundToInt()
            .coerceIn(top + 1, size.height - 1)
        return base.copy(
            boardRect = ScreenRect(
                left, top, (base.viewportRect.rightExclusive - 1 - left).coerceAtLeast(1),
                bottom - top
            )
        )
    }

    private fun estimatedLayout(size: ScreenSize): ScreenLayout {
        require(size.width > 0 && size.height > 0)
        val header = (size.height * FALLBACK_HEADER_FRACTION).roundToInt()
        val action = (size.height * FALLBACK_ACTION_TOP_FRACTION).roundToInt()
        val navigation = (size.height * FALLBACK_NAVIGATION_TOP_FRACTION).roundToInt()
        val left = (size.width * BOARD_LEFT_FRACTION).roundToInt()
        val top = (header + size.height * BOARD_TOP_AFTER_HEADER_FRACTION).roundToInt()
        val hudTop = (action - size.height * HUD_TOP_OFFSET_FRACTION).roundToInt()
        val bottom = hudTop - 1
        val hudBottom = (action - size.height * HUD_BOTTOM_OFFSET_FRACTION).roundToInt()
        val hudLeft = (size.width * HUD_LEFT_FRACTION).roundToInt()
        val hudRight = (size.width * HUD_RIGHT_FRACTION).roundToInt()
        return ScreenLayout(
            size,
            ScreenRect(left, top, (size.width - 2 - left).coerceAtLeast(1),
                (bottom - top + 1).coerceAtLeast(1)),
            ScreenRect(hudLeft, hudTop, (hudRight - hudLeft).coerceAtLeast(1),
                (hudBottom - hudTop).coerceAtLeast(1)),
            ScreenRect(0, header, size.width, (top - header).coerceAtLeast(1)),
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

    /** Estimated canvas bottom, exclusive, aligned to the coordinate HUD top edge. */
    internal fun estimatedCanvasBottom(size: ScreenSize): Int =
        estimatedLayout(size).coordinateHudRect.top.coerceIn(1, size.height - 1)

    fun colorButton(size: ScreenSize): ScreenPoint =
        colorButton(size, currentLayout(size))

    internal fun colorButton(size: ScreenSize, layout: ScreenLayout): ScreenPoint {
        val profile = detectedProfileFor(size)
        if (profile != null) {
            val rect = profile.colorButton.toPixels(size)
            // The palette glyph is on the right side of the combined swatch/palette control.
            return ScreenPoint(rect.left + rect.width * COLOR_GLYPH_TAP_FRACTION, rect.top + rect.height / 2f)
        }
        return ScreenPoint(size.width * COLOR_BUTTON_X_FRACTION, layout.actionBarCenterY)
    }

    fun placeButton(size: ScreenSize): ScreenPoint =
        placeButton(size, currentLayout(size))

    internal fun placeButton(size: ScreenSize, layout: ScreenLayout): ScreenPoint {
        val profile = detectedProfileFor(size)
        if (profile != null) {
            val rect = profile.placeButton.toPixels(size)
            return ScreenPoint(rect.left + rect.width / 2f, rect.top + rect.height / 2f)
        }
        return ScreenPoint(size.width * PLACE_BUTTON_X_FRACTION, layout.actionBarCenterY)
    }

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
        detectedProfileFor(size)?.let { profile ->
            val rect = profile.paletteGrid.toPixels(size)
            val x = rect.left + rect.width * (position.column + 0.5f) / 4f
            val y = rect.top + rect.height * (position.row + 0.5f) / 4f
            return ScreenPoint(x, y)
        }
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
        val viewport = observedLayout?.takeIf { it.size == size }?.viewportRect
            ?: ScreenRect(0, 0, size.width, size.height)
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                centers += ScreenPoint(
                    viewport.left + viewport.width * SWATCH_X_FALLBACK[column],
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
    ): ScreenPoint {
        val viewport = observedLayout?.takeIf { it.size == size }?.viewportRect
            ?: ScreenRect(0, 0, size.width, size.height)
        return ScreenPoint(
            viewport.left + viewport.width * PALETTE_CLOSE_X_FRACTION,
            firstRowY - rowStep * PALETTE_CLOSE_Y_OFFSET
        )
    }

    /**
     * Finds the four-by-four palette by matching the known palette colors at
     * regularly spaced swatch centers. The row spacing is derived from the
     * horizontal grid pitch, while the first row is searched over the lower
     * portion of the screen. A small neighborhood average tolerates scaling,
     * compression, and the dimming applied to the underlying interface.
     */
    fun paletteOpen(bitmap: Bitmap): Boolean =
        detectPaletteForSetup(bitmap) != null

    internal fun detectPaletteForSetup(bitmap: Bitmap): PaletteGridLayout? {
        val profile = detectedProfileFor(ScreenSize(bitmap.width, bitmap.height))
        val grid = if (profile != null) {
            detectPaletteGrid(bitmap, profile)
        } else {
            detectPaletteGrid(bitmap)
        }
        observedPalette = grid
        return grid
    }

    internal fun detectedPaletteGrid(size: ScreenSize): PaletteGridLayout? =
        observedPalette?.takeIf { it.size == size }

    private fun detectPaletteGrid(
        bitmap: Bitmap,
        profile: InterfaceLayoutProfile
    ): PaletteGridLayout? {
        val size = ScreenSize(bitmap.width, bitmap.height)
        val rect = profile.paletteGrid.toPixels(size)
        val centers = ArrayList<ScreenPoint>(16)
        var matches = 0
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                val x = rect.left + rect.width * (column + 0.5f) / 4f
                val y = rect.top + rect.height * (row + 0.5f) / 4f
                val sample = sampleBitmapColor(bitmap, x.roundToInt(), y.roundToInt())
                    ?: return null
                val expected = RgbSample.fromHex(PaletteGrid.colorAt(row, column)!!)
                if (colorDistance(sample, expected) <= SWATCH_COLOR_TOLERANCE) matches++
                centers += ScreenPoint(x, y)
            }
        }
        // Manual placement is a precise rectangle, so require 15 of 16
        // swatch centers to agree before accepting it as a valid palette.
        if (matches < MIN_MANUAL_SWATCH_MATCHES) return null
        return PaletteGridLayout(size, centers, rect.height / 4f)
    }

    private fun sampleBitmapColor(bitmap: Bitmap, x: Int, y: Int): RgbSample? {
        if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) return null
        val pixel = bitmap.getPixel(x, y)
        return RgbSample(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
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

        val viewport = observedLayout?.takeIf { it.size == size }?.viewportRect
            ?: ScreenRect(0, 0, width, height)
        val xCenters = SWATCH_X_FALLBACK.map { viewport.left + viewport.width * it }
        val horizontalPitch = (xCenters.last() - xCenters.first()) / 3f
        val minRowStep = (horizontalPitch * PALETTE_MIN_ROW_STEP_RATIO).roundToInt()
        val maxRowStep = (horizontalPitch * PALETTE_MAX_ROW_STEP_RATIO).roundToInt()
        val firstYMin = (viewport.top + viewport.height * PALETTE_FIRST_ROW_MIN_FRACTION).roundToInt()
        val firstYMax = (viewport.top + viewport.height * PALETTE_FIRST_ROW_MAX_FRACTION).roundToInt()
        val expectedFirstY = viewport.top + viewport.height * PALETTE_FIRST_ROW_Y_FRACTION
        val expectedStep = viewport.height * PALETTE_ROW_STEP_FRACTION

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
        val size = ScreenSize(bitmap.width, bitmap.height)
        val profileRect = detectedProfileFor(size)?.colorButton?.toPixels(size)
        if (profileRect != null) {
            val y = (profileRect.top + 2).coerceIn(0, bitmap.height - 1)
            var bright = 0
            var samples = 0
            for (index in 0 until COLOR_BUTTON_BORDER_SAMPLES) {
                val x = profileRect.left +
                    (profileRect.width - 1) * index / (COLOR_BUTTON_BORDER_SAMPLES - 1)
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) > 220 && Color.green(pixel) > 220 && Color.blue(pixel) > 220) bright++
                samples++
            }
            return hasColorButtonBorderCoverage(bright, samples)
        }

        // Button width changes with the embedded WebView scale. Search for
        // its framed top edge within the left side of the detected app window.
        val viewport = layout.viewportRect
        val y = (layout.actionBarTopY +
            layout.actionBarHeight * COLOR_BUTTON_BORDER_Y_FRACTION).roundToInt()
            .coerceIn(0, bitmap.height - 1)
        val xStart = viewport.left + (viewport.width * COLOR_BUTTON_SCAN_LEFT).roundToInt()
        val xEnd = viewport.left + (viewport.width * COLOR_BUTTON_SCAN_RIGHT).roundToInt()
        val minimumRun = (viewport.width * COLOR_BUTTON_MIN_RUN_FRACTION).roundToInt()
        val maximumRun = (viewport.width * COLOR_BUTTON_MAX_RUN_FRACTION).roundToInt()
        val run = findBrightRun(bitmap, y, xStart, xEnd, minimumRun, maximumRun)
            ?: return false
        return run.first - viewport.left <= viewport.width * COLOR_BUTTON_MAX_LEFT_FRACTION
    }

    private fun findBrightRun(
        bitmap: Bitmap,
        y: Int,
        startX: Int,
        endX: Int,
        minimumWidth: Int,
        maximumWidth: Int
    ): IntRange? {
        if (y !in 0 until bitmap.height) return null
        val from = startX.coerceIn(0, bitmap.width - 1)
        val to = endX.coerceIn(from, bitmap.width - 1)
        var runStart = -1
        var best: IntRange? = null
        for (x in from..to) {
            val pixel = bitmap.getPixel(x, y)
            val bright = Color.red(pixel) > 220 &&
                Color.green(pixel) > 220 && Color.blue(pixel) > 220
            if (bright && runStart < 0) runStart = x
            if ((!bright || x == to) && runStart >= 0) {
                val runEnd = if (bright && x == to) x else x - 1
                val runWidth = runEnd - runStart + 1
                if (runWidth in minimumWidth..maximumWidth &&
                    (best == null || runWidth > best.last - best.first + 1)
                ) best = runStart..runEnd
                runStart = -1
            }
        }
        return best
    }

    /**
     * The active button body is checked over a wide region. Its red left edge
     * is deliberately not used for visibility because Pixel Battle contracts
     * that fill temporarily when a stored pixel is spent.
     */
    fun placeButtonVisible(bitmap: Bitmap): Boolean {
        val layout = layoutFor(bitmap) ?: return false
        val width = bitmap.width
        val profileRect = detectedProfileFor(ScreenSize(bitmap.width, bitmap.height))?.placeButton?.toPixels(
            ScreenSize(bitmap.width, bitmap.height)
        )
        val top = profileRect?.top ?: layout.actionBarTopY
        val bottom = profileRect?.bottomExclusive ?: layout.navigationTopY
        val viewport = layout.viewportRect
        val left = profileRect?.left ?: (viewport.left + viewport.width * 0.70f).roundToInt()
        val right = profileRect?.rightExclusive
            ?: (viewport.left + viewport.width * 0.98f).roundToInt()
        val barHeight = (bottom - top).coerceAtLeast(1)
        val xPositions = if (profileRect != null) {
            floatArrayOf(.10f, .22f, .34f, .46f, .58f, .70f, .82f, .94f)
        } else {
            floatArrayOf(.70f, .735f, .77f, .805f, .84f, .875f, .91f, .945f, .975f)
        }
        val yPositions = floatArrayOf(.20f, .50f, .80f)
        var bodySamples = 0
        var rowsWithBody = 0
        for (relativeY in yPositions) {
            var rowSamples = 0
            val y = (top + barHeight * relativeY).roundToInt().coerceIn(0, bitmap.height - 1)
            for (relativeX in xPositions) {
                val x = if (profileRect != null) {
                    (left + (right - left) * relativeX).roundToInt().coerceIn(0, width - 1)
                } else {
                    (viewport.left + viewport.width * relativeX).roundToInt()
                        .coerceIn(0, width - 1)
                }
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
        val probe = detectedProfileFor(ScreenSize(bitmap.width, bitmap.height))?.placeRedProbe?.toPixels(
            ScreenSize(bitmap.width, bitmap.height)
        )
        val y = (probe?.let { it.top + it.height / 2 }
            ?: layout.actionBarCenterY.roundToInt()).coerceIn(0, bitmap.height - 1)
        val points = if (probe != null) floatArrayOf(.20f, .50f, .80f)
            else floatArrayOf(.712f, .719f, .726f)
        var redMatches = 0
        for (fraction in points) {
            val x = if (probe != null) {
                (probe.left + probe.width * fraction).roundToInt()
            } else {
                (layout.viewportRect.left + layout.viewportRect.width * fraction).roundToInt()
            }.coerceIn(0, bitmap.width - 1)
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
        val viewport = detectAppViewport(bitmap)
        if (viewport == null) {
            return "Кадр ${bitmap.width}×${bitmap.height}; окно Pixel Battle не найдено: " +
                "не удалось сопоставить три горизонтальные границы одного окна."
        }
        val cropped = if (viewport.left == 0 && viewport.top == 0 &&
            viewport.width == bitmap.width && viewport.height == bitmap.height
        ) bitmap else Bitmap.createBitmap(
            bitmap, viewport.left, viewport.top, viewport.width, viewport.height
        )
        try {
            val viewportHeight = cropped.height
            val lines = findHorizontalLines(cropped)
            val header = lines.firstOrNull {
                it.y in (viewportHeight * 0.08f).toInt()..(viewportHeight * 0.45f).toInt()
            }
            val bottomLines = lines.filter {
                it.y > (viewportHeight * 0.45f).toInt() &&
                    it.y < (viewportHeight * 0.99f).toInt()
            }
            val online = header?.let { findOnlineCounterRect(cropped, it.y) }
            val detected = detectLayout(bitmap)
            val layoutStatus = when {
                header == null -> "не найдена верхняя разделительная линия"
                bottomLines.size < 2 -> "не найдены две нижние разделительные линии"
                online == null -> "не найдена рамка «Онлайн»"
                detected == null -> "найдены элементы, но их геометрия несовместима"
                else -> "найдены"
            }
            val localLayout = detected
            val buttonStatus = if (localLayout != null) {
                "Цвет=${colorButtonVisible(bitmap)}, ПОСТАВИТЬ=${placeButtonVisible(bitmap)}"
            } else {
                "кнопки не проверены: сначала требуется геометрия окна"
            }
            val lineStatus = "верхняя=${header?.y ?: "нет"}, " +
                "нижние=${bottomLines.joinToString("/") { it.y.toString() }}"
            val onlineStatus = online?.let {
                "${it.left + viewport.left},${it.top + viewport.top},${it.width}×${it.height}"
            } ?: "не найдена"
            return "Кадр ${bitmap.width}×${bitmap.height}; окно=${viewport.left},${viewport.top}," +
                "${viewport.width}×${viewport.height}; границы интерфейса=${layoutStatus}; " +
                "${lineStatus}; рамка «Онлайн»=${onlineStatus}; ${buttonStatus}; " +
                "палитра=${paletteOpen(bitmap)}"
        } finally {
            if (cropped !== bitmap) cropped.recycle()
        }
    }

    private fun layoutFor(bitmap: Bitmap): ScreenLayout? {
        val size = ScreenSize(bitmap.width, bitmap.height)
        observedLayout?.takeIf { it.size == size }?.let { return currentLayout(size) }
        val detected = detectLayout(bitmap)
        if (detected != null) {
            observedLayout = detected
            return currentLayout(size)
        }
        // A saved, user-adjusted profile is a valid fallback for this screen.
        // Without it, automation still refuses to guess from estimated bounds.
        return if (detectedProfileFor(size) != null) currentLayout(size) else null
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
    private const val MIN_HORIZONTAL_RUN_FRACTION = 0.35f
    private const val VIEWPORT_EDGE_TOLERANCE_FRACTION = 0.035f
    private const val MIN_VIEWPORT_WIDTH_FRACTION = 0.35f
    private const val MIN_HEADER_TO_ACTION_GAP = 0.28f
    private const val MIN_ACTION_TO_NAV_GAP = 0.035f
    private const val MAX_ACTION_TO_NAV_GAP = 0.15f
    private const val EXPECTED_HEADER_TO_ACTION_GAP = 0.64f
    private const val EXPECTED_ACTION_TO_NAV_GAP = 0.073f
    private const val EXPECTED_HEADER_FRACTION = 0.185f
    private const val EXPECTED_NAVIGATION_FRACTION = 0.93f
    private const val MIN_VIEWPORT_HEIGHT_FRACTION = 0.65f
    private const val VIEWPORT_TOP_TOLERANCE = 0.04f
    private const val LINE_GROUP_GAP = 3

    private const val BOARD_LEFT_FRACTION = 0.13f
    private const val BOARD_TOP_AFTER_HEADER_FRACTION = 0.055f
    private const val HUD_LEFT_FRACTION = 0.02f
    private const val HUD_RIGHT_FRACTION = 0.78f
    private const val HUD_TOP_OFFSET_FRACTION = 0.053f
    private const val HUD_MID_OFFSET_FRACTION = 0.035f
    private const val HUD_BOTTOM_OFFSET_FRACTION = 0.015f
    private const val HUD_SCAN_LEFT_FRACTION = 0.01f
    private const val HUD_SCAN_RIGHT_FRACTION = 0.90f
    private const val HUD_SCAN_TOP_OFFSET = 0.08f
    private const val HUD_SCAN_BOTTOM_OFFSET = 0.005f
    private const val HUD_MIN_LINE_WIDTH_FRACTION = 0.24f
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
    private const val COLOR_GLYPH_TAP_FRACTION = 0.68f
    private const val COLOR_BUTTON_BORDER_LEFT_FRACTION = 0.026f
    private const val COLOR_BUTTON_BORDER_RIGHT_FRACTION = 0.185f
    private const val COLOR_BUTTON_BORDER_Y_FRACTION = 0.22f
    private const val COLOR_BUTTON_BORDER_SAMPLES = 17
    private const val COLOR_BUTTON_SCAN_LEFT = 0.005f
    private const val COLOR_BUTTON_SCAN_RIGHT = 0.24f
    private const val COLOR_BUTTON_MIN_RUN_FRACTION = 0.055f
    private const val COLOR_BUTTON_MAX_RUN_FRACTION = 0.22f
    private const val COLOR_BUTTON_MAX_LEFT_FRACTION = 0.08f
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
    private const val MIN_MANUAL_SWATCH_MATCHES = 15
    private const val ROW_STEP_PREFERENCE = 2.0
    private const val FIRST_ROW_PREFERENCE = 0.25

    private const val BUTTON_BORDER_COVERAGE = 0.70
    private const val BUTTON_BODY_BACKGROUND_DISTANCE = 32.0
    private const val MIN_BUTTON_BODY_SAMPLES_PER_ROW = 2
    private const val MIN_BUTTON_BODY_SAMPLES = 6
    private const val MIN_BUTTON_BODY_ROWS = 2

    private const val ONLINE_SCAN_LEFT_FRACTION = 0.65f
    private const val ONLINE_SCAN_RIGHT_FRACTION = 0.995f
    private const val ONLINE_SCAN_TOP_OFFSET = 0.006f
    private const val ONLINE_SCAN_BOTTOM_OFFSET = 0.075f
    private const val ONLINE_MIN_WIDTH_FRACTION = 0.14f
    private const val ONLINE_MAX_WIDTH_FRACTION = 0.35f
    private const val ONLINE_MIN_HEIGHT_FRACTION = 0.025f
    private const val ONLINE_MAX_HEIGHT_FRACTION = 0.06f
    private const val ONLINE_EXPECTED_HEIGHT_FRACTION = 0.038f
    private const val ONLINE_EDGE_GROUP_GAP = 3
    private const val ONLINE_EDGE_POSITION_TOLERANCE = 0.025f
    private const val ONLINE_EDGE_PAIR_TOLERANCE = 0.035f
    private const val ONLINE_EDGE_PENALTY = 6.0
    private const val ONLINE_HEIGHT_PENALTY = 1.0
    private const val ONLINE_RECT_PADDING = 2

    private const val FALLBACK_HEADER_FRACTION = 0.185f
    private const val FALLBACK_ACTION_TOP_FRACTION = 0.805f
    private const val FALLBACK_NAVIGATION_TOP_FRACTION = 0.878f
    private const val FALLBACK_PALETTE_CLOSE_Y_FRACTION = 0.675f
}
