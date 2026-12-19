package app.pix.automation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Finds the user's 2×2 calibration marker in a screenshot of the Pixel Battle
 * board and measures the cell pitch from the centers of its four swatches.
 *
 * Marker order:
 *   red    blue
 *   yellow green
 *
 * The marker must have a black (#070710) margin at least one game cell wide
 * on every side. The detector deliberately rejects ambiguous matches.
 */
object BoardScaleCalibrator {
    data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        val rightExclusive: Int get() = left + width
        val bottomExclusive: Int get() = top + height
    }

    data class Marker(
        val cellWidth: Double,
        val cellHeight: Double,
        val bounds: Bounds
    )

    sealed interface Detection {
        data class Found(val marker: Marker) : Detection
        data object NotFound : Detection
        data object Ambiguous : Detection
    }

    enum class Advice {
        SHRINK_MAP,
        ENLARGE_MAP,
        MATCH,
        CHECK_PROPORTIONS
    }

    private data class Component(
        val color: Int,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val area: Int
    ) {
        val rightExclusive: Int get() = left + width
        val bottomExclusive: Int get() = top + height
        val centerX: Double get() = left + (width - 1) / 2.0
        val centerY: Double get() = top + (height - 1) / 2.0
    }

    private val markerColors = intArrayOf(
        0xFFEF4444.toInt(), // red, top-left
        0xFF3B82F6.toInt(), // blue, top-right
        0xFFFACC15.toInt(), // yellow, bottom-left
        0xFF22C55E.toInt()  // green, bottom-right
    )

    private const val BACKGROUND = 0xFF070710.toInt()
    private const val MARKER_COLOR_TOLERANCE = 58.0
    private const val BACKGROUND_TOLERANCE = 22.0
    private const val MIN_COMPONENT_SIDE_PX = 2
    private const val MIN_COMPONENT_DENSITY = 0.42
    private const val GEOMETRY_TOLERANCE_RATIO = 0.18
    private const val MIN_BACKGROUND_RING_RATIO = 0.88
    private const val DEFAULT_SCALE_TOLERANCE_RATIO = 0.05
    private const val MIN_SCALE_TOLERANCE_PX = 0.75

    /**
     * [pixels] is a row-major ARGB screenshot. [searchArea] is restricted to
     * the central board viewport to avoid matching palette/UI controls.
     */
    fun detect(
        screenWidth: Int,
        screenHeight: Int,
        pixels: IntArray,
        searchArea: Bounds
    ): Detection {
        if (screenWidth <= 0 || screenHeight <= 0 ||
            pixels.size != screenWidth * screenHeight ||
            searchArea.left < 0 || searchArea.top < 0 ||
            searchArea.width <= 0 || searchArea.height <= 0 ||
            searchArea.rightExclusive > screenWidth ||
            searchArea.bottomExclusive > screenHeight
        ) return Detection.NotFound

        val regionWidth = searchArea.width
        val regionHeight = searchArea.height
        val regionSizeLong = regionWidth.toLong() * regionHeight.toLong()
        if (regionSizeLong <= 0L || regionSizeLong > Int.MAX_VALUE) return Detection.NotFound
        val regionSize = regionSizeLong.toInt()

        // Cache marker-color classes. Visited pixels are cleared during the
        // flood fill; the original screenshot remains available for ring checks.
        val classes = ByteArray(regionSize)
        for (y in 0 until regionHeight) {
            val sourceOffset = (searchArea.top + y) * screenWidth + searchArea.left
            val targetOffset = y * regionWidth
            for (x in 0 until regionWidth) {
                classes[targetOffset + x] = classifyMarkerColor(pixels[sourceOffset + x]).toByte()
            }
        }

        // Heal isolated one-pixel capture gaps inside a swatch. Only bridge
        // a pixel when the same marker color is present on opposite sides;
        // this avoids freely growing colored regions into the black margin.
        val originalClasses = classes.copyOf()
        for (y in 1 until regionHeight - 1) {
            for (x in 1 until regionWidth - 1) {
                val index = y * regionWidth + x
                if (originalClasses[index].toInt() != 0) continue
                val horizontal = originalClasses[index - 1].toInt()
                val vertical = originalClasses[index - regionWidth].toInt()
                val bridged = when {
                    horizontal != 0 && horizontal == originalClasses[index + 1].toInt() -> horizontal
                    vertical != 0 && vertical == originalClasses[index + regionWidth].toInt() -> vertical
                    else -> 0
                }
                if (bridged != 0) classes[index] = bridged.toByte()
            }
        }

        val queue = IntArray(regionSize)
        val componentsByColor = Array(4) { mutableListOf<Component>() }

        for (start in 0 until regionSize) {
            val color = classes[start].toInt()
            if (color == 0) continue

            var head = 0
            var tail = 0
            queue[tail++] = start
            classes[start] = 0

            var minX = start % regionWidth
            var maxX = minX
            var minY = start / regionWidth
            var maxY = minY
            var area = 0

            while (head < tail) {
                val index = queue[head++]
                val x = index % regionWidth
                val y = index / regionWidth
                area++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                if (x > 0) enqueueIfSame(classes, queue, tail, index - 1, color).also { tail = it }
                if (x + 1 < regionWidth) enqueueIfSame(classes, queue, tail, index + 1, color).also { tail = it }
                if (y > 0) enqueueIfSame(classes, queue, tail, index - regionWidth, color).also { tail = it }
                if (y + 1 < regionHeight) enqueueIfSame(classes, queue, tail, index + regionWidth, color).also { tail = it }
            }

            val componentWidth = maxX - minX + 1
            val componentHeight = maxY - minY + 1
            val density = area.toDouble() / (componentWidth * componentHeight)
            if (componentWidth >= MIN_COMPONENT_SIDE_PX &&
                componentHeight >= MIN_COMPONENT_SIDE_PX &&
                density >= MIN_COMPONENT_DENSITY
            ) {
                componentsByColor[color - 1].add(
                    Component(
                        color = color - 1,
                        left = searchArea.left + minX,
                        top = searchArea.top + minY,
                        width = componentWidth,
                        height = componentHeight,
                        area = area
                    )
                )
            }
        }

        if (componentsByColor.any { it.isEmpty() }) return Detection.NotFound

        val candidates = mutableListOf<Marker>()
        val reds = componentsByColor[0]
        val blues = componentsByColor[1]
        val yellows = componentsByColor[2]
        val greens = componentsByColor[3]

        for (red in reds) {
            for (blue in blues) {
                if (!sameRow(red, blue) || !rightOf(blue, red)) continue
                val topPitch = blue.centerX - red.centerX
                if (!plausiblePitch(topPitch)) continue

                for (yellow in yellows) {
                    if (!sameColumn(red, yellow) || !below(yellow, red)) continue
                    val leftPitch = yellow.centerY - red.centerY
                    if (!plausiblePitch(leftPitch)) continue

                    for (green in greens) {
                        if (!sameRow(yellow, green) || !sameColumn(blue, green)) continue
                        if (!rightOf(green, yellow) || !below(green, blue)) continue

                        val bottomPitch = green.centerX - yellow.centerX
                        val rightPitch = green.centerY - blue.centerY
                        val cellWidth = (topPitch + bottomPitch) / 2.0
                        val cellHeight = (leftPitch + rightPitch) / 2.0

                        if (!closeEnough(topPitch, bottomPitch, GEOMETRY_TOLERANCE_RATIO) ||
                            !closeEnough(leftPitch, rightPitch, GEOMETRY_TOLERANCE_RATIO) ||
                            !closeEnough(cellWidth, cellHeight, 0.15) ||
                            !componentSizesConsistent(red, blue, yellow, green, cellWidth, cellHeight)
                        ) continue

                        val markerLeft = minOf(red.left, yellow.left)
                        val markerTop = minOf(red.top, blue.top)
                        val markerRight = maxOf(blue.rightExclusive, green.rightExclusive)
                        val markerBottom = maxOf(yellow.bottomExclusive, green.bottomExclusive)
                        val markerBounds = Bounds(
                            markerLeft,
                            markerTop,
                            markerRight - markerLeft,
                            markerBottom - markerTop
                        )

                        if (!hasBlackMargin(
                                screenWidth, screenHeight, pixels, searchArea,
                                markerBounds, cellWidth, cellHeight
                            )
                        ) continue

                        candidates.add(Marker(cellWidth, cellHeight, markerBounds))
                    }
                }
            }
        }

        return when (candidates.size) {
            0 -> Detection.NotFound
            1 -> Detection.Found(candidates.single())
            else -> Detection.Ambiguous
        }
    }

    /**
     * Compares displayed template-cell dimensions with measured game-cell
     * pitch. Advice intentionally describes the Pixel Battle map zoom:
     * template smaller -> shrink map; template larger -> enlarge map.
     */
    fun compare(
        templateCellWidth: Double,
        templateCellHeight: Double,
        gameCellWidth: Double,
        gameCellHeight: Double,
        toleranceRatio: Double = DEFAULT_SCALE_TOLERANCE_RATIO
    ): Advice {
        if (templateCellWidth <= 0.0 || templateCellHeight <= 0.0 ||
            gameCellWidth <= 0.0 || gameCellHeight <= 0.0
        ) return Advice.CHECK_PROPORTIONS

        val toleranceX = max(MIN_SCALE_TOLERANCE_PX, gameCellWidth * toleranceRatio)
        val toleranceY = max(MIN_SCALE_TOLERANCE_PX, gameCellHeight * toleranceRatio)
        val differenceX = templateCellWidth - gameCellWidth
        val differenceY = templateCellHeight - gameCellHeight

        return when {
            differenceX < -toleranceX && differenceY < -toleranceY -> Advice.SHRINK_MAP
            differenceX > toleranceX && differenceY > toleranceY -> Advice.ENLARGE_MAP
            abs(differenceX) <= toleranceX && abs(differenceY) <= toleranceY -> Advice.MATCH
            else -> Advice.CHECK_PROPORTIONS
        }
    }

    private fun enqueueIfSame(
        classes: ByteArray,
        queue: IntArray,
        tail: Int,
        index: Int,
        color: Int
    ): Int {
        if (classes[index].toInt() != color) return tail
        classes[index] = 0
        queue[tail] = index
        return tail + 1
    }

    private fun classifyMarkerColor(argb: Int): Int {
        var bestIndex = -1
        var bestDistance = Double.POSITIVE_INFINITY
        for (index in markerColors.indices) {
            val distance = colorDistance(argb, markerColors[index])
            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = index
            }
        }
        return if (bestDistance <= MARKER_COLOR_TOLERANCE) bestIndex + 1 else 0
    }

    private fun isBackground(argb: Int): Boolean =
        colorDistance(argb, BACKGROUND) <= BACKGROUND_TOLERANCE

    private fun colorDistance(first: Int, second: Int): Double {
        val dr = ((first shr 16) and 0xFF) - ((second shr 16) and 0xFF)
        val dg = ((first shr 8) and 0xFF) - ((second shr 8) and 0xFF)
        val db = (first and 0xFF) - (second and 0xFF)
        return sqrt(0.299 * dr * dr + 0.587 * dg * dg + 0.114 * db * db)
    }

    private fun plausiblePitch(pitch: Double): Boolean = pitch >= MIN_COMPONENT_SIDE_PX

    private fun rightOf(first: Component, second: Component): Boolean =
        first.centerX > second.centerX

    private fun below(first: Component, second: Component): Boolean =
        first.centerY > second.centerY

    private fun sameRow(first: Component, second: Component): Boolean =
        abs(first.centerY - second.centerY) <= max(0.75, first.height * 0.18)

    private fun sameColumn(first: Component, second: Component): Boolean =
        abs(first.centerX - second.centerX) <= max(0.75, first.width * 0.18)

    private fun closeEnough(first: Double, second: Double, ratio: Double): Boolean =
        abs(first - second) <= max(0.75, (first + second) / 2.0 * ratio)

    private fun componentSizesConsistent(
        red: Component,
        blue: Component,
        yellow: Component,
        green: Component,
        pitchX: Double,
        pitchY: Double
    ): Boolean {
        val components = listOf(red, blue, yellow, green)
        val expectedWidth = components.map { it.width.toDouble() }.average()
        val expectedHeight = components.map { it.height.toDouble() }.average()
        return components.all {
            closeEnough(it.width.toDouble(), expectedWidth, GEOMETRY_TOLERANCE_RATIO) &&
                closeEnough(it.height.toDouble(), expectedHeight, GEOMETRY_TOLERANCE_RATIO) &&
                closeEnough(it.width.toDouble(), pitchX, 0.30) &&
                closeEnough(it.height.toDouble(), pitchY, 0.30)
        }
    }

    private fun hasBlackMargin(
        screenWidth: Int,
        screenHeight: Int,
        pixels: IntArray,
        searchArea: Bounds,
        marker: Bounds,
        cellWidth: Double,
        cellHeight: Double
    ): Boolean {
        val marginX = cellWidth.toInt().coerceAtLeast(1)
        val marginY = cellHeight.toInt().coerceAtLeast(1)
        val outerLeft = marker.left - marginX
        val outerTop = marker.top - marginY
        val outerRight = marker.rightExclusive + marginX
        val outerBottom = marker.bottomExclusive + marginY

        if (outerLeft < searchArea.left || outerTop < searchArea.top ||
            outerRight > searchArea.rightExclusive || outerBottom > searchArea.bottomExclusive ||
            outerLeft < 0 || outerTop < 0 ||
            outerRight > screenWidth || outerBottom > screenHeight
        ) return false

        // Validate the four side bands and four corner blocks independently.
        // An aggregate percentage could otherwise hide a completely missing
        // corner/side behind the large amount of black pixels elsewhere.
        val zones = arrayOf(
            intArrayOf(outerLeft, outerTop, marker.left, marker.top),
            intArrayOf(marker.left, outerTop, marker.rightExclusive, marker.top),
            intArrayOf(marker.rightExclusive, outerTop, outerRight, marker.top),
            intArrayOf(outerLeft, marker.top, marker.left, marker.bottomExclusive),
            intArrayOf(marker.rightExclusive, marker.top, outerRight, marker.bottomExclusive),
            intArrayOf(outerLeft, marker.bottomExclusive, marker.left, outerBottom),
            intArrayOf(marker.left, marker.bottomExclusive, marker.rightExclusive, outerBottom),
            intArrayOf(marker.rightExclusive, marker.bottomExclusive, outerRight, outerBottom)
        )

        for (zone in zones) {
            if (!isMostlyBackground(
                    screenWidth, pixels,
                    zone[0], zone[1], zone[2], zone[3]
                )
            ) return false
        }
        return true
    }

    private fun isMostlyBackground(
        screenWidth: Int,
        pixels: IntArray,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): Boolean {
        val area = (right - left) * (bottom - top)
        if (area <= 0) return false
        var background = 0
        for (y in top until bottom) {
            val rowOffset = y * screenWidth
            for (x in left until right) {
                if (isBackground(pixels[rowOffset + x])) background++
            }
        }
        return background.toDouble() / area >= MIN_BACKGROUND_RING_RATIO
    }
}
