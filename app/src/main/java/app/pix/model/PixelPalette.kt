package app.pix.model

import android.graphics.Color

data class PaletteColor(val hex: String, val color: Int = Color.parseColor(hex))

data class SwatchPosition(val row: Int, val column: Int)

object PixelPalette {
    // The order supplied by the user; retained for deterministic palette processing.
    val colors = listOf(
        PaletteColor("#0E1022"),
        PaletteColor("#FFFFFF"),
        PaletteColor("#9CA3AF"),
        PaletteColor("#374151"),
        PaletteColor("#22C55E"),
        PaletteColor("#FACC15"),
        PaletteColor("#F97316"),
        PaletteColor("#EF4444"),
        PaletteColor("#14B8A6"),
        PaletteColor("#3B82F6"),
        PaletteColor("#6366F1"),
        PaletteColor("#A855F7"),
        PaletteColor("#06B6D4"),
        PaletteColor("#FDE047"),
        PaletteColor("#92400E"),
        PaletteColor("#EC4899")
    )

    /**
     * Physical palette order from the supplied Pixel Battle screenshot.
     * Each inner list is a row, ordered left-to-right.
     */
    val swatchGrid: List<List<String>> = listOf(
        listOf("#0E1022", "#FFFFFF", "#9CA3AF", "#374151"),
        listOf("#EF4444", "#F97316", "#FACC15", "#22C55E"),
        listOf("#14B8A6", "#3B82F6", "#6366F1", "#A855F7"),
        listOf("#EC4899", "#92400E", "#FDE047", "#06B6D4")
    )

    fun swatchPosition(hex: String): SwatchPosition? {
        val normalized = hex.uppercase()
        val row = swatchGrid.indexOfFirst { colors -> colors.any { it == normalized } }
        if (row < 0) return null
        val column = swatchGrid[row].indexOf(normalized)
        return SwatchPosition(row, column)
    }

    fun nearest(color: Int): PaletteColor {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return colors.minBy { candidate ->
            val dr = r - Color.red(candidate.color)
            val dg = g - Color.green(candidate.color)
            val db = b - Color.blue(candidate.color)
            0.299 * dr * dr + 0.587 * dg * dg + 0.114 * db * db
        }
    }
}
