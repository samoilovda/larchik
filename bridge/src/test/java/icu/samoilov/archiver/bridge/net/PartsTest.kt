package icu.samoilov.archiver.bridge.net

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class PartsTest {
    @Test fun namesStayInTheirFolder() {
        for ((raw, safe) in mapOf("../../etc/passwd" to "passwd", "..\\..\\a.txt" to "a.txt", ".." to "file", "." to "file", "" to "file", "/" to "file", "a/../.." to "file", ".hidden" to "hidden", "...x" to "x", " . .x" to "x",
            "a\u0000b\nc.txt" to "abc.txt", "photo\u202Egpj.exe" to "photogpj.exe", "\u2066x\u2069.txt" to "x.txt", "a\uFEFF\u200B.txt" to "a.txt", "con:a|b?.txt" to "con_a_b_.txt", "x. . ." to "x",
            "Отчёт за май.pdf" to "Отчёт за май.pdf", "写真.jpg" to "写真.jpg", "👩‍🚀.png" to "👩‍🚀.png", "и\u0306.txt" to "й.txt", "dir/sub/a.txt" to "a.txt", "dir/" to "dir", "\uD800.txt" to "txt", "\uDB40\uDC41a" to "a")) assertEquals(raw, safe, safeName(raw))
    }

    @Test fun longNamesKeepTheirEnding() {
        for (name in listOf("я".repeat(5000) + ".jpeg", "😀".repeat(300) + ".jpeg", "a".repeat(100_000) + ".jpeg")) {
            val safe = safeName(name)
            assertTrue(safe.endsWith(".jpeg") && safe.toByteArray().size in 190..200 && '\uFFFD' !in safe)
        }
        assertTrue(safeName("a." + "b".repeat(1000)).length <= 200)
        assertEquals(61, safeText("x".repeat(1_000_000)).length)
        assertEquals("ab", safeText(" \u202Ea\nb\u2028 "))
    }

    @Test fun equalNamesGetNumbers() {
        assertEquals(listOf("a.txt", "A (1).txt", "a (1) (1).txt", "a (2).txt", "b", "b (1)"), distinct(listOf("a.txt", "A.txt", "a (1).txt", "a.txt", "b", "b")))
        assertEquals(1000, distinct(List(1000) { "x" }).toSet().size)
    }

    @Test fun jsonReadsWhatItWrites() {
        val value = mapOf("a" to listOf(1L, -2L, true, null, "q\"\\\n\u0001я😀\u2028"), "b" to emptyMap<String, Any>(), "c" to 1.5)
        assertEquals(value, Json.read(Json.write(value)))
        assertEquals("/\u00e9", Json.read("\"\\/\\u00e9\""))
        for (bad in listOf("", "{", "[1,]", "{\"a\":1,}", "{\"a\":1,\"a\":2}", "{a:1}", "\"\\x\"", "\"\\u12\"", "\"\\u+123\"", "\"\n\"", "tru", "1 2", "--1", "[".repeat(100_000), "NaN", "{\"a\" 1}", "1".repeat(50)))
            assertThrows(bad.take(20), Json.Bad::class.java) { Json.read(bad) }
    }

    @Test fun onlyLocalAddresses() {
        for (good in listOf("10.0.0.1", "172.16.0.1", "172.31.255.1", "192.168.1.5", "169.254.3.4", "fe80::1", "fd00::1", "::ffff:192.168.0.1")) assertTrue(good, isLocal(InetAddress.getByName(good)))
        for (bad in listOf("8.8.8.8", "172.32.0.1", "192.169.0.1", "100.64.0.1", "127.0.0.1", "0.0.0.0", "224.0.0.167", "255.255.255.255", "::1", "::", "2001:db8::1", "fec0::1", "ff02::1", "::ffff:8.8.8.8")) assertFalse(bad, isLocal(InetAddress.getByName(bad)))
        assertEquals(InetAddress.getByName("192.168.1.5") to 1234, typedAddress(" 192.168.1.5:1234 "))
        assertEquals(PORT, typedAddress("10.0.0.2")!!.second)
        for (bad in listOf("", "example.com", "8.8.8.8", "192.168.1", "192.168.1.256", "192.168.1.5:0", "192.168.1.5:70000", "192.168.1.5/24", "127.0.0.1")) assertNull(bad, typedAddress(bad))
    }

    @Test fun devicesAreReadWithCare() {
        val print = "AB".repeat(32)
        val device = Device.read(Json.read("""{"alias":"Ка\u202Eша\n","version":"2.0","deviceModel":null,"deviceType":"fridge","fingerprint":"$print","port":53317,"protocol":"https","announce":true}"""))
        assertEquals(Device("Каша", null, null, print.lowercase()), device)
        assertEquals(device, Device.read(Json.read(Json.write(device.json()))))
        assertEquals("?", Device.read(emptyMap<String, Any>()).alias)
        assertEquals("", Device.read(mapOf("fingerprint" to "short")).fingerprint)
        for (bad in listOf("[]", "{\"port\":0}", "{\"port\":70000}", "{\"port\":\"1\"}", "{\"protocol\":\"ftp\"}")) assertThrows(bad, Json.Bad::class.java) { Device.read(Json.read(bad)) }
        assertEquals("ABAB ABAB ABAB ABAB", shortCode(normal(print)))
    }

    @Test fun offersAreReadWithCare() {
        val here = InetAddress.getByName("10.0.0.2")
        fun read(files: String) = Offer.read("""{"info":{"alias":"a"},"files":{$files}}""", here, null, 3)
        val sum = "0".repeat(64)
        val offer = read(""""1":{"id":"1","fileName":"../x.txt","size":5,"fileType":"text/plain","sha256":"$sum","preview":"hi"},"2":{"fileName":"x.txt","size":0}""")
        assertEquals(listOf("x.txt", "x (1).txt"), offer.files.map { it.name })
        assertEquals(5, offer.size)
        for (bad in listOf("", """"1":{"fileName":"a"}""", """"1":{"fileName":"a","size":-1}""", """"1":{"fileName":"a","size":1.5}""", """"1":{"size":1}""", """"1":5""", """"1":{"id":"2","fileName":"a","size":1}""", """"1":{"fileName":"a","size":1,"sha256":"zz"}""",
            """"1":{"fileName":"a","size":${Long.MAX_VALUE}},"2":{"fileName":"b","size":1}""", """"1":{"fileName":"a","size":99999999999999999999}""", (1..4).joinToString { """"$it":{"fileName":"a","size":1}""" }))
            assertThrows(bad.take(60), Json.Bad::class.java) { read(bad) }
    }
}
