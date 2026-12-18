package app.pix.model

import kotlin.math.sqrt

/**
 * RGB sample read from the center of a board cell in a screen-capture frame.
 * This class is pure Kotlin so the matching logic can be unit-tested on the JVM.
 */
data class RgbSample(val red: Int, val green: Int, val blue: Int) {
    init {
        require(red in 0..255 && green in 0..255 && blue in 0..255)
    }

    companion object {
        fun fromHex(hex: String): RgbSample {
            val value = hex.removePrefix("#")
            require(value.length == 6) { "Expected #RRGGBB color" }
            return RgbSample(
                value.substring(0, 2).toInt(16),
                value.substring(2, 4).toInt(16),
                value.substring(4, 6).toInt(16)
            )
        }
    }
}

sealed interface PaletteRecognition {
    data class Exact(
        val hex: String,
        val distance: Double
    ) : PaletteRecognition

    /**
     * The sample is well explained by a palette color multiplied by a darkening
     * factor. This is characteristic of a selected-cell tint or a dimmed game
     * layer, not evidence that the underlying board cell changed color.
     */
    data class Darkened(
        val underlyingHex: String,
        val factor: Double,
        val residual: Double
    ) : PaletteRecognition

    /** The untouched Pixel Battle canvas background, not a painted palette pixel. */
    data object EmptyCanvas : PaletteRecognition

    data class Unknown(val nearestHex: String?, val distance: Double?) : PaletteRecognition
}

object BoardColorRecognition {
    val paletteHex = listOf(
        "#0E1022", "#FFFFFF", "#9CA3AF", "#374151",
        "#22C55E", "#FACC15", "#F97316", "#EF4444",
        "#14B8A6", "#3B82F6", "#6366F1", "#A855F7",
        "#06B6D4", "#FDE047", "#92400E", "#EC4899"
    )

    // A flat pixel center should be very close to the exact web palette value.
    private const val EXACT_DISTANCE_LIMIT = 8.0
    private const val EMPTY_CANVAS_DISTANCE_LIMIT = 4.5
    private const val DARKENED_RESIDUAL_LIMIT = 8.0
    private val emptyCanvasColor = RgbSample(7, 7, 16)
    private const val MIN_DARKENING_FACTOR = 0.45
    private const val MAX_DARKENING_FACTOR = 0.96

    private val palette = paletteHex.map { it to RgbSample.fromHex(it) }

    fun recognize(sample: RgbSample): PaletteRecognition {
        var nearestHex = palette.first().first
        var nearestDistance = Double.POSITIVE_INFINITY
        for ((hex, rgb) in palette) {
            val candidateDistance = distance(sample, rgb)
            if (candidateDistance < nearestDistance) {
                nearestHex = hex
                nearestDistance = candidateDistance
            }
        }

        if (nearestDistance <= EXACT_DISTANCE_LIMIT) {
            return PaletteRecognition.Exact(nearestHex, nearestDistance)
        }

        // The screenshots show unpainted canvas as #070710. This is a blank
        // board cell, not a selected/dimmed palette pixel. Keep it separate
        // so near-black template cells can still be placed on untouched canvas.
        val blankDistance = distance(sample, emptyCanvasColor)
        if (blankDistance <= EMPTY_CANVAS_DISTANCE_LIMIT) {
            return PaletteRecognition.EmptyCanvas
        }

        var darkenedHex: String? = null
        var darkenedFactor = 0.0
        var darkenedResidual = Double.POSITIVE_INFINITY
        for ((hex, base) in palette) {
            val baseLength = dot(base, base)
            if (baseLength == 0.0) continue

            // Least-squares scalar: observed ~= base * factor.
            val factor = (dot(sample, base) / baseLength).coerceIn(0.0, 1.0)
            if (factor !in MIN_DARKENING_FACTOR..MAX_DARKENING_FACTOR) continue

            val predicted = RgbSample(
                (base.red * factor).toInt().coerceIn(0, 255),
                (base.green * factor).toInt().coerceIn(0, 255),
                (base.blue * factor).toInt().coerceIn(0, 255)
            )
            val residual = distance(sample, predicted)
            if (residual <= DARKENED_RESIDUAL_LIMIT && residual < darkenedResidual) {
                darkenedHex = hex
                darkenedFactor = factor
                darkenedResidual = residual
            }
        }

        return if (darkenedHex != null) {
            PaletteRecognition.Darkened(darkenedHex, darkenedFactor, darkenedResidual)
        } else {
            PaletteRecognition.Unknown(nearestHex, nearestDistance)
        }
    }

    /**
     * Recognize one board cell from several interior samples.
     *
     * A result is accepted only when a strict majority agrees. This keeps a
     * stray grid line, antialiased edge, or capture artefact from deciding the
     * cell color on its own.
     */
    fun recognize(samples: List<RgbSample>): PaletteRecognition {
        if (samples.isEmpty()) return PaletteRecognition.Unknown(null, null)

        val results = samples.map(::recognize)
        val requiredMajority = samples.size / 2 + 1

        val exactWinner = results
            .filterIsInstance<PaletteRecognition.Exact>()
            .groupBy { it.hex }
            .maxByOrNull { it.value.size }
        if (exactWinner != null && exactWinner.value.size >= requiredMajority) {
            return PaletteRecognition.Exact(
                exactWinner.key,
                exactWinner.value.map { it.distance }.average()
            )
        }

        val darkenedWinner = results
            .filterIsInstance<PaletteRecognition.Darkened>()
            .groupBy { it.underlyingHex }
            .maxByOrNull { it.value.size }
        if (darkenedWinner != null && darkenedWinner.value.size >= requiredMajority) {
            return darkenedWinner.value.minBy { it.residual }
        }

        if (results.count { it == PaletteRecognition.EmptyCanvas } >= requiredMajority) {
            return PaletteRecognition.EmptyCanvas
        }

        val nearestUnknown = results
            .filterIsInstance<PaletteRecognition.Unknown>()
            .minByOrNull { it.distance ?: Double.POSITIVE_INFINITY }
        return PaletteRecognition.Unknown(
            nearestUnknown?.nearestHex,
            nearestUnknown?.distance
        )
    }

    private fun dot(a: RgbSample, b: RgbSample): Double =
        a.red.toDouble() * b.red +
            a.green.toDouble() * b.green +
            a.blue.toDouble() * b.blue

    private fun distance(a: RgbSample, b: RgbSample): Double {
        val dr = a.red - b.red
        val dg = a.green - b.green
        val db = a.blue - b.blue
        return sqrt(0.299 * dr * dr + 0.587 * dg * dg + 0.114 * db * db)
    }
}

data class BoardCellKey(val x: Int, val y: Int)

enum class BoardVisualState {
    /** Board visible normally; no cell or palette selection overlay is open. */
    BOARD_READY,

    /** A board cell has been tapped and may be darkened by the mini-app. */
    CELL_SELECTED,

    /** The palette is open; the screenshot shows the board dimmed behind it. */
    PALETTE_OPEN,

    /** A placement is being submitted and the displayed cell may be animated. */
    PLACING
}

sealed interface StableCellColor {
    data class Known(val hex: String, val reusedPreviousFrame: Boolean) : StableCellColor
    data object EmptyCanvas : StableCellColor
    data object NeedsCleanFrame : StableCellColor
    data class Unrecognized(val nearestHex: String?, val distance: Double?) : StableCellColor
}

/**
 * Keeps only colors observed on a clean, unselected board.
 *
 * The automation must call observe() with BOARD_READY before tapping a cell.
 * Observations made while a cell is selected, the palette is open, or a pixel is
 * being placed are deliberately ignored, even when the raw RGB looks plausible.
 */
class StableBoardColorCache {
    private val stableColors = mutableMapOf<BoardCellKey, String>()

    fun observe(
        key: BoardCellKey,
        sample: RgbSample,
        visualState: BoardVisualState
    ): StableCellColor {
        if (visualState != BoardVisualState.BOARD_READY) {
            return stableColors[key]?.let {
                StableCellColor.Known(it, reusedPreviousFrame = true)
            } ?: StableCellColor.NeedsCleanFrame
        }

        return when (val result = BoardColorRecognition.recognize(sample)) {
            is PaletteRecognition.Exact -> {
                stableColors[key] = result.hex
                StableCellColor.Known(result.hex, reusedPreviousFrame = false)
            }

            is PaletteRecognition.Darkened -> {
                stableColors[key]?.let {
                    StableCellColor.Known(it, reusedPreviousFrame = true)
                } ?: StableCellColor.NeedsCleanFrame
            }

            PaletteRecognition.EmptyCanvas -> StableCellColor.EmptyCanvas

            is PaletteRecognition.Unknown -> {
                stableColors[key]?.let {
                    StableCellColor.Known(it, reusedPreviousFrame = true)
                } ?: StableCellColor.Unrecognized(result.nearestHex, result.distance)
            }
        }
    }

    fun get(key: BoardCellKey): String? = stableColors[key]

    fun clear() = stableColors.clear()
}
