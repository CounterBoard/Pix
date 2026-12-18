package app.pix.model

data class SwatchPosition(val row: Int, val column: Int)

/** The exact 4×4 swatch arrangement visible in the user's second screenshot. */
object PaletteGrid {
    val rows: List<List<String>> = listOf(
        listOf("#0E1022", "#FFFFFF", "#9CA3AF", "#374151"),
        listOf("#EF4444", "#F97316", "#FACC15", "#22C55E"),
        listOf("#14B8A6", "#3B82F6", "#6366F1", "#A855F7"),
        listOf("#EC4899", "#92400E", "#FDE047", "#06B6D4")
    )

    fun position(hex: String): SwatchPosition? {
        val normalized = hex.uppercase()
        val row = rows.indexOfFirst { swatches -> swatches.any { it == normalized } }
        if (row < 0) return null
        return SwatchPosition(row, rows[row].indexOf(normalized))
    }

    fun colorAt(row: Int, column: Int): String? =
        rows.getOrNull(row)?.getOrNull(column)
}
