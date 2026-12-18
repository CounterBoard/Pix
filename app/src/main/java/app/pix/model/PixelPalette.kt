package app.pix.model

/**
 * Palette entry stored as an opaque ARGB value. Parsing is implemented locally
 * so perceptual matching is deterministic in both Android and JVM tests.
 */
data class PaletteColor(val hex: String, val color: Int = parsePaletteHex(hex))

private fun parsePaletteHex(hex: String): Int {
    val value = hex.removePrefix("#")
    require(value.length == 6) { "Ожидается цвет в формате #RRGGBB" }
    val rgb = value.toLong(16).toInt()
    return (0xFF shl 24) or rgb
}

object PixelPalette {
    // The order supplied by the user; retained for deterministic tie-breaking.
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

    /** Visual order in the game's 4×4 palette window. */
    val swatchGrid: List<List<String>> get() = PaletteGrid.rows

    fun swatchPosition(hex: String): SwatchPosition? = PaletteGrid.position(hex)

    /**
     * Select the perceptually closest available game color in CIELAB (D65).
     * Unlike raw RGB distance, Lab distance better tracks how different two
     * colors look to a person, especially across saturated and dark shades.
     */
    fun nearest(color: Int): PaletteColor {
        val target = toLab(color)
        var best = colors.first()
        var bestDistance = Double.POSITIVE_INFINITY
        for ((candidate, candidateLab) in labPalette) {
            val distance = deltaE76Squared(target, candidateLab)
            if (distance < bestDistance) {
                best = candidate
                bestDistance = distance
            }
        }
        return best
    }

    private data class Lab(val l: Double, val a: Double, val b: Double)

    // Palette Lab coordinates are calculated once, not for every source cell.
    private val labPalette: List<Pair<PaletteColor, Lab>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        colors.map { it to toLab(it.color) }
    }

    private fun toLab(argb: Int): Lab {
        val red = linearize((argb shr 16 and 0xFF) / 255.0)
        val green = linearize((argb shr 8 and 0xFF) / 255.0)
        val blue = linearize((argb and 0xFF) / 255.0)

        // sRGB -> XYZ, D65 reference white.
        val x = (0.4124564 * red + 0.3575761 * green + 0.1804375 * blue) / 0.95047
        val y = 0.2126729 * red + 0.7151522 * green + 0.0721750 * blue
        val z = (0.0193339 * red + 0.1191920 * green + 0.9503041 * blue) / 1.08883

        val fx = labPivot(x)
        val fy = labPivot(y)
        val fz = labPivot(z)
        return Lab(
            l = 116.0 * fy - 16.0,
            a = 500.0 * (fx - fy),
            b = 200.0 * (fy - fz)
        )
    }

    private fun linearize(channel: Double): Double =
        if (channel <= 0.04045) channel / 12.92
        else Math.pow((channel + 0.055) / 1.055, 2.4)

    private fun labPivot(value: Double): Double =
        if (value > 216.0 / 24389.0) Math.cbrt(value)
        else (24389.0 / 27.0 * value + 16.0) / 116.0

    private fun deltaE76Squared(first: Lab, second: Lab): Double {
        val dl = first.l - second.l
        val da = first.a - second.a
        val db = first.b - second.b
        return dl * dl + da * da + db * db
    }
}
