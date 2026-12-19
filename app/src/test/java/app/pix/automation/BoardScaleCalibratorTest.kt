package app.pix.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardScaleCalibratorTest {
    @Test
    fun detectsOrderedTwoByTwoMarkerWithOneCellBlackMargin() {
        val image = markerImage()
        val result = BoardScaleCalibrator.detect(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
        )

        assertTrue("Expected a marker, got $result", result is BoardScaleCalibrator.Detection.Found)
        val marker = (result as BoardScaleCalibrator.Detection.Found).marker
        assertEquals(12.0, marker.cellWidth, 0.1)
        assertEquals(12.0, marker.cellHeight, 0.1)
        assertEquals(60, marker.bounds.left)
        assertEquals(48, marker.bounds.top)
    }

    @Test
    fun rejectsMarkerWhenBlackMarginIsMissing() {
        val image = markerImage()
        // A non-black neighbouring square violates the required one-cell ring.
        fill(image.pixels, image.width, 48, 36, 12, 12, 0xFFEF4444.toInt())
        val result = BoardScaleCalibrator.detect(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
        )

        assertEquals(BoardScaleCalibrator.Detection.NotFound, result)
    }

    @Test
    fun templateSmallerThanGameCellsMeansShrinkMap() {
        assertEquals(
            BoardScaleCalibrator.Advice.SHRINK_MAP,
            BoardScaleCalibrator.compare(8.0, 8.0, 10.0, 10.0)
        )
    }

    @Test
    fun templateLargerThanGameCellsMeansEnlargeMap() {
        assertEquals(
            BoardScaleCalibrator.Advice.ENLARGE_MAP,
            BoardScaleCalibrator.compare(12.0, 12.0, 10.0, 10.0)
        )
    }

    @Test
    fun smallRoundingDifferenceIsAcceptedAsMatch() {
        assertEquals(
            BoardScaleCalibrator.Advice.MATCH,
            BoardScaleCalibrator.compare(10.3, 10.2, 10.0, 10.0)
        )
    }

    @Test
    fun differentHorizontalAndVerticalScaleRequiresProportionCheck() {
        assertEquals(
            BoardScaleCalibrator.Advice.CHECK_PROPORTIONS,
            BoardScaleCalibrator.compare(8.0, 12.0, 10.0, 10.0)
        )
    }


    @Test
    fun detectsMarkerWhenEachColorCellIsOnlyTwoScreenPixelsWide() {
        val image = tinyMarkerImage(cellSize = 2)
        val result = BoardScaleCalibrator.detect(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
        )

        assertTrue("Expected tiny marker, got $result", result is BoardScaleCalibrator.Detection.Found)
        val marker = (result as BoardScaleCalibrator.Detection.Found).marker
        assertEquals(2.0, marker.cellWidth, 0.1)
        assertEquals(2.0, marker.cellHeight, 0.1)
    }

    @Test
    fun detectsMarkerWhenEachColorCellIsThreeScreenPixelsWide() {
        val image = tinyMarkerImage(cellSize = 3)
        val result = BoardScaleCalibrator.detect(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
        )

        assertTrue("Expected small marker, got $result", result is BoardScaleCalibrator.Detection.Found)
        val marker = (result as BoardScaleCalibrator.Detection.Found).marker
        assertEquals(3.0, marker.cellWidth, 0.1)
        assertEquals(3.0, marker.cellHeight, 0.1)
    }


    @Test
    fun detectsMarkerWithOnePixelCaptureGapsInsideSwatches() {
        val image = markerImage()
        // A one-pixel dark seam can appear when the board is captured at a
        // fractional zoom. The detector should bridge the seam locally.
        for (y in 48 until 72) image.pixels[y * image.width + 65] = 0xFF070710.toInt()
        for (y in 48 until 72) image.pixels[y * image.width + 77] = 0xFF070710.toInt()
        val result = BoardScaleCalibrator.detect(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
        )
        assertTrue("Expected a marker with capture gaps, got $result", result is BoardScaleCalibrator.Detection.Found)
    }

    @Test
    fun detectsMarkerWithSlightColorShiftAndMinorRingNoise() {
        val image = markerImage()
        // Slight channel shifts simulate rendering/capture color variation.
        for (y in 48 until 72) {
            for (x in 60 until 84) {
                val index = y * image.width + x
                val color = image.pixels[index]
                val red = (((color shr 16) and 0xFF) - 8).coerceAtLeast(0)
                val green = (((color shr 8) and 0xFF) - 5).coerceAtLeast(0)
                val blue = ((color and 0xFF) - 4).coerceAtLeast(0)
                image.pixels[index] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        // Keep ring noise below the new tolerance.
        for (y in 36 until 96 step 3) {
            image.pixels[y * image.width + 54] = 0xFF202020.toInt()
        }
        val result = BoardScaleCalibrator.detect(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
        )
        assertTrue("Expected a marker with minor image noise, got $result", result is BoardScaleCalibrator.Detection.Found)
    }

    private fun tinyMarkerImage(cellSize: Int): SyntheticImage {
        val width = 100
        val height = 100
        val pixels = IntArray(width * height) { 0xFF070710.toInt() }
        val left = 40
        val top = 40
        fill(pixels, width, left, top, cellSize, cellSize, 0xFFEF4444.toInt())
        fill(pixels, width, left + cellSize, top, cellSize, cellSize, 0xFF3B82F6.toInt())
        fill(pixels, width, left, top + cellSize, cellSize, cellSize, 0xFFFACC15.toInt())
        fill(pixels, width, left + cellSize, top + cellSize, cellSize, cellSize, 0xFF22C55E.toInt())
        return SyntheticImage(width, height, pixels)
    }

    private data class SyntheticImage(val width: Int, val height: Int, val pixels: IntArray)

    private fun markerImage(): SyntheticImage {
        val width = 180
        val height = 150
        val pixels = IntArray(width * height) { 0xFF070710.toInt() }
        fill(pixels, width, 60, 48, 12, 12, 0xFFEF4444.toInt())
        fill(pixels, width, 72, 48, 12, 12, 0xFF3B82F6.toInt())
        fill(pixels, width, 60, 60, 12, 12, 0xFFFACC15.toInt())
        fill(pixels, width, 72, 60, 12, 12, 0xFF22C55E.toInt())
        return SyntheticImage(width, height, pixels)
    }

    private fun fill(
        pixels: IntArray,
        stride: Int,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        color: Int
    ) {
        for (y in top until top + height) {
            for (x in left until left + width) pixels[y * stride + x] = color
        }
    }
}
