package icu.samoilov.archiver

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class WeightsTest {
    @Test fun believedForAWhile() = runBlocking {
        var now = 0L
        var counted = 0
        var took = 10L
        val folder = File("/a")
        val weights = Weights({ now }) { counted++; now += took; FileActions.Facts(counted.toLong()) }
        assertNull(weights.last(folder))
        weights.of(folder, 1)
        now += 59_000
        assertEquals(1L, weights.of(folder, 1).size)
        now += 2_000
        assertEquals(2L, weights.of(folder, 1).size)
        assertEquals("the folder itself has changed", 3L, weights.of(folder, 2).size)
        weights.doubt()
        assertEquals("the old number stays", 3L, weights.last(folder)?.size)
        took = 30_000
        assertEquals(4L, weights.of(folder, 2).size)
        now += 500_000
        assertEquals("what took long is believed longer", 4L, weights.of(folder, 2).size)
    }

    @Test fun changedWhileCounted() = runBlocking {
        var counted = 0L
        lateinit var weights: Weights
        weights = Weights({ 0 }) { if (counted++ == 0L) weights.doubt(); FileActions.Facts(counted) }
        weights.of(File("/a"), 1)
        assertEquals(2L, weights.of(File("/a"), 1).size)
    }
}
