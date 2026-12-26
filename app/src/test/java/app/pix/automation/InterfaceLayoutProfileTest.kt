package app.pix.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InterfaceLayoutProfileTest {
    private fun detectedProfile() = InterfaceLayoutProfile(
        referenceWidth = 709,
        referenceHeight = 1536,
        canvasLeft = 0.13f,
        canvasTop = 0.24f,
        canvasBottom = 0.75f,
        colorButton = NormalizedRect(0.02f, 0.82f, 0.19f, 0.87f),
        placeButton = NormalizedRect(0.69f, 0.82f, 0.985f, 0.87f),
        placeRedProbe = NormalizedRect(0.70f, 0.84f, 0.73f, 0.85f),
        paletteGrid = NormalizedRect(0.04f, 0.70f, 0.96f, 0.94f)
    )

    @Test
    fun automaticallyDetectedProfileIsReusableAtAnotherResolutionWithSameAspectRatio() {
        val profile = detectedProfile()
        assertTrue(profile.isCompatibleWith(GameUiProfile.ScreenSize(1080, 2340)))
        assertTrue(profile.isCompatibleWith(GameUiProfile.ScreenSize(1440, 3120)))
    }

    @Test
    fun reported1080By2392DisplayRemainsCompatibleWithReferenceProfile() {
        val profile = detectedProfile()
        assertTrue(profile.isCompatibleWith(GameUiProfile.ScreenSize(1080, 2392)))
    }

    @Test
    fun automaticallyDetectedProfileIsRejectedForDifferentOrientationOrAspectRatio() {
        val profile = detectedProfile()
        assertFalse(profile.isCompatibleWith(GameUiProfile.ScreenSize(1536, 709)))
        assertFalse(profile.isCompatibleWith(GameUiProfile.ScreenSize(1200, 1920)))
    }

    @Test
    fun normalizedButtonAndPaletteRectanglesScaleWithScreenResolution() {
        val profile = detectedProfile()
        val button = profile.placeButton.toPixels(GameUiProfile.ScreenSize(694, 1536))
        assertEquals(478, button.left)
        assertEquals(1259, button.top)
        assertEquals(204, button.width)
        assertEquals(76, button.height)

        val grid = profile.paletteGrid.toPixels(GameUiProfile.ScreenSize(709, 1536))
        assertEquals(28, grid.left)
        assertEquals(1075, grid.top)
        assertEquals(652, grid.width)
        assertEquals(368, grid.height)
    }

    @Test
    fun detectedProfileNormalizationKeepsAllGeometryInsideScreen() {
        val profile = detectedProfile().validated()
        assertTrue(profile.canvasLeft in 0f..1f)
        assertTrue(profile.canvasTop < profile.canvasBottom)
        assertTrue(profile.colorButton.isValid())
        assertTrue(profile.placeButton.isValid())
        assertTrue(profile.placeRedProbe.isValid())
        assertTrue(profile.paletteGrid.isValid())
    }
}
