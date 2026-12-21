package app.pix.automation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import app.pix.model.PaletteGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameUiProfileTest {
    @Test
    fun detectsActionBarAfterVerticalLayoutShiftOnSameScreenHeight() {
        val first = createGameScreen(709, 1536, headerY = 282, actionY = 1236, navigationY = 1346)
        val second = createGameScreen(694, 1536, headerY = 287, actionY = 1329, navigationY = 1437)
        try {
            val firstLayout = GameUiProfile.detectLayout(first)
            val secondLayout = GameUiProfile.detectLayout(second)
            assertNotNull(firstLayout)
            assertNotNull(secondLayout)

            GameUiProfile.observe(first)
            val firstColorButton = GameUiProfile.colorButton(
                GameUiProfile.ScreenSize(first.width, first.height)
            )
            GameUiProfile.observe(second)
            val secondColorButton = GameUiProfile.colorButton(
                GameUiProfile.ScreenSize(second.width, second.height)
            )

            assertEquals(1291f, firstColorButton.y, 1f)
            assertEquals(1383f, secondColorButton.y, 1f)
            assertTrue(secondColorButton.y - firstColorButton.y > 80f)
        } finally {
            first.recycle()
            second.recycle()
        }
    }

    @Test
    fun detectsColorAndPlaceControlsRelativeToActionBar() {
        val bitmap = createGameScreen(709, 1536, headerY = 282, actionY = 1236, navigationY = 1346)
        try {
            GameUiProfile.observe(bitmap)
            val size = GameUiProfile.ScreenSize(bitmap.width, bitmap.height)

            assertTrue(GameUiProfile.colorButtonVisible(bitmap))
            assertTrue(GameUiProfile.placeButtonVisible(bitmap))
            assertTrue(GameUiProfile.placeButtonRedVisible(bitmap))

            val color = GameUiProfile.colorButton(size)
            val place = GameUiProfile.placeButton(size)
            assertEquals(0.14f * bitmap.width, color.x, 0.1f)
            assertEquals(0.83f * bitmap.width, place.x, 0.1f)
            assertEquals(color.y, place.y, 0.01f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun boardTapGuardExcludesToolbarHudAndCanvasTools() {
        val bitmap = createGameScreen(694, 1536, headerY = 287, actionY = 1329, navigationY = 1437)
        try {
            GameUiProfile.observe(bitmap)
            val size = GameUiProfile.ScreenSize(bitmap.width, bitmap.height)
            val layout = GameUiProfile.currentLayout(size)

            assertTrue(GameUiProfile.isSafeBoardTap(
                GameUiProfile.ScreenPoint(350f, 700f), size
            ))
            assertFalse(GameUiProfile.isSafeBoardTap(
                GameUiProfile.ScreenPoint(40f, 700f), size
            ))
            assertFalse(GameUiProfile.isSafeBoardTap(
                GameUiProfile.ScreenPoint(220f, layout.coordinateHudRect.top + 10f), size
            ))
            assertFalse(GameUiProfile.isSafeBoardTap(
                GameUiProfile.ScreenPoint(350f, layout.actionBarCenterY), size
            ))
            assertFalse(GameUiProfile.isSafeBoardTap(
                GameUiProfile.ScreenPoint(350f, layout.navigationTopY + 10f), size
            ))
            assertFalse(GameUiProfile.isSafeBoardTap(
                GameUiProfile.ScreenPoint(650f, layout.headerDividerY + 30f), size
            ))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun paletteGridIsLocatedFromItsColorsAndAdaptiveRowPitch() {
        val bitmap = createPaletteScreen()
        try {
            GameUiProfile.observe(bitmap)
            assertTrue(GameUiProfile.paletteOpen(bitmap))
            val size = GameUiProfile.ScreenSize(bitmap.width, bitmap.height)

            val red = GameUiProfile.swatch("#EF4444", size)
            val cyan = GameUiProfile.swatch("#06B6D4", size)
            assertNotNull(red)
            assertNotNull(cyan)
            assertEquals(105f, red!!.x, 2f)
            assertEquals(1218f, red.y, 8f)
            assertEquals(604f, cyan!!.x, 2f)
            assertEquals(1395f, cyan.y, 8f)

            val close = GameUiProfile.paletteClose(size)
            assertEquals(0.91f * bitmap.width, close.x, 1f)
            assertEquals(1037f, close.y, 10f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun initialGuideFitsInsideDetectedBoardAndPreservesAspectRatio() {
        val bitmap = createGameScreen(694, 1536, headerY = 287, actionY = 1329, navigationY = 1437)
        try {
            GameUiProfile.observe(bitmap)
            val size = GameUiProfile.ScreenSize(bitmap.width, bitmap.height)
            val board = GameUiProfile.calibrationSearchRect(size)
            val rect = GameUiProfile.initialGuideRect(1000, 500, size)

            assertTrue(rect.left >= board.left)
            assertTrue(rect.top >= board.top)
            assertTrue(rect.rightExclusive <= board.rightExclusive)
            assertTrue(rect.bottomExclusive <= board.bottomExclusive)
            assertEquals(2f, rect.width.toFloat() / rect.height.toFloat(), 0.02f)
        } finally {
            bitmap.recycle()
        }
    }

    private fun createGameScreen(
        width: Int,
        height: Int,
        headerY: Int,
        actionY: Int,
        navigationY: Int
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(7, 7, 16))
        val canvas = Canvas(bitmap)
        val linePaint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
        canvas.drawRect(0f, headerY.toFloat(), width.toFloat(), headerY + 3f, linePaint)
        canvas.drawRect(0f, actionY.toFloat(), width.toFloat(), actionY + 3f, linePaint)
        canvas.drawRect(0f, navigationY.toFloat(), width.toFloat(), navigationY + 3f, linePaint)

        val actionHeight = navigationY - actionY
        val borderPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        val colorLeft = width * 0.026f
        val colorRight = width * 0.185f
        val colorTop = actionY + actionHeight * 0.18f
        canvas.drawRect(
            colorLeft, colorTop, colorRight,
            colorTop + actionHeight * 0.66f, borderPaint
        )

        val placePaint = Paint().apply { color = Color.rgb(229, 9, 20) }
        canvas.drawRect(
            width * 0.70f, actionY + actionHeight * 0.19f,
            width * 0.98f, actionY + actionHeight * 0.82f,
            placePaint
        )
        return bitmap
    }

    private fun createPaletteScreen(): Bitmap {
        val bitmap = Bitmap.createBitmap(709, 1536, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(7, 7, 16))
        val canvas = Canvas(bitmap)
        val palettePaint = Paint().apply { style = Paint.Style.FILL }
        val xs = floatArrayOf(.148f, .383f, .617f, .852f)
        val rowCenters = intArrayOf(1130, 1218, 1307, 1395)
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                val rgb = Color.parseColor(PaletteGrid.colorAt(row, column)!!)
                palettePaint.color = rgb
                val cx = bitmap.width * xs[column]
                val cy = rowCenters[row].toFloat()
                canvas.drawRect(cx - 73f, cy - 35f, cx + 73f, cy + 35f, palettePaint)
            }
        }
        return bitmap
    }
}
