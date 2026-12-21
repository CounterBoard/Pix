package app.pix.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InterfaceLayoutProfileTest {
    private val size = GameUiProfile.ScreenSize(709, 1536)

    private fun profile() = InterfaceLayoutProfile(
        referenceWidth = 709,
        referenceHeight = 1536,
        canvasLeft = 0.13f,
        canvasTop = 0.24f,
        canvasBottom = 0.80f,
        colorButton = NormalizedRect(0.02f, 0.82f, 0.19f, 0.87f),
        placeButton = NormalizedRect(0.69f, 0.82f, 0.985f, 0.87f),
        placeRedProbe = NormalizedRect(0.70f, 0.84f, 0.73f, 0.85f),
        paletteGrid = NormalizedRect(0.04f, 0.70f, 0.96f, 0.94f)
    )

    @Test
    fun manualFallbackProfileIsCreatedForTheCurrentScreenAndHasEditableGeometry() {
        val size = GameUiProfile.ScreenSize(1080, 2400)
        val profile = InterfaceLayoutProfile.manualDefaults(size)

        assertEquals(1080, profile.referenceWidth)
        assertEquals(2400, profile.referenceHeight)
        assertEquals(0.13f, profile.canvasLeft, 0.0001f)
        assertEquals(0.24f, profile.canvasTop, 0.0001f)
        assertEquals(
            GameUiProfile.estimatedCanvasBottom(size).toFloat() / size.height,
            profile.canvasBottom,
            0.0001f
        )
        assertTrue(profile.rect(
            InterfaceLayoutProfile.Target.PLACE_BUTTON, size
        ).rightExclusive <= size.width)
    }

    @Test
    fun profileRemainsCompatibleAcrossResolutionChangesWithTheSameAspectRatio() {
        assertTrue(profile().isCompatibleWith(GameUiProfile.ScreenSize(1080, 2340)))
        assertTrue(profile().isCompatibleWith(GameUiProfile.ScreenSize(1440, 3120)))
    }

    @Test
    fun profileIsRejectedForLandscapeOrSubstantiallyDifferentAspectRatio() {
        assertTrue(!profile().isCompatibleWith(GameUiProfile.ScreenSize(1536, 709)))
        assertTrue(!profile().isCompatibleWith(GameUiProfile.ScreenSize(1200, 1920)))
    }

    @Test
    fun mapsNormalizedButtonAndPaletteRectanglesToAnotherResolution() {
        val rect = profile().rect(
            InterfaceLayoutProfile.Target.PLACE_BUTTON,
            GameUiProfile.ScreenSize(694, 1536)
        )
        assertEquals(478, rect.left)
        assertEquals(1259, rect.top)
        assertEquals(204, rect.width)
        assertEquals(76, rect.height)

        val grid = profile().rect(InterfaceLayoutProfile.Target.PALETTE_GRID, size)
        assertEquals(28, grid.left)
        assertEquals(1075, grid.top)
        assertEquals(652, grid.width)
        assertEquals(368, grid.height)
    }

    @Test
    fun movingAndScalingSelectedElementsDoesNotModifyOtherElements() {
        val original = profile()
        val moved = original.adjusted(
            InterfaceLayoutProfile.Target.COLOR_BUTTON,
            moveX = 0.02f,
            moveY = -0.01f
        )
        assertEquals(original.placeButton, moved.placeButton)
        assertEquals(original.paletteGrid, moved.paletteGrid)
        assertEquals(original.colorButton.left + 0.02f, moved.colorButton.left, 0.0001f)
        assertEquals(original.colorButton.top - 0.01f, moved.colorButton.top, 0.0001f)

        val scaled = original.adjusted(
            InterfaceLayoutProfile.Target.PALETTE_GRID,
            scale = 1.2f
        )
        assertTrue(scaled.paletteGrid.width > original.paletteGrid.width)
        assertTrue(scaled.paletteGrid.height > original.paletteGrid.height)
    }

    @Test
    fun movingPlaceButtonKeepsRedProbeInsideItsParent() {
        val original = profile()
        val moved = original.adjusted(
            InterfaceLayoutProfile.Target.PLACE_BUTTON,
            moveX = -0.02f,
            moveY = 0.01f,
            scale = 1.1f
        )
        assertTrue(moved.placeRedProbe.left >= moved.placeButton.left)
        assertTrue(moved.placeRedProbe.top >= moved.placeButton.top)
        assertTrue(moved.placeRedProbe.right <= moved.placeButton.right)
        assertTrue(moved.placeRedProbe.bottom <= moved.placeButton.bottom)
    }

    @Test
    fun redProbeCannotBeDraggedOutsidePlaceButton() {
        val original = profile()
        val adjusted = original.adjusted(
            InterfaceLayoutProfile.Target.PLACE_RED_PROBE,
            moveX = -0.8f,
            moveY = 0.9f,
            scale = 1.3f
        )
        assertTrue(adjusted.placeRedProbe.left >= adjusted.placeButton.left)
        assertTrue(adjusted.placeRedProbe.top >= adjusted.placeButton.top)
        assertTrue(adjusted.placeRedProbe.right <= adjusted.placeButton.right)
        assertTrue(adjusted.placeRedProbe.bottom <= adjusted.placeButton.bottom)
    }

    @Test
    fun resettingOneTargetRestoresOnlyThatTargetFromTheEditorBaseline() {
        val baseline = profile()
        val changed = baseline
            .adjusted(InterfaceLayoutProfile.Target.COLOR_BUTTON, moveX = 0.03f, moveY = 0.02f)
            .adjusted(InterfaceLayoutProfile.Target.PALETTE_GRID, scale = 1.2f)

        val reset = changed.resetTarget(InterfaceLayoutProfile.Target.COLOR_BUTTON, baseline)

        assertEquals(baseline.colorButton, reset.colorButton)
        assertEquals(changed.paletteGrid, reset.paletteGrid)
        assertEquals(changed.placeButton, reset.placeButton)
    }

    @Test
    fun resettingPlaceButtonAlsoRestoresItsRedProbe() {
        val baseline = profile()
        val changed = baseline.adjusted(
            InterfaceLayoutProfile.Target.PLACE_BUTTON,
            moveX = -0.02f,
            moveY = 0.01f,
            scale = 1.1f
        )

        val reset = changed.resetTarget(InterfaceLayoutProfile.Target.PLACE_BUTTON, baseline)

        assertEquals(baseline.validated().placeButton, reset.placeButton)
        val expectedProbe = baseline.validated().placeRedProbe
        assertEquals(expectedProbe.left, reset.placeRedProbe.left, 0.0001f)
        assertEquals(expectedProbe.top, reset.placeRedProbe.top, 0.0001f)
        assertEquals(expectedProbe.right, reset.placeRedProbe.right, 0.0001f)
        assertEquals(expectedProbe.bottom, reset.placeRedProbe.bottom, 0.0001f)
    }

    @Test
    fun boundaryChangesAreClampedAndRemainOrdered() {
        val original = profile()
        val top = original.adjusted(
            InterfaceLayoutProfile.Target.TOP_BOUNDARY,
            moveY = 0.3f
        )
        assertTrue(top.canvasTop < top.canvasBottom)
        val bottom = top.adjusted(
            InterfaceLayoutProfile.Target.BOTTOM_BOUNDARY,
            moveY = -0.4f
        )
        assertTrue(bottom.canvasBottom > bottom.canvasTop)
        val left = bottom.adjusted(
            InterfaceLayoutProfile.Target.LEFT_BOUNDARY,
            moveX = 0.5f
        )
        assertTrue(left.canvasLeft in 0.06f..0.30f)
    }

    @Test
    fun resettingCanvasBoundaryDoesNotResetOtherTargets() {
        val baseline = profile()
        val changed = baseline
            .adjusted(InterfaceLayoutProfile.Target.TOP_BOUNDARY, moveY = 0.03f)
            .adjusted(InterfaceLayoutProfile.Target.COLOR_BUTTON, moveX = 0.02f)

        val reset = changed.resetTarget(InterfaceLayoutProfile.Target.TOP_BOUNDARY, baseline)

        assertEquals(baseline.canvasTop, reset.canvasTop, 0.0001f)
        assertEquals(changed.colorButton, reset.colorButton)
        assertEquals(changed.placeButton, reset.placeButton)
    }
    @Test
    fun manualDefaultsPlaceBottomBoundaryAtCoordinateHudTop() {
        val fallback = InterfaceLayoutProfile.manualDefaults(size)
        val hudTop = GameUiProfile.estimatedCanvasBottom(size).toFloat() / size.height
        assertEquals(hudTop, fallback.canvasBottom, 0.0001f)
    }
}
