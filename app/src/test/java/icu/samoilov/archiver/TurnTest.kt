package icu.samoilov.archiver

import android.content.pm.ActivityInfo
import android.view.Surface
import icu.samoilov.archiver.ui.cornerLeft
import icu.samoilov.archiver.ui.orientation
import icu.samoilov.archiver.ui.turned
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnTest {
    @Test fun screenTurnsAgainstTheDevice() {
        assertEquals(Surface.ROTATION_0, turned(355))
        assertEquals(Surface.ROTATION_270, turned(90))
        assertEquals(Surface.ROTATION_180, turned(180))
        assertEquals(Surface.ROTATION_90, turned(270))
    }

    @Test fun flatOrHalfwayOffersNothing() {
        for (angle in listOf(-1, 45, 135, 225, 315)) assertNull(turned(angle))
    }

    @Test fun phonesAndWideTabletsNameTheSameRotationDifferently() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, orientation(Surface.ROTATION_90, upright = true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, orientation(Surface.ROTATION_270, upright = true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, orientation(Surface.ROTATION_0, upright = false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, orientation(Surface.ROTATION_270, upright = false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT, orientation(Surface.ROTATION_90, upright = false))
    }

    @Test fun buttonWaitsInACornerThatIsAtTheBottomForThePerson() {
        // Turned to the left, what was the left edge of the screen is at the bottom. Turned to the right, the right one is.
        assertTrue(cornerLeft(Surface.ROTATION_0, Surface.ROTATION_90))
        assertFalse(cornerLeft(Surface.ROTATION_0, Surface.ROTATION_270))
        assertTrue(cornerLeft(Surface.ROTATION_270, Surface.ROTATION_0))
        assertFalse(cornerLeft(Surface.ROTATION_90, Surface.ROTATION_0))
    }
}
