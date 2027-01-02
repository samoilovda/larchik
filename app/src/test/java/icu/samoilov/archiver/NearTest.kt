package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearTest {
    private fun after(vararg lines: String) = lines.fold(Near() to null as Near.News?) { (near, _), line -> near.take(line) }

    @Test fun `a device comes, changes in its place and goes`() {
        val (near) = after("ready\tAB CD\t53317", "peer\t1\tPhone\tmobile\tF5\t10.0.0.2\tAA\tnew\tlarchik", "peer\t2\tMac\tdesktop\t\t10.0.0.3\tBB\topen\tlocalsend", "peer\t1\tPho\\tne\tmobile\tF5\t10.0.0.2\tAA\tpaired\tlarchik")
        assertEquals(Near.Status.Ready, near.status)
        assertEquals(listOf("Pho\tne", "Mac"), near.peers.map { it.name })
        assertEquals(listOf(Near.Trust.Paired, Near.Trust.Open), near.peers.map { it.trust })
        assertEquals(listOf("2"), near.take("gone\t1").first.peers.map { it.id })
    }

    @Test fun `an offer is asked about only when all of it is known`() {
        val lines = arrayOf("offer\t7\t1\tPhone\tAA\tnone\t2\t30", "file\t7\t1\t10\ta.txt", "file\t7\t2\t20\tb/c.txt")
        assertTrue(after(*lines).first.offers.none { it.asks })
        val asked = after(*lines, "asks\t7").first
        assertEquals(listOf("a.txt", "b/c.txt"), asked.offers.single { it.asks }.files.map { it.name })
        val going = asked.take("began\t7\tin\t1\t2\t30").first
        assertTrue(going.offers.isEmpty())
        // The device was never on the list, only its offer was.
        assertEquals("Phone", going.parcels.single().name)
        val (done, news) = going.take("at\t7\t15\t1").first.take("end\t7\twhole\t2\t2")
        assertTrue(done.parcels.isEmpty())
        assertEquals(15L, (news as Near.News.End).parcel.done)
    }

    @Test fun `pairing ends either way`() {
        val near = after("peer\t1\tMac\tdesktop\t\t10.0.0.3\tBB\tnew\tlarchik", "code\t1\t123456").first
        assertEquals(Near.Pairing("1", "Mac", "123456"), near.pairing)
        near.take("paired\t1").let { (after, news) -> assertNull(after.pairing); assertEquals(Near.News.Paired("Mac"), news) }
        assertNull(near.take("unmatched\t1\tno").first.pairing)
    }

    @Test fun `numbers of a big folder come later, in the same parcel`() {
        val near = after("peer\t1\tMac\tdesktop\t\t10.0.0.3\tBB\tnew\tlarchik", "began\ts1\tout\t1\t0\t0", "began\ts1\tout\t1\t300\t9000").first
        assertEquals(listOf(9000L), near.parcels.map { it.bytes })
    }

    @Test fun `a paired device is known also when it is away`() {
        val near = after("knows\t1\tMac\tBB").first
        assertEquals(listOf("Mac"), near.known.map { it.name })
        assertTrue(near.take("unpaired\t1").first.known.isEmpty())
    }

    @Test fun `an offer there is no room for is told about and not asked`() {
        val (near, news) = after("offer\t7\t-\tPhone\t\tnone\t2\t30", "end\t7\troom\t0\t2")
        assertTrue(near.offers.isEmpty())
        assertEquals("Phone", (news as Near.News.End).parcel.name)
    }

    @Test fun `what makes no sense changes nothing`() {
        val near = after("peer\t1\tMac\tdesktop\t\t10.0.0.3\tBB\tnew\tlarchik").first
        for (line in listOf("", "peer", "peer\t1", "at\t9\tx\t1", "at\t9", "offer\t1\t1\ta\tb\tc\tmany\t1", "end\t4\twhole\t1\t1", "something new\t1")) assertEquals(line, near to null, near.take(line))
    }

    @Test fun `a folder goes with the names inside it and without links`() {
        val top = kotlin.io.path.createTempDirectory().toFile()
        try {
            top.resolve("Отпуск/a").mkdirs(); top.resolve("Отпуск/a/1.txt").writeText("one"); top.resolve("Отпуск/.larchik-1").writeText("x")
            java.nio.file.Files.createSymbolicLink(top.resolve("Отпуск/link").toPath(), top.resolve("away").also { it.mkdir(); it.resolve("2.txt").writeText("two") }.toPath())
            val (all, left) = outgoing(listOf(top.resolve("Отпуск"), top.resolve("gone")))
            assertEquals(listOf("Отпуск/a/1.txt" to 3L), all.map { it.name to it.size })
            assertEquals(2, left)
        } finally { top.sweep() }
    }

    @Test fun `the addon gets what was sent, a few times and not after the end`() {
        var now = 0L
        val sent = Sent { now }
        sent.add(listOf("/a", "/b")); sent.began("1"); sent.add(listOf("/c")); sent.began("2")
        assertFalse(sent.hand("/other"))
        assertEquals(listOf(true, true, true, false), List(4) { sent.hand("/a") })
        sent.ended("1")
        assertFalse(sent.hand("/b")); assertTrue(sent.hand("/c"))
        now = 7 * 3600_000L
        assertFalse(sent.hand("/c"))
    }
}
