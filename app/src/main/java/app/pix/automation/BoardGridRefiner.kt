package app.pix.automation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Refines a coarse marker-based calibration by measuring repeated cell
 * boundaries across the visible canvas. It does not assume square cells and
 * does not depend on palette colors: both grey grid strokes and transitions
 * between differently-colored neighbouring cells contribute edge evidence.
 */
object BoardGridRefiner {
    data class AxisFit(
        val origin: Double,
        val pitch: Double,
        val confidence: Double,
        val inlierCount: Int
    )

    data class Refinement(
        val horizontal: AxisFit?,
        val vertical: AxisFit?
    )

    private data class Observation(
        val index: Double,
        val coordinate: Double,
        val gain: Double
    )

    private data class ScoredPosition(
        val coordinate: Double,
        val score: Double,
        val gain: Double = 0.0
    )

    /**
     * [pixels] is a row-major ARGB image of [screenWidth] × [screenHeight].
     * [searchArea] and [ignoredAreas] use coordinates in this same image.
     *
     * Horizontal fit means vertical canvas boundaries (X origin / cell width).
     * Vertical fit means horizontal canvas boundaries (Y bottom / cell height).
     */
    fun refine(
        screenWidth: Int,
        screenHeight: Int,
        pixels: IntArray,
        searchArea: BoardScaleCalibrator.Bounds,
        initial: BoardScaleCalibrator.Alignment,
        columns: Int,
        rows: Int,
        ignoredAreas: List<BoardScaleCalibrator.Bounds> = emptyList()
    ): Refinement {
        if (screenWidth <= 0 || screenHeight <= 0 ||
            pixels.size.toLong() != screenWidth.toLong() * screenHeight ||
            searchArea.left < 0 || searchArea.top < 0 ||
            searchArea.width < 8 || searchArea.height < 8 ||
            searchArea.rightExclusive > screenWidth ||
            searchArea.bottomExclusive > screenHeight ||
            columns < MIN_GRID_LINES || rows < MIN_GRID_LINES ||
            initial.cellWidth !in MIN_CELL_PITCH..MAX_CELL_PITCH ||
            initial.cellHeight !in MIN_CELL_PITCH..MAX_CELL_PITCH
        ) return Refinement(null, null)

        val ignored = ignoredAreas.mapNotNull { bounds ->
            val left = max(searchArea.left, bounds.left)
            val top = max(searchArea.top, bounds.top)
            val right = min(searchArea.rightExclusive, bounds.rightExclusive)
            val bottom = min(searchArea.bottomExclusive, bounds.bottomExclusive)
            if (right <= left || bottom <= top) null else {
                BoardScaleCalibrator.Bounds(
                    left - searchArea.left,
                    top - searchArea.top,
                    right - left,
                    bottom - top
                )
            }
        }

        val left = initial.leftGridLine - searchArea.left
        val bottom = initial.bottomGridLine - searchArea.top

        // The bottom-left 5×5 marker occupies the lower-left corner. Exclude
        // its arms from the line samples so the marker itself cannot become a
        // false grid-line signal.
        val verticalFit = findRepeatedLines(
            screenWidth = searchArea.width,
            screenHeight = searchArea.height,
            pixels = pixels,
            origin = left,
            pitch = initial.cellWidth,
            lineCount = columns,
            lowCoordinate = bottom - rows * initial.cellHeight,
            highCoordinate = bottom - MARKER_EXCLUSION_CELLS * initial.cellHeight,
            ignoredAreas = ignored,
            verticalLines = true
        )
        val horizontalFit = findRepeatedLines(
            screenWidth = searchArea.width,
            screenHeight = searchArea.height,
            pixels = pixels,
            origin = bottom,
            pitch = initial.cellHeight,
            lineCount = rows,
            lowCoordinate = left + MARKER_EXCLUSION_CELLS * initial.cellWidth,
            highCoordinate = left + columns * initial.cellWidth,
            ignoredAreas = ignored,
            verticalLines = false
        )

        return Refinement(
            horizontal = verticalFit?.copy(origin = verticalFit.origin + searchArea.left),
            vertical = horizontalFit?.copy(origin = horizontalFit.origin + searchArea.top)
        )
    }

    /**
     * Combine independent captures. Two fits are averaged only when they agree;
     * a single strong fit is usable, while conflicting weak fits fall back to
     * the calibration-marker estimate.
     */
    fun combine(
        initial: BoardScaleCalibrator.Alignment,
        first: Refinement,
        second: Refinement
    ): BoardScaleCalibrator.Alignment {
        val horizontal = combineAxis(
            initial.leftGridLine,
            initial.cellWidth,
            initial.horizontalConfidence,
            listOfNotNull(first.horizontal, second.horizontal)
        )
        val vertical = combineAxis(
            initial.bottomGridLine,
            initial.cellHeight,
            initial.verticalConfidence,
            listOfNotNull(first.vertical, second.vertical)
        )
        return initial.copy(
            cellWidth = horizontal.first,
            leftGridLine = horizontal.second,
            horizontalConfidence = horizontal.third,
            cellHeight = vertical.first,
            bottomGridLine = vertical.second,
            verticalConfidence = vertical.third
        )
    }

    private fun combineAxis(
        initialOrigin: Double,
        initialPitch: Double,
        initialConfidence: Double,
        fits: List<AxisFit>
    ): Triple<Double, Double, Double> {
        val valid = fits.filter {
            it.confidence >= MIN_ACCEPTED_CONFIDENCE &&
                it.pitch in MIN_CELL_PITCH..MAX_CELL_PITCH &&
                it.origin.isFinite() && it.pitch.isFinite()
        }
        if (valid.isEmpty()) return Triple(initialPitch, initialOrigin, initialConfidence)

        if (valid.size == 1) {
            val fit = valid.single()
            return Triple(fit.pitch, fit.origin, fit.confidence)
        }

        val first = valid[0]
        val second = valid[1]
        val pitchesAgree = abs(first.pitch - second.pitch) <=
            max(MULTI_FRAME_PITCH_TOLERANCE, initialPitch * MULTI_FRAME_PITCH_TOLERANCE_RATIO)
        val originsAgree = abs(first.origin - second.origin) <=
            max(MULTI_FRAME_ORIGIN_TOLERANCE, initialPitch * MULTI_FRAME_ORIGIN_TOLERANCE_RATIO)

        if (!pitchesAgree || !originsAgree) {
            val best = valid.maxBy { it.confidence }
            if (abs(first.confidence - second.confidence) < CONFLICT_CONFIDENCE_MARGIN) {
                return Triple(initialPitch, initialOrigin, initialConfidence)
            }
            return Triple(best.pitch, best.origin, best.confidence * CONFLICT_CONFIDENCE_PENALTY)
        }

        val weightFirst = first.confidence.coerceAtLeast(0.01)
        val weightSecond = second.confidence.coerceAtLeast(0.01)
        val weightTotal = weightFirst + weightSecond
        val pitch = (first.pitch * weightFirst + second.pitch * weightSecond) / weightTotal
        val origin = (first.origin * weightFirst + second.origin * weightSecond) / weightTotal
        val confidence = min(first.confidence, second.confidence) +
            abs(first.confidence - second.confidence) * 0.25
        return Triple(pitch, origin, confidence.coerceIn(0.0, 1.0))
    }

    private fun findRepeatedLines(
        screenWidth: Int,
        screenHeight: Int,
        pixels: IntArray,
        origin: Double,
        pitch: Double,
        lineCount: Int,
        lowCoordinate: Double,
        highCoordinate: Double,
        ignoredAreas: List<BoardScaleCalibrator.Bounds>,
        verticalLines: Boolean
    ): AxisFit? {
        val orthogonalLength = highCoordinate - lowCoordinate
        if (!origin.isFinite() || orthogonalLength < pitch * MIN_ORTHOGONAL_CELLS) return null
        val sampleCount = min(
            MAX_LINE_SAMPLES,
            max(MIN_LINE_SAMPLES, (orthogonalLength / 5.0).roundToInt())
        )
        val step = orthogonalLength / (sampleCount + 1.0)

        fun observe(
            lineIndex: Int,
            searchOrigin: Double,
            searchPitch: Double
        ): Observation? {
            val expected = if (verticalLines) {
                searchOrigin + lineIndex * searchPitch
            } else {
                searchOrigin - lineIndex * searchPitch
            }
            val searchRadius = (searchPitch * LINE_SEARCH_RADIUS_RATIO)
                .coerceIn(MIN_LINE_SEARCH_RADIUS, MAX_LINE_SEARCH_RADIUS)
            val best = bestLinePosition(
                screenWidth, screenHeight, pixels, expected, searchRadius,
                lowCoordinate, highCoordinate, step, ignoredAreas, verticalLines
            ) ?: return null
            if (best.gain < MIN_LINE_SCORE_GAIN || best.score < MIN_LINE_SCORE) return null
            return Observation(lineIndex.toDouble(), best.coordinate, best.gain)
        }

        // First fit only the first few lines near the marker. A small pitch
        // error compounds with every cell, so this anchor-near fit recentres
        // the search before distant lines are examined.
        val seedCount = min(SEED_LINE_COUNT, lineCount - 1)
        val seedObservations = (1..seedCount).mapNotNull { index ->
            observe(index, origin, pitch)
        }
        if (seedObservations.size < MIN_SEED_OBSERVATIONS) return null
        val seedFit = fitLine(seedObservations) ?: return null
        val seedPitch = abs(seedFit.first)
        if (seedPitch !in MIN_CELL_PITCH..MAX_CELL_PITCH) return null

        // Re-evaluate the whole visible lattice using the anchor-refined fit.
        val observations = (1 until lineCount).mapNotNull { index ->
            observe(index, seedFit.second, seedPitch)
        }
        val minimumObservations = max(
            MINIMUM_OBSERVATIONS,
            ((lineCount - 1) * MIN_OBSERVATION_COVERAGE).roundToInt()
        )
        if (observations.size < minimumObservations) return null

        val initialFit = fitLine(observations) ?: return null
        val initialPitch = abs(initialFit.first)
        val residualLimit = max(MIN_GRID_LINE_RESIDUAL, initialPitch * MAX_GRID_LINE_RESIDUAL_RATIO)
        val inliers = observations.filter { observation ->
            abs(observation.coordinate - (initialFit.first * observation.index + initialFit.second)) <= residualLimit
        }
        if (inliers.size < minimumObservations) return null

        val refinedFit = fitLine(inliers) ?: return null
        val refinedPitch = abs(refinedFit.first)
        if (refinedPitch !in MIN_CELL_PITCH..MAX_CELL_PITCH) return null

        val medianGain = median(inliers.map { it.gain })
        val coverage = inliers.size.toDouble() / (lineCount - 1).coerceAtLeast(1)
        val strength = medianGain / (medianGain + EDGE_CONFIDENCE_OFFSET)
        val confidence = (coverage * strength).coerceIn(0.0, 1.0)
        if (confidence < MIN_ACCEPTED_CONFIDENCE) return null

        // For horizontal grid lines the fit slope is negative as the boundary
        // index increases upward; the intercept therefore describes the bottom.
        return AxisFit(
            origin = refinedFit.second,
            pitch = refinedPitch,
            confidence = confidence,
            inlierCount = inliers.size
        )
    }

    private fun bestLinePosition(
        width: Int,
        height: Int,
        pixels: IntArray,
        expected: Double,
        radius: Double,
        low: Double,
        high: Double,
        sampleStep: Double,
        ignoredAreas: List<BoardScaleCalibrator.Bounds>,
        verticalLines: Boolean
    ): ScoredPosition? {
        val candidates = mutableListOf<ScoredPosition>()
        var candidate = expected - radius
        while (candidate <= expected + radius + 0.001) {
            val rounded = candidate.roundToInt()
            val valid = if (verticalLines) rounded in 1 until width - 1 else rounded in 1 until height - 1
            if (valid) {
                val score = lineEdgeScore(
                    width, height, pixels, rounded, low, high, sampleStep,
                    ignoredAreas, verticalLines
                )
                if (score != null) candidates += ScoredPosition(candidate, score)
            }
            candidate += CANDIDATE_STEP
        }
        if (candidates.size < 3) return null

        val bestIndex = candidates.indices.maxByOrNull { candidates[it].score } ?: return null
        val best = candidates[bestIndex]
        val baseline = median(candidates.map { it.score })
        val gain = best.score - baseline

        var subPixelOffset = 0.0
        if (bestIndex in 1 until candidates.lastIndex) {
            val previous = candidates[bestIndex - 1].score
            val next = candidates[bestIndex + 1].score
            val denominator = previous - 2.0 * best.score + next
            if (abs(denominator) > 0.001) {
                subPixelOffset = (0.5 * (previous - next) / denominator)
                    .coerceIn(-1.0, 1.0) * CANDIDATE_STEP
            }
        }
        return ScoredPosition(best.coordinate + subPixelOffset, best.score, gain)
    }

    private fun lineEdgeScore(
        width: Int,
        height: Int,
        pixels: IntArray,
        line: Int,
        low: Double,
        high: Double,
        step: Double,
        ignoredAreas: List<BoardScaleCalibrator.Bounds>,
        verticalLines: Boolean
    ): Double? {
        var score = 0.0
        var count = 0
        var coordinate = low + step
        while (coordinate < high) {
            val x: Int
            val y: Int
            if (verticalLines) {
                x = line
                y = coordinate.roundToInt()
            } else {
                x = coordinate.roundToInt()
                y = line
            }
            if (x in 1 until width - 1 && y in 1 until height - 1 &&
                !isIgnored(x, y, ignoredAreas)
            ) {
                val before: Int
                val center: Int
                val after: Int
                if (verticalLines) {
                    before = pixels[y * width + x - 1]
                    center = pixels[y * width + x]
                    after = pixels[y * width + x + 1]
                } else {
                    before = pixels[(y - 1) * width + x]
                    center = pixels[y * width + x]
                    after = pixels[(y + 1) * width + x]
                }
                val sideDifference = colorDistance(before, after)
                val centerDifference = (
                    colorDistance(before, center) + colorDistance(center, after)
                    ) * 0.5
                score += max(sideDifference, centerDifference)
                count++
            }
            coordinate += step
        }
        return if (count < MIN_LINE_SAMPLES) null else score / count
    }

    private fun isIgnored(
        x: Int,
        y: Int,
        ignoredAreas: List<BoardScaleCalibrator.Bounds>
    ): Boolean = ignoredAreas.any {
        x >= it.left && x < it.rightExclusive && y >= it.top && y < it.bottomExclusive
    }

    /** Returns slope and intercept for y = slope*x + intercept. */
    private fun fitLine(points: List<Observation>): Pair<Double, Double>? {
        if (points.size < 3) return null
        val meanX = points.sumOf { it.index } / points.size
        val meanY = points.sumOf { it.coordinate } / points.size
        var covariance = 0.0
        var variance = 0.0
        for (point in points) {
            covariance += (point.index - meanX) * (point.coordinate - meanY)
            variance += (point.index - meanX) * (point.index - meanX)
        }
        if (variance <= 0.0) return null
        val slope = covariance / variance
        val intercept = meanY - slope * meanX
        if (!slope.isFinite() || !intercept.isFinite()) return null
        return slope to intercept
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        } else {
            sorted[middle]
        }
    }

    private fun colorDistance(first: Int, second: Int): Double {
        val red = ((first shr 16) and 0xFF) - ((second shr 16) and 0xFF)
        val green = ((first shr 8) and 0xFF) - ((second shr 8) and 0xFF)
        val blue = (first and 0xFF) - (second and 0xFF)
        return sqrt((red * red + green * green + blue * blue).toDouble())
    }

    private const val MIN_GRID_LINES = 12
    private const val MIN_CELL_PITCH = 2.0
    private const val MAX_CELL_PITCH = 120.0
    private const val MIN_ORTHOGONAL_CELLS = 5.5
    private const val MARKER_EXCLUSION_CELLS = 5.5
    private const val LINE_SEARCH_RADIUS_RATIO = 0.36
    private const val MIN_LINE_SEARCH_RADIUS = 1.5
    private const val MAX_LINE_SEARCH_RADIUS = 12.0
    private const val SEED_LINE_COUNT = 8
    private const val MIN_SEED_OBSERVATIONS = 5
    private const val CANDIDATE_STEP = 0.5
    private const val MAX_LINE_SAMPLES = 48
    private const val MIN_LINE_SAMPLES = 8
    private const val MIN_LINE_SCORE = 5.0
    private const val MIN_LINE_SCORE_GAIN = 1.5
    private const val MINIMUM_OBSERVATIONS = 5
    private const val MIN_OBSERVATION_COVERAGE = 0.35
    private const val MIN_GRID_LINE_RESIDUAL = 1.25
    private const val MAX_GRID_LINE_RESIDUAL_RATIO = 0.10
    private const val EDGE_CONFIDENCE_OFFSET = 12.0
    private const val MIN_ACCEPTED_CONFIDENCE = 0.28
    private const val MULTI_FRAME_PITCH_TOLERANCE = 0.6
    private const val MULTI_FRAME_PITCH_TOLERANCE_RATIO = 0.035
    private const val MULTI_FRAME_ORIGIN_TOLERANCE = 1.5
    private const val MULTI_FRAME_ORIGIN_TOLERANCE_RATIO = 0.12
    private const val CONFLICT_CONFIDENCE_MARGIN = 0.18
    private const val CONFLICT_CONFIDENCE_PENALTY = 0.75
}
