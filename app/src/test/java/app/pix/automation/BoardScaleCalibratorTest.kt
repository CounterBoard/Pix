package app.pix.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardScaleCalibratorTest {
    @Test
    fun detectsWhiteOneTwoFourPatternAndMeasuresCellPitch() {
        val image = markerImage(6)
        val result = detect(image)
        assertTrue("Expected 1-2-4 marker, got $result", result is BoardScaleCalibrator.Detection.Found)
        val marker = (result as BoardScaleCalibrator.Detection.Found).marker
        assertEquals(6.0, marker.cellWidth, 0.1)
        assertEquals(6.0, marker.cellHeight, 0.1)
    }

    @Test
    fun detectsSmallTwoPixelWhiteCells() {
        val image = markerImage(2)
        val result = detect(image)
        assertTrue("Expected tiny 1-2-4 marker, got $result", result is BoardScaleCalibrator.Detection.Found)
        val marker = (result as BoardScaleCalibrator.Detection.Found).marker
        assertEquals(2.0, marker.cellWidth, 0.1)
        assertEquals(2.0, marker.cellHeight, 0.1)
    }

    @Test
    fun acceptsSlightlyOffWhiteCapturedPixels() {
        val image = markerImage(4, 0xFFE9E9E9.toInt())
        val result = detect(image)
        assertTrue("Expected antialiased marker, got $result", result is BoardScaleCalibrator.Detection.Found)
    }

    @Test
    fun rejectsIncompletePattern() {
        val image = markerImage(5)
        // Remove one of the four cells in the bottom row.
        fill(image.pixels, image.width, 40 + 4 * 10, 40 + 4 * 10, 5, 5, 0xFF070710.toInt())
        assertEquals(BoardScaleCalibrator.Detection.NotFound, detect(image))
    }

    @Test
    fun templateSmallerThanGameCellsMeansShrinkMap() {
        assertEquals(BoardScaleCalibrator.Advice.SHRINK_MAP,
            BoardScaleCalibrator.compare(8.0, 8.0, 10.0, 10.0))
    }

    @Test
    fun templateLargerThanGameCellsMeansEnlargeMap() {
        assertEquals(BoardScaleCalibrator.Advice.ENLARGE_MAP,
            BoardScaleCalibrator.compare(12.0, 12.0, 10.0, 10.0))
    }

    @Test
    fun smallRoundingDifferenceIsAcceptedAsMatch() {
        assertEquals(BoardScaleCalibrator.Advice.MATCH,
            BoardScaleCalibrator.compare(10.3, 10.2, 10.0, 10.0))
    }

    @Test
    fun differentHorizontalAndVerticalScaleRequiresProportionCheck() {
        assertEquals(BoardScaleCalibrator.Advice.CHECK_PROPORTIONS,
            BoardScaleCalibrator.compare(8.0, 12.0, 10.0, 10.0))
    }

    private data class SyntheticImage(val width: Int, val height: Int, val pixels: IntArray)

    private fun markerImage(cell: Int, white: Int = 0xFFFFFFFF.toInt()): SyntheticImage {
        val width = 140
        val height = 120
        val pixels = IntArray(width * height) { 0xFF070710.toInt() }
        val left = 40
        val top = 40
        val positions = arrayOf(
            0 to 0,
            0 to 2, 2 to 2,
            0 to 4, 2 to 4, 4 to 4, 6 to 4
        )
        for ((x, y) in positions) {
            fill(pixels, width, left + x * cell, top + y * cell, cell, cell, white)
        }
        return SyntheticImage(width, height, pixels)
    }

    private fun detect(image: SyntheticImage) = BoardScaleCalibrator.detect(
        image.width, image.height, image.pixels,
        BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
    )

    private fun fill(
        pixels: IntArray, stride: Int, left: Int, top: Int,
        width: Int, height: Int, color: Int
    ) {
        for (y in top until top + height) for (x in left until left + width) {
            pixels[y * stride + x] = color
        }
    }
}
