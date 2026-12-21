package app.pix.automation

import kotlin.math.abs
import kotlin.math.max

/**
 * Strictly validates the geometry after the guide has been applied.
 *
 * The observed grid must come from pixels outside the guide rectangle. A
 * marker-only estimate or a grid fit from just one axis is not sufficient.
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
        observed: BoardGridRefiner.Refinement
    ): Result {
        val x = observed.horizontal
            ?: return Result(false, "Не удалось независимо подтвердить вертикальные границы сетки.")
        val y = observed.vertical
            ?: return Result(false, "Не удалось независимо подтвердить горизонтальные границы сетки.")

        if (x.confidence < MIN_CONFIDENCE || y.confidence < MIN_CONFIDENCE) {
            return Result(false, "Уверенность повторной проверки ниже допустимого порога.")
        }
        if (x.inlierCount < MIN_INLIERS || y.inlierCount < MIN_INLIERS) {
            return Result(false, "Недостаточно независимых линий для подтверждения обеих осей.")
        }

        val xPitchError = abs(x.pitch - expected.cellWidth)
        val yPitchError = abs(y.pitch - expected.cellHeight)
        val xOriginError = abs(x.origin - expected.leftGridLine)
        val yOriginError = abs(y.origin - expected.bottomGridLine)
        val xPitchLimit = max(MIN_PITCH_ERROR, expected.cellWidth * MAX_PITCH_ERROR_RATIO)
        val yPitchLimit = max(MIN_PITCH_ERROR, expected.cellHeight * MAX_PITCH_ERROR_RATIO)
        val xOriginLimit = max(MIN_ORIGIN_ERROR, expected.cellWidth * MAX_ORIGIN_ERROR_RATIO)
        val yOriginLimit = max(MIN_ORIGIN_ERROR, expected.cellHeight * MAX_ORIGIN_ERROR_RATIO)

        val failures = mutableListOf<String>()
        if (xPitchError > xPitchLimit) failures += "шаг X расходится"
        if (yPitchError > yPitchLimit) failures += "шаг Y расходится"
        if (xOriginError > xOriginLimit) failures += "положение левой границы расходится"
        if (yOriginError > yOriginLimit) failures += "положение нижней границы расходится"

        return Result(
            accepted = failures.isEmpty(),
            reason = if (failures.isEmpty()) {
                "Обе оси подтверждены независимыми границами полотна."
            } else {
                failures.joinToString(", ") + "."
            },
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
