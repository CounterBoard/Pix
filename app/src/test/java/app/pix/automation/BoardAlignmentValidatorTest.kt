package app.pix.automation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardAlignmentValidatorTest {
    private val expected = BoardScaleCalibrator.Alignment(
        cellWidth = 8.0,
        cellHeight = 7.0,
        leftGridLine = 40.0,
        bottomGridLine = 300.0,
        horizontalConfidence = 0.9,
        verticalConfidence = 0.9
    )

    @Test
    fun acceptsMatchingGridAsSupplementalConfirmation() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.2, 8.1, 0.82, 18),
                vertical = BoardGridRefiner.AxisFit(299.8, 6.95, 0.79, 17)
            )
        )
        assertTrue(result.reason, result.accepted)
    }

    @Test
    fun acceptsMarkerCalibrationWhenVerticalGridLinesAreNotVisible() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.0, 8.0, 0.9, 20),
                vertical = null
            )
        )
        assertTrue(result.reason, result.accepted)
    }

    @Test
    fun acceptsMarkerCalibrationWhenHorizontalGridLinesAreNotVisible() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = null,
                vertical = BoardGridRefiner.AxisFit(300.0, 7.0, 0.9, 20)
            )
        )
        assertTrue(result.reason, result.accepted)
    }

    @Test
    fun acceptsMarkerCalibrationWhenGridEvidenceIsWeakOrPartiallyVisible() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.0, 8.0, 0.54, 20),
                vertical = BoardGridRefiner.AxisFit(300.0, 7.0, 0.9, 20)
            )
        )
        assertTrue(result.reason, result.accepted)
    }

    @Test
    fun rejectsStrongCompleteGridThatContradictsMarkerPitch() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.0, 8.3, 0.9, 20),
                vertical = BoardGridRefiner.AxisFit(300.0, 7.0, 0.9, 20)
            )
        )
        assertFalse(result.accepted)
    }

    @Test
    fun rejectsStrongCompleteGridThatContradictsMarkerOrigin() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(41.0, 8.0, 0.9, 20),
                vertical = BoardGridRefiner.AxisFit(300.0, 7.0, 0.9, 20)
            )
        )
        assertFalse(result.accepted)
    }

    @Test
    fun acceptsMarkerCalibrationWhenThereAreTooFewVisibleGridLines() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.0, 8.0, 0.9, 7),
                vertical = BoardGridRefiner.AxisFit(300.0, 7.0, 0.9, 20)
            )
        )
        assertTrue(result.reason, result.accepted)
    }
}
