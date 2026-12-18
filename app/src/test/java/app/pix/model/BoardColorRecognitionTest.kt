package app.pix.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardColorRecognitionTest {
    @Test
    fun paletteGridMatchesScreenshotOrder() {
        assertEquals("#EF4444", PaletteGrid.colorAt(1, 0))
        assertEquals("#FACC15", PaletteGrid.colorAt(1, 2))
        assertEquals("#EC4899", PaletteGrid.colorAt(3, 0))
        assertEquals(SwatchPosition(row = 2, column = 3), PaletteGrid.position("#A855F7"))
    }

    @Test
    fun cleanPaletteColorsAreRecognizedExactly() {
        BoardColorRecognition.paletteHex.forEach { hex ->
            val result = BoardColorRecognition.recognize(RgbSample.fromHex(hex))
            assertTrue("$hex should be exact, got $result", result is PaletteRecognition.Exact)
            assertEquals(hex, (result as PaletteRecognition.Exact).hex)
        }
    }

    @Test
    fun untouchedDarkCanvasIsRecognizedAsEmptyRatherThanDimmedPalettePixel() {
        val result = BoardColorRecognition.recognize(RgbSample(7, 7, 16))
        assertEquals(PaletteRecognition.EmptyCanvas, result)
    }

    @Test
    fun blankCanvasIsNotStoredAsAPaintedPaletteColor() {
        val cache = StableBoardColorCache()
        val key = BoardCellKey(4, 9)
        assertEquals(
            StableCellColor.EmptyCanvas,
            cache.observe(key, RgbSample(7, 7, 16), BoardVisualState.BOARD_READY)
        )
        assertEquals(null, cache.get(key))
    }

    @Test
    fun darkenedSelectedRedIsNotReclassifiedAsAnotherPaletteColor() {
        val red = RgbSample.fromHex("#EF4444")
        val darkened = RgbSample(
            (red.red * 0.72).toInt(),
            (red.green * 0.72).toInt(),
            (red.blue * 0.72).toInt()
        )

        val result = BoardColorRecognition.recognize(darkened)

        assertTrue("Expected a dimming result, got $result", result is PaletteRecognition.Darkened)
        assertEquals("#EF4444", (result as PaletteRecognition.Darkened).underlyingHex)
        assertFalse(result is PaletteRecognition.Exact)
    }

    @Test
    fun selectedCellFrameCannotOverwriteCleanCachedColor() {
        val cache = StableBoardColorCache()
        val cell = BoardCellKey(12, 8)
        val red = RgbSample.fromHex("#EF4444")
        val darkenedRed = RgbSample(
            (red.red * 0.72).toInt(),
            (red.green * 0.72).toInt(),
            (red.blue * 0.72).toInt()
        )

        assertEquals(
            StableCellColor.Known("#EF4444", reusedPreviousFrame = false),
            cache.observe(cell, red, BoardVisualState.BOARD_READY)
        )

        val selected = cache.observe(cell, darkenedRed, BoardVisualState.CELL_SELECTED)
        assertEquals(
            StableCellColor.Known("#EF4444", reusedPreviousFrame = true),
            selected
        )
        assertEquals("#EF4444", cache.get(cell))
    }

    @Test
    fun paletteOpenFrameIsIgnoredEvenIfItLooksLikeAnotherPaletteColor() {
        val cache = StableBoardColorCache()
        val cell = BoardCellKey(2, 4)
        val cleanBlue = RgbSample.fromHex("#3B82F6")

        cache.observe(cell, cleanBlue, BoardVisualState.BOARD_READY)
        val result = cache.observe(
            cell,
            RgbSample.fromHex("#374151"),
            BoardVisualState.PALETTE_OPEN
        )

        assertEquals(StableCellColor.Known("#3B82F6", reusedPreviousFrame = true), result)
        assertEquals("#3B82F6", cache.get(cell))
    }

    @Test
    fun noCleanObservationMeansWaitInsteadOfGuessing() {
        val cache = StableBoardColorCache()
        val result = cache.observe(
            BoardCellKey(0, 0),
            RgbSample.fromHex("#EF4444"),
            BoardVisualState.CELL_SELECTED
        )

        assertEquals(StableCellColor.NeedsCleanFrame, result)
    }

    @Test
    fun multiPointRecognitionAcceptsTheStrictMajorityAndIgnoresOneOutlier() {
        val red = RgbSample.fromHex("#EF4444")
        val result = BoardColorRecognition.recognize(
            listOf(red, red, red, red, RgbSample(100, 160, 80))
        )

        assertTrue("Expected majority red, got $result", result is PaletteRecognition.Exact)
        assertEquals("#EF4444", (result as PaletteRecognition.Exact).hex)
    }

    @Test
    fun multiPointRecognitionDoesNotGuessWhenSamplesAreSplit() {
        val result = BoardColorRecognition.recognize(
            listOf(
                RgbSample.fromHex("#EF4444"),
                RgbSample.fromHex("#EF4444"),
                RgbSample.fromHex("#3B82F6"),
                RgbSample.fromHex("#3B82F6"),
                RgbSample(100, 160, 80)
            )
        )

        assertTrue("A split sample must remain uncertain, got $result", result is PaletteRecognition.Unknown)
    }

    @Test
    fun multiPointRecognitionPreservesDarkenedCellWarningWhenItHasMajority() {
        val red = RgbSample.fromHex("#EF4444")
        val darkenedRed = RgbSample(
            (red.red * 0.72).toInt(),
            (red.green * 0.72).toInt(),
            (red.blue * 0.72).toInt()
        )
        val result = BoardColorRecognition.recognize(
            listOf(darkenedRed, darkenedRed, darkenedRed, red, red)
        )

        assertTrue("Expected a dimming result, got $result", result is PaletteRecognition.Darkened)
        assertEquals("#EF4444", (result as PaletteRecognition.Darkened).underlyingHex)
    }

}
