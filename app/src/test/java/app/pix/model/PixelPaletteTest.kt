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

    @Test
    fun deltaE2000MatchesPublishedReferencePair() {
        val distance = PixelPalette.deltaE2000Lab(
            50.0, 2.6772, -79.7751,
            50.0, 0.0, -82.7485
        )
        assertEquals(2.0425, distance, 0.0001)
    }

    @Test
    fun deltaE2000KeepsExactPaletteColors() {
        PixelPalette.colors.forEach { color ->
            assertEquals(
                color.hex,
                PixelPalette.nearest(color.color, PaletteMetric.DELTA_E_2000).hex
            )
        }
    }
}
