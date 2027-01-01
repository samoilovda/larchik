package icu.samoilov.archiver.bridge.net

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** Both sides over loopback with real TLS, and a stranger who writes whatever it likes. */
class TransferTest {
    companion object {
        private lateinit var one: Identity
        private lateinit var two: Identity
        private val home: InetAddress = InetAddress.getByName("127.0.0.1")

        /** The JDK cannot make a certificate by itself, but its keytool can. */
        private fun make(type: String): Identity {
            val file = File.createTempFile("bridge", ".p12").apply { delete() }
            try {
                val process = ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "a", "-keyalg", type, "-dname", "CN=test", "-storetype", "PKCS12", "-keystore", file.path, "-storepass", "testtest", "-validity", "365")
                    .redirectErrorStream(true).start()
                val said = process.inputStream.readBytes().decodeToString()
                assertEquals(said, 0, process.waitFor())
                val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "testtest".toCharArray()) } }
                return Identity(store.getKey("a", "testtest".toCharArray()) as PrivateKey, store.getCertificate("a") as X509Certificate)
            } finally { file.delete() }
        }

        // LocalSend makes RSA keys, Bridge makes EC ones.
        @BeforeClass @JvmStatic fun keys() { one = make("EC"); two = make("RSA") }
    }

    private class Memory : Store {
        val saved = LinkedHashMap<String, ByteArray>()
        var started = 0
        var dropped = 0
        var room = 1L shl 30
        var hold: () -> Unit = {}
        override fun free() = room
        override fun create(name: String): Sink { synchronized(this) { started++ }; val out = ByteArrayOutputStream(); return object : Sink {
            override val output = out
            override fun commit() { hold(); synchronized(this@Memory) { saved[name] = out.toByteArray() } }
            override fun discard() { synchronized(this@Memory) { dropped++ } }
        } }
    }

    private class Data(override val name: String, val data: ByteArray, override val size: Long = data.size.toLong(), val stream: () -> InputStream = { ByteArrayInputStream(data) }) : Outgoing {
        override val type = "application/octet-stream"
        override fun open() = stream()
    }

    private val clock = ScheduledThreadPoolExecutor(2) { Thread(it).apply { isDaemon = true } }
    private val store = Memory()
    private val asked = LinkedBlockingQueue<Offer>()
    private val ends = LinkedBlockingQueue<Pair<Int, End>>()
    private val withdrawn = LinkedBlockingQueue<Offer>()
    private val met = LinkedBlockingQueue<Peer>()
    private val noRoom = LinkedBlockingQueue<Offer>()
    /** What the user taps, or null to let the question stand. */
    private var tap: Boolean? = true
    private lateinit var receiver: Receiver
    private val client by lazy { Client(two, clock) { true } }
    private val sender = Device("Отправитель", "Mac", "desktop", "", 1)
    private fun peer(print: String = one.fingerprint) = Peer(home, Device("Приёмник", null, "mobile", print, receiver.port))

    @Before fun start() = open(Limits(head = 1500, read = 1500, answer = 20_000, idle = 1000, json = 100_000, files = 50, connections = 12, perAddress = 8))

    private fun open(limits: Limits, allowed: (InetAddress) -> Boolean = { true }) {
        if (::receiver.isInitialized) receiver.close()
        receiver = Receiver(one, store, object : Listener {
            override fun met(peer: Peer) { this@TransferTest.met += peer }
            override fun asked(offer: Offer) { asked += offer; tap?.let { yes -> clock.schedule({ receiver.decide(offer, yes) }, 20, TimeUnit.MILLISECONDS) } }
            override fun withdrawn(offer: Offer) { this@TransferTest.withdrawn += offer }
            override fun ended(offer: Offer, saved: Int, how: End) { ends += saved to how }
            override fun noRoom(offer: Offer) { this@TransferTest.noRoom += offer }
        }, clock, limits, allowed) { Device("Приёмник", null, "mobile", one.fingerprint, receiver.port) }
        receiver.listen(listOf(home), 0)
    }

    @After fun stop() { receiver.close(); clock.shutdownNow() }

    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(8, TimeUnit.SECONDS) ?: throw AssertionError("nothing came")
    private fun send(vararg files: Outgoing, peer: Peer = peer()) = Sender(client, sender.copy(fingerprint = two.fingerprint), peer, files.toList())
    private fun bytes(n: Int, seed: Int = 1) = ByteArray(n).also { java.util.Random(seed.toLong()).nextBytes(it) }
    private fun sum(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    // The stranger: a TLS connection and raw bytes.
    private fun tls(): SSLSocket {
        val raw = Socket(home, receiver.port).apply { soTimeout = 8000 }
        return (two.context(Pin(one.fingerprint)).socketFactory.createSocket(raw, "127.0.0.1", receiver.port, true) as SSLSocket).apply { startHandshake() }
    }
    private fun raw(text: String, more: ByteArray = ByteArray(0)): Int = tls().use { socket ->
        try { socket.outputStream.write(text.toByteArray() + more); socket.outputStream.flush() } catch (_: IOException) {}
        try { Reply.read(socket.inputStream, 100_000).code } catch (_: IOException) { -1 }
    }
    private fun post(path: String, body: ByteArray = ByteArray(0)) = raw("POST $API$path HTTP/1.1\r\nContent-Length: ${body.size}\r\n\r\n", body)
    private fun offer(vararg files: Triple<String, Long, String?>) = Json.write(mapOf("info" to sender.json(), "files" to files.withIndex().associate { (i, f) -> "$i" to mapOf("id" to "$i", "fileName" to f.first, "size" to f.second, "fileType" to "x/y", "sha256" to f.third) }))
    /** An accepted session: the query without its file, and the tokens. */
    private fun session(vararg files: Triple<String, Long, String?>): Pair<String, Map<*, *>> {
        val answer = client.post(peer(), "/prepare-upload", Json.read(offer(*files)))
        assertEquals(200, answer.code)
        val map = Json.read(answer.text) as Map<*, *>
        return map["sessionId"] as String to map["files"] as Map<*, *>
    }

    @Test fun severalFilesArriveAsTheyWere() {
        val big = bytes(3_000_000)
        val files = arrayOf(Data("Отчёт 写真 👩‍🚀.bin", big), Data("empty.txt", ByteArray(0)), Data("../../evil", bytes(70_000, 2)), Data("evil", bytes(3)))
        val sending = send(*files)
        assertEquals(Outcome.Sent(4, 4), sending.send())
        assertEquals(sending.total, sending.sent)
        assertEquals(4 to End.Done, ends.next())
        assertEquals(listOf("Отчёт 写真 👩‍🚀.bin", "empty.txt", "evil", "evil (1)"), store.saved.keys.toList())
        store.saved.values.zip(files).forEach { (got, file) -> assertArrayEquals(file.data, got) }
        val offer = asked.next()
        assertEquals("Отправитель", offer.from.device.alias)
        assertEquals("the certificate of the sender is known", two.fingerprint, offer.proved)
        // And the next one is let in right away.
        assertEquals(Outcome.Sent(1, 1), send(Data("a", bytes(1))).send())
    }

    @Test fun nothingArrivesWithoutATap() {
        tap = false
        repeat(3) { assertEquals(Outcome.Refused, send(Data("a", bytes(10))).send()) }
        assertEquals("the fourth does not reach the screen", Outcome.TooOften, send(Data("a", bytes(10))).send())
        assertEquals(3, asked.size)
        assertEquals(0, store.started)
    }

    @Test fun noAnswerIsNo() {
        tap = null
        open(Limits(answer = 500))
        assertFalse(send(Data("a", bytes(10))).send() is Outcome.Sent)
        withdrawn.next()
        assertFalse("too late", receiver.decide(asked.next(), true))
    }

    @Test fun anotherCertificateGetsNothing() {
        assertEquals(Outcome.Stranger(0, 1), send(Data("a", bytes(10)), peer = peer(two.fingerprint)).send())
        assertTrue(asked.isEmpty())
        assertThrows(IOException::class.java) { Client(two, clock).post(peer(), "/register", null) }
    }

    @Test fun meetingTakesTheFingerprintFromTheCertificate() {
        val found = lookAt(client, sender, home, receiver.port, 1000)!!
        assertEquals(one.fingerprint, found.device.fingerprint)
        assertThrows("a listed device needs a fingerprint", IOException::class.java) { client.post(peer(""), "/register", sender.json()) }
        assertEquals("Приёмник", found.device.alias)
        assertTrue("it said hello without a fingerprint", met.isEmpty())
        for (bad in listOf("", "zz", "ab")) assertEquals(200, post("/register", Json.write(sender.copy(fingerprint = bad).json()).toByteArray()))
        assertEquals(200, post("/register", Json.write(sender.copy(fingerprint = two.fingerprint).json()).toByteArray()))
        assertEquals(two.fingerprint, met.next().device.fingerprint)
        assertTrue(met.isEmpty())
        assertEquals(200, raw("GET $API/info HTTP/1.1\r\n\r\n"))
        assertNull(client.meet(sender, Peer(home, Device("", null, null, "", 1))))
    }

    @Test fun onlyOneSessionAtATime() {
        tap = null
        val first = CompletableFuture.supplyAsync { send(Data("a", bytes(10))).send() }
        val offer = asked.next()
        assertEquals(Outcome.Busy, send(Data("b", bytes(10))).send())
        assertTrue(receiver.decide(offer, true))
        assertEquals(Outcome.Sent(1, 1), first.get(5, TimeUnit.SECONDS))
        ends.next()
        tap = true
        session(Triple("c", 5L, null))
        assertEquals(Outcome.Busy, send(Data("b", bytes(10))).send())
        assertEquals("left alone, it makes room", 0 to End.Broken, ends.next())
        assertTrue(receiver.claim())
        assertEquals("busy sending", Outcome.Busy, send(Data("b", bytes(10))).send())
        receiver.release()
        assertEquals(Outcome.Sent(1, 1), send(Data("b", bytes(10))).send())
    }

    @Test fun wrongTokensOpenNothing() {
        val (id, tokens) = session(Triple("a", 3L, null), Triple("b", 3L, null))
        val data = bytes(3)
        for (query in listOf("", "sessionId=$id&fileId=0", "sessionId=$id&fileId=0&token=x", "sessionId=$id&fileId=0&token=${tokens["1"]}", "sessionId=x&fileId=0&token=${tokens["0"]}", "sessionId=$id&fileId=9&token=${tokens["0"]}", "fileId=0&token=${tokens["0"]}"))
            assertEquals(query, 403, post("/upload?$query", data))
        assertEquals(0, store.started)
        assertEquals(200, post("/upload?sessionId=$id&fileId=0&token=${tokens["0"]}", data))
        assertEquals("the same file again", 403, post("/upload?sessionId=$id&fileId=0&token=${tokens["0"]}", data))
        assertEquals("a cancel with a wrong session does nothing", 200, post("/cancel?sessionId=x"))
        assertEquals(200, post("/upload?sessionId=$id&fileId=1&token=${tokens["1"]}", data))
        assertEquals(2 to End.Done, ends.next())
        assertEquals("the session is over", 403, post("/upload?sessionId=$id&fileId=1&token=${tokens["1"]}", data))
    }

    @Test fun neverMoreNorLessThanAnnounced() {
        fun path(s: Pair<String, Map<*, *>>, file: Int) = "/upload?sessionId=${s.first}&fileId=$file&token=${s.second["$file"]}"
        val s = session(*Array(6) { Triple("f$it", 10L, if (it == 5) sum(bytes(10)) else null) })
        assertEquals("longer", 413, post(path(s, 0), bytes(11)))
        assertEquals("shorter", 400, post(path(s, 1), bytes(9)))
        assertEquals("cut off", -1, tls().use { it.outputStream.write("POST $API${path(s, 2)} HTTP/1.1\r\nContent-Length: 10\r\n\r\nabc".toByteArray()); it.outputStream.flush(); -1 })
        assertEquals("longer in chunks", 413, raw("POST $API${path(s, 3)} HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n6\r\nabcdef\r\n6\r\nabcdef\r\n0\r\n\r\n"))
        assertEquals("chunks that fit", 200, raw("POST $API${path(s, 4)} HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n6\r\nabcdef\r\n4;x=y\r\nabcd\r\n0\r\n\r\n"))
        assertEquals("another content", 422, post(path(s, 5), bytes(10, 7)))
        assertEquals(1 to End.Broken, ends.next())
        assertEquals(listOf("f4"), store.saved.keys.toList())
        assertEquals("nothing is left of the others", store.started - 1, store.dropped)
        val good = session(Triple("sum", 10L, sum(bytes(10)).uppercase()))
        assertEquals(200, post(path(good, 0), bytes(10)))
        assertEquals(1 to End.Done, ends.next())
    }

    /** A file that waits in the middle, so that there is a middle to cancel in. */
    private fun slow(): Pair<Data, CountDownLatch> {
        val middle = CountDownLatch(1)
        val data = bytes(5_000_000)
        return Data("slow", data) { object : ByteArrayInputStream(data) {
            override fun read(to: ByteArray, from: Int, count: Int): Int { if (pos > 1_000_000) { middle.countDown(); Thread.sleep(50) }; return super.read(to, from, count) }
        } } to middle
    }

    @Test fun theSenderCancels() {
        val (file, middle) = slow()
        val sending = send(Data("first", bytes(10)), file)
        val outcome = CompletableFuture.supplyAsync { sending.send() }
        assertTrue(middle.await(5, TimeUnit.SECONDS))
        sending.cancel()
        assertEquals(Outcome.Cancelled, outcome.get(5, TimeUnit.SECONDS))
        val (saved, how) = ends.next()
        assertEquals(1, saved)
        assertTrue(how == End.ByThem || how == End.Broken)
        Thread.sleep(200)
        assertEquals(listOf("first"), store.saved.keys.toList())
        assertEquals(1, store.dropped)
    }

    @Test fun theReceiverCancels() {
        val (file, middle) = slow()
        val sending = send(file)
        val outcome = CompletableFuture.supplyAsync { sending.send() }
        assertTrue(middle.await(5, TimeUnit.SECONDS))
        assertEquals("Отправитель", receiver.cancel()!!.first.device.alias)
        assertEquals(Outcome.Broken(0, 1), outcome.get(5, TimeUnit.SECONDS))
        assertEquals(0 to End.ByUs, ends.next())
        Thread.sleep(200)
        assertTrue(store.saved.isEmpty())
        assertEquals(1, store.dropped)
    }

    @Test fun theQuestionGoesAwayWithTheOneWhoAsked() {
        tap = null
        val sending = send(Data("a", bytes(10)))
        val outcome = CompletableFuture.supplyAsync { sending.send() }
        val offer = asked.next()
        sending.cancel()
        assertEquals(Outcome.Cancelled, outcome.get(5, TimeUnit.SECONDS))
        assertSame(offer, withdrawn.next())
        assertFalse(receiver.decide(offer, true))
        // Called off in words, with the connection still open.
        val second = CompletableFuture.supplyAsync { client.post(peer(), "/prepare-upload", Json.read(offer(Triple("a", 1L, null)))).code }
        asked.next()
        assertEquals(200, post("/cancel"))
        withdrawn.next()
        assertThrows(Exception::class.java) { second.get(5, TimeUnit.SECONDS) }
    }

    @Test fun aFileThatChangedIsNotSentAsWhole() {
        val data = bytes(200_000)
        assertEquals(Outcome.Broken(1, 4), send(Data("grew", data, 199_999), Data("shrank", data, 200_001), Data("gone", data) { throw SecurityException() }, Data("fine", data)).send())
        assertEquals(listOf("fine"), store.saved.keys.toList())
    }

    @Test fun tooBigForThePhone() {
        store.room = 100
        assertFalse(send(Data("a", bytes(101))).send() is Outcome.Sent)
        noRoom.next()
        assertTrue(asked.isEmpty())
        assertEquals(Outcome.Sent(1, 1), send(Data("a", bytes(99))).send())
    }

    @Test fun garbageIsTurnedAway() {
        for ((text, code) in listOf("\r\n\r\n" to 400, "GET\r\n\r\n" to 400, "POST $API/register SPDY/3\r\n\r\n" to 400, "POST http://x/ HTTP/1.1\r\n\r\n" to 400, "GET / HTTP/1.1\r\n\r\n" to 404, "GET $API/register HTTP/1.1\r\n\r\n" to 405, "POST $API/../v2/info HTTP/1.1\r\n\r\n" to 404,
            "POST $API/register HTTP/1.1\r\nContent-Length: -1\r\n\r\n" to 400, "POST $API/register HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n" to 400, "POST $API/register HTTP/1.1\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n" to 400,
            "POST $API/register HTTP/1.1\r\nTransfer-Encoding: gzip\r\n\r\n" to 400, "POST $API/register HTTP/1.1\r\nno colon\r\n\r\n" to 400, "POST $API/register HTTP/1.1\r\nContent-Length: 999999999\r\n\r\n" to 413, "POST $API/register HTTP/1.1\r\nContent-Length: 2\r\n\r\n[]" to 400,
            "POST $API/upload?a=%zz HTTP/1.1\r\n\r\n" to 400, "POST $API/prepare-upload HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n" to 400, "POST $API/prepare-upload HTTP/1.1\r\nContent-Length: 200000\r\n\r\n" to 413,
            "GET /${"a".repeat(20_000)} HTTP/1.1\r\n\r\n" to 431, "GET / HTTP/1.1\r\n${"a: b\r\n".repeat(200)}\r\n" to 404, "GET / HTTP/1.1\r\n${(1..200).joinToString("") { "a$it: b\r\n" }}\r\n" to 431, "GET / HTTP/1.1\r\na\u0000: b\r\n\r\n" to 400))
            assertEquals(text.take(90), code, raw(text))
        // Not even TLS.
        Socket(home, receiver.port).use { it.outputStream.write("GET / HTTP/1.1\r\n\r\n".toByteArray()); it.soTimeout = 5000; try { while (it.inputStream.read() >= 0) { /* an alert */ } } catch (_: java.net.SocketException) {} }
        assertTrue(asked.isEmpty())
        assertEquals(Outcome.Sent(1, 1), send(Data("still here", bytes(5))).send())
    }

    @Test fun slowOnesAreCutOff() {
        val begun = System.nanoTime()
        tls().use { socket ->
            // A byte now and then keeps a plain timeout from ever firing.
            assertThrows(IOException::class.java) { socket.outputStream.write("GET / HTTP/1.1\r\nx: ".toByteArray()); repeat(100) { socket.outputStream.write('a'.code); socket.outputStream.flush(); Thread.sleep(100) } }
        }
        Socket(home, receiver.port).use { it.soTimeout = 8000; assertEquals("no handshake", -1, try { it.inputStream.read() } catch (_: java.net.SocketException) { -1 }) }
        assertTrue(System.nanoTime() - begun < 8_000_000_000)
        val (id, tokens) = session(Triple("a", 1000L, null))
        tls().use { it.outputStream.write("POST $API/upload?sessionId=$id&fileId=0&token=${tokens["0"]} HTTP/1.1\r\nContent-Length: 1000\r\n\r\nabc".toByteArray()); it.outputStream.flush(); assertEquals(0 to End.Broken, ends.next()) }
        assertEquals(1, store.dropped)
    }

    @Test fun aCrowdDoesNotShutTheDoorForGood() {
        val crowd = List(40) { Socket(home, receiver.port) }
        Thread.sleep(300)
        val closed = crowd.count { it.soTimeout = 50; try { it.inputStream.read() < 0 } catch (_: java.net.SocketTimeoutException) { false } catch (_: IOException) { true } }
        assertEquals(32, closed)
        crowd.forEach(::quietly)
        Thread.sleep(300)
        assertEquals(Outcome.Sent(1, 1), send(Data("a", bytes(5))).send())
    }

    @Test fun strangersFromOutsideAreNotHeard() {
        open(Limits(), ::isLocal)
        Socket(home, receiver.port).use { it.soTimeout = 5000; assertEquals(-1, try { it.inputStream.read() } catch (_: java.net.SocketException) { -1 }) }
    }

    @Test fun closingEndsEverything() {
        val (file, middle) = slow()
        val outcome = CompletableFuture.supplyAsync { send(file).send() }
        assertTrue(middle.await(5, TimeUnit.SECONDS))
        val port = receiver.port
        receiver.close()
        assertEquals(Outcome.Broken(0, 1), outcome.get(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(1, store.dropped)
        assertThrows(IOException::class.java) { Socket(home, port).close() }
    }

    /** Receivers can be hostile too. */
    @Test fun aStrangeReceiver() {
        for (answer in listOf("", "hello\r\n\r\n", "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}", "HTTP/1.1 200 OK\r\nContent-Length: 9999999999\r\n\r\n", "HTTP/1.1 200 OK\r\n\r\n" + "[".repeat(50_000), "HTTP/1.1 200 OK\r\n" + "x: y\r\n".repeat(50_000), "HTTP/1.1 302 Found\r\nLocation: http://example.com/\r\n\r\n",
            "HTTP/1.1 200 OK\r\n\r\n{\"sessionId\":5,\"files\":{}}", "HTTP/1.1 500 Oops\r\n\r\n")) ServerSocket(0, 5, home).use { server ->
            val thread = Thread { try { while (true) server.accept().use { Thread.sleep(50); it.getInputStream().read(ByteArray(10_000)); it.getOutputStream().write(answer.toByteArray()); it.getOutputStream().flush(); Thread.sleep(50) } } catch (_: IOException) {} }.apply { isDaemon = true; start() }
            val talks = "200 OK\r\nContent-Length: 2\r" in answer || "[[" in answer || " 302 " in answer || "sessionId" in answer || " 500 " in answer
            assertEquals(answer.take(60), if (talks) Outcome.Failed else Outcome.Unreachable, send(Data("a", bytes(10)), peer = Peer(home, Device("x", null, null, "", server.localPort, secure = false))).send())
            server.close(); thread.join(2000)
        }
        // Takes the offer but hands out no token that was asked for: nothing counts as sent.
        ServerSocket(0, 5, home).use { server ->
            Thread { try { server.accept().use { Thread.sleep(50); it.getInputStream().read(ByteArray(10_000)); it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n{\"sessionId\":\"a\",\"files\":{\"zz\":\"t\"}}".toByteArray()) } } catch (_: IOException) {} }.apply { isDaemon = true }.start()
            assertEquals(Outcome.Nothing, send(Data("a", bytes(10)), peer = Peer(home, Device("x", null, null, "", server.localPort, secure = false))).send())
        }
    }

    /** A LocalSend that takes only what [take] says, answers an upload with [code], and changes its certificate after [same] uploads. */
    private fun choosy(take: (String) -> Boolean, code: Int = 200, same: Int = 99, prepare: Int = 200, act: (Peer) -> Unit) = ServerSocket(0, 5, home).use { server ->
        Thread { try {
            var uploads = 0
            while (true) server.accept().use { raw ->
                val tls = (if (uploads < same) one else two).context(Pin(null)).socketFactory.createSocket(raw, "127.0.0.1", raw.port, true) as SSLSocket
                tls.useClientMode = false
                try {
                    val input = tls.inputStream
                    val request = Request.read(input)
                    val body = Body(input, request.head)
                    if (request.path.endsWith("/prepare-upload")) {
                        val files = Json.read(body.text(100_000)).let { (it as Map<*, *>)["files"] as Map<*, *> }.filterValues { take((it as Map<*, *>)["fileName"] as String) }
                        reply(tls.outputStream, prepare, if (prepare == 200) mapOf("sessionId" to "s", "files" to files.mapValues { "t" }) else null)
                    } else { while (body.read(ByteArray(8192)) >= 0) { /* dropped */ }; uploads++; reply(tls.outputStream, code) }
                } catch (_: IOException) {}
            }
        } catch (_: IOException) {} }.apply { isDaemon = true }.start()
        act(Peer(home, Device("x", null, null, one.fingerprint, server.localPort)))
    }

    @Test fun theOtherSideMayTakeOnlySome() {
        val files = arrayOf(Data("a", bytes(10)), Data("b", bytes(20)), Data("c", bytes(30)))
        choosy({ it != "b" }) { val sending = send(*files, peer = it); assertEquals(Outcome.Sent(2, 3), sending.send()); assertEquals(40, sending.total); assertEquals(40, sending.sent) }
        choosy({ false }) { assertEquals(Outcome.Nothing, send(*files, peer = it).send()) }
        choosy({ true }, prepare = 204) { assertEquals(Outcome.Nothing, send(*files, peer = it).send()) }
        choosy({ it != "b" }, code = 500) { assertEquals(Outcome.Broken(0, 3), send(*files, peer = it).send()) }
    }

    @Test fun everyAnswerHasItsOwnName() {
        for ((code, outcome) in mapOf(500 to Outcome.Failed, 400 to Outcome.Failed, 429 to Outcome.TooOften, 409 to Outcome.Busy, 403 to Outcome.Refused, 401 to Outcome.Locked))
            choosy({ true }, prepare = code) { assertEquals("$code", outcome, send(Data("a", bytes(1)), peer = it).send()) }
        choosy({ true }, same = 2) { assertEquals(Outcome.Stranger(2, 3), send(Data("a", bytes(1)), Data("b", bytes(1)), Data("c", bytes(1)), peer = it).send()) }
    }

    @Test fun whoeverKeepsAskingIsNotShownForEver() {
        tap = null
        repeat(2) { val sending = send(Data("a", bytes(10))); val out = CompletableFuture.supplyAsync { sending.send() }; asked.next(); sending.cancel(); out.get(5, TimeUnit.SECONDS); withdrawn.next() }
        store.room = 5
        assertEquals(Outcome.Failed, send(Data("big", bytes(10))).send())
        noRoom.next()
        repeat(2) { assertEquals(Outcome.TooOften, send(Data("big", bytes(10))).send()) }
        assertTrue(noRoom.isEmpty() && asked.isEmpty())
        // A yes wipes the slate.
        start(); store.room = 1000
        tap = false; repeat(2) { send(Data("a", bytes(1))).send() }
        tap = true; assertEquals(Outcome.Sent(1, 1), send(Data("a", bytes(1))).send())
        tap = false; repeat(3) { assertEquals(Outcome.Refused, send(Data("a", bytes(1))).send()) }
    }

    @Test fun sendingAndARequestExcludeEachOther() {
        tap = null
        val out = CompletableFuture.supplyAsync { send(Data("a", bytes(10))).send() }
        val offer = asked.next()
        assertFalse("a request is waiting", receiver.claim())
        receiver.decide(offer, true)
        assertEquals(Outcome.Sent(1, 1), out.get(5, TimeUnit.SECONDS))
        ends.next()
        assertTrue(receiver.claim())
        assertFalse(receiver.claim())
    }

    @Test fun savingDoesNotHoldUpTheScreen() {
        val saving = CountDownLatch(1); val go = CountDownLatch(1)
        store.hold = { saving.countDown(); go.await(5, TimeUnit.SECONDS) }
        val out = CompletableFuture.supplyAsync { send(Data("a", bytes(10))).send() }
        assertTrue(saving.await(5, TimeUnit.SECONDS))
        assertEquals(10L, CompletableFuture.supplyAsync { receiver.received }.get(1, TimeUnit.SECONDS))
        go.countDown()
        assertEquals(Outcome.Sent(1, 1), out.get(5, TimeUnit.SECONDS))
    }

    @Test fun nothingStartsAfterTheEnd() {
        val loop = java.net.NetworkInterface.getByInetAddress(home)
        Discovery(client, { Device("me", null, null, one.fingerprint) }) {}.apply { close(); announce(listOf(Network(loop, home as java.net.Inet4Address))); assertFalse(listening) }
        val late = ScheduledThreadPoolExecutor(1).apply { shutdownNow() }
        assertNull("not a crash", Client(two, late) { true }.meet(sender, peer()))
    }

    @Test fun aSearchCanBeStopped() = ServerSocket(0, 50, home).use { server ->
        val seen = java.util.concurrent.atomic.AtomicInteger()
        Thread { val kept = ArrayList<Socket>(); try { while (true) { kept += server.accept(); seen.incrementAndGet() } } catch (_: IOException) {} finally { kept.forEach(::quietly) } }.apply { isDaemon = true }.start()
        val search = Thread { try { scan(client, sender, List(300) { home }, server.localPort, {}, {}) } catch (_: InterruptedException) {} }.apply { start() }
        Thread.sleep(500)
        search.interrupt(); search.join(1000)
        assertFalse(search.isAlive)
        Thread.sleep(300)
        val then = seen.get()
        Thread.sleep(5000)
        assertEquals("no new connections", then, seen.get())
        assertTrue(then in 1..64)
    }

    @Test fun announcementsAreReadWithCare() {
        Discovery(client, { Device("me", null, null, one.fingerprint) }) {}.use { discovery ->
            val from = InetAddress.getByName("192.168.1.9")
            val told = Json.write(sender.copy(fingerprint = two.fingerprint).json(announce = true)).toByteArray()
            assertEquals(Peer(from, sender.copy(fingerprint = two.fingerprint)) to true, discovery.heard(told, from))
            assertEquals(false, discovery.heard(Json.write(sender.copy(fingerprint = two.fingerprint).json()).toByteArray(), from)!!.second)
            assertNull("from outside", discovery.heard(told, InetAddress.getByName("8.8.8.8")))
            assertNull("ourselves", discovery.heard(Json.write(Device("me", null, null, one.fingerprint).json(true)).toByteArray(), from))
            assertNull("no fingerprint", discovery.heard(Json.write(sender.json(true)).toByteArray(), from))
            for (junk in listOf(ByteArray(0), bytes(4096), "[]".toByteArray(), "{}".toByteArray())) assertNull(discovery.heard(junk, from))
        }
    }
}
