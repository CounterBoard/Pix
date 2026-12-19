package app.pix.model

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Creates a deterministic route through same-color connected figures.
 *
 * Each figure is drawn in two chessboard passes: first the cells with the
 * seed cell's parity, then the gaps between them. The 5x5 lower-left L marker
 * used by auto-alignment and its one-cell Chebyshev border are reserved until
 * every other template cell has been processed.
 */
object PixelDrawOrder {
    private const val ROUTE_ALGORITHM_VERSION = 2

    fun create(width: Int, height: Int, colors: Array<String>): IntArray {
        require(width > 0 && height > 0)
        val count = width.toLong() * height
        require(count <= Int.MAX_VALUE && colors.size == count.toInt())

        val size = count.toInt()
        val reserved = BooleanArray(size) { index ->
            val x = index % width
            val y = index / width
            isCalibrationReserveCell(x, y, width, height)
        }
        val order = IntArray(size)
        var orderSize = 0

        // Complete all ordinary cells first, starting as close as possible to
        // the lower-left corner without touching the calibration marker.
        orderSize = appendComponents(width, height, colors, reserved, includeReserved = false, order, orderSize)

        // The calibration marker and its one-cell safety margin are deliberately
        // placed at the end, regardless of their lower-left position.
        orderSize = appendComponents(width, height, colors, reserved, includeReserved = true, order, orderSize)

        check(orderSize == size) { "Не удалось построить полный маршрут пикселизации" }
        return order
    }

    /**
     * Mask of the 5x5 L fiducial (five cells up, five right, common corner)
     * expanded by one logical cell in all eight directions.
     */
    fun isCalibrationReserveCell(x: Int, y: Int, width: Int, height: Int): Boolean {
        if (width < 7 || height < 7 || x !in 0 until width || y !in 0 until height) {
            return false
        }
        val inVerticalArmAndMargin = x <= 1 && y in (height - 6)..(height - 1)
        val inHorizontalArmAndMargin = x in 0..5 && y in (height - 2)..(height - 1)
        return inVerticalArmAndMargin || inHorizontalArmAndMargin
    }

    private fun appendComponents(
        width: Int,
        height: Int,
        colors: Array<String>,
        reserved: BooleanArray,
        includeReserved: Boolean,
        order: IntArray,
        initialOrderSize: Int
    ): Int {
        val size = width * height
        fun eligible(index: Int): Boolean = reserved[index] == includeReserved

        val parent = IntArray(size) { it }
        val componentSize = IntArray(size) { 1 }

        // Join same-color neighbours only when both belong to this route phase.
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                if (!eligible(index)) continue
                if (x + 1 < width && eligible(index + 1) && colors[index] == colors[index + 1]) {
                    union(parent, componentSize, index, index + 1)
                }
                if (y + 1 < height && eligible(index + width) &&
                    colors[index] == colors[index + width]
                ) {
                    union(parent, componentSize, index, index + width)
                }
            }
        }

        val componentOf = IntArray(size) { index ->
            if (eligible(index)) find(parent, index) else -1
        }
        val componentQueued = BooleanArray(size)
        val componentSeed = IntArray(size) { -1 }
        val componentQueue = IntArray(size)
        val cellVisited = BooleanArray(size)
        val cellQueue = IntArray(size)

        var componentHead = 0
        var componentTail = 0
        var orderSize = initialOrderSize

        // Traverse rows from bottom to top, left to right. The reserved phase
        // therefore also begins at the lower-left marker corner.
        var firstCell = -1
        for (y in height - 1 downTo 0) {
            for (x in 0 until width) {
                val index = y * width + x
                if (eligible(index)) {
                    firstCell = index
                    break
                }
            }
            if (firstCell >= 0) break
        }
        if (firstCell < 0) return orderSize

        val firstComponent = componentOf[firstCell]
        componentQueued[firstComponent] = true
        componentSeed[firstComponent] = firstCell
        componentQueue[componentTail++] = firstComponent

        while (componentHead < componentTail) {
            val component = componentQueue[componentHead++]
            val seed = componentSeed[component]
            var cellHead = 0
            var cellTail = 0
            cellQueue[cellTail++] = seed
            cellVisited[seed] = true

            // Collect the entire connected same-color figure before changing color.
            while (cellHead < cellTail) {
                val cell = cellQueue[cellHead++]
                val x = cell % width
                val y = cell / width

                fun visitNeighbour(neighbour: Int) {
                    if (!eligible(neighbour)) return
                    val neighbourComponent = componentOf[neighbour]
                    if (neighbourComponent == component) {
                        if (!cellVisited[neighbour]) {
                            cellVisited[neighbour] = true
                            cellQueue[cellTail++] = neighbour
                        }
                    } else if (!componentQueued[neighbourComponent]) {
                        componentQueued[neighbourComponent] = true
                        componentSeed[neighbourComponent] = neighbour
                        componentQueue[componentTail++] = neighbourComponent
                    }
                }

                // Deterministic lower-left growth: left, up, right, down.
                if (x > 0) visitNeighbour(cell - 1)
                if (y > 0) visitNeighbour(cell - width)
                if (x + 1 < width) visitNeighbour(cell + 1)
                if (y + 1 < height) visitNeighbour(cell + width)
            }

            // Chessboard pass 1: the parity containing this figure's seed.
            val preferredParity = ((seed % width) + (seed / width)) and 1
            for (position in 0 until cellTail) {
                val cell = cellQueue[position]
                if ((((cell % width) + (cell / width)) and 1) == preferredParity) {
                    order[orderSize++] = cell
                }
            }

            // Chessboard pass 2: fill all cells left between pass-1 cells.
            for (position in 0 until cellTail) {
                val cell = cellQueue[position]
                if ((((cell % width) + (cell / width)) and 1) != preferredParity) {
                    order[orderSize++] = cell
                }
            }
        }

        return orderSize
    }

    /** Stable fingerprint also changes when the route algorithm changes. */
    fun fingerprint(width: Int, height: Int, colors: Array<String>): Int {
        var hash = 0x811C9DC5.toInt()
        fun mix(value: Int) {
            hash = (hash xor value) * 0x01000193
        }
        mix(ROUTE_ALGORITHM_VERSION)
        mix(width)
        mix(height)
        colors.forEach { mix(it.hashCode()) }
        return hash
    }

    fun isValid(order: IntArray, cellCount: Int): Boolean {
        if (cellCount <= 0 || order.size != cellCount) return false
        val seen = BooleanArray(cellCount)
        for (index in order) {
            if (index !in 0 until cellCount || seen[index]) return false
            seen[index] = true
        }
        return true
    }

    private fun find(parent: IntArray, value: Int): Int {
        var root = value
        while (parent[root] != root) root = parent[root]

        var current = value
        while (parent[current] != current) {
            val next = parent[current]
            parent[current] = root
            current = next
        }
        return root
    }

    private fun union(parent: IntArray, sizes: IntArray, first: Int, second: Int) {
        var rootA = find(parent, first)
        var rootB = find(parent, second)
        if (rootA == rootB) return
        if (sizes[rootA] < sizes[rootB]) {
            val swap = rootA
            rootA = rootB
            rootB = swap
        }
        parent[rootB] = rootA
        sizes[rootA] += sizes[rootB]
    }
}

data class SavedPixelDrawOrder(
    val width: Int,
    val height: Int,
    val fingerprint: Int,
    val indices: IntArray
)

/** Compact binary storage for the route prepared together with the pixel art. */
object PixelDrawOrderStore {
    private const val MAGIC = 0x50495844 // "PIXD"
    private const val VERSION = 2

    fun write(file: File, width: Int, height: Int, fingerprint: Int, order: IntArray) {
        require(PixelDrawOrder.isValid(order, width * height))
        file.parentFile?.mkdirs()
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { output ->
            output.writeInt(MAGIC)
            output.writeInt(VERSION)
            output.writeInt(width)
            output.writeInt(height)
            output.writeInt(fingerprint)
            output.writeInt(order.size)
            order.forEach(output::writeInt)
        }
    }

    fun read(file: File, expectedWidth: Int, expectedHeight: Int): SavedPixelDrawOrder? =
        runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                val width = input.readInt()
                val height = input.readInt()
                val fingerprint = input.readInt()
                val count = input.readInt()
                if (width != expectedWidth || height != expectedHeight ||
                    count.toLong() != width.toLong() * height.toLong()
                ) return null

                val indices = IntArray(count) { input.readInt() }
                if (input.read() != -1 || !PixelDrawOrder.isValid(indices, count)) return null
                SavedPixelDrawOrder(width, height, fingerprint, indices)
            }
        }.getOrNull()
}
