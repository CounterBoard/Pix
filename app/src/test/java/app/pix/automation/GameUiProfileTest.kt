package app.pix.automation

import app.pix.model.SwatchPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameUiProfileTest {
    private val referenceSize = GameUiProfile.ScreenSize(709, 1536)

    @Test
    fun mapsColorAndPlaceButtonsToScreenshotCoordinates() {
        assertEquals(111f, GameUiProfile.colorButton(referenceSize).x, 0.01f)
        assertEquals(1294f, GameUiProfile.colorButton(referenceSize).y, 0.01f)
        assertEquals(591f, GameUiProfile.placeButton(referenceSize).x, 0.01f)
        assertEquals(1294f, GameUiProfile.placeButton(referenceSize).y, 0.01f)
    }

    @Test
    fun recognizesCurrentColorButtonBorderSpan() {
        assertEquals(1257f, GameUiProfile.COLOR_BUTTON_BORDER_Y, 0.01f)
        assertEquals(20f, GameUiProfile.COLOR_BUTTON_BORDER_LEFT, 0.01f)
        assertEquals(130f, GameUiProfile.COLOR_BUTTON_BORDER_RIGHT, 0.01f)
        assertTrue(GameUiProfile.hasColorButtonBorderCoverage(13, 17))
        assertFalse(GameUiProfile.hasColorButtonBorderCoverage(12, 17))
    }

    @Test
    fun detectsPlaceButtonRedOnlyAtItsLeftEdge() {
        assertTrue(GameUiProfile.isPlaceButtonRed(229, 9, 20))
        assertTrue(GameUiProfile.hasPlaceButtonRedCoverage(3, 3))
        assertTrue(GameUiProfile.hasPlaceButtonRedCoverage(2, 3))
        assertFalse(GameUiProfile.hasPlaceButtonRedCoverage(1, 3))
        assertFalse(GameUiProfile.hasPlaceButtonRedCoverage(0, 3))
        assertFalse(GameUiProfile.hasPlaceButtonRedCoverage(0, 0))
        assertFalse(GameUiProfile.isPlaceButtonRed(14, 16, 34))
    }

    @Test
    fun detectsPlaceButtonBodyIndependentlyFromItsRedLeftEdge() {
        assertTrue(GameUiProfile.hasPlaceButtonBodyCoverage(8, 3))
        assertTrue(GameUiProfile.hasPlaceButtonBodyCoverage(6, 2))
        assertFalse(GameUiProfile.hasPlaceButtonBodyCoverage(5, 3))
        assertFalse(GameUiProfile.hasPlaceButtonBodyCoverage(8, 1))
    }

    @Test
    fun mapsAllPaletteColorsToTheSuppliedFourByFourGrid() {
        assertEquals(SwatchPosition(1, 0), app.pix.model.PaletteGrid.position("#EF4444"))
        assertEquals(SwatchPosition(3, 0), app.pix.model.PaletteGrid.position("#EC4899"))

        val red = GameUiProfile.swatch("#EF4444", referenceSize)!!
        assertEquals(105f, red.x, 0.01f)
        assertEquals(1218f, red.y, 0.01f)

        val cyan = GameUiProfile.swatch("#06B6D4", referenceSize)!!
        assertEquals(604f, cyan.x, 0.01f)
        assertEquals(1395f, cyan.y, 0.01f)
    }

    @Test
    fun onlyCentralBoardAreaIsTouchable() {
        assertTrue(GameUiProfile.isSafeBoardTap(GameUiProfile.ScreenPoint(300f, 600f), referenceSize))
        assertFalse(GameUiProfile.isSafeBoardTap(GameUiProfile.ScreenPoint(55f, 400f), referenceSize))
        assertFalse(GameUiProfile.isSafeBoardTap(GameUiProfile.colorButton(referenceSize), referenceSize))
        assertFalse(GameUiProfile.isSafeBoardTap(GameUiProfile.placeButton(referenceSize), referenceSize))
        assertFalse(GameUiProfile.isSafeBoardTap(GameUiProfile.ScreenPoint(350f, 1500f), referenceSize))
        assertFalse(GameUiProfile.isSafeBoardTap(GameUiProfile.ScreenPoint(200f, 1180f), referenceSize))
    }

    @Test
    fun initialGuideFitsInsideSafeBoardArea() {
        val rect = GameUiProfile.initialGuideRect(1000, 1000, referenceSize)
        assertTrue(rect.left >= 90)
        assertTrue(rect.top >= 366)
        assertTrue(rect.left + rect.width <= 708)
        assertTrue(rect.top + rect.height <= 1233)
    }

    @Test
    fun initialGuidePreservesSourceAspectRatio() {
        val rect = GameUiProfile.initialGuideRect(1000, 500, referenceSize)
        assertEquals(2f, rect.width.toFloat() / rect.height.toFloat(), 0.015f)
    }
}
