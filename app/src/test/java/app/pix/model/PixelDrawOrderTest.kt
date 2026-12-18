package app.pix.model

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PixelDrawOrderTest {
    @Test
    fun startsAtTheLowerLeftCell() {
        val width = 4
        val height = 3
        val colors = Array(width * height) { "#EF4444" }

        val order = PixelDrawOrder.create(width, height, colors)

        assertEquals((height - 1) * width, order.first())
    }

    @Test
    fun visitsEveryCellExactlyOnce() {
        val colors = arrayOf(
            "A", "A", "B", "B",
            "A", "C", "B", "D",
            "E", "E", "E", "D"
        )

        val order = PixelDrawOrder.create(4, 3, colors)

        assertTrue(PixelDrawOrder.isValid(order, colors.size))
    }

    @Test
    fun completesEachConnectedSameColorRegionBeforeSwitching() {
        val width = 4
        val height = 3
        val colors = arrayOf(
            "A", "A", "B", "B",
            "A", "C", "B", "D",
            "E", "E", "E", "D"
        )
        val order = PixelDrawOrder.create(width, height, colors)

        // The lower-left E patch is the first connected region and is fully
        // traversed before any cell from another color region.
        assertArrayEquals(intArrayOf(8, 9, 10), order.take(3).toIntArray())

        val regionOf = IntArray(colors.size) { -1 }
        var regionId = 0
        for (start in colors.indices) {
            if (regionOf[start] != -1) continue
            val queue = ArrayDeque<Int>()
            queue.addLast(start)
            regionOf[start] = regionId
            while (queue.isNotEmpty()) {
                val cell = queue.removeFirst()
                val x = cell % width
                val y = cell / width
                val neighbours = intArrayOf(
                    if (x > 0) cell - 1 else -1,
                    if (y > 0) cell - width else -1,
                    if (x + 1 < width) cell + 1 else -1,
                    if (y + 1 < height) cell + width else -1
                )
                for (next in neighbours) {
                    if (next >= 0 && regionOf[next] == -1 && colors[next] == colors[start]) {
                        regionOf[next] = regionId
                        queue.addLast(next)
                    }
                }
            }
            regionId++
        }

        val completedRegions = mutableSetOf<Int>()
        var previousRegion = -1
        for (cell in order) {
            val currentRegion = regionOf[cell]
            if (currentRegion != previousRegion) {
                assertTrue("A completed color region must not be revisited", currentRegion !in completedRegions)
                if (previousRegion != -1) completedRegions.add(previousRegion)
                previousRegion = currentRegion
            }
        }
    }

    @Test
    fun routeIsDeterministic() {
        val colors = arrayOf("A", "B", "A", "B", "A", "B", "A", "B")
        assertArrayEquals(
            PixelDrawOrder.create(4, 2, colors),
            PixelDrawOrder.create(4, 2, colors)
        )
    }

    @Test
    fun routeStoreRoundTripsAndChecksGridDimensions() {
        val colors = arrayOf("A", "A", "B", "C", "B", "C")
        val order = PixelDrawOrder.create(3, 2, colors)
        val fingerprint = PixelDrawOrder.fingerprint(3, 2, colors)
        val file = File.createTempFile("pix-route", ".bin")
        try {
            PixelDrawOrderStore.write(file, 3, 2, fingerprint, order)
            val restored = PixelDrawOrderStore.read(file, 3, 2)
            assertNotNull(restored)
            assertEquals(fingerprint, restored!!.fingerprint)
            assertArrayEquals(order, restored.indices)
            assertNull(PixelDrawOrderStore.read(file, 2, 3))
        } finally {
            file.delete()
        }
    }
}
