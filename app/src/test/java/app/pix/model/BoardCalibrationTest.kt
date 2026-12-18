package app.pix.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BoardCalibrationTest {
    @Test
    fun mapsOppositeCornersAndInteriorCells() {
        val calibration = BoardCalibration(
            templateWidth = 11,
            templateHeight = 6,
            firstCellCenter = CalibrationPoint(100f, 200f),
            lastCellCenter = CalibrationPoint(300f, 300f),
            contentOffsetY = 24f
        )

        assertEquals(ScreenPoint(100f, 224f), calibration.screenCenterForCell(0, 0))
        assertEquals(ScreenPoint(300f, 324f), calibration.screenCenterForCell(10, 5))
        assertEquals(ScreenPoint(200f, 274f), calibration.screenCenterForCell(5, 2))
        assertNull(calibration.screenCenterForCell(11, 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsReversedPoints() {
        BoardCalibration(
            templateWidth = 10,
            templateHeight = 10,
            firstCellCenter = CalibrationPoint(200f, 200f),
            lastCellCenter = CalibrationPoint(100f, 100f)
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnrealisticallySmallCellSpacing() {
        BoardCalibration(
            templateWidth = 100,
            templateHeight = 100,
            firstCellCenter = CalibrationPoint(0f, 0f),
            lastCellCenter = CalibrationPoint(100f, 100f)
        )
    }
}
