package app.pix.model

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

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

/** Perceptual color-distance formula used when mapping source colors to the game palette. */
enum class PaletteMetric {
    DELTA_E_76,
    DELTA_E_2000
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
     * Delta E 76 remains the default for compatibility; Delta E 2000 is
     * available when a closer perceptual match is preferred.
     */
    fun nearest(color: Int, metric: PaletteMetric = PaletteMetric.DELTA_E_76): PaletteColor {
        val target = toLab(color)
        var best = colors.first()
        var bestDistance = Double.POSITIVE_INFINITY
        for ((candidate, candidateLab) in labPalette) {
            val distance = when (metric) {
                PaletteMetric.DELTA_E_76 -> deltaE76Squared(target, candidateLab)
                PaletteMetric.DELTA_E_2000 -> deltaE2000(target, candidateLab)
            }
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

    private fun deltaE2000(first: Lab, second: Lab): Double =
        deltaE2000Lab(first.l, first.a, first.b, second.l, second.a, second.b)

    /** CIEDE2000 reference implementation, exposed internally for numerical tests. */
    internal fun deltaE2000Lab(
        l1: Double, a1: Double, b1: Double,
        l2: Double, a2: Double, b2: Double
    ): Double {
        val c1 = sqrt(a1 * a1 + b1 * b1)
        val c2 = sqrt(a2 * a2 + b2 * b2)
        val meanC = (c1 + c2) / 2.0
        val meanC7 = Math.pow(meanC, 7.0)
        val twentyFive7 = Math.pow(25.0, 7.0)
        val g = 0.5 * (1.0 - sqrt(meanC7 / (meanC7 + twentyFive7)))

        val a1Prime = (1.0 + g) * a1
        val a2Prime = (1.0 + g) * a2
        val c1Prime = sqrt(a1Prime * a1Prime + b1 * b1)
        val c2Prime = sqrt(a2Prime * a2Prime + b2 * b2)
        val h1Prime = hueDegrees(b1, a1Prime)
        val h2Prime = hueDegrees(b2, a2Prime)

        val deltaLPrime = l2 - l1
        val deltaCPrime = c2Prime - c1Prime
        val deltaHueDegrees = when {
            c1Prime * c2Prime == 0.0 -> 0.0
            abs(h2Prime - h1Prime) <= 180.0 -> h2Prime - h1Prime
            h2Prime <= h1Prime -> h2Prime - h1Prime + 360.0
            else -> h2Prime - h1Prime - 360.0
        }
        val deltaHPrime = 2.0 * sqrt(c1Prime * c2Prime) *
            sin(Math.toRadians(deltaHueDegrees / 2.0))

        val meanLPrime = (l1 + l2) / 2.0
        val meanCPrime = (c1Prime + c2Prime) / 2.0
        val meanHuePrime = when {
            c1Prime * c2Prime == 0.0 -> h1Prime + h2Prime
            abs(h1Prime - h2Prime) <= 180.0 -> (h1Prime + h2Prime) / 2.0
            h1Prime + h2Prime < 360.0 -> (h1Prime + h2Prime + 360.0) / 2.0
            else -> (h1Prime + h2Prime - 360.0) / 2.0
        }

        val t = 1.0 -
            0.17 * cos(Math.toRadians(meanHuePrime - 30.0)) +
            0.24 * cos(Math.toRadians(2.0 * meanHuePrime)) +
            0.32 * cos(Math.toRadians(3.0 * meanHuePrime + 6.0)) -
            0.20 * cos(Math.toRadians(4.0 * meanHuePrime - 63.0))
        val deltaTheta = 30.0 * exp(-Math.pow((meanHuePrime - 275.0) / 25.0, 2.0))
        val meanCPrime7 = Math.pow(meanCPrime, 7.0)
        val rC = 2.0 * sqrt(meanCPrime7 / (meanCPrime7 + twentyFive7))
        val lOffset = meanLPrime - 50.0
        val sL = 1.0 + 0.015 * lOffset * lOffset /
            sqrt(20.0 + lOffset * lOffset)
        val sC = 1.0 + 0.045 * meanCPrime
        val sH = 1.0 + 0.015 * meanCPrime * t
        val rT = -sin(Math.toRadians(2.0 * deltaTheta)) * rC

        val lTerm = deltaLPrime / sL
        val cTerm = deltaCPrime / sC
        val hTerm = deltaHPrime / sH
        return sqrt(
            lTerm * lTerm + cTerm * cTerm + hTerm * hTerm +
                rT * cTerm * hTerm
        )
    }

    private fun hueDegrees(blue: Double, red: Double): Double {
        if (blue == 0.0 && red == 0.0) return 0.0
        val angle = Math.toDegrees(atan2(blue, red))
        return if (angle < 0.0) angle + 360.0 else angle
    }
}
