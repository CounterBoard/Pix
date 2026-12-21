package app.pix.automation

import kotlin.math.abs
import kotlin.math.max

/**
 * Validates provisional alignment using independent observations.
 *
 * The 5x5 marker must be detected consistently in two separate screenshots
 * captured with the guide hidden. Repeated canvas edges are additional
 * evidence: they may come from grey grid strokes or transitions between
 * already-painted neighbouring cells. They are optional because boundaries
 * can be invisible or too sparse to form a reliable fit at the current zoom.
 */
object BoardAlignmentValidator {
    data class Result(
        val accepted: Boolean,
        val reason: String,
        val horizontalPitchError: Double? = null,
        val verticalPitchError: Double? = null,
        val horizontalOriginError: Double? = null,
        val verticalOriginError: Double? = null
    )

    fun validate(
        expected: BoardScaleCalibrator.Alignment,
        observed: BoardGridRefiner.Refinement,
        markerIndependentlyConfirmed: Boolean
    ): Result {
        if (!markerIndependentlyConfirmed) {
            return Result(
                false,
                "Повторный независимый снимок не подтвердил положение и шаг калибровочного узора."
            )
        }

        val failures = mutableListOf<String>()
        val confirmedAxes = mutableListOf<String>()
        val insufficientAxes = mutableListOf<String>()
        var xPitchError: Double? = null
        var yPitchError: Double? = null
        var xOriginError: Double? = null
        var yOriginError: Double? = null

        observed.horizontal?.let { x ->
            if (x.confidence < MIN_CONFIDENCE || x.inlierCount < MIN_INLIERS) {
                // A weak or sparse observation is not evidence that the marker
                // geometry is wrong. Keep it as unavailable instead of E07.
                insufficientAxes += "X"
            } else {
                xPitchError = abs(x.pitch - expected.cellWidth)
                xOriginError = abs(x.origin - expected.leftGridLine)
                val pitchLimit = max(MIN_PITCH_ERROR, expected.cellWidth * MAX_PITCH_ERROR_RATIO)
                val originLimit = max(MIN_ORIGIN_ERROR, expected.cellWidth * MAX_ORIGIN_ERROR_RATIO)
                if (xPitchError!! > pitchLimit) failures += "шаг X расходится с полотном"
                if (xOriginError!! > originLimit) failures += "положение левой границы расходится"
                if (xPitchError!! <= pitchLimit && xOriginError!! <= originLimit) {
                    confirmedAxes += "X"
                }
            }
        }

        observed.vertical?.let { y ->
            if (y.confidence < MIN_CONFIDENCE || y.inlierCount < MIN_INLIERS) {
                insufficientAxes += "Y"
            } else {
                yPitchError = abs(y.pitch - expected.cellHeight)
                yOriginError = abs(y.origin - expected.bottomGridLine)
                val pitchLimit = max(MIN_PITCH_ERROR, expected.cellHeight * MAX_PITCH_ERROR_RATIO)
                val originLimit = max(MIN_ORIGIN_ERROR, expected.cellHeight * MAX_ORIGIN_ERROR_RATIO)
                if (yPitchError!! > pitchLimit) failures += "шаг Y расходится с полотном"
                if (yOriginError!! > originLimit) failures += "положение нижней границы расходится"
                if (yPitchError!! <= pitchLimit && yOriginError!! <= originLimit) {
                    confirmedAxes += "Y"
                }
            }
        }

        if (failures.isNotEmpty()) {
            return Result(
                accepted = false,
                reason = failures.distinct().joinToString(", ") + ".",
                horizontalPitchError = xPitchError,
                verticalPitchError = yPitchError,
                horizontalOriginError = xOriginError,
                verticalOriginError = yOriginError
            )
        }

        val reason = when (confirmedAxes.size) {
            2 -> "Обе оси дополнительно подтверждены границами сетки или цветных пикселей полотна."
            1 -> "Ось ${confirmedAxes.single()} дополнительно подтверждена границами полотна; " +
                "вторая ось не имеет достаточно надёжных наблюдений и подтверждена повторным обнаружением маркера."
            else -> {
                val detail = if (insufficientAxes.isEmpty()) {
                    "Границы сетки неразличимы"
                } else {
                    "По осям ${insufficientAxes.distinct().joinToString(" и ")} недостаточно надёжных границ"
                }
                "$detail на текущем масштабе; положение и шаг подтверждены двумя независимыми снимками калибровочного узора."
            }
        }
        return Result(
            accepted = true,
            reason = reason,
            horizontalPitchError = xPitchError,
            verticalPitchError = yPitchError,
            horizontalOriginError = xOriginError,
            verticalOriginError = yOriginError
        )
    }

    private const val MIN_CONFIDENCE = 0.55
    private const val MIN_INLIERS = 8
    private const val MIN_PITCH_ERROR = 0.15
    private const val MAX_PITCH_ERROR_RATIO = 0.025
    private const val MIN_ORIGIN_ERROR = 0.5
    private const val MAX_ORIGIN_ERROR_RATIO = 0.05
}
