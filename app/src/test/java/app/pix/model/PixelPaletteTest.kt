package app.pix.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PixelPaletteTest {
    @Test
    fun exactPaletteColorsRemainExact() {
        PixelPalette.colors.forEach { color ->
            assertEquals(color.hex, PixelPalette.nearest(color.color).hex)
        }
    }

    @Test
    fun slightlyShiftedSourceColorsChooseTheClosestSwatch() {
        val warmRed = 0xFFF14645.toInt()
        val leafGreen = 0xFF25C958.toInt()

        assertEquals("#EF4444", PixelPalette.nearest(warmRed).hex)
        assertEquals("#22C55E", PixelPalette.nearest(leafGreen).hex)
    }

}
