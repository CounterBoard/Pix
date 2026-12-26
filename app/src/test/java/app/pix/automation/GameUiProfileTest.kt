package app.pix.automation

import app.pix.model.PaletteGrid
import app.pix.model.RgbSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameUiProfileTest {
    @Test
    fun detectsPixelBattleViewportInsideSamsungDexMultiWindowScreenshot() {
        val size = GameUiProfile.ScreenSize(1536, 1024)
        val lines = listOf(
            GameUiProfile.HorizontalLine(181, 692.0 / 1536.0, 422, 1113),
            GameUiProfile.HorizontalLine(763, 692.0 / 1536.0, 422, 1113),
            GameUiProfile.HorizontalLine(836, 692.0 / 1536.0, 422, 1113)
        )
        val viewport = GameUiProfile.selectAppViewport(size, lines)
        assertNotNull(viewport)
        assertEquals(422, viewport!!.left)
        assertEquals(692, viewport.width)
        assertEquals(0, viewport.top)
        assertEquals(903, viewport.height)
    }

    @Test
    fun rejectsUnrelatedHorizontalSegmentsThatDoNotShareWindowEdges() {
        val size = GameUiProfile.ScreenSize(1536, 1024)
        val lines = listOf(
            GameUiProfile.HorizontalLine(181, 0.45, 422, 1113),
            GameUiProfile.HorizontalLine(763, 0.27, 0, 414),
            GameUiProfile.HorizontalLine(836, 0.45, 422, 1113)
        )
        assertEquals(null, GameUiProfile.selectAppViewport(size, lines))
    }

    @Test
    fun actionBarAnchorsFollowDifferentVerticalLayouts() {
        val firstSize = GameUiProfile.ScreenSize(709, 1536)
        val secondSize = GameUiProfile.ScreenSize(694, 1536)
        val firstLayout = GameUiProfile.layoutFromSeparators(
            firstSize, headerDividerY = 282, actionBarTopY = 1236, navigationTopY = 1346
        )
        val secondLayout = GameUiProfile.layoutFromSeparators(
            secondSize, headerDividerY = 287, actionBarTopY = 1329, navigationTopY = 1437
        )
        assertNotNull(firstLayout)
        assertNotNull(secondLayout)

        val firstColorButton = GameUiProfile.colorButton(firstSize, firstLayout!!)
        val secondColorButton = GameUiProfile.colorButton(secondSize, secondLayout!!)
        assertEquals(1291f, firstColorButton.y, 0.1f)
        assertEquals(1383f, secondColorButton.y, 0.1f)
        assertTrue(secondColorButton.y - firstColorButton.y > 80f)

        val firstPlace = GameUiProfile.placeButton(firstSize, firstLayout)
        val secondPlace = GameUiProfile.placeButton(secondSize, secondLayout)
        assertEquals(firstColorButton.y, firstPlace.y, 0.01f)
        assertEquals(secondColorButton.y, secondPlace.y, 0.01f)
        assertEquals(0.83f * secondSize.width, secondPlace.x, 0.1f)
    }

    @Test
    fun usesMeasuredCoordinateHudWidthInsteadOfBlockingFixedCanvasBand() {
        val firstSize = GameUiProfile.ScreenSize(709, 1536)
        val firstHud = GameUiProfile.ScreenRect(23, 1155, 302, 59)
        val first = GameUiProfile.layoutFromSeparators(
            firstSize, 282, 1237, 1346, firstHud
        )!!
        assertEquals(firstHud, first.coordinateHudRect)
        assertFalse(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(220f, 1180f), first
        ))
        assertTrue(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(350f, 1140f), first
        ))

        val secondSize = GameUiProfile.ScreenSize(694, 1536)
        val secondHud = GameUiProfile.ScreenRect(22, 1250, 510, 57)
        val second = GameUiProfile.layoutFromSeparators(
            secondSize, 287, 1330, 1437, secondHud
        )!!
        assertEquals(secondHud, second.coordinateHudRect)
        assertFalse(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(450f, 1275f), second
        ))
        assertTrue(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(550f, 1240f), second
        ))
    }

    @Test
    fun canvasTopStartsAtBottomOfOnlineCounterRatherThanHeaderDivider() {
        val size = GameUiProfile.ScreenSize(709, 1536)
        val online = GameUiProfile.ScreenRect(530, 307, 156, 59)
        val layout = GameUiProfile.layoutFromSeparators(
            size,
            headerDividerY = 282,
            actionBarTopY = 1237,
            navigationTopY = 1346,
            detectedHudRect = null,
            onlineCounterRect = online
        )!!

        assertEquals(online.bottomExclusive + 2, layout.boardRect.top)
        assertTrue(layout.boardRect.top > layout.headerDividerY + 60)
        assertEquals(online, layout.onlineCounterRect)
    }

    @Test
    fun manualGeometryOverridesTheDetectedCanvasAndButtonPoints() {
        val original = InterfaceLayoutProfile(
            referenceWidth = 709,
            referenceHeight = 1536,
            canvasLeft = 0.16f,
            canvasTop = 0.25f,
            canvasBottom = 0.82f,
            colorButton = NormalizedRect(0.03f, 0.82f, 0.19f, 0.88f),
            placeButton = NormalizedRect(0.68f, 0.82f, 0.98f, 0.88f),
            placeRedProbe = NormalizedRect(0.69f, 0.84f, 0.72f, 0.85f),
            paletteGrid = NormalizedRect(0.04f, 0.70f, 0.96f, 0.94f)
        )
        GameUiProfile.setDetectedProfile(original)
        try {
            val size = GameUiProfile.ScreenSize(709, 1536)
            val layout = GameUiProfile.currentLayout(size)
            assertEquals(113, layout.boardRect.left)
            assertEquals(384, layout.boardRect.top)
            assertEquals(1260, layout.boardRect.bottomExclusive)

            val color = GameUiProfile.colorButton(size, layout)
            val place = GameUiProfile.placeButton(size, layout)
            assertTrue(color.x < place.x)
            assertEquals(0.1388f * size.width, color.x, 1f)
            assertEquals(0.83f * size.width, place.x, 1f)
        } finally {
            GameUiProfile.setDetectedProfile(null)
        }
    }

    @Test
    fun findsOnlineBadgeAndUsesItsBottomAsCanvasTopOnDifferentWidths() {
        val first = detectOnlineBadge(
            width = 709, height = 1536, headerY = 282,
            left = 530, right = 685, top = 307, bottom = 363
        )
        assertNotNull(first)
        assertTrue(first!!.left in 526..532)
        assertTrue(first.rightExclusive in 684..691)
        assertTrue(first.top in 304..310)
        assertTrue(first.bottomExclusive in 365..371)

        val second = detectOnlineBadge(
            width = 694, height = 1536, headerY = 287,
            left = 519, right = 671, top = 312, bottom = 366
        )
        assertNotNull(second)
        assertTrue(second!!.left in 515..521)
        assertTrue(second.rightExclusive in 670..677)
        assertTrue(second.top in 309..315)
        assertTrue(second.bottomExclusive in 368..374)
    }

    @Test
    fun doesNotAcceptAnUnframedOnlineCounter() {
        val size = GameUiProfile.ScreenSize(709, 1536)
        val pixels = IntArray(size.width * size.height) { 0xFF070710.toInt() }
        val found = GameUiProfile.detectOnlineCounterRect(
            size,
            headerDividerY = 282,
            readRow = { y, destination ->
                System.arraycopy(pixels, y * size.width, destination, 0, size.width)
            },
            readPixel = { x, y -> pixels[y * size.width + x] }
        )
        assertEquals(null, found)
    }

    @Test
    fun rejectsInvalidOrInconsistentSeparatorGeometry() {
        val size = GameUiProfile.ScreenSize(709, 1536)
        assertEquals(
            null,
            GameUiProfile.layoutFromSeparators(
                size, headerDividerY = 282, actionBarTopY = 1236, navigationTopY = 1248
            )
        )
        assertEquals(
            null,
            GameUiProfile.layoutFromSeparators(
                size, headerDividerY = 282, actionBarTopY = 340, navigationTopY = 450
            )
        )
    }

    @Test
    fun boardTapGuardExcludesToolbarHudAndCanvasTools() {
        val size = GameUiProfile.ScreenSize(694, 1536)
        val layout = GameUiProfile.layoutFromSeparators(
            size, headerDividerY = 287, actionBarTopY = 1329, navigationTopY = 1437
        )!!
        val board = layout.boardRect
        val hud = layout.coordinateHudRect

        assertTrue(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(board.left + 250f, board.top + 250f), layout
        ))
        assertFalse(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(40f, board.top + 250f), layout
        ))
        assertFalse(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(hud.left + 200f, hud.top + 10f), layout
        ))
        assertFalse(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(350f, layout.actionBarCenterY), layout
        ))
        assertFalse(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(350f, layout.navigationTopY + 10f), layout
        ))
        assertFalse(GameUiProfile.isSafeBoardTap(
            GameUiProfile.ScreenPoint(650f, layout.headerDividerY + 30f), layout
        ))
    }

    @Test
    fun detectsFourByFourPaletteFromColorsAndCurrentRowPitch() {
        val size = GameUiProfile.ScreenSize(709, 1536)
        val xCenters = floatArrayOf(.148f, .383f, .617f, .852f)
        val rowCenters = intArrayOf(1130, 1218, 1307, 1395)
        val swatchColors = PaletteGrid.rows.map { row -> row.map { hex -> RgbSample.fromHex(hex) } }

        val detected = GameUiProfile.detectPaletteGrid(size) { x, y ->
            var found: RgbSample? = null
            for (row in 0 until 4) {
                for (column in 0 until 4) {
                    val cx = (size.width * xCenters[column]).toInt()
                    val cy = rowCenters[row]
                    if (kotlin.math.abs(x - cx) <= 72 && kotlin.math.abs(y - cy) <= 34) {
                        found = swatchColors[row][column]
                    }
                }
            }
            found ?: RgbSample(7, 7, 16)
        }

        assertNotNull(detected)
        val red = detected!!.center(1, 0)!!
        val cyan = detected.center(3, 3)!!
        assertEquals(105f, red.x, 2f)
        assertEquals(1218f, red.y, 3f)
        assertEquals(604f, cyan.x, 2f)
        assertEquals(1395f, cyan.y, 3f)

        val close = GameUiProfile.paletteClosePoint(size, detected.center(0, 0)!!.y, detected.rowStep)
        assertEquals(0.91f * size.width, close.x, 1f)
        assertEquals(1037f, close.y, 6f)
    }

    @Test
    fun paletteSwatchCoordinatesScaleWithScreenWidth() {
        val size = GameUiProfile.ScreenSize(694, 1536)
        val centers = GameUiProfile.paletteGridCenters(size, 1130f, 88f)
        assertEquals(16, centers.size)
        assertEquals(102.7f, centers[0].x, 0.1f)
        assertEquals(591.3f, centers[15].x, 0.1f)
        assertEquals(1394f, centers[15].y, 0.1f)
    }

    @Test
    fun initialGuideFitsInsideDetectedBoardAndPreservesAspectRatio() {
        val size = GameUiProfile.ScreenSize(694, 1536)
        val layout = GameUiProfile.layoutFromSeparators(
            size, headerDividerY = 287, actionBarTopY = 1329, navigationTopY = 1437
        )!!
        val board = layout.boardRect
        val rect = GameUiProfile.initialGuideRect(1000, 500, layout)

        assertTrue(rect.left >= board.left)
        assertTrue(rect.top >= board.top)
        assertTrue(rect.rightExclusive <= board.rightExclusive)
        assertTrue(rect.bottomExclusive <= board.bottomExclusive)
        assertEquals(2f, rect.width.toFloat() / rect.height.toFloat(), 0.02f)
    }

    @Test
    fun placeButtonPresenceAndRedStateUseSeparateChecks() {
        assertTrue(GameUiProfile.isPlaceButtonRed(229, 9, 20))
        assertTrue(GameUiProfile.hasPlaceButtonRedCoverage(3, 3))
        assertTrue(GameUiProfile.hasPlaceButtonRedCoverage(2, 3))
        assertFalse(GameUiProfile.hasPlaceButtonRedCoverage(1, 3))
        assertFalse(GameUiProfile.hasPlaceButtonRedCoverage(0, 3))
        assertFalse(GameUiProfile.hasPlaceButtonRedCoverage(0, 0))

        assertTrue(GameUiProfile.hasPlaceButtonBodyCoverage(8, 3))
        assertTrue(GameUiProfile.hasPlaceButtonBodyCoverage(6, 2))
        assertFalse(GameUiProfile.hasPlaceButtonBodyCoverage(5, 3))
        assertFalse(GameUiProfile.hasPlaceButtonBodyCoverage(8, 1))
    }
    private fun detectOnlineBadge(
        width: Int,
        height: Int,
        headerY: Int,
        left: Int,
        right: Int,
        top: Int,
        bottom: Int
    ): GameUiProfile.ScreenRect? {
        val pixels = IntArray(width * height) { 0xFF070710.toInt() }
        for (y in top..bottom) {
            for (x in left..right) {
                val onBorder = x == left || x == right || y == top || y == bottom
                if (onBorder) pixels[y * width + x] = 0xFFFFFFFF.toInt()
            }
        }
        val size = GameUiProfile.ScreenSize(width, height)
        return GameUiProfile.detectOnlineCounterRect(
            size,
            headerY,
            readRow = { y, destination ->
                System.arraycopy(pixels, y * width, destination, 0, width)
            },
            readPixel = { x, y -> pixels[y * width + x] }
        )
    }

    @Test
    fun canvasBottomUsesTopEdgeOfDetectedCoordinateAndZoomHud() {
        val size = GameUiProfile.ScreenSize(709, 1536)
        val hud = GameUiProfile.ScreenRect(22, 1155, 510, 59)
        val layout = GameUiProfile.layoutFromSeparators(
            size,
            headerDividerY = 282,
            actionBarTopY = 1237,
            navigationTopY = 1346,
            detectedHudRect = hud
        )!!
        assertEquals(hud.top, layout.boardRect.bottomExclusive)
    }

    @Test
    fun estimatedCanvasBottomAlsoStopsAtEstimatedHudTop() {
        val size = GameUiProfile.ScreenSize(709, 1536)
        val hud = GameUiProfile.coordinateHudRect(size)
        assertEquals(hud.top, GameUiProfile.estimatedCanvasBottom(size))
    }
}
