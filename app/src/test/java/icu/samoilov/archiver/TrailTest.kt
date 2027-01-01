package icu.samoilov.archiver

import icu.samoilov.archiver.ui.Spot
import icu.samoilov.archiver.ui.Trail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrailTest {
    private val gone = mutableListOf<String>()
    private val trail = Trail<String> { gone += it }
    private val home = Spot("home", 0)
    private val root = Spot("/s", 1, "home")
    private val music = Spot("/s/m", 2, "/s")
    private val player = Spot("player", 1000)

    @Test fun deeperAndBack() {
        assertEquals(true, trail.turn(home, "home", root))
        assertEquals(true, trail.turn(root, "root", music))
        assertEquals("root", trail.under(music))
        assertEquals(false, trail.turn(music, "music", root))
        assertEquals("home", trail.under(root))
        // The picture that was under is not needed once the screen itself is there.
        assertEquals(listOf("root"), gone)
    }

    @Test fun onlyTheScreenBackLeadsTo() {
        // A shortcut goes past the folders in between.
        trail.turn(home, "home", music)
        assertNull(trail.under(music))
        trail.turn(music, "music", player)
        assertEquals("music", trail.under(player))
        assertNull(trail.under(player.copy(back = Unit)))
    }

    @Test fun sameLevelKeepsWhatIsBehind() {
        trail.turn(music, "music", player)
        val other = Spot("pdf", 1000)
        assertNull(trail.turn(player, "player", other))
        assertEquals("music", trail.under(other))
    }

    @Test fun backPastWhatWasNeverShown() {
        trail.turn(music, "music", player)
        assertEquals(false, trail.turn(player, "player", home))
        assertNull(trail.under(home))
        assertEquals(listOf("music"), gone)
    }

    @Test fun keepsFew() {
        var at = home
        repeat(16) { val next = Spot("$it", it + 1); trail.turn(at, "p$it", next); at = next }
        assertEquals(listOf("p0", "p1", "p2", "p3"), gone)
        assertEquals("p15", trail.under(at))
    }
}
