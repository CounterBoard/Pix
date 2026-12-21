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
    fun acceptsMatchingIndependentGridOnBothAxes() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.2, 8.1, 0.82, 18),
                vertical = BoardGridRefiner.AxisFit(299.8, 6.95, 0.79, 17)
            ),
            markerIndependentlyConfirmed = true
        )
        assertTrue(result.reason, result.accepted)
    }

    @Test
    fun acceptsWhenVerticalGridBoundariesAreNotVisible() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.2, 8.1, 0.82, 18),
                vertical = null
            ),
            markerIndependentlyConfirmed = true
        )
        assertTrue(result.reason, result.accepted)
    }

    @Test
    fun acceptsWhenGridIsNotVisibleAtCurrentZoom() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(null, null),
            markerIndependentlyConfirmed = true
        )
        assertTrue(result.reason, result.accepted)
        assertTrue(result.reason.contains("Границы сетки неразличимы"))
    }

    @Test
    fun rejectsWhenMarkerWasNotIndependentlyConfirmed() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(null, null),
            markerIndependentlyConfirmed = false
        )
        assertFalse(result.accepted)
    }

    @Test
    fun treatsLowConfidenceAxisAsUnavailableInsteadOfRejectingMarkerCalibration() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.0, 8.0, 0.54, 20),
                vertical = null
            ),
            markerIndependentlyConfirmed = true
        )
        assertTrue(result.reason, result.accepted)
        assertTrue(result.reason.contains("недостаточно надёжных границ"))
    }

    @Test
    fun rejectsPitchErrorThatWouldCompoundAcrossTheTemplate() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.0, 8.3, 0.9, 20),
                vertical = null
            ),
            markerIndependentlyConfirmed = true
        )
        assertFalse(result.accepted)
    }

    @Test
    fun rejectsOriginOffsetEvenWhenCellPitchMatches() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = null,
                vertical = BoardGridRefiner.AxisFit(302.0, 7.0, 0.9, 20)
            ),
            markerIndependentlyConfirmed = true
        )
        assertFalse(result.accepted)
    }

    @Test
    fun treatsSparseAxisEvidenceAsUnavailableInsteadOfRejectingMarkerCalibration() {
        val result = BoardAlignmentValidator.validate(
            expected,
            BoardGridRefiner.Refinement(
                horizontal = BoardGridRefiner.AxisFit(40.0, 8.0, 0.9, 7),
                vertical = null
            ),
            markerIndependentlyConfirmed = true
        )
        assertTrue(result.reason, result.accepted)
        assertTrue(result.reason.contains("недостаточно надёжных границ"))
    }
}
