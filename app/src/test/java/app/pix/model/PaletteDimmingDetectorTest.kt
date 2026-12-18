package app.pix.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaletteDimmingDetectorTest {
    @Test
    fun detectsBroadPaletteDimLayer() {
        val clean = List(100) { 160.0 }
        val dimmed = List(100) { 88.0 }

        assertTrue(PaletteDimmingDetector.isDimmed(clean, dimmed))
    }

    @Test
    fun oneDarkenedSelectedCellDoesNotTriggerPaletteState() {
        val clean = List(100) { 160.0 }
        val selected = clean.toMutableList().apply { this[42] = 90.0 }

        assertFalse(PaletteDimmingDetector.isDimmed(clean, selected))
    }

    @Test
    fun aFewChangingCellsDoNotTriggerPaletteState() {
        val clean = List(100) { 150.0 }
        val current = clean.toMutableList().apply {
            for (index in 0 until 8) this[index] = 70.0
        }

        assertFalse(PaletteDimmingDetector.isDimmed(clean, current))
    }

    @Test
    fun ignoresNearBlackReferencePoints() {
        val clean = List(100) { 12.0 }
        val current = List(100) { 0.0 }

        assertFalse(PaletteDimmingDetector.isDimmed(clean, current))
    }

    @Test
    fun detectsDimmingOnTheNearBlackCanvasFromTheScreenshots() {
        val clean = List(100) { 7.4 }
        val dimmed = List(100) { 2.1 }

        assertTrue(
            PaletteDimmingDetector.isDimmed(
                referenceLuminance = clean,
                currentLuminance = dimmed,
                minReferenceLuminance = 4.0
            )
        )
    }

    @Test
    fun requiresEnoughReliableSamples() {
        val clean = List(8) { 180.0 }
        val current = List(8) { 80.0 }

        assertFalse(PaletteDimmingDetector.isDimmed(clean, current))
    }
}
