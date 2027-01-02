package icu.samoilov.archiver.ui

import org.junit.Assert.*
import org.junit.Test

class RunnerTest {
    @Test fun `both ends can be reached`() {
        val place = Stand(0f, 10, 2127)
        assertEquals(0, place.item(0f)); assertEquals(2117, place.item(1f)); assertEquals(2117, place.item(7f))
        assertEquals(1f, Stand(2117f, 10, 2127).share, 0f)
    }

    @Test fun `only long lists have a handle`() {
        assertFalse(Stand(0f, 10, 30).long); assertTrue(Stand(0f, 10, 31).long); assertFalse(Stand(0f, 0, 0).long)
        assertEquals(0f, Stand(0f, 10, 5).share, 0f)
    }
}
