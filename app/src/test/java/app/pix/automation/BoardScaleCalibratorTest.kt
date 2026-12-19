package app.pix.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardScaleCalibratorTest {
    @Test
    fun detectsSquareGameCellGridAndFindsLowerLeftAnchor() {
        val image = gridImage(8.0)
        val result = detect(image)
        assertTrue("Expected a grid, got $result", result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(8.0, alignment.cellWidth, 0.25)
        assertEquals(8.0, alignment.cellHeight, 0.25)
        assertEquals(0.0, alignment.leftGridLine, 0.5)
        assertEquals(256.0, alignment.bottomGridLine, 0.6)
        assertTrue(alignment.horizontalConfidence >= 0.32)
        assertTrue(alignment.verticalConfidence >= 0.32)
    }

    @Test
    fun detectsFractionalCellPitchAtDifferentZoom() {
        val image = gridImage(5.5)
        val result = detect(image)
        assertTrue("Expected a fractional-pitch grid, got $result", result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(5.5, alignment.cellWidth, 0.5)
        assertEquals(5.5, alignment.cellHeight, 0.5)
    }

    @Test
    fun detectsVerySmallTwoPixelCells() {
        val image = gridImage(2.0)
        val result = detect(image)
        assertTrue("Expected a two-pixel grid, got $result", result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(2.0, alignment.cellWidth, 0.25)
        assertEquals(2.0, alignment.cellHeight, 0.25)
    }

    @Test
    fun ignoresOverlayAndHudRectanglesDuringGridDetection() {
        val image = gridImage(8.0)
        val ignored = listOf(
            BoardScaleCalibrator.Bounds(0, 0, 100, 100),
            BoardScaleCalibrator.Bounds(120, 120, 80, 80)
        )
        val result = BoardScaleCalibrator.detectGrid(
            image.width,
            image.height,
            image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height),
            ignored
        )
        assertTrue("Expected a grid outside ignored rectangles, got $result",
            result is BoardScaleCalibrator.Detection.Found)
    }

    @Test
    fun rejectsImageWithoutRepeatedCellBoundaries() {
        val image = noisyImage(260, 260)
        assertEquals(BoardScaleCalibrator.Detection.NotFound, detect(image))
    }

    @Test
    fun rejectsInvalidSearchArea() {
        val image = gridImage(8.0)
        assertEquals(
            BoardScaleCalibrator.Detection.NotFound,
            BoardScaleCalibrator.detectGrid(
                image.width,
                image.height,
                image.pixels,
                BoardScaleCalibrator.Bounds(-1, 0, image.width, image.height)
            )
        )
    }

    private data class SyntheticImage(val width: Int, val height: Int, val pixels: IntArray)

    private fun gridImage(cellPitch: Double): SyntheticImage {
        val width = 260
        val height = 260
        val pixels = IntArray(width * height) { 0xFF070710.toInt() }
        var row = 0
        var top = 0
        while (top < height) {
            val bottom = ((row + 1) * cellPitch).toInt().let { if (it <= top) top + 1 else it }
            var column = 0
            var left = 0
            while (left < width) {
                val right = ((column + 1) * cellPitch).toInt().let { if (it <= left) left + 1 else it }
                val red = 30 + ((column * 37 + row * 13) % 220)
                val green = 30 + ((column * 17 + row * 47) % 220)
                val blue = 30 + ((column * 71 + row * 29) % 220)
                val color = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
                for (y in top until minOf(bottom, height)) {
                    for (x in left until minOf(right, width)) pixels[y * width + x] = color
                }
                left = right
                column++
            }
            top = bottom
            row++
        }
        return SyntheticImage(width, height, pixels)
    }

    private fun noisyImage(width: Int, height: Int): SyntheticImage {
        var seed = 0x13579BDF
        val pixels = IntArray(width * height) {
            seed = seed * 1_103_515_245 + 12_345
            val red = (seed ushr 16) and 0xFF
            seed = seed * 1_103_515_245 + 12_345
            val green = (seed ushr 16) and 0xFF
            seed = seed * 1_103_515_245 + 12_345
            val blue = (seed ushr 16) and 0xFF
            (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
        }
        return SyntheticImage(width, height, pixels)
    }

    private fun detect(image: SyntheticImage) = BoardScaleCalibrator.detectGrid(
        image.width,
        image.height,
        image.pixels,
        BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
    )
}
