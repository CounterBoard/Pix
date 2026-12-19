package app.pix.automation

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Finds the repeated square-cell lattice directly on the Pixel Battle canvas.
 *
 * The overlay is anchored at the lower-left lattice intersection: its lower-left
 * corner is placed on that game-grid intersection, then its width and height
 * are calculated from the measured cell pitch and the template grid dimensions.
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

    private data class PeriodEstimate(
        val pitch: Double,
        val correlation: Double,
        val phase: Double,
        val phaseConcentration: Double
    )

    private const val MIN_CELL_PITCH = 2.0
    private const val MAX_CELL_PITCH = 40.0
    private const val PITCH_SEARCH_STEP = 0.25
    private const val MIN_PERIOD_CORRELATION = 0.32
    private const val MIN_PHASE_CONCENTRATION = 1.55
    private const val MIN_EDGE_DIFFERENCE = 28

    fun detectGrid(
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

        // Sum color edges along each display column/row. A real cell lattice
        // produces periodic peaks even when neighboring cells have different
        // colors and there are no explicit grid-line pixels.
        val verticalEdges = DoubleArray(width)
        val horizontalEdges = DoubleArray(height)
        for (y in 0 until height) {
            val row = y * width
            val screenRow = (searchArea.top + y) * screenWidth
            for (x in 1 until width) {
                val index = row + x
                if (ignored[index] || ignored[index - 1]) continue
                val difference = colorDifference(
                    pixels[screenRow + x],
                    pixels[screenRow + x - 1]
                )
                if (difference >= MIN_EDGE_DIFFERENCE) verticalEdges[x] += difference.toDouble()
            }
        }
        for (y in 1 until height) {
            val row = y * width
            val previousRow = row - width
            val screenRow = (searchArea.top + y) * screenWidth
            val previousScreenRow = screenRow - screenWidth
            for (x in 0 until width) {
                val index = row + x
                if (ignored[index] || ignored[previousRow + x]) continue
                val difference = colorDifference(
                    pixels[screenRow + x],
                    pixels[previousScreenRow + x]
                )
                if (difference >= MIN_EDGE_DIFFERENCE) horizontalEdges[y] += difference.toDouble()
            }
        }

        val horizontal = findPeriod(verticalEdges) ?: return Detection.NotFound
        val vertical = findPeriod(horizontalEdges) ?: return Detection.NotFound
        val averagePitch = (horizontal.pitch + vertical.pitch) / 2.0
        if (abs(horizontal.pitch - vertical.pitch) > maxOf(0.9, averagePitch * 0.18)) {
            return Detection.NotFound
        }

        // Pick the first detected vertical lattice line at the left of the
        // canvas and the last detected horizontal line at its lower edge.
        val left = searchArea.left + horizontal.phase
        val lastRelativeY = searchArea.height - 1.0
        val bottomSteps = floor((lastRelativeY - vertical.phase) / vertical.pitch)
        val bottom = searchArea.top + vertical.phase + bottomSteps * vertical.pitch
        if (left < searchArea.left || left >= searchArea.rightExclusive ||
            bottom < searchArea.top || bottom >= searchArea.bottomExclusive
        ) return Detection.NotFound

        return Detection.Found(
            Alignment(
                cellWidth = horizontal.pitch,
                cellHeight = vertical.pitch,
                leftGridLine = left,
                bottomGridLine = bottom,
                horizontalConfidence = horizontal.correlation,
                verticalConfidence = vertical.correlation
            )
        )
    }

    private fun findPeriod(profile: DoubleArray): PeriodEstimate? {
        val maxPitch = minOf(MAX_CELL_PITCH, (profile.size - 1) / 6.0)
        if (maxPitch < MIN_CELL_PITCH) return null

        val candidates = mutableListOf<Pair<Double, Double>>()
        var pitch = MIN_CELL_PITCH
        while (pitch <= maxPitch + 1e-6) {
            candidates += pitch to correlation(profile, pitch)
            pitch += PITCH_SEARCH_STEP
        }

        val peaks = mutableListOf<Pair<Double, Double>>()
        for (index in candidates.indices) {
            val score = candidates[index].second
            if (score < MIN_PERIOD_CORRELATION) continue
            val previous = candidates.getOrNull(index - 1)?.second ?: Double.NEGATIVE_INFINITY
            val next = candidates.getOrNull(index + 1)?.second ?: Double.NEGATIVE_INFINITY
            if (score >= previous && score >= next) peaks += candidates[index]
        }

        // The fundamental cell spacing is the smallest strong periodic peak.
        // Multiples of the cell pitch also correlate, so choosing the largest
        // score would frequently double or triple the measured cell size.
        for ((candidatePitch, score) in peaks.sortedBy { it.first }) {
            val (phase, concentration) = findPhase(profile, candidatePitch)
            if (concentration >= MIN_PHASE_CONCENTRATION) {
                return PeriodEstimate(candidatePitch, score, phase, concentration)
            }
        }
        return null
    }

    private fun correlation(values: DoubleArray, lag: Double): Double {
        val count = floor(values.size - lag).toInt()
        if (count < 12) return Double.NEGATIVE_INFINITY

        var sumA = 0.0
        var sumB = 0.0
        var sumAA = 0.0
        var sumBB = 0.0
        var sumAB = 0.0
        for (index in 0 until count) {
            val a = values[index]
            val b = interpolate(values, index + lag)
            sumA += a
            sumB += b
            sumAA += a * a
            sumBB += b * b
            sumAB += a * b
        }

        val covariance = sumAB - sumA * sumB / count
        val varianceA = sumAA - sumA * sumA / count
        val varianceB = sumBB - sumB * sumB / count
        if (varianceA <= 1e-9 || varianceB <= 1e-9) return Double.NEGATIVE_INFINITY
        return (covariance / sqrt(varianceA * varianceB)).coerceIn(-1.0, 1.0)
    }

    private fun findPhase(profile: DoubleArray, pitch: Double): Pair<Double, Double> {
        val averageEnergy = profile.average()
        if (averageEnergy <= 1e-9) return 0.0 to 0.0

        val steps = ceil(pitch / PITCH_SEARCH_STEP).toInt().coerceAtLeast(1)
        var bestPhase = 0.0
        var bestMean = 0.0
        for (step in 0 until steps) {
            val phase = step * pitch / steps
            var position = phase
            var sum = 0.0
            var count = 0
            while (position < profile.lastIndex) {
                sum += interpolate(profile, position)
                count++
                position += pitch
            }
            if (count > 0) {
                val mean = sum / count
                if (mean > bestMean) {
                    bestMean = mean
                    bestPhase = phase
                }
            }
        }
        return bestPhase to (bestMean / averageEnergy)
    }

    private fun interpolate(values: DoubleArray, position: Double): Double {
        val lower = floor(position).toInt().coerceIn(0, values.lastIndex)
        val upper = (lower + 1).coerceAtMost(values.lastIndex)
        val fraction = (position - lower).coerceIn(0.0, 1.0)
        return values[lower] * (1.0 - fraction) + values[upper] * fraction
    }

    private fun colorDifference(first: Int, second: Int): Int {
        val red = abs(((first shr 16) and 0xFF) - ((second shr 16) and 0xFF))
        val green = abs(((first shr 8) and 0xFF) - ((second shr 8) and 0xFF))
        val blue = abs((first and 0xFF) - (second and 0xFF))
        return red + green + blue
    }
}
