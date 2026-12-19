package app.pix.automation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Detects a monochrome 1-2-4 calibration marker:
 *
 *   white
 *
 *   white  white
 *
 *   white  white  white  white
 *
 * White cells are separated by one dark game cell. The upper-left cell is
 * the origin; the detector measures game-cell pitch from the repeated pattern.
 */
object BoardScaleCalibrator {
    data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        val rightExclusive: Int get() = left + width
        val bottomExclusive: Int get() = top + height
    }

    data class Marker(val cellWidth: Double, val cellHeight: Double, val bounds: Bounds)

    sealed interface Detection {
        data class Found(val marker: Marker) : Detection
        data object NotFound : Detection
        data object Ambiguous : Detection
    }

    enum class Advice { SHRINK_MAP, ENLARGE_MAP, MATCH, CHECK_PROPORTIONS }

    private data class Component(
        val left: Int, val top: Int, val width: Int, val height: Int, val area: Int
    ) {
        val centerX get() = left + (width - 1) / 2.0
        val centerY get() = top + (height - 1) / 2.0
        val right get() = left + width
        val bottom get() = top + height
    }

    private const val MIN_SIDE = 2
    private const val WHITE_MIN = 178
    private const val WHITE_CHANNEL_SPREAD = 78
    private const val MIN_DENSITY = 0.38
    private const val POSITION_TOLERANCE = 0.38
    private const val SIZE_TOLERANCE = 0.48
    private const val DEFAULT_SCALE_TOLERANCE_RATIO = 0.05
    private const val MIN_SCALE_TOLERANCE_PX = 0.75

    // The seven white-cell centers, in game-cell units from the first cell.
    private val pattern = arrayOf(
        0 to 0,
        0 to 2, 2 to 2,
        0 to 4, 2 to 4, 4 to 4, 6 to 4
    )

    fun detect(
        screenWidth: Int,
        screenHeight: Int,
        pixels: IntArray,
        searchArea: Bounds
    ): Detection {
        if (screenWidth <= 0 || screenHeight <= 0 ||
            pixels.size != screenWidth * screenHeight ||
            searchArea.left < 0 || searchArea.top < 0 ||
            searchArea.width <= 0 || searchArea.height <= 0 ||
            searchArea.rightExclusive > screenWidth ||
            searchArea.bottomExclusive > screenHeight
        ) return Detection.NotFound

        val w = searchArea.width
        val h = searchArea.height
        val sizeLong = w.toLong() * h.toLong()
        if (sizeLong <= 0L || sizeLong > Int.MAX_VALUE) return Detection.NotFound
        val size = sizeLong.toInt()
        val white = BooleanArray(size)
        for (y in 0 until h) {
            val src = (searchArea.top + y) * screenWidth + searchArea.left
            val dst = y * w
            for (x in 0 until w) white[dst + x] = isWhite(pixels[src + x])
        }

        val queue = IntArray(size)
        val components = mutableListOf<Component>()
        for (start in 0 until size) {
            if (!white[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            white[start] = false
            var minX = start % w
            var maxX = minX
            var minY = start / w
            var maxY = minY
            var area = 0
            while (head < tail) {
                val index = queue[head++]
                val x = index % w
                val y = index / w
                area++
                minX = minOf(minX, x); maxX = maxOf(maxX, x)
                minY = minOf(minY, y); maxY = maxOf(maxY, y)
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val ni = ny * w + nx
                    if (white[ni]) {
                        white[ni] = false
                        queue[tail++] = ni
                    }
                }
            }
            val cw = maxX - minX + 1
            val ch = maxY - minY + 1
            if (cw >= MIN_SIDE && ch >= MIN_SIDE &&
                area.toDouble() / (cw * ch) >= MIN_DENSITY
            ) {
                components += Component(
                    searchArea.left + minX, searchArea.top + minY, cw, ch, area
                )
            }
        }
        if (components.size < pattern.size) return Detection.NotFound

        val matches = mutableListOf<Marker>()
        for (anchor in components) {
            val cellW = anchor.width.toDouble()
            val cellH = anchor.height.toDouble()
            val selected = mutableListOf<Component>()
            var valid = true
            for ((xUnits, yUnits) in pattern) {
                val expectedX = anchor.centerX + xUnits * cellW
                val expectedY = anchor.centerY + yUnits * cellH
                val candidates = components.filter { candidate ->
                    abs(candidate.centerX - expectedX) <= max(1.0, cellW * POSITION_TOLERANCE) &&
                        abs(candidate.centerY - expectedY) <= max(1.0, cellH * POSITION_TOLERANCE) &&
                        abs(candidate.width - cellW) <= max(1.0, cellW * SIZE_TOLERANCE) &&
                        abs(candidate.height - cellH) <= max(1.0, cellH * SIZE_TOLERANCE)
                }.sortedBy { abs(it.centerX - expectedX) + abs(it.centerY - expectedY) }
                val found = candidates.firstOrNull { candidate -> selected.none { it === candidate } }
                if (found == null) {
                    valid = false
                    break
                }
                selected += found
            }
            if (!valid) continue

            // Reject a match if an extra bright component sits inside the
            // marker's footprint; this reduces accidental matches on UI text.
            val left = selected.minOf { it.left }
            val top = selected.minOf { it.top }
            val right = selected.maxOf { it.right }
            val bottom = selected.maxOf { it.bottom }
            val extras = components.filter { it.centerX >= left && it.centerX < right &&
                it.centerY >= top && it.centerY < bottom }
            if (extras.size != pattern.size) continue

            val avgW = selected.map { it.width.toDouble() }.average()
            val avgH = selected.map { it.height.toDouble() }.average()
            if (selected.any {
                    abs(it.width - avgW) > max(1.0, avgW * SIZE_TOLERANCE) ||
                    abs(it.height - avgH) > max(1.0, avgH * SIZE_TOLERANCE)
                }
            ) continue

            val measuredW = (selected[1].centerX - selected[0].centerX +
                (selected[2].centerX - selected[1].centerX) +
                (selected[4].centerX - selected[3].centerX) +
                (selected[5].centerX - selected[4].centerX) +
                (selected[6].centerX - selected[5].centerX)) / 5.0
            val measuredH = ((selected[1].centerY - selected[0].centerY) +
                (selected[3].centerY - selected[1].centerY)) / 4.0
            // Horizontal steps are two cells; vertical rows are also two cells.
            val pitchW = measuredW / 2.0
            val pitchH = measuredH
            if (pitchW < MIN_SIDE || pitchH < MIN_SIDE ||
                abs(pitchW - pitchH) > max(1.0, (pitchW + pitchH) * 0.18)
            ) continue

            val bounds = Bounds(left, top, right - left, bottom - top)
            val candidate = Marker(pitchW, pitchH, bounds)
            if (matches.none { closeMarker(it, candidate) }) matches += candidate
        }

        return when (matches.size) {
            0 -> Detection.NotFound
            1 -> Detection.Found(matches.single())
            else -> Detection.Ambiguous
        }
    }

    fun compare(
        templateCellWidth: Double,
        templateCellHeight: Double,
        gameCellWidth: Double,
        gameCellHeight: Double,
        toleranceRatio: Double = DEFAULT_SCALE_TOLERANCE_RATIO
    ): Advice {
        if (templateCellWidth <= 0.0 || templateCellHeight <= 0.0 ||
            gameCellWidth <= 0.0 || gameCellHeight <= 0.0
        ) return Advice.CHECK_PROPORTIONS
        val tx = max(MIN_SCALE_TOLERANCE_PX, gameCellWidth * toleranceRatio)
        val ty = max(MIN_SCALE_TOLERANCE_PX, gameCellHeight * toleranceRatio)
        val dx = templateCellWidth - gameCellWidth
        val dy = templateCellHeight - gameCellHeight
        return when {
            dx < -tx && dy < -ty -> Advice.SHRINK_MAP
            dx > tx && dy > ty -> Advice.ENLARGE_MAP
            abs(dx) <= tx && abs(dy) <= ty -> Advice.MATCH
            else -> Advice.CHECK_PROPORTIONS
        }
    }

    private fun isWhite(argb: Int): Boolean {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return minOf(r, g, b) >= WHITE_MIN &&
            maxOf(r, g, b) - minOf(r, g, b) <= WHITE_CHANNEL_SPREAD
    }

    private fun closeMarker(a: Marker, b: Marker): Boolean =
        abs(a.bounds.left - b.bounds.left) <= 1 &&
            abs(a.bounds.top - b.bounds.top) <= 1 &&
            abs(a.cellWidth - b.cellWidth) < 0.75 &&
            abs(a.cellHeight - b.cellHeight) < 0.75
}
