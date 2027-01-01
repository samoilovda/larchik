package icu.samoilov.archiver.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class PanelsTest {
    @Test fun `neither panel gets too narrow and the choice comes back with the room`() {
        assertEquals(.5f, fit(.5f, 1012.dp), 0f)
        assertEquals(.28f, fit(.1f, 1012.dp), .001f); assertEquals(.72f, fit(.9f, 1012.dp), .001f)
        assertEquals(.5f, fit(.9f, 400.dp), 0f)
        assertEquals(.8f, fit(.8f, 1412.dp), .01f)
    }
}
