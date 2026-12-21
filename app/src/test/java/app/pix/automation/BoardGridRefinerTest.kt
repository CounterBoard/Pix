package app.pix.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor

class BoardGridRefinerTest {
    @Test
    fun refinesDifferentHorizontalAndVerticalPitchesFromGreyCanvasGrid() {
        val image = canvasGrid(
            width = 400,
            height = 350,
            left = 50.4,
            bottom = 300.0,
            cellWidth = 8.2,
            cellHeight = 7.1,
            columns = 30,
            rows = 27
        )
        val initial = BoardScaleCalibrator.Alignment(
            cellWidth = 8.0,
            cellHeight = 7.3,
            leftGridLine = 51.2,
            bottomGridLine = 299.2,
            horizontalConfidence = 0.8,
            verticalConfidence = 0.8
        )

        val refinement = BoardGridRefiner.refine(
            image.width,
            image.height,
            image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height),
            initial,
            columns = 30,
            rows = 27
        )

        assertNotNull("Expected the vertical canvas lines to refine X geometry", refinement.horizontal)
        assertNotNull("Expected the horizontal canvas lines to refine Y geometry", refinement.vertical)
        assertEquals(8.2, refinement.horizontal!!.pitch, 0.25)
        assertEquals(50.4, refinement.horizontal.origin, 0.8)
        assertEquals(7.1, refinement.vertical!!.pitch, 0.25)
        assertEquals(300.0, refinement.vertical.origin, 0.8)
        assertTrue(refinement.horizontal.confidence >= 0.28)
        assertTrue(refinement.vertical.confidence >= 0.28)
    }

    @Test
    fun combinesTwoConsistentCapturesWithoutAveragingConflictingAxes() {
        val image = canvasGrid(
            width = 400,
            height = 350,
            left = 50.4,
            bottom = 300.0,
            cellWidth = 8.2,
            cellHeight = 7.1,
            columns = 30,
            rows = 27
        )
        val initial = BoardScaleCalibrator.Alignment(
            cellWidth = 8.0,
            cellHeight = 7.3,
            leftGridLine = 51.2,
            bottomGridLine = 299.2,
            horizontalConfidence = 0.8,
            verticalConfidence = 0.8
        )
        val fit = BoardGridRefiner.refine(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height),
            initial, 30, 27
        )
        val combined = BoardGridRefiner.combine(initial, fit, fit)

        assertEquals(8.2, combined.cellWidth, 0.25)
        assertEquals(7.1, combined.cellHeight, 0.25)
        assertEquals(50.4, combined.leftGridLine, 0.8)
        assertEquals(300.0, combined.bottomGridLine, 0.8)
    }

    @Test
    fun refinesCellBoundariesFromColorTransitionsWhenGreyGridIsAbsent() {
        val image = canvasGrid(
            width = 400,
            height = 350,
            left = 50.4,
            bottom = 300.0,
            cellWidth = 8.2,
            cellHeight = 7.1,
            columns = 30,
            rows = 27,
            drawGreyGrid = false
        )
        val initial = BoardScaleCalibrator.Alignment(
            cellWidth = 8.0,
            cellHeight = 7.3,
            leftGridLine = 51.2,
            bottomGridLine = 299.2,
            horizontalConfidence = 0.8,
            verticalConfidence = 0.8
        )

        val refinement = BoardGridRefiner.refine(
            image.width, image.height, image.pixels,
            BoardScaleCalibrator.Bounds(0, 0, image.width, image.height),
            initial, columns = 30, rows = 27
        )

        assertNotNull("Expected colour boundaries to refine X geometry", refinement.horizontal)
        assertNotNull("Expected colour boundaries to refine Y geometry", refinement.vertical)
        assertEquals(8.2, refinement.horizontal!!.pitch, 0.3)
        assertEquals(7.1, refinement.vertical!!.pitch, 0.3)
    }

    @Test
    fun leavesMarkerGeometryUnchangedWhenCanvasHasNoRepeatedEdges() {
        val width = 360
        val height = 320
        val pixels = IntArray(width * height) { 0xFF323232.toInt() }
        val initial = BoardScaleCalibrator.Alignment(
            cellWidth = 8.0,
            cellHeight = 7.0,
            leftGridLine = 50.0,
            bottomGridLine = 300.0,
            horizontalConfidence = 0.9,
            verticalConfidence = 0.9
        )

        val refinement = BoardGridRefiner.refine(
            width, height, pixels,
            BoardScaleCalibrator.Bounds(0, 0, width, height),
            initial, columns = 30, rows = 27
        )

        assertEquals(null, refinement.horizontal)
        assertEquals(null, refinement.vertical)
        val combined = BoardGridRefiner.combine(initial, refinement, refinement)
        assertEquals(initial.cellWidth, combined.cellWidth, 0.0)
        assertEquals(initial.cellHeight, combined.cellHeight, 0.0)
        assertEquals(initial.leftGridLine, combined.leftGridLine, 0.0)
        assertEquals(initial.bottomGridLine, combined.bottomGridLine, 0.0)
    }

    @Test
    fun doesNotAcceptASingleGridCaptureAsIndependentConfirmation() {
        val initial = BoardScaleCalibrator.Alignment(
            cellWidth = 8.0,
            cellHeight = 7.0,
            leftGridLine = 50.0,
            bottomGridLine = 300.0,
            horizontalConfidence = 0.8,
            verticalConfidence = 0.8
        )
        val oneCapture = BoardGridRefiner.Refinement(
            horizontal = BoardGridRefiner.AxisFit(50.0, 8.2, 0.95, 20),
            vertical = BoardGridRefiner.AxisFit(300.0, 7.1, 0.95, 20)
        )

        val combined = BoardGridRefiner.combine(
            initial, oneCapture, BoardGridRefiner.Refinement(null, null)
        )

        assertEquals(initial.cellWidth, combined.cellWidth, 0.0)
        assertEquals(initial.cellHeight, combined.cellHeight, 0.0)
        assertEquals(initial.leftGridLine, combined.leftGridLine, 0.0)
        assertEquals(initial.bottomGridLine, combined.bottomGridLine, 0.0)
    }

    @Test
    fun conflictingGridCapturesFallBackToMarkerInsteadOfChoosingTheStrongerOne() {
        val initial = BoardScaleCalibrator.Alignment(
            cellWidth = 8.0,
            cellHeight = 7.0,
            leftGridLine = 50.0,
            bottomGridLine = 300.0,
            horizontalConfidence = 0.8,
            verticalConfidence = 0.8
        )
        val first = BoardGridRefiner.Refinement(
            horizontal = BoardGridRefiner.AxisFit(50.0, 8.0, 0.95, 20),
            vertical = BoardGridRefiner.AxisFit(300.0, 7.0, 0.95, 20)
        )
        val conflicting = BoardGridRefiner.Refinement(
            horizontal = BoardGridRefiner.AxisFit(54.0, 8.8, 0.70, 20),
            vertical = BoardGridRefiner.AxisFit(304.0, 7.8, 0.70, 20)
        )

        val combined = BoardGridRefiner.combine(initial, first, conflicting)

        assertEquals(initial.cellWidth, combined.cellWidth, 0.0)
        assertEquals(initial.cellHeight, combined.cellHeight, 0.0)
        assertEquals(initial.leftGridLine, combined.leftGridLine, 0.0)
        assertEquals(initial.bottomGridLine, combined.bottomGridLine, 0.0)
    }

    private data class SyntheticImage(val width: Int, val height: Int, val pixels: IntArray)

    private fun canvasGrid(
        width: Int,
        height: Int,
        left: Double,
        bottom: Double,
        cellWidth: Double,
        cellHeight: Double,
        columns: Int,
        rows: Int,
        drawGreyGrid: Boolean = true
    ): SyntheticImage {
        val pixels = IntArray(width * height) { 0xFF070710.toInt() }
        val palette = intArrayOf(
            0xFF202C44.toInt(),
            0xFF9B3939.toInt(),
            0xFF287B55.toInt(),
            0xFF9A7B27.toInt(),
            0xFF4D3D91.toInt(),
            0xFF318F9A.toInt(),
            0xFFB05B9B.toInt()
        )
        val top = bottom - rows * cellHeight
        val leftEdge = floor(left).toInt()
        val rightEdge = floor(left + columns * cellWidth).toInt()
        val topEdge = floor(top).toInt()
        val bottomEdge = floor(bottom).toInt()

        for (row in 0 until rows) {
            val y1 = floor(top + row * cellHeight).toInt()
            val y2 = floor(top + (row + 1) * cellHeight).toInt()
            for (column in 0 until columns) {
                val x1 = floor(left + column * cellWidth).toInt()
                val x2 = floor(left + (column + 1) * cellWidth).toInt()
                val color = palette[(row * 3 + column * 5) % palette.size]
                for (y in y1 until y2) {
                    if (y !in 0 until height) continue
                    for (x in x1 until x2) {
                        if (x in 0 until width) pixels[y * width + x] = color
                    }
                }
            }
        }

        // Draw neutral grid strokes over all cells. Each stroke is independent
        // of the palette color underneath it, as on a canvas with grey lines.
        if (drawGreyGrid) {
            val grid = 0xFF888888.toInt()
            for (column in 0..columns) {
            val x = floor(left + column * cellWidth).toInt()
            if (x in 0 until width) {
                for (y in topEdge..bottomEdge) {
                    if (y in 0 until height) pixels[y * width + x] = grid
                }
            }
        }
            for (row in 0..rows) {
                val y = floor(top + row * cellHeight).toInt()
                if (y in 0 until height) {
                    for (x in leftEdge..rightEdge) {
                        if (x in 0 until width) pixels[y * width + x] = grid
                    }
                }
            }
        }
        return SyntheticImage(width, height, pixels)
    }
}
