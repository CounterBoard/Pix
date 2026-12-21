package app.pix.automation

import kotlin.math.abs
import kotlin.math.max

/**
 * Validates the applied geometry against optional, independently visible
 * canvas-grid evidence. The L-marker is the primary calibration source;
 * grid lines are supplemental and may be absent at normal zoom levels.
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
        val y = observed.vertical

        // Grid evidence is optional. A partial, weak or missing fit must not
        // invalidate a marker calibration; it is simply not used as a verdict.
        if (x == null || y == null ||
            x.confidence < MIN_CONFIDENCE || y.confidence < MIN_CONFIDENCE ||
            x.inlierCount < MIN_INLIERS || y.inlierCount < MIN_INLIERS
        ) {
            return Result(
                accepted = true,
                reason = "Сетка неразличима на этом масштабе; использовано совмещение по независимо найденному маркеру."
            )
        }

        // Only a complete, sufficiently strong two-axis grid fit may veto the
        // marker result. It can never be required for acceptance.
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
                "Обе оси дополнительно подтверждены видимыми границами полотна."
            } else {
                "Надёжно различимая сетка противоречит маркеру: " +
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
