package app.pix.automation

import app.pix.model.BoardColorRecognition
import app.pix.model.RgbSample
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds the user's 5-by-5 L-shaped calibration mark:
 * five same-color cells upward and five to the right, sharing the corner cell.
 *
 * The shared lower-left cell defines the template anchor. The distance between
 * the first and fifth cell centers on each arm defines the cell pitch.
 */
object BoardScaleCalibrator {
    data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        val rightExclusive: Int get() = left + width
        val bottomExclusive: Int get() = top + height
    }

    data class Alignment(
        val cellWidth: Double,
        val cellHeight: Double,
        val leftGridLine: Double,
        val bottomGridLine: Double,
        val horizontalConfidence: Double,
        val verticalConfidence: Double
    )

    sealed interface Detection {
        data class Found(val alignment: Alignment) : Detection
        data object NotFound : Detection
    }

    private data class Candidate(
        val alignment: Alignment,
        val confidence: Double,
        val componentSize: Int
    )

    private val markerColors = BoardColorRecognition.paletteHex.map(RgbSample::fromHex)

    private const val MIN_CELL_PITCH = 1.8
    private const val MAX_CELL_PITCH = 120.0
    private const val COLOR_EXACT_LIMIT = 11.0
    private const val DARKENED_RESIDUAL_LIMIT = 10.0
    private const val MIN_DARKENING_FACTOR = 0.35
    private const val MAX_DARKENING_FACTOR = 0.98
    private const val MIN_EXPECTED_CELL_MATCH = 0.60
    private const val MAX_UNEXPECTED_CELL_MATCH = 0.25

    fun detectCornerMarker(
        screenWidth: Int,
        screenHeight: Int,
        pixels: IntArray,
        searchArea: Bounds,
        ignoredAreas: List<Bounds> = emptyList()
    ): Detection {
        if (screenWidth <= 0 || screenHeight <= 0 ||
            pixels.size != screenWidth * screenHeight ||
            searchArea.left < 0 || searchArea.top < 0 ||
            searchArea.width < 16 || searchArea.height < 16 ||
            searchArea.rightExclusive > screenWidth ||
            searchArea.bottomExclusive > screenHeight
        ) return Detection.NotFound

        val areaSizeLong = searchArea.width.toLong() * searchArea.height.toLong()
        if (areaSizeLong <= 0L || areaSizeLong > Int.MAX_VALUE) return Detection.NotFound
        val areaSize = areaSizeLong.toInt()
        val width = searchArea.width
        val height = searchArea.height
        val ignored = BooleanArray(areaSize)

        for (area in ignoredAreas) {
            val left = maxOf(area.left, searchArea.left)
            val top = maxOf(area.top, searchArea.top)
            val right = minOf(area.rightExclusive, searchArea.rightExclusive)
            val bottom = minOf(area.bottomExclusive, searchArea.bottomExclusive)
            if (right <= left || bottom <= top) continue
            for (y in top until bottom) {
                val row = (y - searchArea.top) * width
                for (x in left until right) ignored[row + x - searchArea.left] = true
            }
        }

        // Classify palette-colored pixels once. A selected-cell tint is also
        // mapped back to its underlying palette color, so a selection frame
        // does not automatically break the marker into separate components.
        val labels = IntArray(areaSize) { -1 }
        for (y in 0 until height) {
            val screenRow = (searchArea.top + y) * screenWidth
            val row = y * width
            for (x in 0 until width) {
                val index = row + x
                if (ignored[index]) continue
                labels[index] = classifyMarkerColor(pixels[screenRow + searchArea.left + x])
            }
        }

        // Bridge one-pixel antialiasing/grid gaps while keeping boundaries
        // between different colors ambiguous rather than merging them.
        val expandedLabels = IntArray(areaSize) { -1 }
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val colorId = labels[row + x]
                if (colorId < 0) continue
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny !in 0 until height) continue
                    val nextRow = ny * width
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx !in 0 until width) continue
                        val next = nextRow + nx
                        if (ignored[next]) continue
                        val previous = expandedLabels[next]
                        expandedLabels[next] = when {
                            previous == -1 || previous == colorId -> colorId
                            else -> -2
                        }
                    }
                }
            }
        }

        val visited = BooleanArray(areaSize)
        val queue = IntArray(areaSize)
        var best: Candidate? = null

        for (start in 0 until areaSize) {
            val colorId = expandedLabels[start]
            if (colorId < 0 || visited[start]) continue

            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            var minX = start % width
            var maxX = minX
            var minY = start / width
            var maxY = minY

            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                minX = minOf(minX, x)
                maxX = maxOf(maxX, x)
                minY = minOf(minY, y)
                maxY = maxOf(maxY, y)

                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny !in 0 until height) continue
                    val nextRow = ny * width
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        if (nx !in 0 until width) continue
                        val next = nextRow + nx
                        if (!visited[next] && expandedLabels[next] == colorId) {
                            visited[next] = true
                            queue[tail++] = next
                        }
                    }
                }
            }

            val componentWidth = maxX - minX + 1
            val componentHeight = maxY - minY + 1
            if (tail < 24 || componentWidth < 8 || componentHeight < 8) continue

            val columnCounts = IntArray(componentWidth)
            val rowCounts = IntArray(componentHeight)
            for (position in 0 until tail) {
                val index = queue[position]
                columnCounts[index % width - minX]++
                rowCounts[index / width - minY]++
            }

            val verticalThreshold = (columnCounts.maxOrNull()!! +
                columnCounts.minOrNull()!!) / 2.0
            val horizontalThreshold = (rowCounts.maxOrNull()!! +
                rowCounts.minOrNull()!!) / 2.0

            var verticalArmThickness = 0
            while (verticalArmThickness < componentWidth &&
                columnCounts[verticalArmThickness] > verticalThreshold
            ) verticalArmThickness++

            var horizontalArmThickness = 0
            while (horizontalArmThickness < componentHeight &&
                rowCounts[componentHeight - 1 - horizontalArmThickness] > horizontalThreshold
            ) horizontalArmThickness++

            if (verticalArmThickness < 2 || horizontalArmThickness < 2 ||
                verticalArmThickness > componentWidth * 0.40 ||
                horizontalArmThickness > componentHeight * 0.40
            ) continue

            // The horizontal arm spans four cell intervals beyond the vertical
            // arm's thickness; likewise for the vertical arm.
            val cellWidth = (componentWidth - verticalArmThickness) / 4.0
            val cellHeight = (componentHeight - horizontalArmThickness) / 4.0
            val averagePitch = (cellWidth + cellHeight) / 2.0
            if (cellWidth !in MIN_CELL_PITCH..MAX_CELL_PITCH ||
                cellHeight !in MIN_CELL_PITCH..MAX_CELL_PITCH ||
                abs(cellWidth - cellHeight) > maxOf(0.75, averagePitch * 0.18)
            ) continue

            // Recover the centers of the shared corner cell from the two arm
            // thicknesses. The one-pixel dilation cancels out in these centers.
            val cornerCenterX = minX + verticalArmThickness / 2.0
            val cornerCenterY = minY + componentHeight - horizontalArmThickness / 2.0

            val initialTopCenterY = cornerCenterY - 4.0 * cellHeight

            // Refine the geometry from the actual pixels inside each of the
            // nine expected cells. The bottom arm supplies five X observations;
            // the left arm supplies five Y observations. Linear regression
            // averages rasterization noise instead of trusting component bounds.
            val horizontalCenters = mutableListOf<Pair<Double, Double>>()
            val verticalCenters = mutableListOf<Pair<Double, Double>>()
            for (step in 0 until 5) {
                val expectedX = cornerCenterX + step * cellWidth
                val expectedY = initialTopCenterY + 4.0 * cellHeight
                val measuredX = measureCellCenter(
                    labels, width, height, colorId,
                    expectedX, expectedY, cellWidth, cellHeight, horizontal = true
                ) ?: continue
                horizontalCenters += step.toDouble() to measuredX

                val verticalExpectedX = cornerCenterX
                val verticalExpectedY = initialTopCenterY + step * cellHeight
                val measuredY = measureCellCenter(
                    labels, width, height, colorId,
                    verticalExpectedX, verticalExpectedY,
                    cellWidth, cellHeight, horizontal = false
                ) ?: continue
                verticalCenters += step.toDouble() to measuredY
            }
            if (horizontalCenters.size != 5 || verticalCenters.size != 5) continue

            val horizontalFit = fitLine(horizontalCenters) ?: continue
            val verticalFit = fitLine(verticalCenters) ?: continue
            val refinedCellWidth = horizontalFit.first
            val refinedCellHeight = verticalFit.first
            val refinedCornerCenterX = horizontalFit.second
            val refinedCornerCenterY = verticalFit.second + 4.0 * refinedCellHeight
            val refinedTopCenterY = refinedCornerCenterY - 4.0 * refinedCellHeight

            val refinedAveragePitch = (refinedCellWidth + refinedCellHeight) / 2.0
            if (refinedCellWidth !in MIN_CELL_PITCH..MAX_CELL_PITCH ||
                refinedCellHeight !in MIN_CELL_PITCH..MAX_CELL_PITCH ||
                abs(refinedCellWidth - refinedCellHeight) >
                    maxOf(0.75, refinedAveragePitch * 0.18)
            ) continue

            val sampleRadiusX = floor(refinedCellWidth * 0.18).toInt().coerceAtLeast(0)
            val sampleRadiusY = floor(refinedCellHeight * 0.18).toInt().coerceAtLeast(0)
            var minimumHorizontalMatch = 1.0
            var minimumVerticalMatch = 1.0
            var maximumUnexpectedMatch = 0.0
            var valid = true

            // Re-check all nine marked cells and all sixteen empty cells at
            // the refined geometry. A false or partial pattern is rejected.
            for (row in 0 until 5) {
                for (column in 0 until 5) {
                    // Geometry is expressed in continuous pixel-center
                    // coordinates; floor selects the pixel containing that center.
                    val centerX = floor(refinedCornerCenterX + column * refinedCellWidth).toInt()
                    val centerY = floor(refinedTopCenterY + row * refinedCellHeight).toInt()
                    val fraction = matchingFraction(
                        labels, width, height, colorId,
                        centerX, centerY, sampleRadiusX, sampleRadiusY
                    )
                    val expected = column == 0 || row == 4
                    if (expected) {
                        if (row == 4) minimumHorizontalMatch = minOf(minimumHorizontalMatch, fraction)
                        if (column == 0) minimumVerticalMatch = minOf(minimumVerticalMatch, fraction)
                        if (fraction < MIN_EXPECTED_CELL_MATCH) valid = false
                    } else {
                        maximumUnexpectedMatch = maxOf(maximumUnexpectedMatch, fraction)
                        if (fraction > MAX_UNEXPECTED_CELL_MATCH) valid = false
                    }
                }
            }
            if (!valid) continue

            val leftGridLine = searchArea.left + refinedCornerCenterX - refinedCellWidth / 2.0
            val bottomGridLine = searchArea.top + refinedCornerCenterY + refinedCellHeight / 2.0
            val horizontalConfidence = (minimumHorizontalMatch -
                maximumUnexpectedMatch * 0.25).coerceIn(0.0, 1.0)
            val verticalConfidence = (minimumVerticalMatch -
                maximumUnexpectedMatch * 0.25).coerceIn(0.0, 1.0)
            val confidence = minOf(horizontalConfidence, verticalConfidence)
            val candidate = Candidate(
                alignment = Alignment(
                    cellWidth = refinedCellWidth,
                    cellHeight = refinedCellHeight,
                    leftGridLine = leftGridLine,
                    bottomGridLine = bottomGridLine,
                    horizontalConfidence = horizontalConfidence,
                    verticalConfidence = verticalConfidence
                ),
                confidence = confidence,
                componentSize = tail
            )
            if (best == null ||
                candidate.confidence > best!!.confidence ||
                (candidate.confidence == best!!.confidence &&
                    candidate.componentSize > best!!.componentSize)
            ) best = candidate
        }

        return best?.let { Detection.Found(it.alignment) } ?: Detection.NotFound
    }

    /**
     * Measures the center of one marker cell using only its interior pixels.
     * Coordinates are returned in continuous screen-pixel space (pixel centers
     * are shifted by +0.5 so the result describes the cell's geometric center).
     */
    private fun measureCellCenter(
        labels: IntArray,
        width: Int,
        height: Int,
        colorId: Int,
        expectedX: Double,
        expectedY: Double,
        pitchX: Double,
        pitchY: Double,
        horizontal: Boolean
    ): Double? {
        val radiusX = floor(pitchX * 0.30).toInt().coerceAtLeast(0)
        val radiusY = floor(pitchY * 0.30).toInt().coerceAtLeast(0)
        // expectedX/expectedY describe geometric coordinates (pixel centers
        // are x + 0.5 / y + 0.5). Convert them to containing pixel indices
        // with floor; roundToInt shifts exact half-pixel centers into the
        // neighbouring cell, which breaks 2 px pitches and fractional grids.
        val centerX = floor(expectedX).toInt()
        val centerY = floor(expectedY).toInt()
        var sum = 0.0
        var count = 0
        for (y in centerY - radiusY..centerY + radiusY) {
            if (y !in 0 until height) continue
            for (x in centerX - radiusX..centerX + radiusX) {
                if (x !in 0 until width || labels[y * width + x] != colorId) continue
                sum += if (horizontal) x + 0.5 else y + 0.5
                count++
            }
        }
        val windowArea = (radiusX * 2 + 1) * (radiusY * 2 + 1)
        if (count < maxOf(1, (windowArea * 0.30).roundToInt())) return null
        return sum / count
    }

    /** Returns slope and intercept for y = slope*x + intercept. */
    private fun fitLine(points: List<Pair<Double, Double>>): Pair<Double, Double>? {
        if (points.size < 3) return null
        val meanX = points.sumOf { it.first } / points.size
        val meanY = points.sumOf { it.second } / points.size
        var covariance = 0.0
        var variance = 0.0
        for ((x, y) in points) {
            covariance += (x - meanX) * (y - meanY)
            variance += (x - meanX) * (x - meanX)
        }
        if (variance <= 0.0) return null
        val slope = covariance / variance
        val intercept = meanY - slope * meanX
        if (!slope.isFinite() || !intercept.isFinite()) return null
        return slope to intercept
    }

    private fun matchingFraction(
        labels: IntArray,
        width: Int,
        height: Int,
        colorId: Int,
        centerX: Int,
        centerY: Int,
        radiusX: Int,
        radiusY: Int
    ): Double {
        var matching = 0
        var total = 0
        for (y in centerY - radiusY..centerY + radiusY) {
            if (y !in 0 until height) continue
            for (x in centerX - radiusX..centerX + radiusX) {
                if (x !in 0 until width) continue
                total++
                if (labels[y * width + x] == colorId) matching++
            }
        }
        return if (total == 0) 0.0 else matching.toDouble() / total
    }

    /**
     * Return the nearest palette index for a flat or darkened palette pixel.
     * The almost-black palette entry is accepted only as an exact match because
     * the untouched canvas background is itself almost black.
     */
    private fun classifyMarkerColor(color: Int): Int {
        val sample = RgbSample(
            (color shr 16) and 0xFF,
            (color shr 8) and 0xFF,
            color and 0xFF
        )

        var nearestIndex = -1
        var nearestDistance = Double.POSITIVE_INFINITY
        for (index in markerColors.indices) {
            val distance = colorDistance(sample, markerColors[index])
            if (distance < nearestDistance) {
                nearestDistance = distance
                nearestIndex = index
            }
        }

        if (nearestIndex == 0) {
            return if (nearestDistance <= 5.5) 0 else -1
        }
        if (nearestDistance <= COLOR_EXACT_LIMIT) return nearestIndex

        var darkenedIndex = -1
        var bestResidual = Double.POSITIVE_INFINITY
        for (index in 1 until markerColors.size) {
            val base = markerColors[index]
            val length = dot(base, base)
            if (length <= 0.0) continue
            val factor = (dot(sample, base) / length).coerceIn(0.0, 1.0)
            if (factor !in MIN_DARKENING_FACTOR..MAX_DARKENING_FACTOR) continue
            val predicted = RgbSample(
                (base.red * factor).roundToInt().coerceIn(0, 255),
                (base.green * factor).roundToInt().coerceIn(0, 255),
                (base.blue * factor).roundToInt().coerceIn(0, 255)
            )
            val residual = colorDistance(sample, predicted)
            if (residual <= DARKENED_RESIDUAL_LIMIT && residual < bestResidual) {
                bestResidual = residual
                darkenedIndex = index
            }
        }
        return darkenedIndex
    }

    private fun dot(a: RgbSample, b: RgbSample): Double =
        a.red.toDouble() * b.red +
            a.green.toDouble() * b.green +
            a.blue.toDouble() * b.blue

    private fun colorDistance(a: RgbSample, b: RgbSample): Double {
        val red = a.red - b.red
        val green = a.green - b.green
        val blue = a.blue - b.blue
        return sqrt(0.299 * red * red + 0.587 * green * green + 0.114 * blue * blue)
    }
}
