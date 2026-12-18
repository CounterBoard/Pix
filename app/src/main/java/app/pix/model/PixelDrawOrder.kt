package app.pix.model

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Builds a human-like route through an image:
 * 1. Start at the lower-left cell.
 * 2. Fill its complete 4-connected same-color region with breadth-first growth.
 * 3. Move to a neighbouring color region and grow that region in the same way.
 *
 * The result contains every logical cell exactly once and is deterministic.
 */
object PixelDrawOrder {
    fun create(width: Int, height: Int, colors: Array<String>): IntArray {
        require(width > 0 && height > 0)
        val count = width.toLong() * height
        require(count <= Int.MAX_VALUE && colors.size == count.toInt())

        val size = count.toInt()
        val parent = IntArray(size) { it }
        val componentSize = IntArray(size) { 1 }

        // Join horizontally and vertically adjacent cells of the same color.
        for (y in 0 until height) {
            val rowStart = y * width
            for (x in 0 until width) {
                val index = rowStart + x
                if (x + 1 < width && colors[index] == colors[index + 1]) {
                    union(parent, componentSize, index, index + 1)
                }
                if (y + 1 < height && colors[index] == colors[index + width]) {
                    union(parent, componentSize, index, index + width)
                }
            }
        }

        val componentOf = IntArray(size) { find(parent, it) }
        val componentQueued = BooleanArray(size)
        val componentSeed = IntArray(size) { -1 }
        val componentQueue = IntArray(size)
        val cellVisited = BooleanArray(size)
        val cellQueue = IntArray(size)
        val order = IntArray(size)

        var componentHead = 0
        var componentTail = 0
        var orderSize = 0

        // Logical coordinates start at the upper-left, so lower-left is the
        // first cell of the last row.
        val firstCell = (height - 1) * width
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

            // Finish this whole connected color patch before switching to a
            // different patch. Neighbour order makes the route reproducible.
            while (cellHead < cellTail) {
                val cell = cellQueue[cellHead++]
                order[orderSize++] = cell
                val x = cell % width
                val y = cell / width

                if (x > 0) {
                    val neighbour = cell - 1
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

                if (y > 0) {
                    val neighbour = cell - width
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

                if (x + 1 < width) {
                    val neighbour = cell + 1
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

                if (y + 1 < height) {
                    val neighbour = cell + width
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
            }
        }

        check(orderSize == size) { "Не удалось построить полный маршрут пикселизации" }
        return order
    }

    /** Stable fingerprint ties a saved route to the exact prepared color grid. */
    fun fingerprint(width: Int, height: Int, colors: Array<String>): Int {
        var hash = 0x811C9DC5.toInt()
        fun mix(value: Int) {
            hash = (hash xor value) * 0x01000193
        }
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
    private const val VERSION = 1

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
