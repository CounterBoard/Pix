package app.pix.model

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

data class BoardAnalysisResult(
    val visualState: BoardVisualState,
    val cells: Map<BoardCellKey, StableCellColor>,
    val knownCount: Int,
    val unknownCount: Int,
    val dimmedCellCount: Int
)

/**
 * Samples the calibrated center of each target cell. A clean reference frame is
 * captured only when the user explicitly confirms that the game's color palette
 * is closed and no cell is selected.
 */
class BoardFrameAnalyzer {
    private val cache = StableBoardColorCache()
    private var referenceLuminance: List<Double>? = null

    fun saveCleanReference(frame: Bitmap, calibration: BoardCalibration): Boolean {
        if (!isCalibrationInsideFrame(frame, calibration)) return false
        referenceLuminance = referencePoints(calibration).mapNotNull { (x, y) ->
            luminance(sampleRgb(frame, x, y))
        }
        return !referenceLuminance.isNullOrEmpty()
    }

    fun analyze(frame: Bitmap, calibration: BoardCalibration): BoardAnalysisResult? {
        if (!isCalibrationInsideFrame(frame, calibration)) return null

        val locations = referencePoints(calibration)
        val dimming = detectPaletteDimming(frame, calibration, locations)
        val state = if (dimming) BoardVisualState.PALETTE_OPEN else BoardVisualState.BOARD_READY

        val result = LinkedHashMap<BoardCellKey, StableCellColor>()
        var known = 0
        var unknown = 0
        var darkened = 0

        for (y in 0 until calibration.templateHeight) {
            for (x in 0 until calibration.templateWidth) {
                val point = calibration.screenCenterForCell(x, y) ?: continue
                val sample = sampleRgb(frame, point.x, point.y)
                val cell = BoardCellKey(x, y)
                val stable = cache.observe(cell, sample, state)
                result[cell] = stable
                when (stable) {
                    is StableCellColor.Known -> known++
                    StableCellColor.NeedsCleanFrame -> unknown++
                    is StableCellColor.Unrecognized -> unknown++
                }
                if (!dimming &&
                    BoardColorRecognition.recognize(sample) is PaletteRecognition.Darkened
                ) {
                    darkened++
                }
            }
        }

        return BoardAnalysisResult(
            visualState = state,
            cells = result,
            knownCount = known,
            unknownCount = unknown,
            dimmedCellCount = darkened
        )
    }

    fun clear() {
        cache.clear()
        referenceLuminance = null
    }

    private fun detectPaletteDimming(
        frame: Bitmap,
        calibration: BoardCalibration,
        locations: List<Pair<Float, Float>>
    ): Boolean {
        val reference = referenceLuminance ?: return false
        val ratios = ArrayList<Double>(locations.size)
        locations.forEachIndexed { index, (x, y) ->
            val base = reference.getOrNull(index) ?: return@forEachIndexed
            if (base < MIN_REFERENCE_LUMA) return@forEachIndexed
            val current = luminance(sampleRgb(frame, x, y)) ?: return@forEachIndexed
            ratios += current / base
        }
        if (ratios.size < MIN_DIMMING_SAMPLES) return false
        val sorted = ratios.sorted()
        val median = sorted[sorted.size / 2]
        val darkenedFraction = ratios.count { it < DIMMED_SAMPLE_RATIO }.toDouble() / ratios.size
        return median < MEDIAN_DIMMING_RATIO && darkenedFraction >= MIN_DIMMED_FRACTION
    }

    /**
     * Uses at most 256 evenly distributed target cells. The median ignores a
     * small number of naturally changing/selected cells while detecting the
     * broad dim layer shown in the supplied palette-open screenshot.
     */
    private fun referencePoints(calibration: BoardCalibration): List<Pair<Float, Float>> {
        val total = calibration.templateWidth * calibration.templateHeight
        val count = min(total, MAX_REFERENCE_POINTS)
        if (count == total) {
            return buildList(total) {
                for (y in 0 until calibration.templateHeight) {
                    for (x in 0 until calibration.templateWidth) {
                        val point = calibration.screenCenterForCell(x, y) ?: continue
                        add(point.x to point.y)
                    }
                }
            }
        }
        return (0 until count).map { index ->
            val flat = ((index.toLong() * (total - 1)) / max(1, count - 1)).toInt()
            val x = flat % calibration.templateWidth
            val y = flat / calibration.templateWidth
            val point = calibration.screenCenterForCell(x, y)!!
            point.x to point.y
        }
    }

    private fun isCalibrationInsideFrame(frame: Bitmap, calibration: BoardCalibration): Boolean {
        val first = calibration.screenCenterForCell(0, 0) ?: return false
        val last = calibration.screenCenterForCell(
            calibration.templateWidth - 1,
            calibration.templateHeight - 1
        ) ?: return false

        val left = min(first.x, last.x)
        val top = min(first.y, last.y)
        val right = max(first.x, last.x)
        val bottom = max(first.y, last.y)
        return left >= 0f && top >= 0f &&
            right < frame.width.toFloat() && bottom < frame.height.toFloat()
    }

    private fun sampleRgb(frame: Bitmap, centerX: Float, centerY: Float): RgbSample {
        val x = centerX.toInt().coerceIn(0, frame.width - 1)
        val y = centerY.toInt().coerceIn(0, frame.height - 1)
        val color = frame.getPixel(x, y)
        return RgbSample(
            android.graphics.Color.red(color),
            android.graphics.Color.green(color),
            android.graphics.Color.blue(color)
        )
    }

    private fun luminance(rgb: RgbSample): Double? {
        val value = 0.299 * rgb.red + 0.587 * rgb.green + 0.114 * rgb.blue
        return value.takeIf { it >= 0.0 }
    }

    companion object {
        private const val MAX_REFERENCE_POINTS = 256
        private const val MIN_DIMMING_SAMPLES = 12
        private const val MIN_REFERENCE_LUMA = 30.0
        private const val DIMMED_SAMPLE_RATIO = 0.84
        private const val MEDIAN_DIMMING_RATIO = 0.82
        private const val MIN_DIMMED_FRACTION = 0.65
    }
}
