package app.pix.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor

class BoardScaleCalibratorTest {
    @Test
    fun detectsFiveByFiveLMarkerAndFindsLowerLeftAnchor() {
        val image = markerImage(8.0)
        val result = detect(image)
        assertTrue("Expected an L marker, got $result", result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(8.0, alignment.cellWidth, 0.25)
        assertEquals(8.0, alignment.cellHeight, 0.25)
        assertEquals(40.0, alignment.leftGridLine, 0.5)
        assertEquals(80.0, alignment.bottomGridLine, 0.5)
        assertTrue(alignment.horizontalConfidence >= 0.60)
        assertTrue(alignment.verticalConfidence >= 0.60)
    }

    @Test
    fun toleratesSmallColorShiftInMarkerPixels() {
        val image = markerImage(8.0, markerColor = 0xFFE8E8FF.toInt())
        val result = detect(image)
        assertTrue("Expected a slightly color-shifted L marker, got $result",
            result is BoardScaleCalibrator.Detection.Found)
    }

    @Test
    fun detectsFractionalCellPitch() {
        val image = markerImage(5.5)
        val result = detect(image)
        assertTrue("Expected a fractional-pitch L marker, got $result",
            result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(5.5, alignment.cellWidth, 0.6)
        assertEquals(5.5, alignment.cellHeight, 0.6)
    }

    @Test
    fun refinesTranslatedFractionalMarkerFromAllNineCellCenters() {
        val image = markerImage(7.3, originX = 73, originY = 91)
        val result = detect(image)
        assertTrue("Expected a translated fractional-pitch L marker, got $result",
            result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(7.3, alignment.cellWidth, 0.35)
        assertEquals(7.3, alignment.cellHeight, 0.35)
        assertEquals(73.0, alignment.leftGridLine, 0.45)
        assertEquals(91.0 + 5.0 * 7.3, alignment.bottomGridLine, 0.45)
    }

    @Test
    fun detectsNonSquareCellPitchWithoutRejectingCalibration() {
        val image = markerImage(8.0, horizontalPitch = 9.5, verticalPitch = 6.5)
        val result = detect(image)
        assertTrue("Expected a non-square-cell L marker, got $result",
            result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(9.5, alignment.cellWidth, 0.6)
        assertEquals(6.5, alignment.cellHeight, 0.6)
    }

    @Test
    fun rejectsMarkerWhenAnEmptyCellContainsSameColorNoise() {
        val image = markerImage(8.0, fillOneEmptyCell = true)
        assertEquals(BoardScaleCalibrator.Detection.NotFound, detect(image))
    }

    @Test
    fun detectsVerySmallTwoPixelCells() {
        val image = markerImage(2.0)
        val result = detect(image)
        assertTrue("Expected a two-pixel L marker, got $result",
            result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(2.0, alignment.cellWidth, 0.25)
        assertEquals(2.0, alignment.cellHeight, 0.25)
    }

    @Test
    fun toleratesOnePixelGapsBetweenMarkerCells() {
        val image = markerImage(6.0, gap = 1)
        val result = detect(image)
        assertTrue("Expected a gapped L marker, got $result",
            result is BoardScaleCalibrator.Detection.Found)

        val alignment = (result as BoardScaleCalibrator.Detection.Found).alignment
        assertEquals(6.0, alignment.cellWidth, 0.25)
        assertEquals(6.0, alignment.cellHeight, 0.25)
    }

    @Test
    fun toleratesDarkenedSelectedCornerCell() {
        val image = markerImage(8.0, darkenBottomLeftCell = true)
        val result = detect(image)
        assertTrue("Expected the selected-cell marker to remain detectable, got $result",
            result is BoardScaleCalibrator.Detection.Found)
    }

    @Test
    fun rejectsFullFiveByFiveBlock() {
        val image = markerImage(8.0, fillFullBlock = true)
        assertEquals(BoardScaleCalibrator.Detection.NotFound, detect(image))
    }

    @Test
    fun rejectsLMarkerWithMissingArmCell() {
        val image = markerImage(8.0, omitOneMarkerCell = true)
        assertEquals(BoardScaleCalibrator.Detection.NotFound, detect(image))
    }

    @Test
    fun ignoresHudArea() {
        val image = markerImage(8.0)
        val ignored = listOf(BoardScaleCalibrator.Bounds(0, 0, 20, 20))
        val result = BoardScaleCalibrator.detectCornerMarker(
            image.width,
            image.height,
            image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height),
            ignored
        )
        assertTrue(result is BoardScaleCalibrator.Detection.Found)
    }

    @Test
    fun rejectsImageWithoutMarker() {
        val image = noisyImage(260, 260)
        assertEquals(BoardScaleCalibrator.Detection.NotFound, detect(image))
    }

    @Test
    fun rejectsInvalidSearchArea() {
        val image = markerImage(8.0)
        assertEquals(
            BoardScaleCalibrator.Detection.NotFound,
            BoardScaleCalibrator.detectCornerMarker(
                image.width,
                image.height,
                image.pixels,
                BoardScaleCalibrator.Bounds(-1, 0, image.width, image.height)
            )
        )
    }

    private data class SyntheticImage(val width: Int, val height: Int, val pixels: IntArray)

    private fun markerImage(
        pitch: Double,
        gap: Int = 0,
        darkenBottomLeftCell: Boolean = false,
        fillFullBlock: Boolean = false,
        omitOneMarkerCell: Boolean = false,
        originX: Int = 40,
        originY: Int = 40,
        fillOneEmptyCell: Boolean = false,
        markerColor: Int = 0xFFFFFFFF.toInt(),
        horizontalPitch: Double = pitch,
        verticalPitch: Double = pitch
    ): SyntheticImage {
        val width = 260
        val height = 260
        val pixels = IntArray(width * height) { 0xFF070710.toInt() }
        val cellWidth = horizontalPitch - gap
        val cellHeight = verticalPitch - gap
        val cells = mutableListOf<Pair<Int, Int>>()

        if (fillFullBlock) {
            for (row in 0 until 5) for (column in 0 until 5) cells += column to row
        } else {
            for (row in 0 until 5) cells += 0 to row
            for (column in 1 until 5) cells += column to 4
        }

        if (omitOneMarkerCell && cells.isNotEmpty()) cells.removeAt(1)
        if (fillOneEmptyCell) cells += 2 to 2

        for ((column, row) in cells) {
            val left = originX + floor(column * horizontalPitch).toInt()
            val top = originY + floor(row * verticalPitch).toInt()
            val right = originX + floor(column * horizontalPitch + cellWidth).toInt()
            val bottom = originY + floor(row * verticalPitch + cellHeight).toInt()
            val selected = darkenBottomLeftCell && column == 0 && row == 4
            val color = if (selected) 0xFF808080.toInt() else markerColor
            for (y in top until bottom) {
                for (x in left until right) {
                    pixels[y * width + x] = color
                }
            }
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

    private fun detect(image: SyntheticImage) = BoardScaleCalibrator.detectCornerMarker(
        image.width,
        image.height,
        image.pixels,
        BoardScaleCalibrator.Bounds(0, 0, image.width, image.height)
    )
}
