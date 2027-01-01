package icu.samoilov.archiver.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class PanelsTest {
    @Test fun `neither panel gets too narrow and the choice comes back with the room`() {
        assertEquals(.5f, fit(.5f, 1016.dp), 0f)
        assertEquals(.28f, fit(.1f, 1016.dp), .001f); assertEquals(.72f, fit(.9f, 1016.dp), .001f)
        assertEquals(.5f, fit(.9f, 400.dp), 0f)
        assertEquals(.8f, fit(.8f, 1416.dp), .01f)
    }

    @Test fun `the border moves from the keyboard only between two panels`() {
        fun press(code: Int, both: Boolean) = command(code, Screen.Files, ctrl = true, shift = true, both = both)
        assertEquals(Command.BorderLeft, press(android.view.KeyEvent.KEYCODE_DPAD_LEFT, true))
        assertEquals(Command.BorderRight, press(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, true))
        assertNull(press(android.view.KeyEvent.KEYCODE_DPAD_LEFT, false))
    }
}
